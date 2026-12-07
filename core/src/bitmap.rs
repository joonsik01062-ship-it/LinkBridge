//! 재개용 청크 비트맵(규격 5.6, 5.7 청크 수신 규칙).
//!
//! 선로 표현은 두 가지다: 닫힌 구간 목록 `[[시작, 끝], ...]`(메시지 전체에서 2,000개 이하), 그리고
//! 구간이 너무 많을 때의 Base64 비트맵(`have_bitmap: [{file_index, bitmap}]`). 비트맵의 비트
//! 순서는 **MSB 우선**(청크 0 = 첫 바이트의 최상위 비트 0x80)이다.
//!
//! 모든 연산은 64비트 워드 단위라 비용이 `chunk_count / 64`와 구간 수에 비례한다(비트 단위 반복
//! 없음). `chunk_count`는 [`MAX_CHUNK_COUNT`]로 제한된다.

use crate::error::ErrorCode;
use crate::message::{b64_encode, HaveBitmapEntry, HaveEntry};
use base64::{engine::general_purpose::STANDARD, Engine};

/// 한 메시지의 `have` 구간 총합 상한. 넘으면 `have_bitmap`을 쓴다.
pub const MAX_RANGES_ON_WIRE: usize = 2000;
/// 한 파일의 chunk_count 상한(2^22).
pub const MAX_CHUNK_COUNT: u32 = 4_194_304;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChunkBitmap {
    count: u32,
    /// 청크 i는 `words[i / 64]`의 비트 `i % 64`(LSB 기준). 범위 밖 비트는 항상 0.
    words: Vec<u64>,
    received: u32,
}

/// 선로에 실을 표현.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HaveWire {
    Ranges(Vec<[u32; 2]>),
    Bitmap(String),
}

/// 한 파일의 `have` 항목(구간 또는 비트맵).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HaveItem {
    Ranges(HaveEntry),
    Bitmap(HaveBitmapEntry),
}

impl ChunkBitmap {
    /// `chunk_count`가 [`MAX_CHUNK_COUNT`]를 넘으면 `InconsistentOffer`(3011).
    pub fn new(chunk_count: u32) -> Result<Self, ErrorCode> {
        if chunk_count > MAX_CHUNK_COUNT {
            return Err(ErrorCode::InconsistentOffer);
        }
        Ok(ChunkBitmap {
            count: chunk_count,
            words: vec![0; (chunk_count as usize).div_ceil(64)],
            received: 0,
        })
    }

    pub fn chunk_count(&self) -> u32 {
        self.count
    }

    pub fn received(&self) -> u32 {
        self.received
    }

    pub fn is_complete(&self) -> bool {
        self.received == self.count
    }

    pub fn contains(&self, idx: u32) -> bool {
        idx < self.count && self.words[(idx / 64) as usize] >> (idx % 64) & 1 == 1
    }

    /// 청크 하나를 기록한다. 새로 기록되면 `Ok(true)`, 중복이면 `Ok(false)`(다시 쓰지 말고 ACK는
    /// 정상), 범위 밖이면 `ChunkOutOfRange`(3009, 전송 취소 사유).
    pub fn record(&mut self, idx: u32) -> Result<bool, ErrorCode> {
        if idx >= self.count {
            return Err(ErrorCode::ChunkOutOfRange);
        }
        let w = &mut self.words[(idx / 64) as usize];
        let bit = 1u64 << (idx % 64);
        if *w & bit != 0 {
            return Ok(false);
        }
        *w |= bit;
        self.received += 1;
        Ok(true)
    }

    /// 0번부터 연속으로 받은 마지막 청크 번호. 하나도 없으면 -1.
    pub fn ack_through(&self) -> i64 {
        let mut n: i64 = 0;
        for w in &self.words {
            if *w == u64::MAX {
                n += 64;
                continue;
            }
            n += i64::from((!*w).trailing_zeros());
            break;
        }
        n.min(i64::from(self.count)) - 1
    }

