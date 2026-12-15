use super::*;
use crate::websrv::parse_head;

struct FakeBackend {
    saved: Mutex<Vec<(String, String, Vec<u8>)>>,
    fail: AtomicBool,
}
impl ShareBackend for FakeBackend {
    fn save(&self, folder: &str, name: &str, data: &[u8]) -> Result<String, String> {
        if self.fail.load(Ordering::SeqCst) {
            return Err("디스크 오류".into());
        }
        lock(&self.saved).push((folder.into(), name.into(), data.to_vec()));
        Ok(format!("{folder}/{name}"))
    }
    fn lan_ip(&self) -> Option<IpAddr> {
        Some("127.0.0.1".parse().unwrap())
    }
}

fn svc() -> (Arc<ShareService>, Arc<FakeBackend>) {
    let be = Arc::new(FakeBackend {
        saved: Mutex::new(vec![]),
        fail: AtomicBool::new(false),
    });
    (ShareService::new(be.clone(), true), be)
}

fn head(raw: &str) -> Head {
    parse_head(raw.replace('\n', "\r\n").as_bytes()).unwrap()
}

fn call(s: &ShareService, ip: &str, raw: &str, body: &[u8]) -> (u16, Value) {
    let h = head(raw);
    let cap = s.shared.body_cap_at(&h, Instant::now());
    if h.content_length > cap {
        return (413, Value::Null);
    }
    let r = s
        .shared
        .handle_at(ip.parse().unwrap(), &h, body.to_vec(), Instant::now());
    (
        r.status,
        serde_json::from_slice(&r.body).unwrap_or(Value::Null),
    )
}

fn up(
    s: &ShareService,
    code: &str,
    ip: &str,
    name: &str,
    sender: &str,
    data: &[u8],
) -> (u16, Value) {
    let raw = format!(
        "POST /m/{code}/up HTTP/1.1\nContent-Length: {}\nX-Name: {}\nX-Sender: {}\nX-Subject: %EA%B3%BC%ED%95%99",
        data.len(),
        urlenc(name),
        urlenc(sender)
    );
    call(s, ip, &raw, data)
}

fn urlenc(s: &str) -> String {
    s.bytes()
        .map(|b| {
            if b.is_ascii_alphanumeric() || b == b'.' {
                (b as char).to_string()
            } else {
                format!("%{b:02X}")
            }
        })
        .collect()
}

#[test]
fn similarity_groups_related_opinions_only() {
    assert!(similar("급식 개선", "급식을 개선해요"));
    assert!(similar("체육대회 하자", "체육 대회 하자!!"));
    assert!(!similar("급식 개선", "도서관 책 늘리기"));
    assert!(!similar("", "아무거나"));
    let t: Vec<String> = [
        "급식 개선",
        "급식을 개선해요",
        "교복 자율화",
        "교복 자율화 해주세요",
        "도서관 확대",
    ]
    .iter()
    .map(|s| s.to_string())
    .collect();
    let g = group_ids(&t);
    assert_eq!(g, vec![0, 0, 2, 2, 4]);
}

#[test]
fn code_and_token_shapes() {
    let c = new_code();
    assert_eq!(c.len(), 8);
    assert!(c.bytes().all(|b| b.is_ascii_alphanumeric()
        && b != b'0'
        && b != b'o'
        && b != b'l'
        && b != b'1'
        && b != b'i'));
    assert_ne!(c, new_code());
    assert!(valid_token(&new_token()) && !valid_token("abc") && !valid_token(&"g".repeat(32)));
}

