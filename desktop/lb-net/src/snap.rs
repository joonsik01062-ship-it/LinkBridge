//! 화면 조준해서 가져오기(아이디어 25) 노트북 쪽(규격 2.25, 메시지 0x1303 SNAP_REQ·0x1304 SNAP_RES, 사진은 0x1305 덩어리로 받아 간다).
//! 폰이 창 목록을 묻고, 창 하나(또는 전체 화면)와 그 안의 영역(1000분율)을 고르면 노트북이 **원본 픽셀을 PNG(무손실)로** 덩어리 창고에 올린다.
//! 창을 고르면 그 창만 그려 담는다(겹친 다른 창은 안 들어간다). 전체 화면·영역은 화면에 보이는 그대로라 겹친 창이 함께 찍힌다.
//!
//! 지원: Windows(`lb-os`). macOS·Linux는 광고하지 않고 요청에는 `unsupported`로 답한다(가짜 동작 없음).
//! 안전: 기본 꺼짐 스위치, 등록 기기의 직접 연결만, 분당 12번, 사진은 16 MiB 이하. 마지막 가져간 시각은 화면에 보인다. 이미지·창 제목은 로그에 남기지 않는다.
use crate::blobs::{BlobStore, MAX_BLOB};
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "snap";
pub const MAX_PER_MIN: usize = 12;
/// 한 장의 가로·세로 픽셀 합 상한(안전).
pub const MAX_PIXELS: u64 = 48_000_000;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SnapWin {
    pub id: u64,
    pub title: String,
    pub exe: String,
    pub w: u32,
    pub h: u32,
    pub minimized: bool,
}

/// 캡처한 원본 픽셀(BGRA, 위에서 아래).
pub struct Raw {
    pub w: u32,
    pub h: u32,
    pub bgra: Vec<u8>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Target {
    Screen,
    Window(u64),
}

pub trait SnapBackend: Send + Sync {
    fn supported(&self) -> bool;
    fn list_windows(&self) -> Vec<SnapWin>;
    fn capture(&self, t: Target) -> Result<Raw, String>;
}

/// 영역(1000분율). 전체는 (0,0,1000,1000).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Region {
    pub x: u32,
    pub y: u32,
    pub w: u32,
    pub h: u32,
}

impl Region {
    pub const FULL: Region = Region {
        x: 0,
        y: 0,
        w: 1000,
        h: 1000,
    };

    pub fn parse(v: Option<&Value>) -> Result<Region, &'static str> {
        let Some(v) = v.filter(|v| !v.is_null()) else {
            return Ok(Region::FULL);
        };
        let g = |k: &str| {
            v.get(k)
                .and_then(Value::as_u64)
                .and_then(|x| u32::try_from(x).ok())
        };
        let (Some(x), Some(y), Some(w), Some(h)) = (g("x"), g("y"), g("w"), g("h")) else {
            return Err("영역 값이 올바르지 않아요.");
        };
        if w < 10 || h < 10 || x > 1000 || y > 1000 || x + w > 1000 || y + h > 1000 {
            return Err("영역이 화면을 벗어나거나 너무 작아요.");
        }
        Ok(Region { x, y, w, h })
    }
}

/// BGRA에서 영역을 잘라 RGB로 바꾼다(알파는 GDI가 채우지 않으므로 버린다). 너무 작아지면 `None`.
pub fn crop_rgb(raw: &Raw, r: Region) -> Option<(u32, u32, Vec<u8>)> {
    let (w, h) = (u64::from(raw.w), u64::from(raw.h));
    if w == 0 || h == 0 || raw.bgra.len() as u64 != w * h * 4 || w * h > MAX_PIXELS {
        return None;
    }
    let x0 = (w * u64::from(r.x) / 1000) as usize;
    let y0 = (h * u64::from(r.y) / 1000) as usize;
    let cw = ((w * u64::from(r.w) / 1000) as usize).min(raw.w as usize - x0);
    let ch = ((h * u64::from(r.h) / 1000) as usize).min(raw.h as usize - y0);
    if cw == 0 || ch == 0 {
        return None;
    }
    let mut out = Vec::with_capacity(cw * ch * 3);
    for y in y0..y0 + ch {
        let row = &raw.bgra[(y * raw.w as usize + x0) * 4..(y * raw.w as usize + x0 + cw) * 4];
        for px in row.chunks(4) {
            out.extend_from_slice(&[px[2], px[1], px[0]]);
        }
    }
    Some((cw as u32, ch as u32, out))
}

