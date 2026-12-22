//! 그거 어디 갔지(아이디어 10) · 내 자료에게 질문(아이디어 30)의 노트북 쪽 서비스(규격 2.25, 메시지 0x1301 FIND_REQ·0x1302 FIND_RES, 덩어리 받기 0x1305·0x1306).
//!
//! 사용자가 노트북 앱에서 **직접 고른 폴더만** 색인한다(기본 꺼짐 스위치, 폴더 없으면 아무것도 안 함). 폰은 경로가 아니라 **결과 번호**(`id`)만 보내고,
//! 노트북은 번호를 자기 색인에서만 찾아 실제 파일인지(링크·폴더 밖 거절) 다시 확인한다. 열기는 문서·표·그림·글 종류만(코드·실행 형식 거절),
//! 폰으로 받기는 16 MiB 이하·실행 파일 아님을 확인한 뒤 덩어리 창고(`blobs`)에 올린다. 분당 90번. 파일 내용·질문은 로그에 남기지 않는다.
//! AI·의미 검색은 없다: 글자가 같은 문단만 찾고, 근거가 약하면 `unknown`(모른다)으로 답한다.
use crate::blobs::{self, BlobStore};
use crate::docsearch::{self, FileQuery, Index, Kind};
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant, SystemTime};

pub const FEATURE_FIND: &str = "find";
pub const FEATURE_ASK: &str = "ask_docs";
pub const MAX_PER_MIN: usize = 90;
pub const MAX_QUERY_CHARS: usize = 200;
pub const REINDEX_AFTER: Duration = Duration::from_secs(15 * 60);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// OS에 닿는 일(시험에서는 가짜).
pub trait FindBackend: Send + Sync {
    /// 파일을 운영체제 기본 프로그램으로 연다.
    fn open_path(&self, p: &std::path::Path) -> bool;
}

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct FindView {
    pub enabled: bool,
    pub roots: Vec<String>,
    pub excludes: Vec<String>,
    pub building: bool,
    pub indexed_files: usize,
    pub content_files: u32,
    pub truncated: bool,
    pub built_ms: u64,
    pub handled: u64,
}

pub struct FindService {
    backend: Arc<dyn FindBackend>,
    sink: Arc<dyn Sink>,
    blobs: Arc<BlobStore>,
    enabled: AtomicBool,
    building: AtomicBool,
    roots: Mutex<Vec<PathBuf>>,
    excludes: Mutex<Vec<PathBuf>>,
    index: Mutex<Option<Arc<Index>>>,
    built_at: Mutex<Option<Instant>>,
    recent: Mutex<VecDeque<Instant>>,
    handled: std::sync::atomic::AtomicU64,
}

fn res(req: &Value, status: &str, msg: &str) -> Value {
    json!({"req": req, "status": status, "message": msg})
}

/// 보낼 때 막을 이름: 실행 형식. 코드 파일(py·js·sh)은 폰으로 읽어 가는 건 허용한다(열기는 따로 막는다).
pub fn stage_blocked(name: &str) -> bool {
    let l = name.to_lowercase();
    let stripped = ["py", "pyw", "js", "sh", "bash", "pl", "rb", "php"]
        .iter()
        .find_map(|e| l.strip_suffix(&format!(".{e}")))
        .unwrap_or(&l);
    blobs::blocked_ext(stripped)
}

/// 일반 파일만, 상한 안에서 읽는다. 비었거나 상한을 넘으면 `Ok(None)`.
fn read_bounded(p: &std::path::Path, max: usize) -> std::io::Result<Option<Vec<u8>>> {
    use std::io::Read;
    let f = std::fs::File::open(p)?;
    let md = f.metadata()?;
    if !md.is_file() || md.len() == 0 || md.len() > max as u64 {
        return Ok(None);
    }
    let mut data = Vec::with_capacity(md.len() as usize);
    f.take(max as u64 + 1).read_to_end(&mut data)?;
    if data.is_empty() || data.len() > max {
        return Ok(None);
    }
    Ok(Some(data))
}

