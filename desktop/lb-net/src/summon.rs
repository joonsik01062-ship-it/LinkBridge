//! 잊은 파일 소환(규격 2.35, SUMMON_REQ 0x1431 / SUMMON_RES 0x1432, 기능 `summon`). 밖에서 폰으로 노트북의 파일 이름을 찾고 작은 파일 하나를 받는다.
//!
//! 안전 설계(요약; 자세한 검토는 docs/제작-완성라운드.md):
//! * 노트북 스위치 **기본 꺼짐**. 허용 폴더(allow-list) 밖은 찾지도 보내지도 않는다. 모든 요청은 **요청마다 폰 지문 서명**이 있어야 한다.
//! * 폰은 안드로이드 Keystore의 P-256 키(`setUserAuthenticationRequired`)로, 노트북이 준 **일회용 난수**와 (요청 번호, 동작, 대상 해시)에 묶어 서명한다.
//!   서명은 BiometricPrompt CryptoObject로만 나온다. 노트북은 `ring`(ECDSA_P256_SHA256_ASN1)으로 검증한다. 도전값은 한 번 쓰면 사라지고 60초 뒤 만료된다.
//! * 공개 키 등록은 **노트북 화면에서 연 짧은 등록 창(2분)** 안에서만 된다. 그 밖의 등록 요청은 거절한다.
//! * 요청 횟수 제한, 서명 실패 3회 잠금(15분), 감사 기록(파일 내용은 기록하지 않음).
//! * 중계(인터넷)로 가는 것은 이름 목록과 **2 MiB 이하** 파일의 24 KiB 조각뿐이다(중계 구간은 종단 암호화). 더 크면 '같은 Wi-Fi에서'로 안내한다.
use crate::blobs::{blocked_ext, looks_executable};
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use base64::{engine::general_purpose::STANDARD, Engine};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use ring::rand::{SecureRandom, SystemRandom};
use ring::signature::{UnparsedPublicKey, ECDSA_P256_SHA256_ASN1};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use std::io::Read;
use std::path::{Component, Path, PathBuf};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "summon";
/// 중계로도 보낼 수 있는 파일 크기 상한(넘으면 '같은 Wi-Fi에서').
pub const MAX_FETCH: u64 = 2 * 1024 * 1024;
pub const CHUNK: usize = 24 * 1024;
pub const MAX_RESULTS: usize = 20;
pub const CHALLENGE_TTL_MS: u64 = 60_000;
pub const ENROLL_WINDOW_MS: u64 = 120_000;
pub const XFER_TTL_MS: u64 = 5 * 60_000;
pub const MAX_BEGIN_PER_MIN: usize = 6;
pub const MAX_BEGIN_PER_HOUR: usize = 30;
pub const LOCK_FAILS: usize = 3;
pub const LOCK_MS: u64 = 15 * 60_000;
const FAIL_WINDOW_MS: u64 = 10 * 60_000;
const MAX_PENDING: usize = 4;
const MAX_KEYS: usize = 8;
const MAX_ROOTS: usize = 8;
const MAX_DEPTH: usize = 6;
const MAX_VISIT: usize = 20_000;
const SEARCH_BUDGET: Duration = Duration::from_secs(2);
const AUDIT_KEEP: usize = 100;

/// P-256 SPKI(X.509) 앞머리(고정 26바이트). 뒤에 비압축 점 65바이트(0x04||X||Y)가 온다.
const SPKI_P256_PREFIX: [u8; 26] = [
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce, 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a,
    0x86, 0x48, 0xce, 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
];

/// 안드로이드 `publicKey.encoded`(SPKI)에서 비압축 점 65바이트를 꺼낸다. 모양이 다르면 None.
pub fn spki_to_point(spki: &[u8]) -> Option<Vec<u8>> {
    if spki.len() != 26 + 65 || spki[..26] != SPKI_P256_PREFIX || spki[26] != 0x04 {
        return None;
    }
    Some(spki[26..].to_vec())
}

/// 서명하는 글: `LB-SUMMON-v1\0 req \0 action \0 sha256(target) \0 nonce`. 폰도 같은 바이트를 만든다.
pub fn signed_message(req: &str, action: &str, target: &str, nonce: &[u8]) -> Vec<u8> {
    let mut m = b"LB-SUMMON-v1\0".to_vec();
    m.extend_from_slice(req.as_bytes());
    m.push(0);
    m.extend_from_slice(action.as_bytes());
    m.push(0);
    m.extend_from_slice(&Sha256::digest(target.as_bytes()));
    m.push(0);
    m.extend_from_slice(nonce);
    m
}