#[test]
fn mailbox_requires_switch_and_host_approval_before_saving() {
    let be = Arc::new(FakeBackend {
        saved: Mutex::new(vec![]),
        fail: AtomicBool::new(false),
    });
    let off = ShareService::new(be.clone(), false);
    assert!(off.start_mailbox(&[]).is_err() && off.start_board(false, true).is_err());

    let (s, be) = svc();
    let info = s.start_mailbox(&["민수".into(), "지은".into()]).unwrap();
    assert!(
        info.url.starts_with("http://127.0.0.1:")
            && info.url.ends_with(&format!("/m/{}/", info.code))
    );
    assert!(info.qr_svg.starts_with("<svg"));
    assert!(s.start_mailbox(&[]).is_err(), "동시에 하나만");
    let code = info.code.clone();
    // 올리면 대기만, 저장은 아직 아님
    let (st, j) = up(
        &s,
        &code,
        "192.168.0.5",
        "보고서.pdf",
        "민수",
        b"%PDF-1.4 hi",
    );
    assert_eq!(st, 200);
    let id = j["id"].as_u64().unwrap() as u32;
    assert!(lock(&be.saved).is_empty());
    let v = s.view().mailbox.unwrap();
    assert_eq!(v.pending.len(), 1);
    assert_eq!(
        v.missing,
        vec!["지은".to_string()],
        "민수는 냈고 지은이 아직"
    );
    let (_, st) = call(
        &s,
        "192.168.0.5",
        &format!("GET /m/{code}/st?id={id} HTTP/1.1"),
        b"",
    );
    assert_eq!(st["state"], "pending");
    // 거절하면 저장 안 되고 버려진다
    let (_, j2) = up(&s, &code, "192.168.0.6", "나쁨.txt", "지은", b"hello");
    let id2 = j2["id"].as_u64().unwrap() as u32;
    assert!(s.reject_upload(id2));
    assert!(lock(&be.saved).is_empty());
    assert!(
        s.approve_upload(id2).is_err(),
        "이미 거절한 파일은 저장할 수 없다"
    );
    let (_, st) = call(
        &s,
        "192.168.0.6",
        &format!("GET /m/{code}/st?id={id2} HTTP/1.1"),
        b"",
    );
    assert_eq!(st["state"], "rejected");
    // 승인하면 과목 폴더에 새 파일
    let place = s.approve_upload(id).unwrap();
    assert!(place.contains("우편함/과학") && place.ends_with("보고서.pdf"));
    assert_eq!(lock(&be.saved).len(), 1);
    assert_eq!(lock(&be.saved)[0].2, b"%PDF-1.4 hi");
    assert!(s.view().mailbox.unwrap().saved.len() == 1);
    // 닫으면 대기 파일은 저장 없이 사라진다
    let (_, j3) = up(&s, &code, "192.168.0.7", "c.txt", "수진", b"x");
    assert!(j3["ok"] == true);
    s.close_mailbox();
    assert_eq!(lock(&be.saved).len(), 1);
    assert!(s.view().mailbox.unwrap().pending.is_empty());
    assert!(!s.view().serving, "방이 없으면 서버도 닫힌다");
}

