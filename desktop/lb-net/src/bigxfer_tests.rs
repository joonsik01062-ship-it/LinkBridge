use super::*;
use std::sync::atomic::{AtomicU64, Ordering};

static N: AtomicU64 = AtomicU64::new(0);

fn tmpdir() -> PathBuf {
    let d = std::env::temp_dir().join(format!(
        "lb-big-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst)
    ));
    let _ = fs::remove_dir_all(&d);
    fs::create_dir_all(&d).unwrap();
    d
}

struct B {
    dir: PathBuf,
    on: bool,
    free: Option<u64>,
}
impl BigBackend for B {
    fn enabled(&self) -> bool {
        self.on
    }
    fn dest_dir(&self) -> Option<PathBuf> {
        Some(self.dir.clone())
    }
    fn free_bytes(&self, _d: &Path) -> Option<u64> {
        self.free
    }
}

#[derive(Default)]
struct Cap(Mutex<Vec<(String, MsgType)>>);
impl Sink for Cap {
    fn send_ctl(&self, d: &str, t: MsgType, _m: Message) -> bool {
        lock(&self.0).push((d.to_string(), t));
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}

fn svc(dir: &Path, on: bool, free: Option<u64>) -> (Arc<BigService>, Arc<Cap>) {
    let c = Arc::new(Cap::default());
    (
        BigService::new(
            Arc::new(B {
                dir: dir.to_path_buf(),
                on,
                free,
            }),
            c.clone(),
        ),
        c,
    )
}

fn st(s: &BigService, v: Value) -> Value {
    s.process("d1", &v).unwrap()
}

fn data(n: usize) -> Vec<u8> {
    (0..n).map(|i| (i * 31 % 251) as u8).collect()
}

fn begin(s: &BigService, name: &str, x: &str, d: &[u8]) -> Value {
    st(
        s,
        json!({"req":"b","kind":"big_begin","xfer":x,"name":name,"size":d.len()}),
    )
}

fn send_chunk(s: &BigService, x: &str, d: &[u8], off: usize) -> Value {
    let end = (off + CHUNK).min(d.len());
    st(
        s,
        json!({"req":format!("c{off}"),"kind":"big_chunk","xfer":x,"off":off,
               "data":STANDARD.encode(&d[off..end]),"csha":sha_hex(&d[off..end])}),
    )
}

fn end(s: &BigService, x: &str, d: &[u8]) -> Value {
    st(
        s,
        json!({"req":"e","kind":"big_end","xfer":x,"sha":sha_hex(d)}),
    )
}

#[test]
fn full_transfer_renames_atomically_and_never_overwrites() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let d = data(CHUNK * 3 + 100);
    assert_eq!(begin(&s, "큰.pdf", "x1", &d)["status"], "ok");
    let mut off = 0;
    while off < d.len() {
        let r = send_chunk(&s, "x1", &d, off);
        assert_eq!(r["status"], "ok");
        off = r["next"].as_u64().unwrap() as usize;
    }
    // 끝나기 전에는 최종 이름이 없다
    assert!(!dir.join("큰.pdf").exists());
    let r = end(&s, "x1", &d);
    assert_eq!(r["status"], "ok", "{r}");
    assert_eq!(fs::read(dir.join("큰.pdf")).unwrap(), d);
    // 같은 이름으로 한 번 더: 번호가 붙고 기존 파일은 그대로
    assert_eq!(begin(&s, "큰.pdf", "x2", &d)["status"], "ok");
    let mut off = 0;
    while off < d.len() {
        off = send_chunk(&s, "x2", &d, off)["next"].as_u64().unwrap() as usize;
    }
    let r = end(&s, "x2", &d);
    assert_eq!(r["saved_as"], "큰 (2).pdf");
    assert_eq!(fs::read(dir.join("큰.pdf")).unwrap(), d);
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn resume_after_reconnect_continues_from_acked_offset() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let d = data(CHUNK * 5);
    begin(&s, "a.zip", "xr", &d);
    send_chunk(&s, "xr", &d, 0);
    send_chunk(&s, "xr", &d, CHUNK);
    // 새 서비스(앱 재시작)에서 같은 xfer로 begin → next가 받은 만큼
    let (s2, _) = svc(&dir, true, None);
    let r = begin(&s2, "a.zip", "xr", &d);
    assert_eq!(r["next"].as_u64().unwrap(), (CHUNK * 2) as u64);
    let mut off = CHUNK * 2;
    while off < d.len() {
        off = send_chunk(&s2, "xr", &d, off)["next"].as_u64().unwrap() as usize;
    }
    assert_eq!(end(&s2, "xr", &d)["status"], "ok");
    assert_eq!(fs::read(dir.join("a.zip")).unwrap(), d);
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn offset_mismatch_reports_next_and_duplicates_do_not_corrupt() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let d = data(CHUNK * 3);
    begin(&s, "a.zip", "xo", &d);
    assert_eq!(send_chunk(&s, "xo", &d, 0)["status"], "ok");
    let dup = send_chunk(&s, "xo", &d, 0);
    assert_eq!(dup["status"], "offset");
    assert_eq!(dup["next"].as_u64().unwrap(), CHUNK as u64);
    let skip = send_chunk(&s, "xo", &d, CHUNK * 2);
    assert_eq!(skip["status"], "offset");
    send_chunk(&s, "xo", &d, CHUNK);
    send_chunk(&s, "xo", &d, CHUNK * 2);
    assert_eq!(end(&s, "xo", &d)["status"], "ok");
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn bad_hash_discards_and_early_end_says_missing() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let d = data(CHUNK * 2);
    begin(&s, "a.zip", "xh", &d);
    send_chunk(&s, "xh", &d, 0);
    assert_eq!(end(&s, "xh", &d)["status"], "missing");
    send_chunk(&s, "xh", &d, CHUNK);
    let wrong = data(CHUNK * 2 - 1);
    assert_eq!(end(&s, "xh", &wrong)["status"], "bad_hash");
    assert!(fs::read_dir(dir.join(".partial")).unwrap().next().is_none());
    // 청크 해시 불일치
    begin(&s, "a.zip", "xh2", &d);
    let r = st(
        &s,
        json!({"req":"z","kind":"big_chunk","xfer":"xh2","off":0,
               "data":STANDARD.encode(&d[..CHUNK]),"csha":"00"}),
    );
    assert_eq!(r["status"], "bad_hash");
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn gates_switch_size_blocked_free_space_busy_rate() {
    let dir = tmpdir();
    let d = data(100);
    let (off, _) = svc(&dir, false, None);
    assert_eq!(begin(&off, "a.zip", "x", &d)["status"], "disabled");
    let (s, _) = svc(&dir, true, Some(10 * 1024 * 1024));
    // 2 GiB 초과
    let r = st(
        &s,
        json!({"req":"b","kind":"big_begin","xfer":"x","name":"a.zip","size":MAX_BIG+1}),
    );
    assert_eq!(r["status"], "too_large");
    assert_eq!(begin(&s, "a.exe", "x", &d)["status"], "blocked");
    assert_eq!(begin(&s, "a.pdf.exe", "x", &d)["status"], "blocked");
    // 공간 부족(여유분 때문에 작은 파일도 거절)
    assert_eq!(begin(&s, "a.zip", "x", &d)["status"], "no_space");
    let (s, _) = svc(&dir, true, Some(u64::MAX));
    assert_eq!(begin(&s, "a.zip", "x1", &d)["status"], "ok");
    assert_eq!(begin(&s, "b.zip", "x2", &d)["status"], "busy");
    // 같은 전송의 begin은 이어받기로 통과
    assert_eq!(begin(&s, "a.zip", "x1", &d)["status"], "ok");
    // 분당 10번
    let (s, _) = svc(&dir, true, None);
    let mut last = String::new();
    for i in 0..12 {
        let r = begin(&s, "a.zip", &format!("r{i}"), &d);
        last = r["status"].as_str().unwrap().to_string();
        let _ = st(
            &s,
            json!({"req":"c","kind":"big_cancel","xfer":format!("r{i}")}),
        );
    }
    assert_eq!(last, "rate_limited");
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn executable_content_is_rejected_at_end() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let mut d = b"MZ".to_vec();
    d.extend(data(500));
    begin(&s, "innocent.dat", "xe", &d);
    send_chunk(&s, "xe", &d, 0);
    assert_eq!(end(&s, "xe", &d)["status"], "blocked");
    assert!(!dir.join("innocent.dat").exists());
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn cancel_removes_partial_and_wrong_device_cannot_write() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let d = data(CHUNK * 2);
    begin(&s, "a.zip", "xc", &d);
    send_chunk(&s, "xc", &d, 0);
    let other = s
        .process(
            "d2",
            &json!({"req":"q","kind":"big_chunk","xfer":"xc","off":CHUNK,"data":"AA=="}),
        )
        .unwrap();
    assert_eq!(other["status"], "gone");
    assert_eq!(
        st(&s, json!({"req":"c","kind":"big_cancel","xfer":"xc"}))["status"],
        "ok"
    );
    assert!(fs::read_dir(dir.join(".partial")).unwrap().next().is_none());
    assert_eq!(send_chunk(&s, "xc", &d, CHUNK)["status"], "gone");
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn push_to_phone_offer_pull_resume_and_change_detection() {
    let dir = tmpdir();
    let (s, cap) = svc(&dir, true, None);
    let file = dir.join("보고서.pdf");
    let d = data(CHUNK * 2 + 7);
    fs::write(&file, &d).unwrap();
    let offer = s.offer_file("d1", &file).unwrap();
    assert_eq!(lock(&cap.0)[0].1, MsgType::BigPush);
    assert_eq!(offer["sha256"], sha_hex(&d));
    let id = offer["push"].as_str().unwrap().to_string();
    // 아무 위치부터(이어받기), 32 KiB 배수만
    let r = st(&s, json!({"req":"p1","kind":"pull","push":id,"off":CHUNK}));
    assert_eq!(r["status"], "ok");
    assert_eq!(
        STANDARD.decode(r["data"].as_str().unwrap()).unwrap(),
        &d[CHUNK..CHUNK * 2]
    );
    assert_eq!(r["done"], false);
    let r = st(
        &s,
        json!({"req":"p2","kind":"pull","push":id,"off":CHUNK*2}),
    );
    assert_eq!(r["done"], true);
    assert_eq!(
        st(&s, json!({"req":"p3","kind":"pull","push":id,"off":5}))["status"],
        "invalid"
    );
    // 다른 기기는 못 가져간다
    let o = s
        .process("d9", &json!({"req":"p4","kind":"pull","push":id,"off":0}))
        .unwrap();
    assert_eq!(o["status"], "gone");
    // 파일이 바뀌면 거절
    fs::write(&file, data(CHUNK * 2 + 9)).unwrap();
    assert_eq!(
        st(&s, json!({"req":"p5","kind":"pull","push":id,"off":0}))["status"],
        "gone"
    );
    // 거절하면 사라짐
    let file2 = dir.join("x.txt");
    fs::write(&file2, b"hello").unwrap();
    let id2 = s.offer_file("d1", &file2).unwrap()["push"]
        .as_str()
        .unwrap()
        .to_string();
    st(
        &s,
        json!({"req":"r","kind":"push_reply","push":id2,"accept":false}),
    );
    assert_eq!(
        st(&s, json!({"req":"p6","kind":"pull","push":id2,"off":0}))["status"],
        "gone"
    );
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn push_refuses_executables_folders_and_links() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    let exe = dir.join("a.exe");
    fs::write(&exe, b"hi").unwrap();
    assert!(s.offer_file("d1", &exe).is_err());
    let disguised = dir.join("b.dat");
    fs::write(&disguised, b"MZxxxx").unwrap();
    assert!(s.offer_file("d1", &disguised).is_err());
    assert!(s.offer_file("d1", &dir).is_err());
    assert!(s.offer_file("d1", &dir.join("none.txt")).is_err());
    let _ = fs::remove_dir_all(dir);
}

#[test]
fn features_advertise_quick_big() {
    let dir = tmpdir();
    let (s, _) = svc(&dir, true, None);
    assert_eq!(BigHandler(s).features(), vec!["quick_big".to_string()]);
    let _ = fs::remove_dir_all(dir);
}
