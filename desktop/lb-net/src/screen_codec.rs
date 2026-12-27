//! 화면 영상 만들기·조립(5단계, 규격 2.7): 캡처한 BGRA 화면을 줄여 JPEG 한 장으로 압축하고, `SCREEN_DATA` 본문(앞머리 25바이트)을 만들고 읽는다.
//! OS와 무관한 순수 로직이라 Linux에서도 시험한다. 첫 버전의 코덱은 `mjpeg`(JPEG 연속)다.
use jpeg_encoder::{ColorType, Encoder, SamplingFactor};

/// 색 정보(크로마) 표본 방식. 움직이는 장은 4:2:0(절반 크기·약 2배 빠름), 멎은 선명한 장은 4:4:4(글자 가장자리 색 번짐 없음).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Chroma {
    C444,
    C420,
}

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

/// [`scale_to_rgb`]의 부드러운 판(멎은 선명한 한 장용): 줄일 때 가까운 네 픽셀을 섞어(쌍선형) 글자 가장자리가 들쭉날쭉하지 않게 한다.
/// 같은 크기(`dw == w`)이면 [`scale_to_rgb`]와 같다. 줄일 때는 여러 스레드로 나눠 계산한다.
pub fn scale_to_rgb_smooth(
    bgra: &[u8],
    w: u32,
    h: u32,
    stride: usize,
    dw: u32,
    dh: u32,
) -> Vec<u8> {
    if dw >= w && dh >= h {
        return scale_to_rgb(bgra, w, h, stride, dw, dh);
    }
    let (dwu, dhu) = (dw as usize, dh as usize);
    let (wu, hu) = (w as usize, h as usize);
    let mut out = vec![0u8; dwu * dhu * 3];
    // 8비트 소수 위치(픽셀 중심 기준)의 가로 표: (왼쪽 픽셀 바이트 위치, 오른쪽 픽셀 바이트 위치, 오른쪽 가중치 0..=256).
    let xs: Vec<(usize, usize, u32)> = (0..dwu)
        .map(|x| {
            let f = (((x as u64 * 2 + 1) * w as u64 * 128) / dw as u64).saturating_sub(128);
            let x0 = ((f >> 8) as usize).min(wu - 1);
            let x1 = (x0 + 1).min(wu - 1);
            (x0 * 4, x1 * 4, (f & 255) as u32)
        })
        .collect();
    // 큰 화면은 가로 띠로 나눠 최대 4개 스레드가 동시에 줄인다(움직이는 장에도 쓸 수 있게).
    let bands = std::thread::available_parallelism()
        .map_or(1, |n| n.get())
        .clamp(1, 4);
    let per = dhu.div_ceil(bands).max(1);
    std::thread::scope(|sc| {
        for (band, chunk) in out.chunks_mut(per * dwu * 3).enumerate() {
            let xs = &xs;
            sc.spawn(move || {
                for (i, orow) in chunk.chunks_mut(dwu * 3).enumerate() {
                    let y = band * per + i;
                    let f = (((y as u64 * 2 + 1) * h as u64 * 128) / dh as u64).saturating_sub(128);
                    let y0 = ((f >> 8) as usize).min(hu - 1);
                    let y1 = (y0 + 1).min(hu - 1);
                    let wy = (f & 255) as u32;
                    let (r0, r1) = (&bgra[y0 * stride..], &bgra[y1 * stride..]);
                    for (x, &(a, b, wx)) in xs.iter().enumerate() {
                        let o = x * 3;
                        for (c, oc) in [(2usize, 0usize), (1, 1), (0, 2)] {
                            let top = r0[a + c] as u32 * (256 - wx) + r0[b + c] as u32 * wx;
                            let bot = r1[a + c] as u32 * (256 - wx) + r1[b + c] as u32 * wx;
                            orow[o + oc] = ((top * (256 - wy) + bot * wy + 32768) >> 16) as u8;
                        }
                    }
                }
            });
        }
    });
    out
}