#[test]
fn mailbox_rejects_bad_uploads() {
    let (s, be) = svc();
    let code = s.start_mailbox(&[]).unwrap().code;
    let ip = "192.168.0.9";
    for (n, d) in [
        ("virus.exe", &b"MZ"[..]),
        ("a.pdf.exe", b"x"),
        ("run.bat", b"x"),
        ("메모.txt", b"MZ\x90\0"),
        ("script.txt", b"#!/bin/sh\nrm"),
        ("x.lnk", b"x"),
        ("empty.txt", b""),
    ] {
        let (st, j) = up(&s, &code, ip, n, "철수", d);
        assert!(st == 403 || st == 400, "{n}: {st}");
        assert_eq!(j["ok"], false, "{n}");
    }
    // 이름 없음, 보낸 사람 없음
    assert_eq!(
        up(&s, &code, ip, "../../etc/passwd", "철수", b"x").0,
        200,
        "경로는 평탄화되어 passwd 가 된다"
    );
    assert_eq!(up(&s, &code, ip, "a.txt", "", b"x").0, 400);
    // 너무 큰 몸은 읽기 전에 거절
    let h = head(&format!(
        "POST /m/{code}/up HTTP/1.1\nContent-Length: {}\nX-Name: a.txt\nX-Sender: a",
        MAX_FILE + 1
    ));
    assert!(h.content_length > s.shared.body_cap_at(&h, Instant::now()));
    // 틀린 코드는 404, 코드 없는 경로·목록 주소도 404
    for p in [
        "/m/zzzzzzzz/",
        "/m/",
        "/",
        "/m/zzzz",
        "/b/zzzzzzzz/state",
        "/etc/passwd",
        "/m/zzzzzzzz/up",
    ] {
        let (st, _) = call(&s, ip, &format!("GET {p} HTTP/1.1"), b"");
        assert_eq!(st, 404, "{p}");
    }
    // 틀린 코드로는 몸을 읽지도 않는다
    let h = head("POST /m/zzzzzzzz/up HTTP/1.1\nContent-Length: 5\nX-Name: a.txt");
    assert_eq!(s.shared.body_cap_at(&h, Instant::now()), 0);
    // IP당 개수 제한
    for i in 0..MAX_UPLOADS_PER_IP {
        let (st, _) = up(&s, &code, "192.168.0.50", &format!("f{i}.txt"), "민", b"x");
        assert_eq!(st, 200);
    }
    assert_eq!(up(&s, &code, "192.168.0.50", "more.txt", "민", b"x").0, 429);
    assert!(lock(&be.saved).is_empty());
    // 저장 실패하면 대기로 되돌아가 다시 시도할 수 있다
    let id = s.view().mailbox.unwrap().pending[0].id;
    be.fail.store(true, Ordering::SeqCst);
    assert!(s.approve_upload(id).is_err());
    assert!(s.view().mailbox.unwrap().pending.iter().any(|u| u.id == id));
    be.fail.store(false, Ordering::SeqCst);
    assert!(s.approve_upload(id).is_ok());
}

#[test]
fn mailbox_expires_after_ten_minutes() {
    let (s, _) = svc();
    let code = s.start_mailbox(&[]).unwrap().code;
    up(&s, &code, "192.168.0.5", "a.txt", "민", b"x");
    let h = head(&format!("GET /m/{code}/ HTTP/1.1"));
    let t = Instant::now() + ROOM_TTL + Duration::from_secs(1);
    assert_eq!(
        s.shared
            .handle_at("192.168.0.5".parse().unwrap(), &h, vec![], t)
            .status,
        410
    );
    s.tick_at(t);
    assert!(
        s.view().mailbox.unwrap().pending.is_empty(),
        "만료되면 대기 파일 폐기"
    );
    assert!(!s.view().serving);
}

fn join(s: &ShareService, code: &str, ip: &str) -> (u16, Value) {
    call(
        s,
        ip,
        &format!("POST /b/{code}/join HTTP/1.1\nContent-Length: 0"),
        b"",
    )
}
fn card(s: &ShareService, code: &str, tok: &str, ip: &str, text: &str) -> Value {
    call(
        s,
        ip,
        &format!(
            "POST /b/{code}/card HTTP/1.1\nContent-Length: {}\nX-Token: {tok}\nX-Nick: %EA%B0%80",
            text.len()
        ),
        text.as_bytes(),
    )
    .1
}
fn vote(s: &ShareService, code: &str, tok: &str, ip: &str, id: u64) -> Value {
    call(
        s,
        ip,
        &format!("POST /b/{code}/vote?card={id} HTTP/1.1\nContent-Length: 0\nX-Token: {tok}"),
        b"",
    )
    .1
}
fn state(s: &ShareService, code: &str, tok: &str, ip: &str) -> (u16, Value) {
    call(
        s,
        ip,
        &format!("GET /b/{code}/state HTTP/1.1\nX-Token: {tok}"),
        b"",
    )
}