/// ECDSA P-256/SHA-256, DER 서명 검증.
pub fn verify_signature(point: &[u8], msg: &[u8], sig_der: &[u8]) -> bool {
    UnparsedPublicKey::new(&ECDSA_P256_SHA256_ASN1, point)
        .verify(msg, sig_der)
        .is_ok()
}

fn hex(d: &[u8]) -> String {
    d.iter().map(|b| format!("{b:02x}")).collect()
}

fn unhex(s: &str) -> Option<Vec<u8>> {
    if !s.len().is_multiple_of(2) {
        return None;
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok())
        .collect()
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// OS·저장소 일(시험에서는 가짜).
pub trait SummonBackend: Send + Sync {
    fn now_ms(&self) -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0)
    }
    fn load(&self) -> Option<String>;
    fn save(&self, text: &str) -> bool;
    /// 감사 기록 한 줄을 덧붙인다(파일 내용은 넣지 않는다).
    fn audit(&self, line: &str);
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct EnrolledKey {
    pub device: String,
    /// 비압축 점(65바이트)의 16진수.
    pub point: String,
    pub name: String,
    pub added_ms: u64,
}

#[derive(Serialize, Deserialize, Default, Clone)]
struct Saved {
    enabled: bool,
    roots: Vec<String>,
    keys: Vec<EnrolledKey>,
}

struct Pending {
    device: String,
    req: String,
    action: String,
    target: String,
    nonce: Vec<u8>,
    expires: u64,
}

struct Xfer {
    device: String,
    id: String,
    name: String,
    data: Vec<u8>,
    expires: u64,
    served: usize,
}

