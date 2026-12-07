//! 재개용 청크 비트맵(규격 5.6, 5.7 청크 수신 규칙).
//!
//! 선로 표현은 두 가지다: 닫힌 구간 목록 `[[시작, 끝], ...]`(2,000개 이하), 그리고 구간이 너무
//! 많을 때의 Base64 비트맵. 비트맵의 비트 순서는 규격에 없어 **MSB 우선**(청크 0 = 첫 바이트의
//! 최상위 비트)으로 정했다(OPEN_QUESTIONS 참고).

use crate::error::ErrorCode;
use crate::message::{b64_encode, HaveBitmapEntry, HaveEntry};
use base64::{engine::general_purpose::STANDARD, Engine};

/// 이 개수를 넘으면 `have` 대신 `have_bitmap`을 쓴다.
pub const MAX_RANGES_ON_WIRE: usize = 2000;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChunkBitmap {
    count: u32,
    words: Vec<u64>,
    received: u32,
}

/// 선로에 실을 표현.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HaveWire {
    Ranges(Vec<[u32; 2]>),
    Bitmap(String),
}

impl ChunkBitmap {
    pub fn new(chunk_count: u32) -> Self {
        ChunkBitmap {
            count: chunk_count,
            words: vec![0; (chunk_count as usize).div_ceil(64)],
            received: 0,
        }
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

    fn collect(&self, want: bool) -> Vec<[u32; 2]> {
        let mut out = Vec::new();
        let mut start: Option<u32> = None;
        for i in 0..self.count {
            let has = self.contains(i) == want;
            match (has, start) {
                (true, None) => start = Some(i),
                (false, Some(s)) => {
                    out.push([s, i - 1]);
                    start = None;
                }
                _ => {}
            }
        }
        if let Some(s) = start {
            out.push([s, self.count - 1]);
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

    /// 구간 목록으로 복원. `start > end` -> `Malformed`, `end >= chunk_count` -> `ChunkOutOfRange`.
    /// 겹치거나 정렬되지 않은 구간은 허용하고 합친다.
    pub fn from_ranges(chunk_count: u32, ranges: &[[u32; 2]]) -> Result<Self, ErrorCode> {
        let mut b = ChunkBitmap::new(chunk_count);
        for [s, e] in ranges {
            if s > e {
                return Err(ErrorCode::Malformed);
            }
            if *e >= chunk_count {
                return Err(ErrorCode::ChunkOutOfRange);
            }
            for i in *s..=*e {
                b.record(i)?;
            }
        }
        Ok(b)
    }

    /// MSB 우선 비트맵 바이트(길이 = ceil(count/8), 남는 비트는 0).
    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = vec![0u8; (self.count as usize).div_ceil(8)];
        for i in 0..self.count {
            if self.contains(i) {
                out[(i / 8) as usize] |= 0x80 >> (i % 8);
            }
        }
        out
    }

    /// 비트맵 바이트에서 복원. 길이가 다르거나 남는 비트가 1이면 `Malformed`.
    pub fn from_bytes(chunk_count: u32, bytes: &[u8]) -> Result<Self, ErrorCode> {
        if bytes.len() != (chunk_count as usize).div_ceil(8) {
            return Err(ErrorCode::Malformed);
        }
        let mut b = ChunkBitmap::new(chunk_count);
        for i in 0..chunk_count {
            if bytes[(i / 8) as usize] & (0x80 >> (i % 8)) != 0 {
                b.record(i)?;
            }
        }
        if let Some(last) = bytes.last() {
            let used = chunk_count % 8;
            if used != 0 && last & (0xFFu8 >> used) != 0 {
                return Err(ErrorCode::Malformed);
            }
        }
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

    /// `FILE_ACCEPT.have` / `TRANSFER_RESUME.have` 항목으로.
    pub fn to_have_entry(&self, file_index: u32) -> HaveEntry {
        HaveEntry {
            file_index,
            ranges: self.ranges(),
        }
    }

    pub fn to_have_bitmap_entry(&self, file_index: u32) -> HaveBitmapEntry {
        HaveBitmapEntry {
            file_index,
            bitmap: b64_encode(&self.to_bytes()),
        }
    }
}

/// 윈도우 검사(5.7): `chunk_index > ack_through + window`이면 `WindowExceeded`(3010).
/// 호출 측이 같은 전송에서 3회 반복되면 전송을 취소한다.
pub fn check_window(chunk_index: u32, ack_through: i64, window: u32) -> Result<(), ErrorCode> {
    if i64::from(chunk_index) > ack_through + i64::from(window) {
        Err(ErrorCode::WindowExceeded)
    } else {
        Ok(())
    }
}