#[test]
fn board_one_person_one_vote_and_host_approval() {
    let (s, _) = svc();
    let code = s.start_board(false, true).unwrap().code;
    let a = join(&s, &code, "192.168.0.11").1["token"]
        .as_str()
        .unwrap()
        .to_string();
    let b = join(&s, &code, "192.168.0.12").1["token"]
        .as_str()
        .unwrap()
        .to_string();
    // 토큰 없이는 상태·의견·투표 모두 403
    assert_eq!(state(&s, &code, "", "192.168.0.11").0, 403);
    assert_eq!(state(&s, &code, &"0".repeat(32), "192.168.0.11").0, 403);
    assert_eq!(
        call(
            &s,
            "192.168.0.11",
            &format!("POST /b/{code}/card HTTP/1.1\nContent-Length: 1"),
            b"x"
        )
        .0,
        403
    );
    // 방장 승인 전에는 남에게 안 보이고 투표도 안 된다
    let r = card(&s, &code, &a, "192.168.0.11", "급식 개선");
    assert_eq!(
        (r["ok"].clone(), r["pending"].clone()),
        (json!(true), json!(true))
    );
    assert_eq!(
        state(&s, &code, &b, "192.168.0.12").1["groups"]
            .as_array()
            .unwrap()
            .len(),
        0
    );
    assert_eq!(
        state(&s, &code, &a, "192.168.0.11").1["groups"][0]["cards"][0]["pending"],
        true
    );
    let id = s.view().board.unwrap().groups[0].cards[0].id as u64;
    assert_eq!(vote(&s, &code, &b, "192.168.0.12", id)["ok"], false);
    assert!(s.approve_card(id as u32, true));
    // 한 사람 한 표
    assert_eq!(vote(&s, &code, &b, "192.168.0.12", id)["ok"], true);
    let c2 = card(&s, &code, &b, "192.168.0.12", "교복 자율화");
    assert_eq!(c2["ok"], true);
    let id2 = s
        .view()
        .board
        .unwrap()
        .groups
        .iter()
        .flat_map(|g| g.cards.iter())
        .find(|c| c.text == "교복 자율화")
        .unwrap()
        .id;
    s.approve_card(id2, true);
    // b가 다른 의견을 누르면 표가 옮겨질 뿐 두 표가 되지 않는다
    vote(&s, &code, &b, "192.168.0.12", id2 as u64);
    let v = s.view().board.unwrap();
    assert_eq!(v.voted, 1);
    let total: u32 = v.groups.iter().map(|g| g.votes).sum();
    assert_eq!(total, 1);
    // 같은 의견을 다시 누르면 취소
    vote(&s, &code, &b, "192.168.0.12", id2 as u64);
    assert_eq!(s.view().board.unwrap().voted, 0);
    // 없는 의견
    assert_eq!(vote(&s, &code, &b, "192.168.0.12", 9999)["ok"], false);
    // 방장이 의견을 지우면 그 표도 사라진다
    vote(&s, &code, &a, "192.168.0.11", id2 as u64);
    assert!(s.approve_card(id2, false));
    assert_eq!(s.view().board.unwrap().voted, 0);
}