#[derive(Default)]
struct Guard {
    begins: VecDeque<u64>,
    fails: VecDeque<u64>,
    locked_until: u64,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct SummonView {
    pub enabled: bool,
    pub roots: Vec<String>,
    pub keys: Vec<(String, String)>,
    /// 등록 창이 남은 초(닫혀 있으면 0).
    pub enroll_secs_left: u64,
    pub audit: Vec<String>,
}

pub struct SummonService {
    be: Arc<dyn SummonBackend>,
    sink: Arc<dyn Sink>,
    data: Mutex<Saved>,
    pending: Mutex<Vec<Pending>>,
    xfers: Mutex<Vec<Xfer>>,
    guards: Mutex<Vec<(String, Guard)>>,
    global: Mutex<VecDeque<u64>>,
    enroll_until: Mutex<u64>,
    audit: Mutex<VecDeque<String>>,
    rng: SystemRandom,
}

/// 허용 폴더 안에서도 찾지도 보내지도 않는 폴더 이름(소문자). 사용자 폴더 아래의 앱 데이터·비밀 보관 폴더가 여기에 든다.
const SENSITIVE_DIRS: [&str; 14] = [
    ".ssh",
    ".gnupg",
    ".aws",
    "appdata",
    "application data",
    "local settings",
    "windows",
    "system32",
    "program files",
    "program files (x86)",
    "programdata",
    ".config",
    "$recycle.bin",
    "user data",
];

/// 찾지도 보내지도 않는 파일 이름(소문자): 브라우저 프로필(Login Data·Cookies 등)·레지스트리 보관·열쇠·비밀번호 보관 파일.
fn sensitive_file(low: &str) -> bool {
    const NAMES: [&str; 17] = [
        "login data",
        "cookies",
        "web data",
        "history",
        "logins.json",
        "key3.db",
        "key4.db",
        "cert9.db",
        "ntuser.dat",
        "usrclass.dat",
        "id_rsa",
        "id_ed25519",
        "id_ecdsa",
        "known_hosts",
        "authorized_keys",
        "secrets.json",
        "credentials",
    ];
    const EXTS: [&str; 13] = [
        "key", "pem", "pfx", "p12", "kdbx", "kdb", "ppk", "ovpn", "dat", "db", "sqlite",
        "keychain", "gpg",
    ];
    NAMES.contains(&low)
        || low.starts_with("ntuser.dat")
        || low.rsplit_once('.').is_some_and(|(_, e)| EXTS.contains(&e))
}

/// 허용 폴더로 쓸 수 있는가: 절대 경로, 실제 폴더, 드라이브 뿌리·사용자 폴더 자체처럼 너무 넓지 않음, 비밀이 모이는 폴더 이름 없음.
pub fn root_ok(p: &str) -> Result<PathBuf, String> {
    let path = Path::new(p.trim());
    if !path.is_absolute() {
        return Err("전체 경로(드라이브부터)를 써 주세요.".into());
    }
    let canon = std::fs::canonicalize(path).map_err(|_| "폴더를 찾지 못했어요.".to_string())?;
    if !canon.is_dir() {
        return Err("폴더가 아니에요.".into());
    }
    let names: Vec<String> = canon
        .components()
        .filter_map(|c| match c {
            Component::Normal(n) => Some(n.to_string_lossy().to_lowercase()),
            _ => None,
        })
        .collect();
    if names.len() < 2 {
        return Err("너무 넓은 폴더예요. 문서 폴더처럼 구체적인 폴더를 골라 주세요.".into());
    }
    if names.iter().any(|n| SENSITIVE_DIRS.contains(&n.as_str())) {
        return Err("이 폴더는 허용할 수 없어요(시스템·비밀 정보 폴더).".into());
    }
    // 시스템 폴더(유닉스 계열의 맨 위 폴더).
    const SYSTEM_TOP: [&str; 10] = [
        "etc", "usr", "bin", "sbin", "proc", "sys", "dev", "boot", "lib", "system",
    ];
    // macOS: /etc, /var, /tmp 는 실제로 /private/etc … 로 풀린다. 앞의 private 을 벗기고 본다.
    let top = if names.first().is_some_and(|n| n == "private") {
        names.get(1)
    } else {
        names.first()
    };
    if top.is_some_and(|n| SYSTEM_TOP.contains(&n.as_str()) || (n == "library" && names.len() < 3))
    {
        return Err("이 폴더는 허용할 수 없어요(시스템 폴더).".into());
    }
    // 사용자 폴더 자체(누구의 것이든)와 그 위 폴더(C:\Users, /home)는 너무 넓다: 문서·바탕 화면처럼 하위 폴더를 골라야 한다.
    if names.len() == 2 && matches!(names[0].as_str(), "users" | "home") {
        return Err(
            "사용자 폴더 전체는 허용할 수 없어요. 문서 폴더처럼 구체적인 폴더를 골라 주세요."
                .into(),
        );
    }
    for var in ["USERPROFILE", "HOME"] {
        let Some(h) = std::env::var_os(var).filter(|h| !h.is_empty()) else {
            continue;
        };
        if let Ok(h) = std::fs::canonicalize(h) {
            if h.starts_with(&canon) {
                return Err("사용자 폴더 전체는 허용할 수 없어요. 문서 폴더처럼 구체적인 폴더를 골라 주세요.".into());
            }
        }
    }
    Ok(canon)
}

impl SummonService {
    pub fn new(be: Arc<dyn SummonBackend>, sink: Arc<dyn Sink>) -> Arc<Self> {
        let me = Arc::new(SummonService {
            be,
            sink,
            data: Mutex::new(Saved::default()),
            pending: Mutex::new(Vec::new()),
            xfers: Mutex::new(Vec::new()),
            guards: Mutex::new(Vec::new()),
            global: Mutex::new(VecDeque::new()),
            enroll_until: Mutex::new(0),
            audit: Mutex::new(VecDeque::new()),
            rng: SystemRandom::new(),
        });
        if let Some(t) = me.be.load() {
            if let Ok(d) = serde_json::from_str::<Saved>(&t) {
                *lock(&me.data) = d;
            }
        }
        me
    }

    fn persist(&self) {
        if let Ok(t) = serde_json::to_string(&*lock(&self.data)) {
            let _ = self.be.save(&t);
        }
    }
    fn rnd(&self, n: usize) -> Vec<u8> {
        let mut b = vec![0u8; n];
        if self.rng.fill(&mut b).is_err() {
            // 난수를 못 얻으면 쓸 수 없다: 0만 있는 도전값은 서명 대상이 되지 않게 빈 값을 돌려 호출한 쪽이 거절한다.
            return Vec::new();
        }
        b
    }
    fn note(&self, device: &str, what: &str, result: &str) {
        let line = format!("{}\t{}\t{}\t{}", self.be.now_ms(), device, what, result);
        self.be.audit(&line);
        let mut a = lock(&self.audit);
        a.push_back(line);
        while a.len() > AUDIT_KEEP {
            a.pop_front();
        }
    }