    /// `from` 이상에서 비트가 `want`인 첫 청크 번호. 없으면 `count`. 워드 단위로 건너뛴다.
    fn find_next(&self, from: u32, want: bool) -> u32 {
        if from >= self.count {
            return self.count;
        }
        let mut wi = (from / 64) as usize;
        let load = |i: usize| if want { self.words[i] } else { !self.words[i] };
        let mut w = load(wi) & (u64::MAX << (from % 64));
        loop {
            if w != 0 {
                let idx = wi as u64 * 64 + u64::from(w.trailing_zeros());
                return idx.min(u64::from(self.count)) as u32;
            }
            wi += 1;
            if wi >= self.words.len() {
                return self.count;
            }
            w = load(wi);
        }
    }

    fn collect(&self, want: bool) -> Vec<[u32; 2]> {
        let mut out = Vec::new();
        let mut i = self.find_next(0, want);
        while i < self.count {
            let end = self.find_next(i, !want);
            out.push([i, end - 1]);
            i = self.find_next(end, want);
        }
        out
    }

    /// 받은 청크의 닫힌 구간 목록(오름차순, 인접 구간은 합쳐짐).
    pub fn ranges(&self) -> Vec<[u32; 2]> {
        self.collect(true)
    }

    /// 아직 못 받은 청크의 닫힌 구간 목록(재개 시 보내야 할 것).
    pub fn missing_ranges(&self) -> Vec<[u32; 2]> {
        self.collect(false)
    }

    fn set_range(&mut self, s: u32, e: u32) {
        let (sw, ew) = ((s / 64) as usize, (e / 64) as usize);
        let lo = u64::MAX << (s % 64);
        let hi = u64::MAX >> (63 - e % 64);
        if sw == ew {
            self.words[sw] |= lo & hi;
        } else {
            self.words[sw] |= lo;
            for w in &mut self.words[sw + 1..ew] {
                *w = u64::MAX;
            }
            self.words[ew] |= hi;
        }
    }

    fn recount(&mut self) {
        self.received = self.words.iter().map(|w| w.count_ones()).sum();
    }

    /// 구간 목록으로 복원. 한도(5.6): 구간 수 <= 2,000(`Malformed`), 각 구간 `start <= end`
    /// (`Malformed`), `end < chunk_count`(`ChunkOutOfRange`), **구간 길이 합계(겹침 포함) <=
    /// chunk_count**(`Malformed`). 겹치거나 정렬되지 않은 구간은 허용하고 합친다. 비용은 구간 수와
    /// `chunk_count / 64`에 비례한다.
    pub fn from_ranges(chunk_count: u32, ranges: &[[u32; 2]]) -> Result<Self, ErrorCode> {
        let mut b = ChunkBitmap::new(chunk_count)?;
        if ranges.len() > MAX_RANGES_ON_WIRE {
            return Err(ErrorCode::Malformed);
        }
        let mut total: u64 = 0;
        for [s, e] in ranges {
            if s > e {
                return Err(ErrorCode::Malformed);
            }
            if *e >= chunk_count {
                return Err(ErrorCode::ChunkOutOfRange);
            }
            total += u64::from(*e) - u64::from(*s) + 1;
            if total > u64::from(chunk_count) {
                return Err(ErrorCode::Malformed);
            }
            b.set_range(*s, *e);
        }
        b.recount();
        Ok(b)
    }

    /// MSB 우선 비트맵 바이트(길이 = ceil(count/8), 남는 비트는 0).
    pub fn to_bytes(&self) -> Vec<u8> {
        let n = (self.count as usize).div_ceil(8);
        (0..n)
            .map(|k| ((self.words[k / 8] >> ((k % 8) * 8)) as u8).reverse_bits())
            .collect()
    }