/// BGRA 화면을 `dw` x `dh`(짝수)의 NV12(BT.709 제한 범위: Y 면 다음에 U·V가 번갈아 오는 면)로 바꾼다. H.264 인코더 입력이다.
/// 크기가 다르면 가까운 네 픽셀을 섞어 줄인다(글자가 들쭉날쭉하지 않게). 큰 화면은 가로 띠로 나눠 최대 4개 스레드가 동시에 바꾼다.
pub fn bgra_to_nv12(bgra: &[u8], w: u32, h: u32, stride: usize, dw: u32, dh: u32) -> Vec<u8> {
    let (dwu, dhu) = (dw as usize & !1, dh as usize & !1);
    let (wu, hu) = (w as usize, h as usize);
    let mut out = vec![0u8; dwu * dhu * 3 / 2];
    if dwu == 0 || dhu == 0 || wu == 0 || hu == 0 {
        return out;
    }
    let pos = |i: usize, src: usize, dst: usize| -> (usize, usize, u32) {
        if src == dst {
            return (i, i, 0);
        }
        let f = (((i as u64 * 2 + 1) * src as u64 * 128) / dst as u64).saturating_sub(128);
        let a = ((f >> 8) as usize).min(src - 1);
        (a, (a + 1).min(src - 1), (f & 255) as u32)
    };
    let xs: Vec<(usize, usize, u32)> = (0..dwu).map(|x| pos(x, wu, dwu)).collect();
    let direct = wu == dwu && hu == dhu;
    let bands = std::thread::available_parallelism()
        .map_or(1, |n| n.get())
        .clamp(1, 4);
    let pairs = dhu / 2;
    let per = pairs.div_ceil(bands).max(1);
    let (ys, uvs) = out.split_at_mut(dwu * dhu);
    std::thread::scope(|sc| {
        for (band, (yb, uvb)) in ys
            .chunks_mut(per * 2 * dwu)
            .zip(uvs.chunks_mut(per * dwu))
            .enumerate()
        {
            let xs = &xs;
            sc.spawn(move || {
                // 같은 크기면 원본 줄을 그대로 읽는다(옮겨 담지 않는다).
                let n = if direct { 0 } else { dwu * 4 };
                let (mut b0, mut b1) = (vec![0u8; n], vec![0u8; n]);
                let mut mixed = vec![0u16; if direct { 0 } else { wu * 4 }];
                for (i, (yp, uv)) in yb.chunks_mut(2 * dwu).zip(uvb.chunks_mut(dwu)).enumerate() {
                    let y = (band * per + i) * 2;
                    let (r0, r1): (&[u8], &[u8]) = if direct {
                        (
                            &bgra[y * stride..][..wu * 4],
                            &bgra[(y + 1) * stride..][..wu * 4],
                        )
                    } else {
                        for (yy, b) in [(y, &mut b0), (y + 1, &mut b1)] {
                            let (y0, y1, wy) = pos(yy, hu, dhu);
                            scale_row(
                                &bgra[y0 * stride..][..wu * 4],
                                &bgra[y1 * stride..][..wu * 4],
                                wy,
                                xs,
                                &mut mixed,
                                b,
                            );
                        }
                        (&b0, &b1)
                    };
                    let (l0, l1) = yp.split_at_mut(dwu);
                    luma_row(r0, l0);
                    luma_row(r1, l1);
                    chroma_row(r0, r1, uv);
                }
            });
        }
    });
    out
}

/// 두 줄을 세로로 섞은(`mixed`) 다음 가로로 섞어 BGRA 한 줄을 만든다. 세로를 먼저 통째로 섞어야 컴파일러가 여러 점을 한꺼번에 계산한다.
fn scale_row(
    r0: &[u8],
    r1: &[u8],
    wy: u32,
    xs: &[(usize, usize, u32)],
    mixed: &mut [u16],
    out: &mut [u8],
) {
    let (w1, w0) = (wy as u16, 256 - wy as u16);
    for ((m, &a), &b) in mixed.iter_mut().zip(r0).zip(r1) {
        *m = a as u16 * w0 + b as u16 * w1;
    }
    let px = mixed.as_chunks::<4>().0;
    for (o, &(a, b, wx)) in out.as_chunks_mut::<4>().0.iter_mut().zip(xs) {
        let (p, q) = (&px[a], &px[b]);
        for c in 0..3 {
            o[c] = ((p[c] as u32 * (256 - wx) + q[c] as u32 * wx + 32768) >> 16) as u8;
        }
    }
}

