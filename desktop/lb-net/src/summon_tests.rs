use super::*;
use ring::signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_ASN1_SIGNING};
use std::sync::atomic::{AtomicU64, Ordering};

static N: AtomicU64 = AtomicU64::new(0);

fn tmpdir() -> PathBuf {
    // Windows의 임시 폴더는 AppData 아래라 '비밀 정보 폴더'로 거절되므로 소스 폴더 옆의 시험용 폴더를 쓴다.
    let base = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target-test-tmp");
    let d = base.join(format!(
        "lb-summon-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst)
    ));
    let _ = std::fs::remove_dir_all(&d);
    // 허용 폴더는 너무 넓지 않아야 하므로 두 단계 아래에 만든다.
    let d = d.join("docs").join("work");
    std::fs::create_dir_all(&d).unwrap();
    d
}

struct Be {
    now: Mutex<u64>,
    log: Mutex<Vec<String>>,
    saved: Mutex<Option<String>>,
}
impl SummonBackend for Be {
    fn now_ms(&self) -> u64 {
        *lock(&self.now)
    }
    fn load(&self) -> Option<String> {
        lock(&self.saved).clone()
    }
    fn save(&self, t: &str) -> bool {
        *lock(&self.saved) = Some(t.to_string());
        true
    }
    fn audit(&self, l: &str) {
        lock(&self.log).push(l.to_string());
    }
}

struct NoSink;
impl Sink for NoSink {
    fn send_ctl(&self, _d: &str, _t: MsgType, _m: Message) -> bool {
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}

struct Phone {
    kp: EcdsaKeyPair,
    rng: SystemRandom,
}
impl Phone {
    fn new() -> Phone {
        let rng = SystemRandom::new();
        let pkcs8 = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &rng).unwrap();
        Phone {
            kp: EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, pkcs8.as_ref(), &rng)
                .unwrap(),
            rng,
        }
    }
    /// 안드로이드 `publicKey.encoded`와 같은 SPKI.
    fn spki_b64(&self) -> String {
        let mut v = SPKI_P256_PREFIX.to_vec();
        v.extend_from_slice(self.kp.public_key().as_ref());
        STANDARD.encode(v)
    }
    fn sign(&self, req: &str, action: &str, target: &str, nonce_b64: &str) -> String {
        let nonce = STANDARD.decode(nonce_b64).unwrap();
        let m = signed_message(req, action, target, &nonce);
        STANDARD.encode(self.kp.sign(&self.rng, &m).unwrap().as_ref())
    }
}

struct Env {
    svc: Arc<SummonService>,
    be: Arc<Be>,
    root: PathBuf,
    phone: Phone,
}

fn env(enabled: bool, enroll: bool) -> Env {
    let be = Arc::new(Be {
        now: Mutex::new(1_000_000),
        log: Mutex::new(vec![]),
        saved: Mutex::new(None),
    });
    let svc = SummonService::new(be.clone(), Arc::new(NoSink));
    let root = tmpdir();
    svc.set_roots(&[root.to_string_lossy().to_string()])
        .unwrap();
    let phone = Phone::new();
    if enabled {
        svc.set_enabled(true);
    }
    if enroll {
        svc.open_enroll().unwrap();
        let r = svc
            .process(
                "ph",
                &json!({"req":"e1","op":"enroll","pub":phone.spki_b64(),"name":"내 폰"}),
            )
            .unwrap();
        assert_eq!(r["status"], "ok", "{r}");
    }
    Env {
        svc,
        be,
        root,
        phone,
    }
}

impl Env {
    fn call(&self, v: Value) -> Value {
        self.svc.process("ph", &v).unwrap()
    }
    /// begin → 서명 → finish 한 번.
    fn run(&self, req: &str, action: &str, target: &str) -> Value {
        let b = self.call(json!({"req":req,"op":"begin","action":action,"target":target}));
        if b["status"] != "challenge" {
            return b;
        }
        let sig = self
            .phone
            .sign(req, action, target, b["nonce"].as_str().unwrap());
        self.call(json!({"req":req,"op":"finish","sig":sig}))
    }
    fn advance(&self, ms: u64) {
        *lock(&self.be.now) += ms;
    }
}

