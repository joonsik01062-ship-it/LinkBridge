//! 화면 영상 만들기·조립(5단계, 규격 2.7): 캡처한 BGRA 화면을 줄여 JPEG 한 장으로 압축하고, `SCREEN_DATA` 본문(앞머리 25바이트)을 만들고 읽는다.
//! OS와 무관한 순수 로직이라 Linux에서도 시험한다. 첫 버전의 코덱은 `mjpeg`(JPEG 연속)다.
use jpeg_encoder::{ColorType, Encoder};

/// `SCREEN_DATA` 앞머리: session_id(16) + frame_seq(4) + pts_ms(4) + flags(1).
pub const HEADER_LEN: usize = 25;
pub const FLAG_KEY: u8 = 0b01;
pub const FLAG_CONFIG: u8 = 0b10;
/// 데이터 프레임 본문 한도(규격 1.3).
pub const MAX_BODY: usize = 1_048_576;

/// 크기 맞춤: 가로세로 비율을 지키며 `max_w` x `max_h` 안에 들어오게(확대하지 않는다). 짝수로 맞춘다.
pub fn fit(w: u32, h: u32, max_w: u32, max_h: u32) -> (u32, u32) {
    if w == 0 || h == 0 {
        return (2, 2);
    }
    let scale = (max_w as f64 / w as f64)
        .min(max_h as f64 / h as f64)
        .min(1.0);
    let nw = ((w as f64 * scale) as u32).max(2) & !1;
    let nh = ((h as f64 * scale) as u32).max(2) & !1;
    (nw.max(2), nh.max(2))
}

/// BGRA(32비트, 한 줄 `stride` 바이트) 이미지를 `dw` x `dh` 로 줄인 RGB 바이트(3바이트/픽셀)로 만든다(가까운 픽셀 표본 추출: 빠르다).
pub fn scale_to_rgb(bgra: &[u8], w: u32, h: u32, stride: usize, dw: u32, dh: u32) -> Vec<u8> {
    let (dwu, dhu) = (dw as usize, dh as usize);
    let mut out = vec![0u8; dwu * dhu * 3];
    // 가로 위치 표는 한 번만 만든다(픽셀마다 나눗셈을 하지 않는다).
    let xs: Vec<usize> = (0..dw)
        .map(|x| (x as u64 * w as u64 / dw as u64) as usize * 4)
        .collect();
    for y in 0..dhu {
        let sy = (y as u64 * h as u64 / dh as u64) as usize;
        let row = &bgra[sy * stride..];
        let orow = &mut out[y * dwu * 3..(y + 1) * dwu * 3];
        if dw == w {
            for x in 0..dwu {
                let (i, o) = (x * 4, x * 3);
                orow[o] = row[i + 2];
                orow[o + 1] = row[i + 1];
                orow[o + 2] = row[i];
            }
        } else {
            for (x, &sx) in xs.iter().enumerate() {
                let o = x * 3;
                orow[o] = row[sx + 2];
                orow[o + 1] = row[sx + 1];
                orow[o + 2] = row[sx];
            }
        }
    }
    out
}

/// RGB 이미지를 JPEG 한 장으로 압축한다. `quality` 1~100.
pub fn encode_jpeg(rgb: &[u8], w: u32, h: u32, quality: u8) -> Result<Vec<u8>, String> {
    if w == 0 || h == 0 || w > 65535 || h > 65535 || rgb.len() != w as usize * h as usize * 3 {
        return Err("이미지 크기가 맞지 않아요.".into());
    }
    let mut out = Vec::with_capacity(rgb.len() / 8);
    Encoder::new(&mut out, quality.clamp(1, 100))
        .encode(rgb, w as u16, h as u16, ColorType::Rgb)
        .map_err(|e| format!("JPEG 압축 실패: {e}"))?;
    Ok(out)
}

/// `SCREEN_DATA` 본문 만들기. 본문이 한도(1 MiB)를 넘으면 `None`(호출 측이 화질을 낮춰 다시 만든다).
pub fn pack(session: &[u8; 16], seq: u32, pts_ms: u32, flags: u8, jpeg: &[u8]) -> Option<Vec<u8>> {
    if HEADER_LEN + jpeg.len() > MAX_BODY {
        return None;
    }
    let mut b = Vec::with_capacity(HEADER_LEN + jpeg.len());
    b.extend_from_slice(session);
    b.extend_from_slice(&seq.to_be_bytes());
    b.extend_from_slice(&pts_ms.to_be_bytes());
    b.push(flags);
    b.extend_from_slice(jpeg);
    Some(b)
}

#[derive(Debug, PartialEq, Eq)]
pub struct Unpacked<'a> {
    pub session: [u8; 16],
    pub seq: u32,
    pub pts_ms: u32,
    pub flags: u8,
    pub data: &'a [u8],
}