    pub fn enabled(&self) -> bool {
        lock(&self.data).enabled
    }
    /// 스위치. 끄면 대기 중인 도전값과 전송도 버린다.
    pub fn set_enabled(&self, on: bool) {
        lock(&self.data).enabled = on;
        if !on {
            lock(&self.pending).clear();
            lock(&self.xfers).clear();
            *lock(&self.enroll_until) = 0;
        }
        self.persist();
        self.note("-", "switch", if on { "on" } else { "off" });
    }
    pub fn set_roots(&self, list: &[String]) -> Result<Vec<String>, String> {
        if list.len() > MAX_ROOTS {
            return Err(format!("폴더는 {MAX_ROOTS}개까지예요."));
        }
        let mut out = Vec::new();
        for p in list.iter().filter(|p| !p.trim().is_empty()) {
            let c = root_ok(p).map_err(|e| format!("'{p}': {e}"))?;
            let s = c.to_string_lossy().to_string();
            if !out.contains(&s) {
                out.push(s);
            }
        }
        lock(&self.data).roots = out.clone();
        self.persist();
        self.note("-", "roots", &format!("{}개", out.len()));
        Ok(out)
    }
    /// 노트북 화면의 [폰 등록 시작]: 2분 동안만 공개 키 등록을 받는다.
    pub fn open_enroll(&self) -> Result<(), String> {
        if !self.enabled() {
            return Err("먼저 소환 기능을 켜 주세요.".into());
        }
        *lock(&self.enroll_until) = self.be.now_ms() + ENROLL_WINDOW_MS;
        self.note("-", "enroll_window", "open");
        Ok(())
    }
    pub fn close_enroll(&self) {
        *lock(&self.enroll_until) = 0;
    }
    pub fn revoke(&self, device: &str) {
        lock(&self.data).keys.retain(|k| k.device != device);
        self.persist();
        self.note(device, "revoke", "ok");
    }
    pub fn view(&self) -> SummonView {
        let d = lock(&self.data);
        let now = self.be.now_ms();
        SummonView {
            enabled: d.enabled,
            roots: d.roots.clone(),
            keys: d
                .keys
                .iter()
                .map(|k| (k.device.clone(), k.name.clone()))
                .collect(),
            enroll_secs_left: lock(&self.enroll_until).saturating_sub(now) / 1000,
            audit: lock(&self.audit).iter().rev().take(30).cloned().collect(),
        }
    }

    fn reply(&self, device: &str, v: Value) {
        self.sink.send_ctl(
            device,
            MsgType::SummonRes,
            Message::Other(MsgType::SummonRes, v),
        );
    }

    /// 요청 하나를 처리해 답을 만든다(None이면 답하지 않음: 요청 번호가 없는 것 등).
    pub fn process(&self, device: &str, v: &Value) -> Option<Value> {
        let req = v.get("req").and_then(Value::as_str)?;
        if req.is_empty()
            || req.len() > 64
            || !req
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
        {
            return None;
        }
        let op = v.get("op").and_then(Value::as_str).unwrap_or("");
        let now = self.be.now_ms();
        let r = |status: &str, msg: &str| json!({"req": req, "op": op, "status": status, "message": msg});
        self.sweep(now);
        if !self.enabled() {
            return Some(r(
                "disabled",
                "노트북에서 '잊은 파일 소환'이 꺼져 있어요(기본 꺼짐).",
            ));
        }
        Some(match op {
            "status" => {
                let d = lock(&self.data);
                let mut o = r("ok", "");
                o["enrolled"] = json!(d.keys.iter().any(|k| k.device == device));
                o["roots"] = json!(d.roots.len());
                o["max_fetch"] = json!(MAX_FETCH);
                o
            }
            "enroll" => self.enroll(device, req, v, now),
            "begin" => self.begin(device, req, v, now),
            "finish" => self.finish(device, req, v, now),
            "chunk" => self.chunk(device, req, v, now),
            _ => r("invalid", "알 수 없는 요청이에요."),
        })
    }

    fn sweep(&self, now: u64) {
        lock(&self.pending).retain(|p| p.expires > now);
        lock(&self.xfers).retain(|x| x.expires > now);
    }

