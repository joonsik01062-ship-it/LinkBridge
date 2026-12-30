use super::*;

fn words(v: &[(&str, i32, i32)]) -> Vec<(String, R)> {
    v.iter()
        .map(|(t, l, r)| (t.to_string(), (*l, 0, *r, 20)))
        .collect()
}

#[test]
fn korean_letters_join_and_wide_gaps_split() {
    let p = phrases(vec![words(&[
        ("새", 0, 18),
        ("로", 20, 38),
        ("만", 48, 66),
        ("들", 68, 86),
        ("기", 88, 106),
        ("설", 200, 218),
        ("정", 220, 238),
    ])]);
    assert_eq!(
        p.iter().map(|x| joined(x)).collect::<Vec<_>>(),
        ["새로 만들기", "설정"]
    );
    let p = phrases(vec![words(&[("New", 0, 40), ("chat", 46, 90)])]);
    assert_eq!(joined(&p[0]), "New chat");
}

#[test]
fn how_sure_a_match_is() {
    let p = |t: &str| {
        let mut x = 0;
        let v: Vec<(String, R)> = t
            .split(' ')
            .map(|w| {
                let r = (x, 0, x + 20 * w.chars().count() as i32, 20);
                x = r.2 + 10;
                (w.to_string(), r)
            })
            .collect();
        phrases(vec![v])
    };
    let sure = |screen: &str, say: &str| look_for(&p(screen), say).first().map(|h| h.sure);
    assert_eq!(sure("새로 만들기", "새로 만들기"), Some(3));
    assert_eq!(sure("+ 새로 만들기", "새로 만들기"), Some(3));
    assert_eq!(sure("○ 설정 열기", "설정"), Some(2));
    assert_eq!(sure("설정값", "설정"), Some(1));
    assert_eq!(sure("설정 버튼", "설정 버튼"), Some(3));
    assert_eq!(sure("설정", "설정 버튼"), Some(3));
    // 한 글자를 잘못 읽었다: 묻는다.
    assert_eq!(sure("새로 만둘기", "새로 만들기"), Some(0));
    assert_eq!(sure("구독 취소", "구독"), Some(1));
    assert_eq!(sure("설정", "로그인"), None);
    // 두 글자 이름은 비슷한 것으로 치지 않는다.
    assert_eq!(sure("실정", "설정"), None);
}

#[test]
fn risky_names() {
    for n in [
        "삭제",
        "보내기",
        "결제하기",
        "전원 끄기",
        "종료",
        "Shut down",
        "Log out",
        "로그아웃",
    ] {
        assert!(risky(n), "{n}");
    }
    for n in ["설정", "새로 만들기", "검색", "Settings", "알림 켜기"] {
        assert!(!risky(n), "{n}");
    }
}

#[test]
fn sides() {
    let area = (0, 0, 1000, 800);
    let at = |s: &str, r: R| Spot::named(s).unwrap().holds(r, area);
    assert!(at("left", (10, 10, 50, 30)) && !at("right", (10, 10, 50, 30)));
    assert!(at("top-right", (900, 10, 950, 30)) && !at("bottom", (900, 10, 950, 30)));
    assert!(at("center", (480, 390, 520, 410)) && !at("center", (10, 10, 50, 30)));
}