pub fn unpack(body: &[u8]) -> Option<Unpacked<'_>> {
    if body.len() < HEADER_LEN {
        return None;
    }
    let mut session = [0u8; 16];
    session.copy_from_slice(&body[..16]);
    Some(Unpacked {
        session,
        seq: u32::from_be_bytes(body[16..20].try_into().ok()?),
        pts_ms: u32::from_be_bytes(body[20..24].try_into().ok()?),
        flags: body[24],
        data: &body[HEADER_LEN..],
    })
}

/// 목표 크기(바이트)에 맞는 화질을 찾는다: 한도를 넘으면 화질을 25씩 낮춰 다시 압축한다(최저 20).
pub fn encode_within(
    rgb: &[u8],
    w: u32,
    h: u32,
    mut quality: u8,
    limit: usize,
) -> Result<Vec<u8>, String> {
    loop {
        let j = encode_jpeg(rgb, w, h, quality)?;
        if HEADER_LEN + j.len() <= limit || quality <= 20 {
            return Ok(j);
        }
        quality = quality.saturating_sub(25).max(20);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn gradient(w: u32, h: u32) -> Vec<u8> {
        let mut v = Vec::new();
        for y in 0..h {
            for x in 0..w {
                v.extend_from_slice(&[(x * 255 / w) as u8, (y * 255 / h) as u8, 128, 255]);
            }
        }
        v
    }

    #[test]
    fn fit_keeps_aspect_never_upscales_and_is_even() {
        assert_eq!(fit(1920, 1080, 1280, 720), (1280, 720));
        assert_eq!(fit(800, 600, 1280, 720), (800, 600));
        assert_eq!(fit(2560, 1440, 1280, 720), (1280, 720));
        assert_eq!(fit(1000, 1000, 1280, 720), (720, 720));
        let (w, h) = fit(1366, 768, 1280, 720);
        assert!(w % 2 == 0 && h % 2 == 0 && w <= 1280 && h <= 720);
    }

    #[test]
    fn scaling_and_jpeg_produce_a_valid_jpeg() {
        let src = gradient(640, 360);
        let rgb = scale_to_rgb(&src, 640, 360, 640 * 4, 320, 180);
        assert_eq!(rgb.len(), 320 * 180 * 3);
        // 첫 픽셀: BGRA(0, 0, 128, 255) -> RGB(128, 0, 0)... (x=0,y=0): B=0,G=0,R=128 순서는 [x,y,128]=B,G,R
        assert_eq!(&rgb[..3], &[128, 0, 0]);
        let j = encode_jpeg(&rgb, 320, 180, 60).unwrap();
        assert_eq!(&j[..2], &[0xFF, 0xD8], "JPEG 시작 표시");
        assert_eq!(&j[j.len() - 2..], &[0xFF, 0xD9], "JPEG 끝 표시");
        assert!(j.len() < rgb.len() / 4, "압축이 됐다: {}", j.len());
    }

    #[test]
    fn bad_sizes_are_errors() {
        assert!(encode_jpeg(&[0; 10], 4, 4, 50).is_err());
        assert!(encode_jpeg(&[], 0, 0, 50).is_err());
    }

    #[test]
    fn pack_and_unpack_roundtrip_and_limits() {
        let sid = [7u8; 16];
        let b = pack(&sid, 0x01020304, 99, FLAG_KEY, b"abc").unwrap();
        assert_eq!(b.len(), HEADER_LEN + 3);
        let u = unpack(&b).unwrap();
        assert_eq!(
            (u.session, u.seq, u.pts_ms, u.flags, u.data),
            (sid, 0x01020304, 99, FLAG_KEY, &b"abc"[..])
        );
        assert!(unpack(&b[..24]).is_none());
        assert!(pack(&sid, 1, 1, 0, &vec![0; MAX_BODY]).is_none());
        assert!(pack(&sid, 1, 1, 0, &vec![0; MAX_BODY - HEADER_LEN]).is_some());
    }

    #[test]
    fn encode_within_lowers_quality_until_it_fits() {
        // 잡음 이미지는 잘 안 줄어든다: 작은 한도에 맞추려면 화질을 낮춰야 한다.
        let mut x = 12345u32;
        let rgb: Vec<u8> = (0..320 * 180 * 3)
            .map(|_| {
                x = x.wrapping_mul(1664525).wrapping_add(1013904223);
                (x >> 24) as u8
            })
            .collect();
        let hi = encode_jpeg(&rgb, 320, 180, 90).unwrap().len();
        let fitted = encode_within(&rgb, 320, 180, 90, hi / 2).unwrap().len();
        assert!(fitted < hi);
    }
}