impl FindService {
    pub fn new(
        backend: Arc<dyn FindBackend>,
        sink: Arc<dyn Sink>,
        blobs: Arc<BlobStore>,
        enabled: bool,
        roots: Vec<PathBuf>,
        excludes: Vec<PathBuf>,
    ) -> Arc<FindService> {
        Arc::new(FindService {
            backend,
            sink,
            blobs,
            enabled: AtomicBool::new(enabled),
            building: AtomicBool::new(false),
            roots: Mutex::new(roots),
            excludes: Mutex::new(excludes),
            index: Mutex::new(None),
            built_at: Mutex::new(None),
            recent: Mutex::new(VecDeque::new()),
            handled: Default::default(),
        })
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::SeqCst)
    }

    /// 끄면 색인(메모리의 파일 이름·글 조각)을 즉시 버린다.
    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::SeqCst);
        if !on {
            *lock(&self.index) = None;
            *lock(&self.built_at) = None;
        }
    }

    pub fn roots(&self) -> Vec<PathBuf> {
        lock(&self.roots).clone()
    }

    pub fn excludes(&self) -> Vec<PathBuf> {
        lock(&self.excludes).clone()
    }

    /// 색인 폴더 추가(검사 통과한 실제 경로만). 이미 있으면 그대로. 바꾸면 색인은 비운다. 새 목록을 돌려준다.
    pub fn add_root(&self, input: &str) -> Result<Vec<PathBuf>, String> {
        let p = crate::vault::validate_root(input)?;
        let mut g = lock(&self.roots);
        if g.contains(&p) {
            return Ok(g.clone());
        }
        if g.len() >= docsearch::MAX_ROOTS {
            return Err(format!(
                "폴더는 {}개까지만 고를 수 있어요.",
                docsearch::MAX_ROOTS
            ));
        }
        g.push(p);
        let out = g.clone();
        drop(g);
        *lock(&self.index) = None;
        Ok(out)
    }

    pub fn remove_root(&self, input: &str) -> Vec<PathBuf> {
        let mut g = lock(&self.roots);
        g.retain(|p| p.to_string_lossy() != input.trim());
        let out = g.clone();
        drop(g);
        *lock(&self.index) = None;
        out
    }

    pub fn add_exclude(&self, input: &str) -> Result<Vec<PathBuf>, String> {
        let p = crate::vault::validate_root(input)?;
        let mut g = lock(&self.excludes);
        if !g.contains(&p) {
            if g.len() >= 20 {
                return Err("제외 폴더는 20개까지만 둘 수 있어요.".into());
            }
            g.push(p);
        }
        let out = g.clone();
        drop(g);
        *lock(&self.index) = None;
        Ok(out)
    }

    pub fn remove_exclude(&self, input: &str) -> Vec<PathBuf> {
        let mut g = lock(&self.excludes);
        g.retain(|p| p.to_string_lossy() != input.trim());
        let out = g.clone();
        drop(g);
        *lock(&self.index) = None;
        out
    }

    /// 색인을 (다시) 만든다. 이미 만드는 중이면 아무것도 안 한다. 오래 걸릴 수 있으니 따로 스레드에서 부른다.
    pub fn rebuild(&self) -> bool {
        if !self.enabled() || self.building.swap(true, Ordering::SeqCst) {
            return false;
        }
        let roots = self.roots();
        let ex = self.excludes();
        let ix = if roots.is_empty() {
            None
        } else {
            Some(Arc::new(Index::build(&roots, &ex, now_ms())))
        };
        if self.enabled() {
            *lock(&self.index) = ix;
            *lock(&self.built_at) = Some(Instant::now());
        }
        self.building.store(false, Ordering::SeqCst);
        true
    }

    /// 주기 점검: 켜져 있고 폴더가 있는데 색인이 없거나 오래됐으면 다시 만든다.
    pub fn tick(&self) {
        if !self.enabled() || self.roots().is_empty() {
            return;
        }
        let stale = lock(&self.built_at)
            .map(|t| t.elapsed() > REINDEX_AFTER)
            .unwrap_or(true);
        if stale {
            self.rebuild();
        }
    }

    pub fn view(&self) -> FindView {
        let ix = lock(&self.index).clone();
        FindView {
            enabled: self.enabled(),
            roots: self
                .roots()
                .iter()
                .map(|p| p.to_string_lossy().to_string())
                .collect(),
            excludes: self
                .excludes()
                .iter()
                .map(|p| p.to_string_lossy().to_string())
                .collect(),
            building: self.building.load(Ordering::SeqCst),
            indexed_files: ix.as_ref().map(|i| i.files.len()).unwrap_or(0),
            content_files: ix.as_ref().map(|i| i.content_files).unwrap_or(0),
            truncated: ix.as_ref().map(|i| i.truncated).unwrap_or(false),
            built_ms: ix.as_ref().map(|i| i.built_ms).unwrap_or(0),
            handled: self.handled.load(Ordering::Relaxed),
        }
    }

    fn rate_ok(&self) -> bool {
        let mut r = lock(&self.recent);
        let now = Instant::now();
        while r
            .front()
            .is_some_and(|t| now.duration_since(*t) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_PER_MIN {
            return false;
        }
        r.push_back(now);
        true
    }

    /// FIND_REQ 처리. 항상 응답을 만든다(요청 번호가 없으면 `None`).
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
        let rq = json!(req);
        self.handled.fetch_add(1, Ordering::Relaxed);
        if !self.enabled() {
            return Some(res(
                &rq,
                "disabled",
                "노트북에서 '폰이 이 폴더들을 검색·질문하도록 허용'이 꺼져 있어요. 노트북 앱에서 켜 주세요.",
            ));
        }
        if !self.rate_ok() {
            return Some(res(
                &rq,
                "rate_limited",
                "요청이 너무 많아요. 잠시 뒤 다시 해 주세요.",
            ));
        }
        let op = v.get("op").and_then(Value::as_str).unwrap_or("");
        let ix = lock(&self.index).clone();
        if op == "status" {
            let vw = self.view();
            return Some(json!({"req": rq, "status": "ok", "folders": vw.roots.len(),
                "files": vw.indexed_files, "content_files": vw.content_files,
                "building": vw.building, "truncated": vw.truncated, "built_ms": vw.built_ms}));
        }
        let Some(ix) = ix else {
            let msg = if self.building.load(Ordering::SeqCst) {
                "노트북이 색인을 만드는 중이에요. 잠시 뒤 다시 해 주세요."
            } else if self.roots().is_empty() {
                "노트북에서 찾을 폴더를 먼저 골라 주세요."
            } else {
                "노트북에서 [색인 만들기]를 눌러 주세요."
            };
            return Some(res(&rq, "no_index", msg));
        };
        let q = v.get("q").and_then(Value::as_str).unwrap_or("");
        if q.chars().count() > MAX_QUERY_CHARS {
            return Some(res(&rq, "invalid", "검색어가 너무 길어요."));
        }
        let limit = v
            .get("limit")
            .and_then(Value::as_u64)
            .unwrap_or(20)
            .clamp(1, 30) as usize;
        match op {
            "search" => Some(self.op_search(&rq, &ix, v, q, limit)),
            "ask" => Some(self.op_ask(&rq, &ix, q, limit.min(5))),
            "open" => Some(self.op_open(&rq, &ix, v)),
            "stage" => Some(self.op_stage(&rq, &ix, device, v)),
            _ => Some(res(&rq, "invalid", "알 수 없는 요청이에요.")),
        }
    }

    fn file_json(ix: &Index, id: u32, reason: &str, line: u32) -> Value {
        let f = ix.file(id).expect("id from index");
        json!({"id": id, "name": f.name, "rel": f.rel, "kind": f.kind.as_str(), "size": f.size,
               "mtime_ms": f.mtime_ms, "reason": reason, "line": line})
    }

    fn op_search(&self, rq: &Value, ix: &Index, v: &Value, q: &str, limit: usize) -> Value {
        let tz = v
            .get("tz")
            .and_then(Value::as_i64)
            .unwrap_or(0)
            .clamp(-840, 840) as i32;
        let (rest, since, until, when_label) = docsearch::parse_when(q, now_ms(), tz);
        let (rest, kind_word) = docsearch::parse_kind(&rest);
        let kind = v
            .get("kind")
            .and_then(Value::as_str)
            .and_then(Kind::parse)
            .or(kind_word);
        let days = v.get("days").and_then(Value::as_u64).unwrap_or(0).min(3650);
        let since = if days > 0 {
            since.max(now_ms().saturating_sub(days * 86_400_000))
        } else {
            since
        };
        if rest.trim().is_empty() && when_label.is_none() && kind.is_none() && days == 0 {
            return res(rq, "invalid", "검색어나 날짜·종류를 적어 주세요.");
        }
        let hits = ix.find(&FileQuery {
            text: rest,
            kind,
            since_ms: since,
            until_ms: until,
            limit,
        });
        let items: Vec<Value> = hits
            .iter()
            .map(|h| Self::file_json(ix, h.id, &h.reason, h.line))
            .collect();
        json!({"req": rq, "status": "ok", "items": items, "when": when_label,
               "note": "수정한 날짜 기준이에요. 내용은 글 파일(txt·md·csv·코드)만 읽어요.",
               "message": if items.is_empty() { "맞는 파일을 찾지 못했어요. 다른 낱말이나 조건으로 해 보세요." } else { "" }})
    }

    fn op_ask(&self, rq: &Value, ix: &Index, q: &str, limit: usize) -> Value {
        if q.trim().is_empty() {
            return res(rq, "invalid", "질문을 적어 주세요.");
        }
        let ps = ix.ask(q, limit);
        if ps.is_empty() {
            return json!({"req": rq, "status": "ok", "answer": "unknown", "passages": [],
                "message": "고른 자료에서 근거를 찾지 못했어요. 모르는 내용이에요."});
        }
        let items: Vec<Value> = ps
            .iter()
            .map(|p| {
                let f = ix.file(p.file).expect("id from index");
                json!({"id": p.file, "name": f.name, "rel": f.rel, "line": p.line,
                       "text": docsearch::excerpt(&p.text, q, 320), "score": (p.score * 100.0).round() / 100.0})
            })
            .collect();
        json!({"req": rq, "status": "ok", "answer": "passages", "passages": items,
               "message": "질문과 같은 낱말이 들어 있는 문단이에요. 뜻을 풀어 쓴 답이 아니라 원문 그대로예요."})
    }

    fn pick(&self, rq: &Value, ix: &Index, v: &Value) -> Result<(u32, PathBuf), Value> {
        let id = v
            .get("id")
            .and_then(Value::as_u64)
            .and_then(|x| u32::try_from(x).ok());
        let Some(id) = id.filter(|i| ix.file(*i).is_some()) else {
            return Err(res(
                rq,
                "invalid",
                "결과 번호가 올바르지 않아요. 다시 검색해 주세요.",
            ));
        };
        match docsearch::resolve_safe(ix, id) {
            Some(p) => Ok((id, p)),
            None => Err(res(rq, "gone", "파일이 없어졌거나 열 수 없는 위치예요.")),
        }
    }

    fn op_open(&self, rq: &Value, ix: &Index, v: &Value) -> Value {
        let (id, p) = match self.pick(rq, ix, v) {
            Ok(x) => x,
            Err(e) => return e,
        };
        let f = ix.file(id).expect("checked");
        if blobs::blocked_ext(&f.name)
            || blobs::open_blocked_ext(&f.name)
            || matches!(f.kind, Kind::Code | Kind::Other)
        {
            return res(rq, "blocked", "코드·실행 형식·웹 문서(html·svg) 파일은 노트북에서 대신 열지 않아요. 폰으로 받아 보거나 직접 열어 주세요.");
        }
        if self.backend.open_path(&p) {
            res(rq, "ok", "노트북에서 열었어요.")
        } else {
            res(rq, "failed", "노트북에서 열지 못했어요.")
        }
    }

    fn op_stage(&self, rq: &Value, ix: &Index, device: &str, v: &Value) -> Value {
        let (id, p) = match self.pick(rq, ix, v) {
            Ok(x) => x,
            Err(e) => return e,
        };
        let f = ix.file(id).expect("checked");
        if stage_blocked(&f.name) {
            return res(rq, "blocked", "실행 파일은 폰으로 보내지 않아요.");
        }
        if f.size == 0 || f.size > blobs::MAX_BLOB as u64 {
            return res(
                rq,
                "too_large",
                "파일이 비었거나 16MB를 넘어서 보낼 수 없어요.",
            );
        }
        // 색인 뒤에 커졌을 수 있으니 메타데이터로 다시 보고, 읽기도 상한까지만 한다.
        let data = match read_bounded(&p, blobs::MAX_BLOB) {
            Ok(Some(d)) => d,
            Ok(None) => {
                return res(
                    rq,
                    "too_large",
                    "파일이 비었거나 16MB를 넘어서 보낼 수 없어요.",
                )
            }
            Err(_) => return res(rq, "gone", "파일을 읽지 못했어요."),
        };
        if blobs::looks_executable(&data[..data.len().min(1024)]) {
            return res(rq, "blocked", "실행 파일처럼 보여 보내지 않아요.");
        }
        let name = blobs::safe_name(&f.name, "file");
        match self
            .blobs
            .put(device, &name, "application/octet-stream", data)
        {
            Ok(info) => {
                let mut j = info.to_json();
                j["req"] = rq.clone();
                j["status"] = json!("ok");
                j
            }
            Err(_) => res(
                rq,
                "too_large",
                "지금은 보낼 수 없어요. 잠시 뒤 다시 해 주세요.",
            ),
        }
    }
}