#[test]
fn board_limits_anonymity_and_closing() {
    let (s, _) = svc();
    let code = s.start_board(true, false).unwrap().code;
    let ip = "192.168.0.20";
    let t1 = join(&s, &code, ip).1["token"].as_str().unwrap().to_string();
    for _ in 1..MAX_TOKENS_PER_IP {
        assert_eq!(join(&s, &code, ip).0, 200);
    }
    assert_eq!(join(&s, &code, ip).0, 403, "IP당 참가 수 제한");
    // 의견 검증
    assert_eq!(card(&s, &code, &t1, ip, "   ")["ok"], false);
    assert_eq!(card(&s, &code, &t1, ip, &"가".repeat(141))["ok"], false);
    assert_eq!(
        card(&s, &code, &t1, ip, "<script>alert(1)</script>")["ok"],
        true
    );
    assert_eq!(
        card(&s, &code, &t1, ip, "<script>alert(1)</script>")["ok"],
        false,
        "같은 글 중복"
    );
    assert_eq!(card(&s, &code, &t1, ip, "둘째")["ok"], true);
    assert_eq!(card(&s, &code, &t1, ip, "셋째")["ok"], true);
    assert_eq!(
        card(&s, &code, &t1, ip, "넷째")["ok"],
        false,
        "한 사람 3개까지"
    );
    // 익명 모드: 이름이 새지 않는다(화면·결과 파일 모두)
    let (_, st) = state(&s, &code, &t1, ip);
    assert!(st["groups"][0]["cards"][0]["nick"].is_null());
    assert!(s
        .view()
        .board
        .unwrap()
        .groups
        .iter()
        .flat_map(|g| &g.cards)
        .all(|c| c.nick.is_empty()));
    // 바로 보이는 모드(방장 승인 없음)
    assert_eq!(st["groups"].as_array().unwrap().len(), 3);
    // 닫으면 새 의견·투표 거절
    s.close_board();
    assert_eq!(card(&s, &code, &t1, ip, "다섯")["ok"], false);
    let id = s.view().board.unwrap().groups[0].cards[0].id as u64;
    assert_eq!(vote(&s, &code, &t1, ip, id)["ok"], false);
    assert!(!s.view().serving);
}

#[test]
fn board_result_text_and_extend_rules() {
    let (s, be) = svc();
    let code = s.start_board(false, false).unwrap().code;
    let a = join(&s, &code, "192.168.0.31").1["token"]
        .as_str()
        .unwrap()
        .to_string();
    let b = join(&s, &code, "192.168.0.32").1["token"]
        .as_str()
        .unwrap()
        .to_string();
    card(&s, &code, &a, "192.168.0.31", "급식 개선");
    card(&s, &code, &b, "192.168.0.32", "급식을 개선해요");
    card(&s, &code, &b, "192.168.0.32", "도서관 확대");
    let v = s.view().board.unwrap();
    assert_eq!(v.groups.len(), 2, "비슷한 의견은 한 묶음");
    let first = v.groups.iter().find(|g| g.cards.len() == 2).unwrap().cards[0].id as u64;
    vote(&s, &code, &a, "192.168.0.31", first);
    vote(&s, &code, &b, "192.168.0.32", first);
    let path = s.save_board_result("20250101-1200").unwrap();
    assert!(path.starts_with("모둠판/결과-"));
    let txt = String::from_utf8(lock(&be.saved)[0].2.clone()).unwrap();
    assert!(txt.contains("1위  2표  급식 개선") && txt.contains("비슷한 의견: 급식을 개선해요"));
    assert!(
        s.extend_board() && s.extend_board() && !s.extend_board(),
        "최대 2번 연장"
    );
    s.set_enabled(false);
    assert!(s.view().board.is_none() && !s.view().serving);
}

#[test]
fn live_server_serves_pages_and_hides_everything_else() {
    use std::io::{Read, Write};
    let (s, _) = svc();
    let info = s.start_board(false, false).unwrap();
    let addr: SocketAddr = info
        .url
        .trim_start_matches("http://")
        .split('/')
        .next()
        .unwrap()
        .parse()
        .unwrap();
    let get = |p: &str| {
        let mut c = std::net::TcpStream::connect(addr).unwrap();
        c.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        c.write_all(format!("GET {p} HTTP/1.1\r\nHost: x\r\n\r\n").as_bytes())
            .unwrap();
        let mut out = Vec::new();
        let _ = c.read_to_end(&mut out);
        String::from_utf8_lossy(&out).to_string()
    };
    let page = get(&format!("/b/{}/", info.code));
    assert!(
        page.starts_with("HTTP/1.1 200")
            && page.contains("암호화 없이(HTTP)")
            && !page.contains("%NOTICE%")
    );
    assert!(!page.contains("innerHTML"));
    assert!(get("/").starts_with("HTTP/1.1 404"));
    assert!(get("/b/").starts_with("HTTP/1.1 404"));
    assert!(
        get(&format!("/m/{}/", info.code)).starts_with("HTTP/1.1 404"),
        "우편함은 열지 않았다"
    );
    s.close_all();
}

