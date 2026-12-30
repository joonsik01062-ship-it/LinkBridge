//! 글자 인식에 넣기 전에 화면 조각을 키운다(작은 글씨를 훨씬 잘 읽는다). 어디서나 시험된다.

/// 화면(한 줄 = `sw` 점, BGRA)의 (`x`, `y`, `w`×`h`) 조각을 `k`배로 키운다(네 점 섞기). 너비·높이도 준다.
pub(crate) fn scaled(
    px: &[u8],
    sw: usize,
    (x, y, w, h): (usize, usize, usize, usize),
    k: f32,
) -> (usize, usize, Vec<u8>) {
    let (dw, dh) = (
        ((w as f32 * k) as usize).max(1),
        ((h as f32 * k) as usize).max(1),
    );
    let mut out = vec![0u8; dw * dh * 4];
    // 그 자리의 앞 점, 뒤 점, 뒤 점의 몫(256 가운데).
    let axis = |d: usize, n: usize| {
        let at = ((d as f32 + 0.5) / k - 0.5).clamp(0.0, (n - 1) as f32);
        let a = at as usize;
        (a, (a + 1).min(n - 1), ((at - a as f32) * 256.0) as u32)
    };
    let cols: Vec<_> = (0..dw).map(|d| axis(d, w)).collect();
    for (dy, row) in out.chunks_exact_mut(dw * 4).enumerate() {
        let (y0, y1, fy) = axis(dy, h);
        for (p, &(x0, x1, fx)) in row.as_chunks_mut::<4>().0.iter_mut().zip(&cols) {
            let at = |cx: usize, cy: usize| ((y + cy) * sw + x + cx) * 4;
            let c = [at(x0, y0), at(x1, y0), at(x0, y1), at(x1, y1)];
            for (i, o) in p.iter_mut().enumerate() {
                let v = |n: usize| u32::from(px[c[n] + i]);
                let top = v(0) * (256 - fx) + v(1) * fx;
                let low = v(2) * (256 - fx) + v(3) * fx;
                *o = ((top * (256 - fy) + low * fy) >> 16) as u8;
            }
        }
    }
    (dw, dh, out)
}

/// 글자 인식이 좋아하는 모양으로: 흑백, 어두운 화면이면 뒤집어 흰 바탕 검은 글씨, 옅은 글씨는 진하게.
pub(crate) fn plain(px: &mut [u8]) {
    let luma = |p: &[u8]| {
        ((u32::from(p[0]) * 29 + u32::from(p[1]) * 150 + u32::from(p[2]) * 77) >> 8) as u8
    };
    let n = (px.len() / 4).max(1) as u64;
    let (mut lo, mut hi, mut sum) = (255u8, 0u8, 0u64);
    for p in px.as_chunks::<4>().0 {
        let v = luma(p);
        (lo, hi, sum) = (lo.min(v), hi.max(v), sum + u64::from(v));
    }
    let dark = sum / n < 128;
    let span = u32::from(hi.saturating_sub(lo)).max(1);
    for p in px.as_chunks_mut::<4>().0 {
        let v = u32::from(luma(p).saturating_sub(lo)) * 255 / span;
        let v = v.min(255) as u8;
        let v = if dark { 255 - v } else { v };
        p[..3].fill(v);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dark_screens_become_black_on_white() {
        // 어두운 바탕 셋에 옅은 글씨 하나.
        let mut px: Vec<u8> = [30u8, 30, 30, 120]
            .iter()
            .flat_map(|&v| [v, v, v, 255])
            .collect();
        plain(&mut px);
        assert_eq!((px[0], px[12], px[15]), (255, 0, 255));
        // 밝은 바탕은 뒤집지 않는다.
        let mut px: Vec<u8> = [250u8, 250, 250, 100]
            .iter()
            .flat_map(|&v| [v, v, v, 255])
            .collect();
        plain(&mut px);
        assert_eq!((px[0], px[12]), (255, 0));
    }

    #[test]
    fn crops_and_doubles() {
        // 3×2 화면에서 오른쪽 2×2.
        let px: Vec<u8> = [9u8, 0, 100, 9, 100, 200]
            .iter()
            .flat_map(|&v| [v, v, v, 255])
            .collect();
        let (w, h, out) = scaled(&px, 3, (1, 0, 2, 2), 2.0);
        assert_eq!((w, h, out.len()), (4, 4, 64));
        // 모서리는 원래 점 그대로, 사이는 섞인 값.
        assert_eq!(&out[..4], &[0, 0, 0, 255]);
        assert_eq!(out[12], 100);
        assert_eq!(out[60], 200);
        assert!(out[4] > 0 && out[4] < 100);
        // 배율 1이면 조각 그대로.
        let (_, _, same) = scaled(&px, 3, (1, 0, 2, 2), 1.0);
        assert_eq!((same[0], same[12]), (0, 200));
    }
}