    /// 비트맵 바이트에서 복원. 길이가 다르거나 남는 비트가 1이면 `Malformed`.
    pub fn from_bytes(chunk_count: u32, bytes: &[u8]) -> Result<Self, ErrorCode> {
        let mut b = ChunkBitmap::new(chunk_count)?;
        if bytes.len() != (chunk_count as usize).div_ceil(8) {
            return Err(ErrorCode::Malformed);
        }
        if let Some(last) = bytes.last() {
            let used = chunk_count % 8;
            if used != 0 && last & (0xFFu8 >> used) != 0 {
                return Err(ErrorCode::Malformed);
            }
        }
        for (k, byte) in bytes.iter().enumerate() {
            b.words[k / 8] |= u64::from(byte.reverse_bits()) << ((k % 8) * 8);
        }
        b.recount();
        Ok(b)
    }

    pub fn from_base64(chunk_count: u32, s: &str) -> Result<Self, ErrorCode> {
        let bytes = STANDARD.decode(s).map_err(|_| ErrorCode::Malformed)?;
        Self::from_bytes(chunk_count, &bytes)
    }

    /// 선로 표현 선택: 구간이 2,000개 이하면 구간 목록, 넘으면 Base64 비트맵.
    pub fn to_wire(&self) -> HaveWire {
        let r = self.ranges();
        if r.len() > MAX_RANGES_ON_WIRE {
            HaveWire::Bitmap(b64_encode(&self.to_bytes()))
        } else {
            HaveWire::Ranges(r)
        }
    }

    /// 한 파일의 `have` 항목. 구간이 2,000개를 넘으면 `have_bitmap` 항목으로 바꾼다.
    /// (여러 파일을 한 메시지에 담을 때의 총합 한도는 [`build_have`]가 지킨다.)
    pub fn to_have_entry(&self, file_index: u32) -> HaveItem {
        match self.to_wire() {
            HaveWire::Ranges(ranges) => HaveItem::Ranges(HaveEntry { file_index, ranges }),
            HaveWire::Bitmap(bitmap) => HaveItem::Bitmap(HaveBitmapEntry { file_index, bitmap }),
        }
    }

    pub fn to_have_bitmap_entry(&self, file_index: u32) -> HaveBitmapEntry {
        HaveBitmapEntry {
            file_index,
            bitmap: b64_encode(&self.to_bytes()),
        }
    }
}

/// 여러 파일의 비트맵을 `FILE_ACCEPT`/`TRANSFER_RESUME`의 `have`/`have_bitmap`으로 만든다.
/// **메시지 전체의 구간 합계가 2,000개를 넘지 않도록** 앞 파일부터 구간 목록을 쓰고, 남은 예산에
/// 안 들어가는 파일은 비트맵으로 바꾼다. 결과 JSON이 64 KiB 제어 프레임에 들어가는지는 호출 측이
/// `encode_frame`으로 확인한다(큰 비트맵 문제는 OPEN_QUESTIONS).
pub fn build_have(files: &[(u32, &ChunkBitmap)]) -> (Vec<HaveEntry>, Vec<HaveBitmapEntry>) {
    let mut budget = MAX_RANGES_ON_WIRE;
    let (mut have, mut maps) = (Vec::new(), Vec::new());
    for (idx, bm) in files {
        let r = bm.ranges();
        if r.len() <= budget {
            budget -= r.len();
            have.push(HaveEntry {
                file_index: *idx,
                ranges: r,
            });
        } else {
            maps.push(bm.to_have_bitmap_entry(*idx));
        }
    }
    (have, maps)
}

/// 윈도우 검사(5.7): `chunk_index > ack_through + window`이면 `WindowExceeded`(3010).
/// 호출 측이 같은 전송에서 3회 반복되면 전송을 취소한다. 정수 오버플로로 패닉하지 않는다.
pub fn check_window(chunk_index: u32, ack_through: i64, window: u32) -> Result<(), ErrorCode> {
    if i64::from(chunk_index) > ack_through.saturating_add(i64::from(window)) {
        Err(ErrorCode::WindowExceeded)
    } else {
        Ok(())
    }
}