    fn enroll(&self, device: &str, req: &str, v: &Value, now: u64) -> Value {
        let res = |s: &str, m: &str| json!({"req": req, "op": "enroll", "status": s, "message": m});
        if *lock(&self.enroll_until) <= now {
            self.note(device, "enroll", "closed");
            return res(
                "enroll_closed",
                "노트북 앱에서 [폰 등록 시작]을 먼저 눌러 주세요(2분 동안만 열려요).",
            );
        }
        let point = v
            .get("pub")
            .and_then(Value::as_str)
            .and_then(|s| STANDARD.decode(s).ok())
            .and_then(|b| spki_to_point(&b));
        let Some(point) = point else {
            self.note(device, "enroll", "bad_key");
            return res("bad_key", "공개 키 모양이 올바르지 않아요.");
        };
        let name: String = v
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or("")
            .chars()
            .filter(|c| !c.is_control())
            .take(40)
            .collect();
        {
            let mut d = lock(&self.data);
            d.keys.retain(|k| k.device != device);
            if d.keys.len() >= MAX_KEYS {
                return res(
                    "full",
                    "등록된 폰이 너무 많아요. 노트북 앱에서 하나를 지워 주세요.",
                );
            }
            d.keys.push(EnrolledKey {
                device: device.to_string(),
                point: hex(&point),
                name,
                added_ms: now,
            });
        }
        *lock(&self.enroll_until) = 0; // 한 번 등록하면 창을 닫는다.
        self.persist();
        self.note(device, "enroll", "ok");
        res("ok", "이 폰을 등록했어요.")
    }

    fn guard_check(&self, device: &str, now: u64, count_begin: bool) -> Result<(), &'static str> {
        let mut gs = lock(&self.guards);
        let i = match gs.iter().position(|(d, _)| d == device) {
            Some(i) => i,
            None => {
                gs.push((device.to_string(), Guard::default()));
                gs.len() - 1
            }
        };
        let g = &mut gs[i].1;
        if g.locked_until > now {
            return Err("locked");
        }
        if count_begin {
            while g
                .begins
                .front()
                .is_some_and(|t| now.saturating_sub(*t) > 3_600_000)
            {
                g.begins.pop_front();
            }
            let last_min = g
                .begins
                .iter()
                .filter(|t| now.saturating_sub(**t) <= 60_000)
                .count();
            if last_min >= MAX_BEGIN_PER_MIN || g.begins.len() >= MAX_BEGIN_PER_HOUR {
                return Err("rate");
            }
            g.begins.push_back(now);
        }
        Ok(())
    }

    fn fail(&self, device: &str, now: u64) {
        let mut gs = lock(&self.guards);
        if let Some((_, g)) = gs.iter_mut().find(|(d, _)| d == device) {
            while g
                .fails
                .front()
                .is_some_and(|t| now.saturating_sub(*t) > FAIL_WINDOW_MS)
            {
                g.fails.pop_front();
            }
            g.fails.push_back(now);
            if g.fails.len() >= LOCK_FAILS {
                g.locked_until = now + LOCK_MS;
                g.fails.clear();
            }
        }
    }

