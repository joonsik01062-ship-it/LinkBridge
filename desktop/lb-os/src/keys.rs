//! 입력 이벤트의 이름 → Windows 가상 키 코드, 정규화 좌표 → 절대 좌표(OS와 무관한 순수 계산이라 Linux에서도 시험한다).

/// 규격 2.7의 키 이름을 Windows 가상 키 코드(VK_*)로. 모르는 이름은 `None`.
pub fn vk_for(name: &str) -> Option<u16> {
    let n = name.trim();
    if n.chars().count() == 1 {
        let c = n.chars().next()?;
        return match c {
            'a'..='z' => Some(c.to_ascii_uppercase() as u16),
            'A'..='Z' | '0'..='9' => Some(c as u16),
            ' ' => Some(0x20),
            '=' => Some(0xBB), // VK_OEM_PLUS (Ctrl+= 확대)
            '-' => Some(0xBD), // VK_OEM_MINUS (Ctrl+- 축소)
            _ => None,
        };
    }
    let k = match n {
        "Backspace" => 0x08,
        "Tab" => 0x09,
        "Enter" => 0x0D,
        "Escape" => 0x1B,
        "Space" => 0x20,
        "PageUp" => 0x21,
        "PageDown" => 0x22,
        "End" => 0x23,
        "Home" => 0x24,
        "ArrowLeft" => 0x25,
        "ArrowUp" => 0x26,
        "ArrowRight" => 0x27,
        "ArrowDown" => 0x28,
        "Delete" => 0x2E,
        _ => {
            // F1~F12
            let num: u16 = n.strip_prefix('F')?.parse().ok()?;
            if (1..=12).contains(&num) {
                0x6F + num
            } else {
                return None;
            }
        }
    };
    Some(k)
}

/// 수정 키 이름 → VK(`ctrl`·`alt`·`shift`·`meta`).
pub fn vk_for_mod(name: &str) -> Option<u16> {
    match name {
        "ctrl" => Some(0x11),
        "alt" => Some(0x12),
        "shift" => Some(0x10),
        "meta" => Some(0x5B),
        _ => None,
    }
}

/// 캡처 프레임 기준 0~10000 정규화 좌표를 가상 데스크톱 전체 기준 0~65535 절대 좌표로 바꾼다(`MOUSEEVENTF_VIRTUALDESK`).
/// `mon_*`는 캡처 중인 모니터의 가상 데스크톱 좌표, `virt_*`는 가상 데스크톱 전체. 범위 밖(0~10000 밖)은 `None`.
pub fn abs_from_norm(
    nx: i32,
    ny: i32,
    mon: (i32, i32, i32, i32),
    virt: (i32, i32, i32, i32),
) -> Option<(i32, i32)> {
    if !(0..=10_000).contains(&nx) || !(0..=10_000).contains(&ny) {
        return None;
    }
    let (ml, mt, mw, mh) = mon;
    let (vl, vt, vw, vh) = virt;
    if mw <= 0 || mh <= 0 || vw <= 0 || vh <= 0 {
        return None;
    }
    // 반올림: 내림이면 평균 반 픽셀씩 왼쪽·위로 치우쳐 작은 단추를 놓친다.
    let px = ml as i64 + (nx as i64 * (mw as i64 - 1) + 5_000) / 10_000;
    let py = mt as i64 + (ny as i64 * (mh as i64 - 1) + 5_000) / 10_000;
    let ax = ((px - vl as i64) * 65_535) / (vw as i64 - 1).max(1);
    let ay = ((py - vt as i64) * 65_535) / (vh as i64 - 1).max(1);
    Some((ax.clamp(0, 65_535) as i32, ay.clamp(0, 65_535) as i32))
}