pub struct FindHandler(pub Arc<FindService>);

impl FrameHandler for FindHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if !matches!(t, MsgType::FindReq | MsgType::BlobReq) {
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
        let _ = std::thread::Builder::new()
            .name("lb-find".into())
            .spawn(move || {
                if t == MsgType::BlobReq {
                    // 덩어리 받기는 색인 스위치가 켜져 있을 때만(꺼져 있으면 창고가 비어 있어 어차피 `gone`).
                    let r = svc.blobs.handle(&d, &v);
                    svc.sink
                        .send_ctl(&d, MsgType::BlobRes, Message::Other(MsgType::BlobRes, r));
                } else if let Some(r) = svc.process(&d, &v) {
                    svc.sink
                        .send_ctl(&d, MsgType::FindRes, Message::Other(MsgType::FindRes, r));
                }
            });
        true
    }

    fn features(&self) -> Vec<String> {
        vec![FEATURE_FIND.to_string(), FEATURE_ASK.to_string()]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    struct FakeBackend(Mutex<Vec<String>>);
    impl FindBackend for FakeBackend {
        fn open_path(&self, p: &std::path::Path) -> bool {
            lock(&self.0).push(p.to_string_lossy().to_string());
            true
        }
    }
    struct NoSink;
    impl Sink for NoSink {
        fn send_ctl(&self, _: &str, _: MsgType, _: Message) -> bool {
            true
        }
        fn send_data(&self, _: &str, _: Vec<u8>) -> bool {
            true
        }
        fn set_fast(&self, _: bool) {}
    }

    fn setup() -> (PathBuf, Arc<FindService>, Arc<FakeBackend>) {
        static N: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let d = std::env::temp_dir().join(format!(
            "lb-find-{}-{}-{}",
            std::process::id(),
            now_ms(),
            N.fetch_add(1, Ordering::SeqCst)
        ));
        let sub = d.join("과목");
        fs::create_dir_all(&sub).unwrap();
        fs::write(
            sub.join("과학노트.md"),
            "광합성은 식물이 빛으로 포도당을 만드는 과정이다.\n",
        )
        .unwrap();
        fs::write(sub.join("run.py"), "print('광합성')\n").unwrap();
        fs::write(sub.join("가짜.txt"), b"MZ\x90\0\x03\0\0\0").unwrap();
        fs::write(sub.join("악성.exe"), b"MZ\x90\0").unwrap();
        fs::write(sub.join("보고서.docx"), b"PK\x03\x04docx").unwrap();
        fs::write(sub.join("소개페이지.html"), "<html>광합성</html>").unwrap();
        fs::write(sub.join("그림도형.svg"), "<svg onload=x></svg>").unwrap();
        fs::write(sub.join("매크로문서.docm"), b"PK\x03\x04docm").unwrap();
        let root = fs::canonicalize(&d).unwrap();
        let be = Arc::new(FakeBackend(Mutex::new(vec![])));
        let svc = FindService::new(
            be.clone(),
            Arc::new(NoSink),
            Arc::new(BlobStore::new()),
            true,
            vec![root.clone()],
            vec![],
        );
        svc.rebuild();
        (root, svc, be)
    }

    fn call(svc: &FindService, v: Value) -> Value {
        svc.process("dev", &v).unwrap()
    }

    #[test]
    fn off_or_no_folder_does_nothing() {
        let be = Arc::new(FakeBackend(Mutex::new(vec![])));
        let svc = FindService::new(
            be,
            Arc::new(NoSink),
            Arc::new(BlobStore::new()),
            false,
            vec![],
            vec![],
        );
        assert_eq!(
            call(&svc, json!({"req":"a","op":"search","q":"x"}))["status"],
            "disabled"
        );
        svc.set_enabled(true);
        assert_eq!(
            call(&svc, json!({"req":"a","op":"search","q":"x"}))["status"],
            "no_index"
        );
        assert!(svc.process("d", &json!({"op":"search"})).is_none());
        assert!(svc
            .process("d", &json!({"req":"a b","op":"search"}))
            .is_none());
    }

    #[test]
    fn search_ask_and_unknown() {
        let (d, svc, _) = setup();
        let r = call(&svc, json!({"req":"a","op":"search","q":"과학"}));
        assert_eq!(r["status"], "ok");
        assert_eq!(r["items"][0]["name"], "과학노트.md");
        assert!(r["items"][0]["reason"].as_str().unwrap().contains("이름"));
        let r = call(&svc, json!({"req":"a","op":"ask","q":"광합성이 뭐야?"}));
        assert_eq!(r["answer"], "passages");
        assert!(r["passages"][0]["text"]
            .as_str()
            .unwrap()
            .contains("광합성"));
        let r = call(
            &svc,
            json!({"req":"a","op":"ask","q":"블록체인 합의 알고리즘은?"}),
        );
        assert_eq!(r["answer"], "unknown");
        assert!(r["message"].as_str().unwrap().contains("찾지 못했어요"));
        assert_eq!(
            call(&svc, json!({"req":"a","op":"search","q":""}))["status"],
            "invalid"
        );
        assert_eq!(
            call(&svc, json!({"req":"a","op":"search","q":"가".repeat(300)}))["status"],
            "invalid"
        );
        assert_eq!(
            call(&svc, json!({"req":"a","op":"zzz"}))["status"],
            "invalid"
        );
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn open_and_stage_guards() {
        let (d, svc, be) = setup();
        let id_of = |name: &str| {
            let r = call(&svc, json!({"req":"a","op":"search","q":name}));
            r["items"][0]["id"].as_u64().unwrap()
        };
        // 문서는 열린다, 코드·실행 파일은 안 열린다
        let docx = id_of("보고서");
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":docx}))["status"],
            "ok"
        );
        assert_eq!(lock(&be.0).len(), 1);
        let py = id_of("run");
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":py}))["status"],
            "blocked"
        );
        let exe = id_of("악성");
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":exe}))["status"],
            "blocked"
        );
        assert_eq!(
            call(&svc, json!({"req":"s","op":"stage","id":exe}))["status"],
            "blocked"
        );
        // html·svg는 노트북에서 열지 않고(폰으로 받기만), 매크로 문서는 열기·보내기 모두 막는다
        let html = id_of("소개페이지");
        let svg = id_of("그림도형");
        for id in [html, svg] {
            assert_eq!(
                call(&svc, json!({"req":"o","op":"open","id":id}))["status"],
                "blocked"
            );
        }
        assert_eq!(
            call(&svc, json!({"req":"s","op":"stage","id":html}))["status"],
            "ok"
        );
        let docm = id_of("매크로문서");
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":docm}))["status"],
            "blocked"
        );
        assert_eq!(
            call(&svc, json!({"req":"s","op":"stage","id":docm}))["status"],
            "blocked"
        );
        // 이름은 txt지만 내용이 실행 파일
        let fake = id_of("가짜");
        assert_eq!(
            call(&svc, json!({"req":"s","op":"stage","id":fake}))["status"],
            "blocked"
        );
        // 코드 파일은 폰으로 읽어 가기는 허용
        let st = call(&svc, json!({"req":"s","op":"stage","id":py}));
        assert_eq!(st["status"], "ok");
        assert_eq!(st["name"], "run.py");
        assert_eq!(st["sha256"].as_str().unwrap().len(), 64);
        // 폴더 밖·없는 번호·잘못된 값은 거절, 경로를 보내도 쓰지 않는다
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":99999}))["status"],
            "invalid"
        );
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":"../../etc/passwd"}))["status"],
            "invalid"
        );
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","path":"/etc/passwd"}))["status"],
            "invalid"
        );
        // 파일이 사라지면 gone
        fs::remove_file(d.join("과목/보고서.docx")).unwrap();
        assert_eq!(
            call(&svc, json!({"req":"o","op":"open","id":docx}))["status"],
            "gone"
        );
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn rate_limit_and_switch_off_drops_index() {
        let (d, svc, _) = setup();
        for _ in 0..MAX_PER_MIN {
            call(&svc, json!({"req":"a","op":"status"}));
        }
        assert_eq!(
            call(&svc, json!({"req":"a","op":"status"}))["status"],
            "rate_limited"
        );
        svc.set_enabled(false);
        assert_eq!(svc.view().indexed_files, 0);
        assert_eq!(
            call(&svc, json!({"req":"a","op":"status"}))["status"],
            "disabled"
        );
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn stage_blocked_rules() {
        assert!(stage_blocked("a.exe") && stage_blocked("a.exe.py") && stage_blocked("x.bat"));
        assert!(!stage_blocked("a.py") && !stage_blocked("a.pdf") && !stage_blocked("a.js"));
    }
}