pub fn encode_png(w: u32, h: u32, rgb: &[u8]) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    {
        let mut enc = png::Encoder::new(&mut out, w, h);
        enc.set_color(png::ColorType::Rgb);
        enc.set_depth(png::BitDepth::Eight);
        enc.set_compression(png::Compression::Fast);
        let mut wr = enc.write_header().map_err(|e| e.to_string())?;
        wr.write_image_data(rgb).map_err(|e| e.to_string())?;
    }
    Ok(out)
}

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct SnapView {
    pub enabled: bool,
    pub supported: bool,
    pub taken: u64,
    pub last: String,
}

pub struct SnapService {
    backend: Arc<dyn SnapBackend>,
    sink: Arc<dyn Sink>,
    blobs: Arc<BlobStore>,
    enabled: AtomicBool,
    taken: AtomicU64,
    last: Mutex<String>,
    recent: Mutex<VecDeque<Instant>>,
    busy: AtomicBool,
}

fn res(req: &Value, status: &str, msg: &str) -> Value {
    json!({"req": req, "status": status, "message": msg})
}

impl SnapService {
    pub fn new(
        backend: Arc<dyn SnapBackend>,
        sink: Arc<dyn Sink>,
        blobs: Arc<BlobStore>,
        enabled: bool,
    ) -> Arc<SnapService> {
        Arc::new(SnapService {
            backend,
            sink,
            blobs,
            enabled: AtomicBool::new(enabled),
            taken: AtomicU64::new(0),
            last: Mutex::new(String::new()),
            recent: Mutex::new(VecDeque::new()),
            busy: AtomicBool::new(false),
        })
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::SeqCst);
    }

    pub fn view(&self) -> SnapView {
        SnapView {
            enabled: self.enabled.load(Ordering::SeqCst),
            supported: self.backend.supported(),
            taken: self.taken.load(Ordering::Relaxed),
            last: lock(&self.last).clone(),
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
        if !self.enabled.load(Ordering::SeqCst) {
            return Some(res(
                &rq,
                "disabled",
                "노트북에서 '폰이 창·화면 사진을 가져가도록 허용'이 꺼져 있어요. 노트북 앱에서 켜 주세요.",
            ));
        }
        if !self.backend.supported() {
            return Some(res(&rq, "unsupported", "이 노트북(맥·리눅스)에서는 아직 화면 가져오기를 지원하지 않아요. Windows 노트북에서만 돼요."));
        }
        if !self.rate_ok() {
            return Some(res(
                &rq,
                "rate_limited",
                "너무 자주 요청했어요. 잠시 뒤 다시 해 주세요.",
            ));
        }
        match v.get("op").and_then(Value::as_str).unwrap_or("") {
            "list" => {
                let items: Vec<Value> = self
                    .backend
                    .list_windows()
                    .into_iter()
                    .filter(|w| !w.minimized && w.w >= 40 && w.h >= 40)
                    .take(60)
                    .map(
                        |w| json!({"id": w.id, "title": w.title, "exe": w.exe, "w": w.w, "h": w.h}),
                    )
                    .collect();
                Some(json!({"req": rq, "status": "ok", "windows": items}))
            }
            "shot" => Some(self.shot(&rq, device, v)),
            _ => Some(res(&rq, "invalid", "알 수 없는 요청이에요.")),
        }
    }

    fn shot(&self, rq: &Value, device: &str, v: &Value) -> Value {
        let region = match Region::parse(v.get("region")) {
            Ok(r) => r,
            Err(m) => return res(rq, "invalid", m),
        };
        let target = match v.get("target").and_then(Value::as_str) {
            Some("screen") => Target::Screen,
            Some("window") => match v.get("id").and_then(Value::as_u64) {
                // 폰이 보낸 번호가 지금 창 목록에 있는 창이어야 한다(아무 번호나 캡처하지 않는다).
                Some(id)
                    if self
                        .backend
                        .list_windows()
                        .iter()
                        .any(|w| w.id == id && !w.minimized) =>
                {
                    Target::Window(id)
                }
                _ => {
                    return res(
                        rq,
                        "gone",
                        "그 창을 찾지 못했어요(닫혔거나 최소화됨). 창 목록을 새로 받아 주세요.",
                    )
                }
            },
            _ => return res(rq, "invalid", "무엇을 가져올지 알 수 없어요."),
        };
        if self.busy.swap(true, Ordering::SeqCst) {
            return res(rq, "busy", "다른 화면을 가져오는 중이에요.");
        }
        let out = (|| {
            let raw = self.backend.capture(target)?;
            let (w, h, rgb) = crop_rgb(&raw, region).ok_or("화면을 읽지 못했어요.".to_string())?;
            let png = encode_png(w, h, &rgb)?;
            if png.len() > MAX_BLOB {
                return Err("사진이 16MB를 넘어요. 영역을 줄여 주세요.".to_string());
            }
            let name = format!("screen-{}x{}.png", w, h);
            let info = self
                .blobs
                .put(device, &name, "image/png", png)
                .map_err(|_| "지금은 보낼 수 없어요.".to_string())?;
            Ok((info, w, h))
        })();
        self.busy.store(false, Ordering::SeqCst);
        match out {
            Ok((info, w, h)) => {
                self.taken.fetch_add(1, Ordering::Relaxed);
                *lock(&self.last) = format!("{w}x{h} 사진을 폰으로 보냈어요");
                let mut j = info.to_json();
                j["req"] = rq.clone();
                j["status"] = json!("ok");
                j["w"] = json!(w);
                j["h"] = json!(h);
                j
            }
            Err(m) => res(rq, "failed", &m),
        }
    }
}