/// 핸드폰 마우스의 상대 이동: 지금 위치 `cur`에 `(dx, dy)`를 더해 가상 데스크톱 `virt`(왼쪽·위·너비·높이) 안으로 자른다.
/// 윈도의 포인터 가속(빠르게 연속으로 들어온 이동이 몇 배로 튀는 것)을 거치지 않고 1:1 픽셀로 옮기려고 쓴다. 너비·높이가 0 이하면 자르지 않는다.
pub fn offset_clamped(cur: (i32, i32), d: (i32, i32), virt: (i32, i32, i32, i32)) -> (i32, i32) {
    let (vl, vt, vw, vh) = virt;
    let mut x = cur.0 as i64 + d.0 as i64;
    let mut y = cur.1 as i64 + d.1 as i64;
    if vw > 0 && vh > 0 {
        x = x.clamp(vl as i64, vl as i64 + vw as i64 - 1);
        y = y.clamp(vt as i64, vt as i64 + vh as i64 - 1);
    }
    (
        x.clamp(i32::MIN as i64, i32::MAX as i64) as i32,
        y.clamp(i32::MIN as i64, i32::MAX as i64) as i32,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn relative_move_is_one_to_one_and_clamped_to_the_desktop() {
        let v = (0, 0, 1920, 1080);
        assert_eq!(offset_clamped((100, 100), (5, -7), v), (105, 93));
        assert_eq!(offset_clamped((1915, 1075), (50, 50), v), (1919, 1079));
        assert_eq!(offset_clamped((3, 3), (-50, -50), v), (0, 0));
        // 왼쪽 모니터가 음수 좌표인 배치.
        let v = (-1920, 0, 3840, 1080);
        assert_eq!(offset_clamped((-1900, 10), (-100, 0), v), (-1920, 10));
        // 크기를 모르면 자르지 않는다.
        assert_eq!(offset_clamped((10, 10), (5, 5), (0, 0, 0, 0)), (15, 15));
    }

    #[test]
    fn norm_to_pixel_rounds_instead_of_truncating() {
        // 1920 폭: 5000/10000은 959.5 → 960(내림이면 959).
        let m = (0, 0, 1920, 1080);
        let (ax, _) = abs_from_norm(5_000, 0, m, m).unwrap();
        let px = (ax as i64 * 1920) / 65_536;
        assert_eq!(px, 960);
        // 끝은 그대로 끝 화소(1919)를 가리킨다.
        let (ax, _) = abs_from_norm(10_000, 0, m, m).unwrap();
        assert_eq!(ax, 65_535);
    }

    #[test]
    fn key_names() {
        assert_eq!(vk_for("Enter"), Some(0x0D));
        assert_eq!(vk_for("Escape"), Some(0x1B));
        assert_eq!(vk_for("a"), Some(0x41));
        assert_eq!(vk_for("="), Some(0xBB));
        assert_eq!(vk_for("-"), Some(0xBD));
        assert_eq!(vk_for("Z"), Some(0x5A));
        assert_eq!(vk_for("5"), Some(0x35));
        assert_eq!(vk_for("F1"), Some(0x70));
        assert_eq!(vk_for("F12"), Some(0x7B));
        assert_eq!(vk_for("F13"), None);
        assert_eq!(vk_for("ArrowLeft"), Some(0x25));
        assert_eq!(vk_for("!"), None);
        assert_eq!(vk_for("Nope"), None);
        assert_eq!(vk_for_mod("ctrl"), Some(0x11));
        assert_eq!(vk_for_mod("x"), None);
    }

    #[test]
    fn coordinates_single_monitor() {
        let m = (0, 0, 1920, 1080);
        assert_eq!(abs_from_norm(0, 0, m, m), Some((0, 0)));
        assert_eq!(abs_from_norm(10_000, 10_000, m, m), Some((65_535, 65_535)));
        let (x, y) = abs_from_norm(5_000, 5_000, m, m).unwrap();
        assert!((x - 32_767).abs() <= 40 && (y - 32_767).abs() <= 40);
        assert_eq!(abs_from_norm(-1, 0, m, m), None);
        assert_eq!(abs_from_norm(0, 10_001, m, m), None);
    }

    #[test]
    fn coordinates_second_monitor_on_the_right_and_negative_origin() {
        // 가상 데스크톱 3840 x 1080, 둘째 모니터가 오른쪽
        let virt = (0, 0, 3840, 1080);
        let (x, _) = abs_from_norm(0, 0, (1920, 0, 1920, 1080), virt).unwrap();
        assert!((x - 32_768).abs() <= 40);
        let (x, _) = abs_from_norm(10_000, 0, (1920, 0, 1920, 1080), virt).unwrap();
        assert_eq!(x, 65_535);
        // 왼쪽 모니터가 음수 좌표
        let virt = (-1920, 0, 3840, 1080);
        assert_eq!(
            abs_from_norm(0, 0, (-1920, 0, 1920, 1080), virt),
            Some((0, 0))
        );
        assert_eq!(abs_from_norm(0, 0, (0, 0, 1920, 1080), (0, 0, 0, 0)), None);
    }
}