#[test]
fn message_has_a_fixed_layout() {
    let m = signed_message("r1", "fetch", "0:a.txt", &[7u8; 32]);
    let sha = Sha256::digest(b"0:a.txt");
    let mut want = b"LB-SUMMON-v1\0r1\0fetch\0".to_vec();
    want.extend_from_slice(&sha);
    want.push(0);
    want.extend_from_slice(&[7u8; 32]);
    assert_eq!(m, want);
    // 폰(Kotlin) 시험과 같은 값이어야 하는 해시.
    assert_eq!(m.len(), 13 + 2 + 1 + 5 + 1 + 32 + 1 + 32);
    assert_eq!(
        hex(&Sha256::digest(&m)),
        "90bab25282a7cc789b6988a34eecf268a0bc277043b7c946cec952649878c6b3"
    );
}

#[test]
fn spki_parsing_is_strict() {
    let p = Phone::new();
    let spki = STANDARD.decode(p.spki_b64()).unwrap();
    assert_eq!(spki_to_point(&spki).unwrap(), p.kp.public_key().as_ref());
    assert!(spki_to_point(&spki[1..]).is_none());
    let mut bad = spki.clone();
    bad[10] ^= 1;
    assert!(spki_to_point(&bad).is_none());
    assert!(spki_to_point(&[]).is_none());
}

#[test]
fn off_by_default_and_unenrolled_phone_is_rejected() {
    let e = env(false, false);
    assert_eq!(
        e.call(json!({"req":"a","op":"status"}))["status"],
        "disabled"
    );
    assert!(e.svc.open_enroll().is_err());
    e.svc.set_enabled(true);
    let r = e.call(json!({"req":"b","op":"begin","action":"search","target":"x"}));
    assert_eq!(r["status"], "not_enrolled");
}

#[test]
fn enrollment_only_inside_the_laptop_opened_window() {
    let e = env(true, false);
    let enr =
        |id: &str| e.call(json!({"req":id,"op":"enroll","pub":e.phone.spki_b64(),"name":"폰"}));
    assert_eq!(enr("e1")["status"], "enroll_closed");
    e.svc.open_enroll().unwrap();
    assert_eq!(
        e.call(json!({"req":"e2","op":"enroll","pub":"AAAA","name":"x"}))["status"],
        "bad_key"
    );
    assert_eq!(enr("e3")["status"], "ok");
    // 한 번 등록하면 창이 닫힌다.
    assert_eq!(enr("e4")["status"], "enroll_closed");
    // 창은 시간이 지나면 닫힌다.
    e.svc.open_enroll().unwrap();
    e.advance(ENROLL_WINDOW_MS + 1);
    assert_eq!(enr("e5")["status"], "enroll_closed");
    // 다른 기기가 같은 창에서 등록해도 따로 등록된다(기기별 키).
    assert_eq!(e.svc.view().keys.len(), 1);
}