    fn begin(&self, device: &str, req: &str, v: &Value, now: u64) -> Value {
        let res = |s: &str, m: &str| json!({"req": req, "op": "begin", "status": s, "message": m});
        let action = v.get("action").and_then(Value::as_str).unwrap_or("");
        let target = v.get("target").and_then(Value::as_str).unwrap_or("");
        if !matches!(action, "search" | "fetch")
            || target.is_empty()
            || target.chars().count() > 300
        {
            return res("invalid", "요청이 올바르지 않아요.");
        }
        if !lock(&self.data).keys.iter().any(|k| k.device == device) {
            self.note(device, action, "not_enrolled");
            return res("not_enrolled", "이 폰은 아직 등록되지 않았어요. 노트북 앱에서 [폰 등록 시작]을 누른 뒤 폰에서 등록해 주세요.");
        }
        if lock(&self.data).roots.is_empty() {
            return res("no_roots", "노트북에 허용된 폴더가 없어요.");
        }
        // 전체(모든 기기) 시간당 한도도 둔다.
        {
            let mut g = lock(&self.global);
            while g
                .front()
                .is_some_and(|t| now.saturating_sub(*t) > 3_600_000)
            {
                g.pop_front();
            }
            if g.len() >= MAX_BEGIN_PER_HOUR * 2 {
                return res("rate", "너무 자주 요청했어요. 잠시 뒤에 다시 해 주세요.");
            }
        }
        match self.guard_check(device, now, true) {
            Err("locked") => {
                self.note(device, action, "locked");
                return res(
                    "locked",
                    "서명 실패가 겹쳐 잠시 잠겼어요. 15분 뒤에 다시 해 주세요.",
                );
            }
            Err(_) => {
                self.note(device, action, "rate");
                return res("rate", "너무 자주 요청했어요. 잠시 뒤에 다시 해 주세요.");
            }
            Ok(()) => {}
        }
        lock(&self.global).push_back(now);
        let nonce = self.rnd(32);
        if nonce.is_empty() {
            return res("failed", "노트북이 난수를 만들지 못했어요.");
        }
        {
            let mut p = lock(&self.pending);
            if p.iter().any(|x| x.device == device && x.req == req) {
                return res("busy", "같은 요청이 이미 있어요.");
            }
            let mine: Vec<usize> = p
                .iter()
                .enumerate()
                .filter(|(_, x)| x.device == device)
                .map(|(i, _)| i)
                .collect();
            if mine.len() >= MAX_PENDING {
                p.remove(mine[0]);
            }
            p.push(Pending {
                device: device.to_string(),
                req: req.to_string(),
                action: action.to_string(),
                target: target.to_string(),
                nonce: nonce.clone(),
                expires: now + CHALLENGE_TTL_MS,
            });
        }
        self.note(device, action, "challenge");
        json!({"req": req, "op": "begin", "status": "challenge", "nonce": STANDARD.encode(&nonce), "ttl_s": CHALLENGE_TTL_MS / 1000})
    }

    fn finish(&self, device: &str, req: &str, v: &Value, now: u64) -> Value {
        let res = |s: &str, m: &str| json!({"req": req, "op": "finish", "status": s, "message": m});
        // 도전값은 성공·실패와 상관없이 한 번 쓰면 사라진다(재사용 불가).
        let p = {
            let mut l = lock(&self.pending);
            l.iter()
                .position(|x| x.device == device && x.req == req)
                .map(|i| l.remove(i))
        };
        let Some(p) = p else {
            return res("expired", "요청이 만료됐어요. 처음부터 다시 해 주세요.");
        };
        if let Err(_w) = self.guard_check(device, now, false) {
            self.note(device, &p.action, "locked");
            return res(
                "locked",
                "서명 실패가 겹쳐 잠시 잠겼어요. 15분 뒤에 다시 해 주세요.",
            );
        }
        let point = lock(&self.data)
            .keys
            .iter()
            .find(|k| k.device == device)
            .and_then(|k| unhex(&k.point));
        let sig = v
            .get("sig")
            .and_then(Value::as_str)
            .and_then(|s| STANDARD.decode(s).ok());
        let msg = signed_message(&p.req, &p.action, &p.target, &p.nonce);
        let ok = matches!((&point, &sig), (Some(pt), Some(sg)) if verify_signature(pt, &msg, sg));
        if !ok {
            self.fail(device, now);
            self.note(device, &p.action, "denied");
            return res("denied", "지문 서명이 맞지 않아요.");
        }
        match p.action.as_str() {
            "search" => self.do_search(device, req, &p.target),
            _ => self.do_fetch(device, req, &p.target, now),
        }
    }

    fn roots(&self) -> Vec<PathBuf> {
        lock(&self.data).roots.iter().map(PathBuf::from).collect()
    }

    fn do_search(&self, device: &str, req: &str, query: &str) -> Value {
        let items = search(&self.roots(), query);
        self.note(device, "search", &format!("ok {}건", items.len()));
        json!({"req": req, "op": "finish", "status": "ok", "kind": "search", "items": items})
    }