/// 밝기(Y) 한 줄. 16비트로만 계산해 한꺼번에 여러 점을 처리한다(가장 큰 값도 65535를 넘지 않는다).
fn luma_row(src: &[u8], dst: &mut [u8]) {
    for (d, s) in dst.iter_mut().zip(src.as_chunks::<4>().0) {
        let p = u32::from_le_bytes(*s);
        let (b, g, r) = (
            (p & 255) as u16,
            ((p >> 8) & 255) as u16,
            ((p >> 16) & 255) as u16,
        );
        *d = (((47 * r + 157 * g + 16 * b + 128) >> 8) + 16) as u8;
    }
}

/// 색(U·V) 한 줄: 두 줄의 2x2점을 평균한다.
fn chroma_row(r0: &[u8], r1: &[u8], uv: &mut [u8]) {
    let rows = r0.as_chunks::<8>().0.iter().zip(r1.as_chunks::<8>().0);
    for (d, (a, b)) in uv.as_chunks_mut::<2>().0.iter_mut().zip(rows) {
        let avg = |c: usize| {
            ((a[c] as u16 + a[c + 4] as u16 + b[c] as u16 + b[c + 4] as u16 + 2) >> 2) as i16
        };
        let (b, g, r) = (avg(0), avg(1), avg(2));
        *d = [
            (((-26 * r - 86 * g + 112 * b + 128) >> 8) + 128) as u8,
            (((112 * r - 102 * g - 10 * b + 128) >> 8) + 128) as u8,
        ];
    }
}

/// RGB 이미지를 JPEG 한 장으로 압축한다(4:4:4). `quality` 1~100.
pub fn encode_jpeg(rgb: &[u8], w: u32, h: u32, quality: u8) -> Result<Vec<u8>, String> {
    encode_jpeg_c(rgb, w, h, quality, Chroma::C444)
}

/// [`encode_jpeg`] + 색 표본 방식 선택.
pub fn encode_jpeg_c(
    rgb: &[u8],
    w: u32,
    h: u32,
    quality: u8,
    chroma: Chroma,
) -> Result<Vec<u8>, String> {
    if w == 0 || h == 0 || w > 65535 || h > 65535 || rgb.len() != w as usize * h as usize * 3 {
        return Err("이미지 크기가 맞지 않아요.".into());
    }
    let mut out = Vec::with_capacity(rgb.len() / 8);
    let mut enc = Encoder::new(&mut out, quality.clamp(1, 100));
    enc.set_sampling_factor(match chroma {
        Chroma::C444 => SamplingFactor::F_1_1,
        Chroma::C420 => SamplingFactor::F_2_2,
    });
    enc.encode(rgb, w as u16, h as u16, ColorType::Rgb)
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
    quality: u8,
    limit: usize,
) -> Result<Vec<u8>, String> {
    encode_within_c(rgb, w, h, quality, limit, Chroma::C444)
}