pub struct SnapHandler(pub Arc<SnapService>);

impl FrameHandler for SnapHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::SnapReq {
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
            .name("lb-snap".into())
            .spawn(move || {
                if let Some(r) = svc.process(&d, &v) {
                    svc.sink
                        .send_ctl(&d, MsgType::SnapRes, Message::Other(MsgType::SnapRes, r));
                }
            });
        true
    }

    fn features(&self) -> Vec<String> {
        if self.0.backend.supported() {
            vec![FEATURE.to_string()]
        } else {
            vec![]
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Fake {
        sup: bool,
    }
    impl SnapBackend for Fake {
        fn supported(&self) -> bool {
            self.sup
        }
        fn list_windows(&self) -> Vec<SnapWin> {
            vec![
                SnapWin {
                    id: 7,
                    title: "메모장".into(),
                    exe: "notepad.exe".into(),
                    w: 200,
                    h: 100,
                    minimized: false,
                },
                SnapWin {
                    id: 8,
                    title: "숨음".into(),
                    exe: "x.exe".into(),
                    w: 200,
                    h: 100,
                    minimized: true,
                },
            ]
        }
        fn capture(&self, t: Target) -> Result<Raw, String> {
            let (w, h) = (40u32, 20u32);
            // 왼쪽 절반 파랑(B=255), 오른쪽 절반 빨강(R=255). 창 7만 허용.
            if let Target::Window(i) = t {
                if i != 7 {
                    return Err("x".into());
                }
            }
            let mut v = Vec::new();
            for _y in 0..h {
                for x in 0..w {
                    if x < w / 2 {
                        v.extend_from_slice(&[255, 0, 0, 0]);
                    } else {
                        v.extend_from_slice(&[0, 0, 255, 0]);
                    }
                }
            }
            Ok(Raw { w, h, bgra: v })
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

    fn svc(sup: bool, on: bool) -> Arc<SnapService> {
        SnapService::new(
            Arc::new(Fake { sup }),
            Arc::new(NoSink),
            Arc::new(BlobStore::new()),
            on,
        )
    }

    #[test]
    fn region_parse_and_crop_keep_original_pixels() {
        assert_eq!(Region::parse(None).unwrap(), Region::FULL);
        assert!(Region::parse(Some(&json!({"x":900,"y":0,"w":200,"h":100}))).is_err());
        assert!(Region::parse(Some(&json!({"x":0,"y":0,"w":5,"h":100}))).is_err());
        assert!(Region::parse(Some(&json!({"x":0,"y":0}))).is_err());
        let raw = Fake { sup: true }.capture(Target::Screen).unwrap();
        let (w, h, rgb) = crop_rgb(
            &raw,
            Region {
                x: 500,
                y: 0,
                w: 500,
                h: 500,
            },
        )
        .unwrap();
        assert_eq!((w, h), (20, 10));
        assert!(
            rgb.chunks(3).all(|p| p == [255, 0, 0]),
            "오른쪽 절반은 빨강 그대로"
        );
        let (w, _, rgb) = crop_rgb(&raw, Region::FULL).unwrap();
        assert_eq!(w, 40);
        assert_eq!(&rgb[0..3], &[0, 0, 255]);
        assert!(crop_rgb(
            &Raw {
                w: 2,
                h: 2,
                bgra: vec![0; 3]
            },
            Region::FULL
        )
        .is_none());
    }

    #[test]
    fn png_roundtrip_is_lossless() {
        let raw = Fake { sup: true }.capture(Target::Screen).unwrap();
        let (w, h, rgb) = crop_rgb(&raw, Region::FULL).unwrap();
        let png = encode_png(w, h, &rgb).unwrap();
        assert_eq!(&png[..8], b"\x89PNG\r\n\x1a\n");
        let dec = png::Decoder::new(std::io::Cursor::new(&png));
        let mut r = dec.read_info().unwrap();
        let mut buf = vec![0; r.output_buffer_size().unwrap()];
        let info = r.next_frame(&mut buf).unwrap();
        assert_eq!(&buf[..info.buffer_size()], &rgb[..]);
    }

    #[test]
    fn off_unsupported_and_limits() {
        let r = svc(true, false)
            .process("d", &json!({"req":"a","op":"list"}))
            .unwrap();
        assert_eq!(r["status"], "disabled");
        let r = svc(false, true)
            .process("d", &json!({"req":"a","op":"list"}))
            .unwrap();
        assert_eq!(r["status"], "unsupported");
        let s = svc(true, true);
        for _ in 0..MAX_PER_MIN {
            s.process("d", &json!({"req":"a","op":"list"}));
        }
        assert_eq!(
            s.process("d", &json!({"req":"a","op":"list"})).unwrap()["status"],
            "rate_limited"
        );
    }

    #[test]
    fn list_hides_minimized_and_shot_checks_window_id() {
        let s = svc(true, true);
        let l = s.process("d", &json!({"req":"a","op":"list"})).unwrap();
        assert_eq!(l["windows"].as_array().unwrap().len(), 1);
        assert_eq!(l["windows"][0]["title"], "메모장");
        // 목록에 없는 창·최소화된 창 번호는 거절
        for id in [999u64, 8] {
            let r = s
                .process(
                    "d",
                    &json!({"req":"a","op":"shot","target":"window","id":id}),
                )
                .unwrap();
            assert_eq!(r["status"], "gone");
        }
        let r = s.process("d", &json!({"req":"a","op":"shot","target":"window","id":7,"region":{"x":0,"y":0,"w":500,"h":1000}})).unwrap();
        assert_eq!(r["status"], "ok");
        assert_eq!((r["w"].as_u64(), r["h"].as_u64()), (Some(20), Some(20)));
        assert_eq!(r["mime"], "image/png");
        assert_eq!(s.view().taken, 1);
        let r = s
            .process("d", &json!({"req":"a","op":"shot","target":"nope"}))
            .unwrap();
        assert_eq!(r["status"], "invalid");
        let r = s.process("d", &json!({"req":"a","op":"shot","target":"screen","region":{"x":0,"y":0,"w":0,"h":0}})).unwrap();
        assert_eq!(r["status"], "invalid");
        assert!(s.process("d", &json!({"op":"list"})).is_none());
    }
}