    fn do_fetch(&self, device: &str, req: &str, id: &str, now: u64) -> Value {
        let res = |s: &str, m: &str| json!({"req": req, "op": "finish", "status": s, "message": m});
        let path = match resolve(&self.roots(), id) {
            Ok(p) => p,
            Err(e) => {
                self.note(device, "fetch", "bad_target");
                return res("invalid", e);
            }
        };
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();
        if blocked_ext(&name) {
            self.note(device, "fetch", "blocked_ext");
            return res("blocked", "이 종류의 파일은 보내지 않아요.");
        }
        let Ok(meta) = std::fs::metadata(&path) else {
            return res("missing", "파일을 찾지 못했어요.");
        };
        if meta.len() > MAX_FETCH {
            self.note(device, "fetch", "too_big");
            return json!({"req": req, "op": "finish", "status": "too_big", "size": meta.len(), "max": MAX_FETCH,
                "message": "파일이 너무 커요(2 MB 넘음). 같은 Wi-Fi에서 요청해 주세요."});
        }
        let mut data = Vec::new();
        let read =
            std::fs::File::open(&path).and_then(|f| f.take(MAX_FETCH + 1).read_to_end(&mut data));
        if read.is_err() || data.len() as u64 > MAX_FETCH {
            return res("failed", "파일을 읽지 못했어요.");
        }
        if looks_executable(&data[..data.len().min(64)]) {
            self.note(device, "fetch", "executable");
            return res("blocked", "이 종류의 파일은 보내지 않아요.");
        }
        let id_hex = hex(&self.rnd(12));
        if id_hex.is_empty() {
            return res("failed", "노트북이 난수를 만들지 못했어요.");
        }
        let sha = hex(&Sha256::digest(&data));
        let chunks = data.len().div_ceil(CHUNK).max(1);
        let size = data.len();
        {
            let mut x = lock(&self.xfers);
            x.retain(|t| t.device != device);
            x.push(Xfer {
                device: device.to_string(),
                id: id_hex.clone(),
                name: name.clone(),
                data,
                expires: now + XFER_TTL_MS,
                served: 0,
            });
        }
        self.note(device, "fetch", &format!("ok {name} {size}B"));
        json!({"req": req, "op": "finish", "status": "ok", "kind": "fetch", "xfer": id_hex, "name": name,
            "size": size, "sha256": sha, "chunks": chunks, "chunk_size": CHUNK})
    }

    fn chunk(&self, device: &str, req: &str, v: &Value, now: u64) -> Value {
        let res = |s: &str, m: &str| json!({"req": req, "op": "chunk", "status": s, "message": m});
        let id = v.get("xfer").and_then(Value::as_str).unwrap_or("");
        let i = v.get("i").and_then(Value::as_u64).unwrap_or(u64::MAX) as usize;
        let mut xs = lock(&self.xfers);
        let Some(x) = xs.iter_mut().find(|x| x.device == device && x.id == id) else {
            return res("expired", "전송이 만료됐어요. 처음부터 다시 해 주세요.");
        };
        let chunks = x.data.len().div_ceil(CHUNK).max(1);
        if i >= chunks || x.served > chunks * 3 + 8 || x.expires <= now {
            return res("invalid", "조각 번호가 올바르지 않아요.");
        }
        x.served += 1;
        let a = i * CHUNK;
        let b = (a + CHUNK).min(x.data.len());
        let body = STANDARD.encode(&x.data[a..b]);
        if i + 1 == chunks {
            let name = x.name.clone();
            drop(xs);
            self.note(device, "fetch_done", &name);
        }
        json!({"req": req, "op": "chunk", "status": "ok", "xfer": id, "i": i, "data": body})
    }
}

fn norm_text(s: &str) -> String {
    s.to_lowercase()
}