#[test]
fn upload_capacity_is_reserved_before_the_body_is_read() {
    let (s, _be) = svc();
    let code = s.start_mailbox(&[]).unwrap().code;
    let mk = |len: usize| {
        head(&format!(
            "POST /m/{code}/up HTTP/1.1\nContent-Length: {len}\nX-Name: a.txt\nX-Sender: a"
        ))
    };
    let now = Instant::now();
    // 25MB 4개 = 100MB 까지 예약되고, 다섯 번째는 몸을 읽기 전에 503
    let big = MAX_PENDING_BYTES / 4;
    let mut got = vec![];
    for _ in 0..4 {
        got.push(s.shared.reserve_at(&mk(big), now).unwrap());
    }
    let refused = s.shared.reserve_at(&mk(1000), now).unwrap_err();
    assert_eq!(refused.status, 503);
    // 하나가 끝나면(실패든 처리든) 자리가 돌아온다
    s.shared.release_at(&mk(big), got.pop().unwrap());
    let r = s.shared.reserve_at(&mk(1000), now).unwrap();
    assert_eq!(r, 1000);
    // 예약해 둔 요청 자신은 처리 단계에서 다시 거절되지 않는다
    let (st, _) = up(&s, &code, "192.168.0.7", "k.txt", "민", &[b'a'; 1000]);
    assert_eq!(st, 200);
    // 개수 한도도 같은 방식
    let (s2, _) = svc();
    let code2 = s2.start_mailbox(&[]).unwrap().code;
    let h2 = head(&format!(
        "POST /m/{code2}/up HTTP/1.1\nContent-Length: 10\nX-Name: a.txt\nX-Sender: a"
    ));
    for _ in 0..MAX_PENDING_FILES {
        assert_eq!(s2.shared.reserve_at(&h2, now).unwrap(), 10);
    }
    assert!(s2.shared.reserve_at(&h2, now).is_err());
    // 업로드가 아닌 요청·없는 방은 예약하지 않는다
    let g = head(&format!("GET /m/{code2}/ HTTP/1.1"));
    assert_eq!(s2.shared.reserve_at(&g, now).unwrap(), 0);
}

#[test]
fn board_group_cache_is_reused_until_cards_change() {
    let (s, _) = svc();
    let code = s.start_board(false, false).unwrap().code;
    let (_, j) = join(&s, &code, "192.168.1.2");
    let tok = j["token"].as_str().unwrap().to_string();
    card(
        &s,
        &code,
        &tok,
        "192.168.1.2",
        "급식 메뉴가 다양했으면 좋겠어요",
    );
    {
        let mut g = lock(&s.shared.rooms);
        let b = g.board.as_mut().unwrap();
        b.ensure_groups();
        assert_eq!(b.gid_ver, b.cards_ver);
        // 캐시를 일부러 비워 두면(집합이 그대로면) 다시 계산하지 않는다
        b.gid.clear();
        b.gid.insert(999, 7);
        b.ensure_groups();
        assert_eq!(b.gid.get(&999), Some(&7));
        b.cards_ver += 1;
        b.ensure_groups();
        assert!(!b.gid.contains_key(&999) && b.gid.len() == b.cards.len());
    }
    let (st, v) = state(&s, &code, &tok, "192.168.1.2");
    assert_eq!(st, 200);
    assert_eq!(v["groups"].as_array().unwrap().len(), 1);
}