#[test]
fn signed_search_finds_names_only_inside_roots() {
    let e = env(true, true);
    std::fs::write(e.root.join("보고서 최종.docx"), b"x").unwrap();
    std::fs::create_dir_all(e.root.join("sub")).unwrap();
    std::fs::write(e.root.join("sub").join("report-final.pdf"), b"y").unwrap();
    std::fs::write(e.root.join(".hidden-report.pdf"), b"z").unwrap();
    std::fs::write(e.root.join("report.exe"), b"MZ").unwrap();
    let outside = e.root.parent().unwrap().join("report-outside.pdf");
    std::fs::write(&outside, b"o").unwrap();
    let r = e.run("s1", "search", "report");
    assert_eq!(r["status"], "ok", "{r}");
    let names: Vec<&str> = r["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|i| i["name"].as_str().unwrap())
        .collect();
    assert_eq!(names, vec!["report-final.pdf"]);
    let r = e.run("s2", "search", "보고서");
    assert_eq!(r["items"][0]["name"], "보고서 최종.docx");
    assert!(r["items"][0]["dir"].as_str().unwrap().starts_with("work"));
}

#[test]
fn fetch_returns_chunks_that_reassemble_with_matching_hash() {
    let e = env(true, true);
    let data: Vec<u8> = (0..(CHUNK * 2 + 123)).map(|i| (i % 251) as u8).collect();
    std::fs::write(e.root.join("계약서.pdf"), &data).unwrap();
    let id = e.run("s1", "search", "계약서")["items"][0]["id"]
        .as_str()
        .unwrap()
        .to_string();
    let f = e.run("f1", "fetch", &id);
    assert_eq!(f["status"], "ok", "{f}");
    assert_eq!(f["chunks"], 3);
    let mut got = Vec::new();
    for i in 0..3 {
        let c = e.call(json!({"req":format!("c{i}"),"op":"chunk","xfer":f["xfer"],"i":i}));
        assert_eq!(c["status"], "ok");
        got.extend(STANDARD.decode(c["data"].as_str().unwrap()).unwrap());
    }
    assert_eq!(got, data);
    assert_eq!(f["sha256"], hex(&Sha256::digest(&got)));
    // 다른 기기는 같은 xfer를 읽을 수 없다.
    let other = e
        .svc
        .process(
            "other",
            &json!({"req":"c9","op":"chunk","xfer":f["xfer"],"i":0}),
        )
        .unwrap();
    assert_eq!(other["status"], "expired");
    // 범위 밖 조각.
    assert_eq!(
        e.call(json!({"req":"c8","op":"chunk","xfer":f["xfer"],"i":3}))["status"],
        "invalid"
    );
}

#[test]
fn files_over_the_cap_are_not_sent_over_the_relay() {
    let e = env(true, true);
    std::fs::write(e.root.join("big.pdf"), vec![1u8; (MAX_FETCH + 1) as usize]).unwrap();
    std::fs::write(e.root.join("ok.pdf"), vec![1u8; MAX_FETCH as usize]).unwrap();
    let r = e.run("a", "fetch", "0:big.pdf");
    assert_eq!(r["status"], "too_big");
    assert!(r["message"].as_str().unwrap().contains("같은 Wi-Fi"));
    assert!(e.call(json!({"req":"b2","op":"chunk","xfer":"x","i":0}))["status"] == "expired");
    assert_eq!(e.run("b", "fetch", "0:ok.pdf")["status"], "ok");
}

#[test]
fn replay_and_wrong_binding_are_denied() {
    let e = env(true, true);
    std::fs::write(e.root.join("a.pdf"), b"a").unwrap();
    std::fs::write(e.root.join("b.pdf"), b"b").unwrap();
    // 같은 서명을 다시 쓰기: 도전값은 한 번만 쓸 수 있다.
    let b = e.call(json!({"req":"r1","op":"begin","action":"fetch","target":"0:a.pdf"}));
    let sig = e
        .phone
        .sign("r1", "fetch", "0:a.pdf", b["nonce"].as_str().unwrap());
    assert_eq!(
        e.call(json!({"req":"r1","op":"finish","sig":sig}))["status"],
        "ok"
    );
    assert_eq!(
        e.call(json!({"req":"r1","op":"finish","sig":sig}))["status"],
        "expired"
    );
    // 다른 대상(b.pdf)에 대한 서명으로 a.pdf를 받으려 하면 거절.
    let b = e.call(json!({"req":"r2","op":"begin","action":"fetch","target":"0:a.pdf"}));
    let wrong = e
        .phone
        .sign("r2", "fetch", "0:b.pdf", b["nonce"].as_str().unwrap());
    assert_eq!(
        e.call(json!({"req":"r2","op":"finish","sig":wrong}))["status"],
        "denied"
    );
    // 다른 동작(search)으로 서명한 것도 거절.
    let b = e.call(json!({"req":"r3","op":"begin","action":"fetch","target":"0:a.pdf"}));
    let wrong = e
        .phone
        .sign("r3", "search", "0:a.pdf", b["nonce"].as_str().unwrap());
    assert_eq!(
        e.call(json!({"req":"r3","op":"finish","sig":wrong}))["status"],
        "denied"
    );
    // 다른 요청 번호의 서명(남의 도전값)도 거절.
    let b = e.call(json!({"req":"r4","op":"begin","action":"fetch","target":"0:a.pdf"}));
    let wrong = e
        .phone
        .sign("r4x", "fetch", "0:a.pdf", b["nonce"].as_str().unwrap());
    assert_eq!(
        e.call(json!({"req":"r4","op":"finish","sig":wrong}))["status"],
        "denied"
    );
}

#[test]
fn a_different_key_or_garbage_signature_never_passes_and_locks_after_three() {
    let e = env(true, true);
    std::fs::write(e.root.join("a.pdf"), b"a").unwrap();
    let thief = Phone::new();
    for i in 0..3 {
        let req = format!("t{i}");
        let b = e.call(json!({"req":req,"op":"begin","action":"fetch","target":"0:a.pdf"}));
        assert_eq!(b["status"], "challenge");
        let sig = if i == 0 {
            thief.sign(&req, "fetch", "0:a.pdf", b["nonce"].as_str().unwrap())
        } else {
            "AAAA".to_string()
        };
        assert_eq!(
            e.call(json!({"req":req,"op":"finish","sig":sig}))["status"],
            "denied"
        );
    }
    // 이제 진짜 폰도 잠긴다.
    assert_eq!(e.run("ok1", "search", "a")["status"], "locked");
    e.advance(LOCK_MS + 1);
    assert_eq!(e.run("ok2", "search", "a")["status"], "ok");
}

#[test]
fn challenge_expires_and_begin_is_rate_limited() {
    let e = env(true, true);
    let b = e.call(json!({"req":"x1","op":"begin","action":"search","target":"q"}));
    let sig = e
        .phone
        .sign("x1", "search", "q", b["nonce"].as_str().unwrap());
    e.advance(CHALLENGE_TTL_MS + 1);
    assert_eq!(
        e.call(json!({"req":"x1","op":"finish","sig":sig}))["status"],
        "expired"
    );
    let mut last = Value::Null;
    for i in 0..(MAX_BEGIN_PER_MIN + 2) {
        last = e.call(json!({"req":format!("q{i}"),"op":"begin","action":"search","target":"q"}));
    }
    assert_eq!(last["status"], "rate");
    e.advance(61_000);
    assert_eq!(
        e.call(json!({"req":"qq","op":"begin","action":"search","target":"q"}))["status"],
        "challenge"
    );
}

#[test]
fn bad_targets_and_traversal_are_refused_after_a_valid_signature() {
    let e = env(true, true);
    std::fs::write(e.root.parent().unwrap().join("secret.pdf"), b"s").unwrap();
    for t in [
        "0:../secret.pdf",
        "0:/etc/passwd",
        "1:a.pdf",
        "x:a.pdf",
        "0:.hidden",
        "0:a\\b.pdf",
        "0:",
        "nocolon",
        "0:sub//a.pdf",
    ] {
        e.advance(15_000);
        let r = e.run("t", "fetch", t);
        assert_ne!(r["status"], "ok", "{t}");
        assert_ne!(r["status"], "rate", "{t}");
    }
    // 실행 파일 종류는 확장자와 머리말 모두 막는다.
    std::fs::write(e.root.join("run.pdf"), b"MZ\x90\0\x03").unwrap();
    e.advance(61_000);
    assert_eq!(e.run("m", "fetch", "0:run.pdf")["status"], "blocked");
    e.advance(61_000);
    std::fs::write(e.root.join("tool.bat"), b"echo hi").unwrap();
    assert_eq!(e.run("m2", "fetch", "0:tool.bat")["status"], "blocked");
}

#[cfg(unix)]
#[test]
fn symlinks_are_never_followed() {
    let e = env(true, true);
    let outside = e.root.parent().unwrap().join("outside.pdf");
    std::fs::write(&outside, b"o").unwrap();
    std::os::unix::fs::symlink(&outside, e.root.join("link.pdf")).unwrap();
    assert!(e.run("s", "search", "link")["items"]
        .as_array()
        .unwrap()
        .is_empty());
    assert_ne!(e.run("f", "fetch", "0:link.pdf")["status"], "ok");
}

#[test]
fn roots_must_be_specific_folders() {
    let e = env(true, false);
    assert!(e.svc.set_roots(&["relative/dir".into()]).is_err());
    assert!(e.svc.set_roots(&["/".into()]).is_err());
    assert!(e
        .svc
        .set_roots(&["/nonexistent-lb-dir/x/y".into()])
        .is_err());
    let d = tmpdir().join(".ssh");
    std::fs::create_dir_all(&d).unwrap();
    assert!(e.svc.set_roots(&[d.to_string_lossy().to_string()]).is_err());
    assert_eq!(e.svc.set_roots(&[]).unwrap().len(), 0);
    let no_roots = e
        .svc
        .process(
            "x",
            &json!({"req":"n","op":"begin","action":"search","target":"q"}),
        )
        .unwrap();
    assert_eq!(no_roots["status"], "not_enrolled");
}

#[test]
fn audit_log_records_actions_without_file_contents_and_settings_persist() {
    let e = env(true, true);
    std::fs::write(e.root.join("비밀.pdf"), b"TOP-SECRET-CONTENT").unwrap();
    e.run("s", "search", "비밀");
    e.run("f", "fetch", "0:비밀.pdf");
    let log = lock(&e.be.log).join("\n");
    assert!(log.contains("search") && log.contains("fetch") && log.contains("enroll"));
    assert!(!log.contains("TOP-SECRET"));
    assert!(!lock(&e.svc.audit).is_empty());
    // 다시 켜면 저장된 설정(스위치·허용 폴더·등록 키)을 읽는다.
    let again = SummonService::new(e.be.clone(), Arc::new(NoSink));
    assert!(again.enabled());
    assert_eq!(again.view().roots.len(), 1);
    assert_eq!(again.view().keys.len(), 1);
    again.revoke("ph");
    assert_eq!(again.view().keys.len(), 0);
    again.set_enabled(false);
    assert_eq!(
        again
            .process("ph", &json!({"req":"z","op":"status"}))
            .unwrap()["status"],
        "disabled"
    );
}

#[test]
fn turning_the_switch_off_drops_pending_challenges_and_transfers() {
    let e = env(true, true);
    std::fs::write(e.root.join("a.pdf"), b"a").unwrap();
    let b = e.call(json!({"req":"p","op":"begin","action":"fetch","target":"0:a.pdf"}));
    let sig = e
        .phone
        .sign("p", "fetch", "0:a.pdf", b["nonce"].as_str().unwrap());
    e.svc.set_enabled(false);
    e.svc.set_enabled(true);
    assert_eq!(
        e.call(json!({"req":"p","op":"finish","sig":sig}))["status"],
        "expired"
    );
}

#[test]
fn handler_takes_only_summon_req_and_advertises_feature() {
    let e = env(true, true);
    let h = SummonHandler(e.svc.clone());
    assert_eq!(h.features(), vec!["summon".to_string()]);
    let m = Message::Other(MsgType::QuickSend, json!({}));
    assert!(!h.on_frame("d", MsgType::QuickSend, Flags::default(), 0, &m));
}

#[test]
fn whole_user_folder_and_system_folders_are_refused_as_roots() {
    for var in ["USERPROFILE", "HOME"] {
        if let Some(h) = std::env::var_os(var).filter(|h| !h.is_empty()) {
            assert!(
                root_ok(&h.to_string_lossy()).is_err(),
                "{var}={h:?} 전체는 거절해야 한다"
            );
            if let Some(up) = Path::new(&h).parent() {
                assert!(
                    root_ok(&up.to_string_lossy()).is_err(),
                    "홈의 위 폴더도 거절"
                );
            }
        }
    }
    #[cfg(unix)]
    {
        assert!(root_ok("/etc").is_err());
        assert!(root_ok("/usr/share").is_err());
    }
}

#[test]
fn sensitive_subfolders_and_files_are_never_found_or_sent() {
    let e = env(true, false);
    let appdata = e.root.join("AppData").join("Local");
    std::fs::create_dir_all(&appdata).unwrap();
    std::fs::write(appdata.join("report-secret.pdf"), b"s").unwrap();
    std::fs::write(e.root.join("Login Data"), b"s").unwrap();
    std::fs::write(e.root.join("report-key.pem"), b"s").unwrap();
    std::fs::write(e.root.join("NTUSER.DAT"), b"s").unwrap();
    std::fs::write(e.root.join("report-ok.pdf"), b"ok").unwrap();
    let roots = vec![e.root.clone()];
    let names: Vec<String> = search(&roots, "report")
        .iter()
        .map(|v| v["name"].as_str().unwrap().to_string())
        .collect();
    assert_eq!(names, vec!["report-ok.pdf".to_string()], "{names:?}");
    assert!(search(&roots, "login").is_empty());
    assert!(search(&roots, "ntuser").is_empty());
    assert!(resolve(&roots, "0:AppData/Local/report-secret.pdf").is_err());
    assert!(resolve(&roots, "0:appdata/Local/report-secret.pdf").is_err());
    assert!(resolve(&roots, "0:Login Data").is_err());
    assert!(resolve(&roots, "0:report-key.pem").is_err());
    assert!(resolve(&roots, "0:report-ok.pdf").is_ok());
}