/// 허용 폴더 안에서 파일 이름으로 찾는다(내용은 보지 않는다). 숨김·심볼릭 링크·실행/스크립트 종류는 건너뛴다.
pub fn search(roots: &[PathBuf], query: &str) -> Vec<Value> {
    let toks: Vec<String> = norm_text(query)
        .split_whitespace()
        .map(|s| s.to_string())
        .filter(|s| !s.is_empty())
        .take(6)
        .collect();
    if toks.is_empty() {
        return Vec::new();
    }
    let start = Instant::now();
    let mut visited = 0usize;
    let mut hits: Vec<(usize, u64, Value)> = Vec::new();
    'roots: for (ri, root) in roots.iter().enumerate() {
        let root_name = root
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_default();
        let mut stack: Vec<(PathBuf, usize)> = vec![(root.clone(), 0)];
        while let Some((dir, depth)) = stack.pop() {
            let Ok(rd) = std::fs::read_dir(&dir) else {
                continue;
            };
            for e in rd.flatten() {
                visited += 1;
                if visited > MAX_VISIT || start.elapsed() > SEARCH_BUDGET {
                    break 'roots;
                }
                let name = e.file_name().to_string_lossy().to_string();
                if name.starts_with('.') || name.starts_with('$') {
                    continue;
                }
                let Ok(ft) = e.file_type() else { continue };
                if ft.is_symlink() {
                    continue;
                }
                if ft.is_dir() {
                    if SENSITIVE_DIRS.contains(&norm_text(&name).as_str()) {
                        continue;
                    }
                    if depth < MAX_DEPTH {
                        stack.push((e.path(), depth + 1));
                    }
                    continue;
                }
                let low = norm_text(&name);
                if !ft.is_file() || blocked_ext(&name) || sensitive_file(&low) {
                    continue;
                }
                let matched = toks.iter().filter(|t| low.contains(t.as_str())).count();
                if matched < toks.len() {
                    continue;
                }
                let Ok(md) = e.metadata() else { continue };
                let Ok(rel) = e.path().strip_prefix(root).map(|p| p.to_path_buf()) else {
                    continue;
                };
                let rel_s = rel
                    .components()
                    .filter_map(|c| match c {
                        Component::Normal(n) => Some(n.to_string_lossy().to_string()),
                        _ => None,
                    })
                    .collect::<Vec<_>>();
                let dir_label = std::iter::once(root_name.clone())
                    .chain(rel_s[..rel_s.len().saturating_sub(1)].iter().cloned())
                    .collect::<Vec<_>>()
                    .join("/");
                let mtime = md
                    .modified()
                    .ok()
                    .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                    .map(|d| d.as_millis() as u64)
                    .unwrap_or(0);
                hits.push((
                    name.len(),
                    mtime,
                    json!({"id": format!("{ri}:{}", rel_s.join("/")), "name": name, "dir": dir_label, "size": md.len(), "mtime_ms": mtime}),
                ));
            }
        }
    }
    // 최근 것 먼저, 이름이 짧은 것(질문과 더 가까운 것) 먼저.
    hits.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
    hits.into_iter().take(MAX_RESULTS).map(|h| h.2).collect()
}

/// `검색 결과 id`(`루트번호:상대경로`)를 실제 파일로 바꾼다. 허용 폴더 밖·링크·폴더·비정상 이름은 거절한다.
pub fn resolve(roots: &[PathBuf], id: &str) -> Result<PathBuf, &'static str> {
    let (ri, rel) = id.split_once(':').ok_or("대상이 올바르지 않아요.")?;
    let ri: usize = ri.parse().map_err(|_| "대상이 올바르지 않아요.")?;
    let root = roots.get(ri).ok_or("대상이 올바르지 않아요.")?;
    if rel.is_empty() || rel.contains('\\') || rel.contains('\0') {
        return Err("대상이 올바르지 않아요.");
    }
    let mut p = root.clone();
    for part in rel.split('/') {
        if part.is_empty()
            || part == "."
            || part == ".."
            || part.starts_with('.')
            || part.contains(':')
        {
            return Err("대상이 올바르지 않아요.");
        }
        if SENSITIVE_DIRS.contains(&norm_text(part).as_str()) {
            return Err("보낼 수 없는 폴더 안의 파일이에요.");
        }
        p.push(part);
    }
    if sensitive_file(&norm_text(rel.rsplit('/').next().unwrap_or(""))) {
        return Err("보낼 수 없는 종류의 파일이에요.");
    }
    let md = std::fs::symlink_metadata(&p).map_err(|_| "파일을 찾지 못했어요.")?;
    if md.file_type().is_symlink() || !md.is_file() {
        return Err("보낼 수 없는 파일이에요.");
    }
    let canon = std::fs::canonicalize(&p).map_err(|_| "파일을 찾지 못했어요.")?;
    let croot = std::fs::canonicalize(root).map_err(|_| "허용 폴더를 찾지 못했어요.")?;
    if !canon.starts_with(&croot) {
        return Err("허용된 폴더 밖이에요.");
    }
    Ok(canon)
}

pub struct SummonHandler(pub Arc<SummonService>);

impl FrameHandler for SummonHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::SummonReq {
            return false;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        if f.is_response() {
            return true;
        }
        let svc = self.0.clone();
        let (d, v) = (device_id.to_string(), v.clone());
        // 검색·파일 읽기가 연결 스레드를 막지 않게 요청마다 스레드 하나.
        let _ = std::thread::Builder::new()
            .name("lb-summon".into())
            .spawn(move || {
                if let Some(r) = svc.process(&d, &v) {
                    svc.reply(&d, r);
                }
            });
        true
    }
    fn features(&self) -> Vec<String> {
        vec![FEATURE.to_string()]
    }
}

#[cfg(test)]
#[path = "summon_tests.rs"]
mod tests;