/// [`encode_within`] + 색 표본 방식 선택.
pub fn encode_within_c(
    rgb: &[u8],
    w: u32,
    h: u32,
    mut quality: u8,
    limit: usize,
    chroma: Chroma,
) -> Result<Vec<u8>, String> {
    loop {
        let j = encode_jpeg_c(rgb, w, h, quality, chroma)?;
        if HEADER_LEN + j.len() <= limit || quality <= 20 {
            return Ok(j);
        }
        quality = quality.saturating_sub(25).max(20);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[ignore = "측정용"]
    fn bench_nv12() {
        for (w, h, dw, dh) in [
            (1920u32, 1080u32, 1920u32, 1080u32),
            (2560, 1600, 1728, 1080),
        ] {
            let src = vec![90u8; (w * h * 4) as usize];
            let mut t: Vec<u64> = (0..120)
                .map(|_| {
                    let s = std::time::Instant::now();
                    std::hint::black_box(bgra_to_nv12(&src, w, h, w as usize * 4, dw, dh));
                    s.elapsed().as_micros() as u64
                })
                .collect();
            t.sort_unstable();
            println!(
                "BENCH 색 바꾸기 {w}x{h}→{dw}x{dh}: 가운데 {:.1}ms 느린 5% {:.1}ms",
                t[60] as f64 / 1000.0,
                t[114] as f64 / 1000.0
            );
        }
    }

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
    fn smooth_scale_matches_size_and_averages_edges() {
        // 흑백 줄무늬(1픽셀마다 번갈아)를 절반으로 줄이면 부드러운 판은 중간 회색 근처, 가까운 표본은 극단값이 된다.
        let (w, h) = (64u32, 8u32);
        let mut src = Vec::new();
        for _y in 0..h {
            for x in 0..w {
                let v = if x % 2 == 0 { 0u8 } else { 255 };
                src.extend_from_slice(&[v, v, v, 255]);
            }
        }
        let smooth = scale_to_rgb_smooth(&src, w, h, w as usize * 4, 32, 4);
        assert_eq!(smooth.len(), 32 * 4 * 3);
        assert!(
            smooth[3..90].iter().all(|v| (90..=165).contains(v)),
            "{smooth:?}"
        );
        let near = scale_to_rgb(&src, w, h, w as usize * 4, 32, 4);
        assert!(near.iter().all(|v| *v == 0 || *v == 255));
        // 같은 크기는 그대로.
        let same = scale_to_rgb_smooth(&src, w, h, w as usize * 4, w, h);
        assert_eq!(same, scale_to_rgb(&src, w, h, w as usize * 4, w, h));
    }

    #[test]
    fn chroma_420_is_smaller_and_valid() {
        let src = gradient(320, 180);
        let rgb = scale_to_rgb(&src, 320, 180, 320 * 4, 320, 180);
        let a = encode_jpeg_c(&rgb, 320, 180, 85, Chroma::C444).unwrap();
        let b = encode_jpeg_c(&rgb, 320, 180, 85, Chroma::C420).unwrap();
        assert_eq!(&b[..2], &[0xFF, 0xD8]);
        assert!(b.len() < a.len(), "{} < {}", b.len(), a.len());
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

#[cfg(test)]
mod nv12_tests {
    use super::bgra_to_nv12;

    /// 빠르게 고치기 전의 계산(느리지만 식이 그대로 보인다): 새 계산이 한 바이트도 다르지 않은지 견준다.
    fn reference(bgra: &[u8], w: u32, h: u32, stride: usize, dw: u32, dh: u32) -> Vec<u8> {
        let (dwu, dhu) = (dw as usize & !1, dh as usize & !1);
        let (wu, hu) = (w as usize, h as usize);
        let mut out = vec![0u8; dwu * dhu * 3 / 2];
        if dwu == 0 || dhu == 0 || wu == 0 || hu == 0 {
            return out;
        }
        let pos = |i: usize, src: usize, dst: usize| -> (usize, usize, u32) {
            if src == dst {
                return (i, i, 0);
            }
            let f = (((i as u64 * 2 + 1) * src as u64 * 128) / dst as u64).saturating_sub(128);
            let a = ((f >> 8) as usize).min(src - 1);
            (a, (a + 1).min(src - 1), (f & 255) as u32)
        };
        let xs: Vec<(usize, usize, u32)> = (0..dwu).map(|x| pos(x, wu, dwu)).collect();
        let direct = wu == dwu && hu == dhu;
        // 출력 한 줄의 (R, G, B)를 채운다.
        let fill = |y: usize, row: &mut [[i32; 3]]| {
            if direct {
                let src = &bgra[y * stride..y * stride + wu * 4];
                for (d, s) in row.iter_mut().zip(src.as_chunks::<4>().0) {
                    *d = [s[2] as i32, s[1] as i32, s[0] as i32];
                }
                return;
            }
            let (y0, y1, wy) = pos(y, hu, dhu);
            let (r0, r1) = (&bgra[y0 * stride..], &bgra[y1 * stride..]);
            for (d, &(a, b, wx)) in row.iter_mut().zip(&xs) {
                let (a, b) = (a * 4, b * 4);
                for (c, oc) in [(2usize, 0usize), (1, 1), (0, 2)] {
                    let top = r0[a + c] as u32 * (256 - wx) + r0[b + c] as u32 * wx;
                    let bot = r1[a + c] as u32 * (256 - wx) + r1[b + c] as u32 * wx;
                    d[oc] = ((top * (256 - wy) + bot * wy + 32768) >> 16) as i32;
                }
            }
        };
        let bands = std::thread::available_parallelism()
            .map_or(1, |n| n.get())
            .clamp(1, 4);
        let pairs = dhu / 2;
        let per = pairs.div_ceil(bands).max(1);
        let (ys, uvs) = out.split_at_mut(dwu * dhu);
        std::thread::scope(|sc| {
            for (band, (yb, uvb)) in ys
                .chunks_mut(per * 2 * dwu)
                .zip(uvs.chunks_mut(per * dwu))
                .enumerate()
            {
                let fill = &fill;
                sc.spawn(move || {
                    let mut top = vec![[0i32; 3]; dwu];
                    let mut bot = vec![[0i32; 3]; dwu];
                    for (i, (yp, uv)) in yb.chunks_mut(2 * dwu).zip(uvb.chunks_mut(dwu)).enumerate()
                    {
                        let y = (band * per + i) * 2;
                        fill(y, &mut top);
                        fill(y + 1, &mut bot);
                        let luma = |p: &[i32; 3]| {
                            (((47 * p[0] + 157 * p[1] + 16 * p[2] + 128) >> 8) + 16) as u8
                        };
                        let (l0, l1) = yp.split_at_mut(dwu);
                        for x in 0..dwu {
                            l0[x] = luma(&top[x]);
                            l1[x] = luma(&bot[x]);
                        }
                        for x in (0..dwu).step_by(2) {
                            let avg = |c: usize| {
                                (top[x][c] + top[x + 1][c] + bot[x][c] + bot[x + 1][c] + 2) >> 2
                            };
                            let (r, g, b) = (avg(0), avg(1), avg(2));
                            uv[x] = (((-26 * r - 86 * g + 112 * b + 128) >> 8) + 128) as u8;
                            uv[x + 1] = (((112 * r - 102 * g - 10 * b + 128) >> 8) + 128) as u8;
                        }
                    }
                });
            }
        });
        out
    }

    #[test]
    fn fast_nv12_matches_the_reference_byte_for_byte() {
        for (w, h, dw, dh, pad) in [
            (320u32, 180u32, 320u32, 180u32, 0usize),
            (322, 182, 322, 182, 24),
            (640, 400, 432, 270, 0),
            (640, 360, 480, 270, 64),
            (66, 38, 64, 36, 0),
            (65, 37, 64, 36, 4),
            (6, 6, 2, 2, 0),
        ] {
            let stride = w as usize * 4 + pad;
            let mut x = w ^ h;
            let src: Vec<u8> = (0..stride * h as usize)
                .map(|_| {
                    x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                    (x >> 24) as u8
                })
                .collect();
            assert!(
                bgra_to_nv12(&src, w, h, stride, dw, dh) == reference(&src, w, h, stride, dw, dh),
                "{w}x{h}+{pad} -> {dw}x{dh}"
            );
        }
    }

    fn solid(w: u32, h: u32, bgr: [u8; 3]) -> Vec<u8> {
        [bgr[0], bgr[1], bgr[2], 255].repeat((w * h) as usize)
    }

    #[test]
    fn nv12_uses_bt709_limited_range_and_keeps_size() {
        for (bgr, y, u, v) in [
            ([0u8, 0, 0], 16u8, 128u8, 128u8),
            ([255, 255, 255], 235, 128, 128),
            ([0, 0, 255], 63, 102, 240),
        ] {
            let out = bgra_to_nv12(&solid(64, 48, bgr), 64, 48, 64 * 4, 64, 48);
            assert_eq!(out.len(), 64 * 48 * 3 / 2);
            assert!(
                out[..64 * 48].iter().all(|&p| p.abs_diff(y) <= 1),
                "Y {bgr:?}"
            );
            assert!(out[64 * 48..]
                .chunks(2)
                .all(|c| c[0].abs_diff(u) <= 1 && c[1].abs_diff(v) <= 1));
        }
    }

    #[test]
    fn nv12_scales_and_every_row_is_written() {
        // 2560x1600 같은 화면을 줄여도 띠 나눔에서 빠지는 줄이 없어야 한다.
        for (w, h, dw, dh) in [
            (200u32, 150u32, 120u32, 90u32),
            (64, 66, 64, 66),
            (66, 38, 64, 36),
        ] {
            let out = bgra_to_nv12(&solid(w, h, [255, 255, 255]), w, h, w as usize * 4, dw, dh);
            assert_eq!(out.len(), (dw * dh * 3 / 2) as usize);
            assert!(out[..(dw * dh) as usize]
                .iter()
                .all(|&p| p.abs_diff(235) <= 1));
            assert!(out[(dw * dh) as usize..]
                .iter()
                .all(|&p| p.abs_diff(128) <= 1));
        }
    }
}
