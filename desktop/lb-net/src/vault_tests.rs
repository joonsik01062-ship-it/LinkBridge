use super::*;
use std::sync::atomic::AtomicUsize;

static N: AtomicUsize = AtomicUsize::new(0);

fn tmp() -> PathBuf {
    let p = std::env::temp_dir().join(format!(
        "lbvault-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst)
    ));
    let _ = fs::remove_dir_all(&p);
    fs::create_dir_all(&p).unwrap();
    fs::canonicalize(&p).unwrap()
}

/// 파일의 수정 시각을 과거로 돌려 "저장이 끝난" 것으로 만든다.
fn age(p: &Path) {
    let f = fs::OpenOptions::new().write(true).open(p).unwrap();
    f.set_modified(SystemTime::now() - Duration::from_secs(30))
        .unwrap();
}

fn put(root: &Path, rel: &str, data: &[u8]) {
    let p = root.join(rel);
    fs::create_dir_all(p.parent().unwrap()).unwrap();
    fs::write(&p, data).unwrap();
    age(&p);
}

#[derive(Default)]
struct FakeSink {
    sent: Mutex<Vec<(String, MsgType, Value)>>,
    online: AtomicBool,
}
impl Sink for FakeSink {
    fn send_ctl(&self, d: &str, t: MsgType, m: Message) -> bool {
        if !self.online.load(Ordering::SeqCst) {
            return false;
        }
        if let Message::Other(_, v) = m {
            lock(&self.sent).push((d.to_string(), t, v));
        }
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}

fn svc(root: &Path) -> (Arc<VaultService>, Arc<FakeSink>) {
    let sink = Arc::new(FakeSink::default());
    sink.online.store(true, Ordering::SeqCst);
    let s = VaultService::new(sink.clone(), true, Some(root.to_str().unwrap()));
    (s, sink)
}

fn sent(s: &FakeSink, t: MsgType) -> Vec<Value> {
    lock(&s.sent)
        .iter()
        .filter(|x| x.1 == t)
        .map(|x| x.2.clone())
        .collect()
}

#[test]
fn validate_root_rejects_bad_places() {
    assert!(validate_root("").is_err());
    assert!(validate_root("relative/dir").is_err());
    assert!(validate_root("/").is_err());
    assert!(validate_root("/etc").is_err());
    assert!(validate_root("/definitely/not/here").is_err());
    let r = tmp();
    fs::write(r.join("f.txt"), b"x").unwrap();
    assert!(validate_root(r.join("f.txt").to_str().unwrap()).is_err());
    assert!(validate_root(r.to_str().unwrap()).is_ok());
    #[cfg(unix)]
    {
        let l = r.with_extension("lnk");
        let _ = fs::remove_file(&l);
        std::os::unix::fs::symlink(&r, &l).unwrap();
        assert!(validate_root(l.to_str().unwrap()).is_err());
        let _ = fs::remove_file(&l);
    }
    if let Some(h) = std::env::var_os("HOME") {
        assert!(validate_root(h.to_str().unwrap()).is_err());
    }
}

#[test]
fn scan_limits_and_skips() {
    let r = tmp();
    put(&r, "a.txt", b"hello");
    put(&r, "sub/b.md", b"x");
    put(&r, ".hidden", b"x");
    put(&r, "~$tmp.docx", b"x");
    put(&r, "x.tmp", b"x");
    put(&r, "복원본/old.txt", b"x");
    put(&r, "empty.txt", b"");
    put(&r, "big.bin", &vec![1u8; MAX_BIG + 1]);
    put(&r, "d1/d2/d3/d4/d5/deep.txt", b"x");
    put(&r, "d1/d2/d3/d4/ok.txt", b"x");
    let names: Vec<String> = scan(&r).into_iter().map(|f| f.rel).collect();
    for n in ["a.txt", "sub/b.md", "d1/d2/d3/d4/ok.txt"] {
        assert!(names.contains(&n.to_string()), "{n} in {names:?}");
    }
    assert_eq!(names.len(), 3, "{names:?}");
}

#[cfg(unix)]
#[test]
fn symlinks_are_not_followed() {
    let r = tmp();
    let outside = tmp();
    put(&outside, "secret.txt", b"secret");
    std::os::unix::fs::symlink(outside.join("secret.txt"), r.join("link.txt")).unwrap();
    std::os::unix::fs::symlink(&outside, r.join("dirlink")).unwrap();
    put(&r, "real.txt", b"real");
    let names: Vec<String> = scan(&r).into_iter().map(|f| f.rel).collect();
    assert_eq!(names, vec!["real.txt".to_string()]);
    assert!(read_checked(&r, "link.txt").is_none());
    assert!(read_checked(&r, "dirlink/secret.txt").is_none());
}

#[test]
fn read_checked_refuses_escapes() {
    let r = tmp();
    let outside = tmp();
    put(&outside, "o.txt", b"o");
    put(&r, "a.txt", b"a");
    assert!(read_checked(&r, "a.txt").is_some());
    for bad in [
        "../o.txt",
        "/etc/passwd",
        "a/../a.txt",
        "",
        "..",
        "sub\\x",
        "./a.txt",
    ] {
        assert!(read_checked(&r, bad).is_none(), "{bad}");
    }
}

#[test]
fn tick_offers_changes_once_and_want_sends_data() {
    let r = tmp();
    put(&r, "essay.txt", b"v1");
    let (s, sink) = svc(&r);
    s.on_status_request("dev1", &json!({"req":"q1"}));
    assert_eq!(sent(&sink, MsgType::VaultStatus).len(), 1);
    s.tick();
    let offers = sent(&sink, MsgType::VaultOffer);
    assert_eq!(offers.len(), 1);
    assert_eq!(offers[0]["rel"], "essay.txt");
    assert_eq!(offers[0]["sha"], sha_hex(b"v1"));
    // 같은 내용은 다시 알리지 않는다.
    s.tick();
    assert_eq!(sent(&sink, MsgType::VaultOffer).len(), 1);
    // 저장(내용 변경) 하면 새 알림.
    put(&r, "essay.txt", b"v2 longer");
    s.tick();
    let offers = sent(&sink, MsgType::VaultOffer);
    assert_eq!(offers.len(), 2);
    assert_eq!(offers[1]["sha"], sha_hex(b"v2 longer"));
    // 내용이 같으면(시각만 변경) 알림 없음.
    put(&r, "essay.txt", b"v2 longer");
    s.tick();
    assert_eq!(sent(&sink, MsgType::VaultOffer).len(), 2);
    // WANT -> DATA
    s.on_want("dev1", &json!({"rel":"essay.txt"}));
    let d = sent(&sink, MsgType::VaultData);
    assert_eq!(d.len(), 1);
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(d[0]["data"].as_str().unwrap())
        .unwrap();
    assert_eq!(bytes, b"v2 longer");
    assert_eq!(d[0]["sha"], sha_hex(&bytes));
}

#[test]
fn want_for_unknown_or_escaping_rel_is_ignored() {
    let r = tmp();
    let outside = tmp();
    put(&outside, "o.txt", b"o");
    put(&r, "a.txt", b"a");
    let (s, sink) = svc(&r);
    s.on_status_request("dev1", &json!({"req":"q"}));
    s.tick();
    for rel in ["../o.txt", "nope.txt", "/etc/passwd", ""] {
        s.on_want("dev1", &json!({ "rel": rel }));
    }
    s.on_want("dev1", &json!({}));
    assert!(sent(&sink, MsgType::VaultData).is_empty());
}

#[test]
fn offers_wait_while_phone_offline_then_resume() {
    let r = tmp();
    put(&r, "a.txt", b"a");
    let (s, sink) = svc(&r);
    s.on_status_request("dev1", &json!({"req":"q"}));
    sink.online.store(false, Ordering::SeqCst);
    s.tick();
    assert!(sent(&sink, MsgType::VaultOffer).is_empty());
    sink.online.store(true, Ordering::SeqCst);
    s.tick();
    assert_eq!(sent(&sink, MsgType::VaultOffer).len(), 1);
    // 다시 맞추기를 요청하면 다시 알린다.
    s.on_status_request("dev1", &json!({"req":"q2","resync":true}));
    assert_eq!(sent(&sink, MsgType::VaultOffer).len(), 2);
}

#[test]
fn disabled_or_no_folder_does_nothing() {
    let r = tmp();
    put(&r, "a.txt", b"a");
    let (s, sink) = svc(&r);
    s.set_enabled(false);
    s.on_status_request("dev1", &json!({"req":"q"}));
    let st = sent(&sink, MsgType::VaultStatus);
    assert_eq!(st[0]["enabled"], false);
    s.tick();
    assert!(sent(&sink, MsgType::VaultOffer).is_empty());
    let data = base64::engine::general_purpose::STANDARD.encode(b"zz");
    s.on_restore(
        "dev1",
        &json!({"req":"r","name":"a.txt","sha":sha_hex(b"zz"),"data":data}),
    );
    assert_eq!(
        sent(&sink, MsgType::VaultRestoreResult)[0]["status"],
        "disabled"
    );
    assert!(!r.join(RESTORE_DIR).exists());
    // 폴더 없음
    let sink2 = Arc::new(FakeSink::default());
    sink2.online.store(true, Ordering::SeqCst);
    let s2 = VaultService::new(sink2.clone(), true, None);
    s2.on_restore(
        "d",
        &json!({"req":"r","name":"a.txt","sha":sha_hex(b"zz"),"data":data}),
    );
    assert_eq!(
        sent(&sink2, MsgType::VaultRestoreResult)[0]["status"],
        "no_folder"
    );
}

fn restore_req(name: &str, bytes: &[u8]) -> Value {
    json!({"req":"r1","name":name,"sha":sha_hex(bytes),
        "data":base64::engine::general_purpose::STANDARD.encode(bytes)})
}

#[test]
fn restore_never_overwrites_and_stays_in_restore_dir() {
    let r = tmp();
    put(&r, "essay.txt", b"current");
    let (s, sink) = svc(&r);
    s.on_restore("d", &restore_req("essay.txt", b"old1"));
    s.on_restore("d", &restore_req("essay.txt", b"old2"));
    let res = sent(&sink, MsgType::VaultRestoreResult);
    assert_eq!(res[0]["status"], "ok");
    assert_eq!(res[1]["status"], "ok");
    assert_ne!(res[0]["saved_as"], res[1]["saved_as"]);
    assert_eq!(fs::read(r.join("essay.txt")).unwrap(), b"current");
    let dir = r.join(RESTORE_DIR);
    let a = dir.join(res[0]["saved_as"].as_str().unwrap());
    let b = dir.join(res[1]["saved_as"].as_str().unwrap());
    assert_eq!(fs::read(a).unwrap(), b"old1");
    assert_eq!(fs::read(b).unwrap(), b"old2");
    // 복원본은 다시 지키지 않는다.
    assert!(scan(&r).iter().all(|f| !f.rel.starts_with(RESTORE_DIR)));
}

#[test]
fn restore_name_traversal_is_flattened() {
    let r = tmp();
    let outside = tmp();
    let (s, sink) = svc(&r);
    for n in [
        "../../evil.txt",
        "..\\..\\evil.txt",
        "/etc/passwd",
        "C:\\Windows\\x.txt",
        "sub/dir/ok.txt",
    ] {
        s.on_restore("d", &restore_req(n, b"data"));
    }
    for v in sent(&sink, MsgType::VaultRestoreResult) {
        if v["status"] == "ok" {
            let name = v["saved_as"].as_str().unwrap();
            assert!(
                !name.contains('/') && !name.contains('\\') && !name.contains(".."),
                "{name}"
            );
            assert!(r.join(RESTORE_DIR).join(name).exists());
        }
    }
    assert!(!r.parent().unwrap().join("evil.txt").exists());
    assert!(fs::read_dir(&outside).unwrap().next().is_none());
    assert!(!r.join("evil.txt").exists());
    for bad in ["", "..", "...", "   ", "/"] {
        assert!(sanitize_name(bad).is_none(), "{bad:?}");
    }
    assert_eq!(sanitize_name("CON.txt").unwrap().0, "_CON");
    assert_eq!(
        sanitize_name("a:b?.txt").unwrap(),
        ("a_b_".into(), ".txt".into())
    );
}

#[test]
fn restore_checks_hash_size_and_rate() {
    let r = tmp();
    let (s, sink) = svc(&r);
    let mut bad = restore_req("a.txt", b"abc");
    bad["sha"] = json!(sha_hex(b"different"));
    s.on_restore("d", &bad);
    let mut nosha = restore_req("a.txt", b"abc");
    nosha.as_object_mut().unwrap().remove("sha");
    s.on_restore("d", &nosha);
    s.on_restore("d", &restore_req("a.txt", &vec![1u8; MAX_FILE + 1]));
    s.on_restore(
        "d",
        &json!({"req":"r","name":"a.txt","sha":"x","data":"!!!notb64"}),
    );
    let res = sent(&sink, MsgType::VaultRestoreResult);
    let codes: Vec<&str> = res.iter().map(|v| v["status"].as_str().unwrap()).collect();
    assert_eq!(codes, vec!["bad_hash", "invalid", "too_large", "invalid"]);
    assert!(!r.join(RESTORE_DIR).join("a (복원).txt").exists());
    for i in 0..MAX_RESTORE_PER_MIN {
        s.on_restore("d", &restore_req(&format!("f{i}.txt"), b"x"));
    }
    let res = sent(&sink, MsgType::VaultRestoreResult);
    assert_eq!(res.last().unwrap()["status"], "rate");
}

#[cfg(unix)]
#[test]
fn restore_dir_symlink_is_refused() {
    let r = tmp();
    let outside = tmp();
    std::os::unix::fs::symlink(&outside, r.join(RESTORE_DIR)).unwrap();
    let (s, sink) = svc(&r);
    s.on_restore("d", &restore_req("a.txt", b"abc"));
    assert_eq!(sent(&sink, MsgType::VaultRestoreResult)[0]["status"], "io");
    assert!(fs::read_dir(&outside).unwrap().next().is_none());
}

#[test]
fn handler_ignores_other_types_and_advertises_feature() {
    let r = tmp();
    let (s, _sink) = svc(&r);
    let h = VaultHandler(s);
    let m = Message::Other(MsgType::WebCmd, json!({}));
    assert!(!h.on_frame("d", MsgType::WebCmd, Flags::control(), 1, &m));
    assert_eq!(
        h.features(),
        vec!["vault".to_string(), "vault_big".to_string()]
    );
}

fn store_svc(root: &Path) -> (Arc<VaultService>, Arc<FakeSink>, PathBuf) {
    let (s, sink) = svc(root);
    let base = tmp();
    s.set_store_base(&base);
    (s, sink, base)
}

fn want(s: &VaultService, rel: &str, content: &[u8]) {
    s.on_want("dev1", &json!({"rel":rel,"sha":sha_hex(content)}));
}

#[test]
fn versions_made_while_phone_is_away_are_caught_up_later() {
    let r = tmp();
    let (s, sink, base) = store_svc(&r);
    sink.online.store(false, Ordering::SeqCst);
    // 폰이 한 번 상태를 물어 받는 쪽이 된 뒤 끊겼다고 본다.
    lock(&s.st).subscriber = Some("dev1".into());
    for body in ["one", "two two", "three three three"] {
        put(&r, "essay.txt", body.as_bytes());
        s.tick();
    }
    assert!(sent(&sink, MsgType::VaultOffer).is_empty());
    assert_eq!(s.view().stored_versions, 3);
    // 연결되면 중간 버전까지 오래된 순으로 전부 알린다.
    sink.online.store(true, Ordering::SeqCst);
    s.on_status_request("dev1", &json!({"req":"q","resync":true}));
    let offers = sent(&sink, MsgType::VaultOffer);
    let shas: Vec<&str> = offers.iter().map(|o| o["sha"].as_str().unwrap()).collect();
    assert_eq!(
        shas,
        vec![
            sha_hex(b"one"),
            sha_hex(b"two two"),
            sha_hex(b"three three three")
        ]
    );
    // 중간 버전도 내려받을 수 있다.
    want(&s, "essay.txt", b"two two");
    let d = sent(&sink, MsgType::VaultData);
    assert_eq!(d.len(), 1);
    assert_eq!(d[0]["sha"], sha_hex(b"two two"));
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn store_lives_outside_watched_folder_and_inside_is_refused() {
    let r = tmp();
    let (s, _sink) = svc(&r);
    s.set_store_base(&r.join("inside"));
    assert!(
        !s.view().store_on,
        "store inside the watched folder is not used"
    );
    let base = tmp();
    s.set_store_base(&base);
    assert!(s.view().store_on);
    put(&r, "a.txt", b"x1");
    s.tick();
    assert_eq!(
        fs::read_dir(&r).unwrap().count(),
        1,
        "nothing written in the folder"
    );
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn big_file_is_sent_in_verified_chunks() {
    let r = tmp();
    let (s, sink, base) = store_svc(&r);
    s.on_status_request("dev1", &json!({"req":"q"}));
    let big: Vec<u8> = (0..(CHUNK_BYTES * 3 + 123))
        .map(|i| (i % 251) as u8)
        .collect();
    put(&r, "big.bin", &big);
    s.tick();
    let o = sent(&sink, MsgType::VaultOffer);
    assert_eq!(o.len(), 1);
    assert_eq!(o[0]["size"], big.len());
    want(&s, "big.bin", &big);
    let mut parts = Vec::new();
    for _ in 0..200 {
        parts = sent(&sink, MsgType::VaultData);
        if parts.len() == 4 {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(parts.len(), 4);
    let mut all = Vec::new();
    for (i, p) in parts.iter().enumerate() {
        assert_eq!(p["idx"], i);
        assert_eq!(p["count"], 4);
        let b = base64::engine::general_purpose::STANDARD
            .decode(p["data"].as_str().unwrap())
            .unwrap();
        assert_eq!(p["csha"], sha_hex(&b));
        all.extend(b);
    }
    assert_eq!(all, big);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn restore_from_local_store_and_gone_and_pin() {
    let r = tmp();
    let (s, sink, base) = store_svc(&r);
    let big = vec![9u8; MAX_FILE + 500];
    put(&r, "doc.bin", &big);
    s.tick();
    let sha = sha_hex(&big);
    // 데이터 없이 (rel, sha)만으로 복원
    s.on_restore(
        "d",
        &json!({"req":"r1","name":"doc.bin","rel":"doc.bin","sha":sha}),
    );
    // 없는 버전
    s.on_restore(
        "d",
        &json!({"req":"r2","name":"doc.bin","rel":"doc.bin","sha":sha_hex(b"zz")}),
    );
    let res = sent(&sink, MsgType::VaultRestoreResult);
    assert_eq!(res[0]["status"], "ok");
    assert_eq!(res[1]["status"], "gone");
    let saved = r
        .join(RESTORE_DIR)
        .join(res[0]["saved_as"].as_str().unwrap());
    assert_eq!(fs::read(saved).unwrap(), big);
    assert_eq!(
        fs::read(r.join("doc.bin")).unwrap(),
        big,
        "original untouched"
    );
    // 고정
    s.on_pin(&json!({"rel":"doc.bin","sha":sha,"pinned":true}));
    assert!(lock(lock(&s.st).store.as_ref().unwrap()).versions()[0].pinned);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn files_over_big_limit_are_ignored() {
    let r = tmp();
    let (s, _sink, base) = store_svc(&r);
    put(&r, "huge.bin", &vec![1u8; MAX_BIG + 1]);
    s.tick();
    assert_eq!(s.view().tracked, 0);
    assert_eq!(s.view().stored_versions, 0);
    let _ = fs::remove_dir_all(&base);
}

#[test]
fn sanitize_rejects_executables_and_judges_reserved_names_by_first_part() {
    for bad in [
        "a.exe",
        "A.BAT",
        "x.cmd",
        "m.msi",
        "s.ps1",
        "q.vbs",
        "z.JS",
        "l.lnk",
        "h.hta",
        "d.dll",
        "r.reg",
        "j.jar",
        "report.pdf.exe",
        "evil.exe.txt",
    ] {
        assert!(sanitize_name(bad).is_none(), "{bad}");
    }
    assert_eq!(
        sanitize_name("메모.txt"),
        Some(("메모".into(), ".txt".into()))
    );
    assert_eq!(sanitize_name("a.tar.gz").map(|x| x.1), Some(".gz".into()));
    // 예약 이름은 첫 점 앞부분 기준: `NUL.txt`, `con.tar.gz`, `aux.`도 막힌다.
    assert_eq!(sanitize_name("NUL.txt").unwrap().0, "_NUL");
    assert_eq!(sanitize_name("con.tar.gz").unwrap().0, "_con.tar");
    assert_eq!(sanitize_name("com1.x.txt").unwrap().0, "_com1.x");
    assert_eq!(sanitize_name("console.txt").unwrap().0, "console");
    let d = tmp();
    assert_eq!(
        write_restored(&d, "go.exe", b"x"),
        Err(RestoreError::Invalid)
    );
}

#[test]
fn big_guard_returns_its_slot_even_on_panic() {
    let c = Arc::new(AtomicUsize::new(0));
    let a = BigGuard::take(&c, 2).unwrap();
    let b = BigGuard::take(&c, 2).unwrap();
    assert!(BigGuard::take(&c, 2).is_none());
    assert_eq!(c.load(Ordering::SeqCst), 2);
    drop(a);
    let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || {
        let _b = b;
        panic!("boom");
    }));
    assert!(r.is_err());
    assert_eq!(c.load(Ordering::SeqCst), 0);
}
