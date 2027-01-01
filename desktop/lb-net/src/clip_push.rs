//! 노트북에서 복사한 글을 폰 클립보드로(`CLIP_PUSH` 0x0E25, 직접 연결 전용, 폰 features `clip_push`).
//! 기본 꺼짐. 비밀번호 관리자 등이 보호 표시를 한 복사본, 글자가 아닌 것, 32 KiB를 넘는 글은 보내지 않는다.
//! 켜기 전에 복사해 둔 것과 폰이 없을 때 복사한 것은 나중에도 보내지 않는다. 글 내용은 저장·기록하지 않는다.

use crate::link::LinkEngine;
use lb_core::frame::MsgType;
use lb_core::message::Message;
use std::sync::Arc;
use std::time::Duration;

pub const FEATURE: &str = "clip_push";
/// 글의 UTF-8 바이트 한도(폰과 같다).
pub const MAX_BYTES: usize = 32 * 1024;
/// 따옴표·줄바꿈이 늘어나도 제어 프레임(64 KiB)에 들어가야 한다.
const MAX_JSON: usize = 60 * 1024;
const EVERY: Duration = Duration::from_millis(700);

/// OS에 닿는 일(시험에서는 가짜).
pub trait Clip: Send {
    /// 클립보드가 바뀔 때마다 달라지는 번호.
    fn seq(&self) -> u32;
    fn protected(&self) -> bool;
    fn text(&self) -> Option<String>;
}

struct System;

impl Clip for System {
    fn seq(&self) -> u32 {
        lb_os::clipboard_seq()
    }
    fn protected(&self) -> bool {
        lb_os::clipboard_is_protected()
    }
    fn text(&self) -> Option<String> {
        lb_os::clipboard_text()
    }
}

#[derive(Default)]
pub struct Watch {
    last: Option<u32>,
}

impl Watch {
    /// 한 번 살핀다. `on`은 스위치가 켜져 있고 받을 폰이 있다는 뜻이다. 보낼 글이 새로 생겼으면 돌려준다.
    pub fn step(&mut self, on: bool, clip: &dyn Clip) -> Option<String> {
        if !on {
            self.last = None;
            return None;
        }
        let seq = clip.seq();
        if self.last.replace(seq).is_none_or(|p| p == seq) || clip.protected() {
            return None;
        }
        let text = clip.text()?;
        // 읽는 사이에 바뀌었으면 이번 것은 버린다(새 것이 보호된 것일 수 있다).
        if clip.seq() != seq || clip.protected() {
            return None;
        }
        let fits = !text.is_empty()
            && text.len() <= MAX_BYTES
            && serde_json::to_string(&text).is_ok_and(|j| j.len() <= MAX_JSON);
        fits.then_some(text)
    }
}

/// 앱이 켜져 있는 동안 도는 살핌 스레드. `engine`은 스위치가 꺼져 있거나 연결 엔진이 없으면 `None`을 준다.
pub fn spawn(engine: impl Fn() -> Option<Arc<LinkEngine>> + Send + 'static) {
    let _ = std::thread::Builder::new()
        .name("lb-clip-push".into())
        .spawn(move || {
            let mut watch = Watch::default();
            loop {
                std::thread::sleep(EVERY);
                let engine = engine();
                let to = engine
                    .as_ref()
                    .map_or_else(Vec::new, |e| e.connected_with_feature(FEATURE));
                let (Some(text), Some(engine)) = (watch.step(!to.is_empty(), &System), engine)
                else {
                    continue;
                };
                for device in to {
                    let body = serde_json::json!({ "text": text });
                    let _ = engine.send(
                        &device,
                        MsgType::ClipPush,
                        Message::Other(MsgType::ClipPush, body),
                    );
                }
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    struct Fake {
        seq: Cell<u32>,
        protected: Cell<bool>,
        text: Option<String>,
    }

    // 시험은 한 스레드다.
    impl Clip for Fake {
        fn seq(&self) -> u32 {
            self.seq.get()
        }
        fn protected(&self) -> bool {
            self.protected.get()
        }
        fn text(&self) -> Option<String> {
            self.text.clone()
        }
    }

    fn copy(c: &mut Fake, text: &str) {
        c.seq.set(c.seq.get() + 1);
        c.text = Some(text.to_string());
    }

    #[test]
    fn only_new_unprotected_text_is_sent() {
        let mut c = Fake {
            seq: Cell::new(5),
            protected: Cell::new(false),
            text: Some("켜기 전에 복사한 것".into()),
        };
        let mut w = Watch::default();
        assert_eq!(w.step(true, &c), None, "이미 있던 것은 보내지 않는다");
        copy(&mut c, "새 글");
        assert_eq!(w.step(true, &c), Some("새 글".into()));
        assert_eq!(w.step(true, &c), None, "같은 것을 두 번 보내지 않는다");
        copy(&mut c, "비밀번호");
        c.protected.set(true);
        assert_eq!(w.step(true, &c), None);
        c.protected.set(false);
        copy(&mut c, &"가".repeat(MAX_BYTES));
        assert_eq!(w.step(true, &c), None, "너무 긴 글");
        copy(&mut c, &"\"".repeat(MAX_BYTES));
        assert_eq!(w.step(true, &c), None, "프레임에 안 들어가는 글");
        c.seq.set(c.seq.get() + 1);
        c.text = None; // 그림·파일
        assert_eq!(w.step(true, &c), None);
    }

    #[test]
    fn what_was_copied_while_off_stays_on_the_laptop() {
        let mut c = Fake {
            seq: Cell::new(1),
            protected: Cell::new(false),
            text: None,
        };
        let mut w = Watch::default();
        w.step(true, &c);
        assert_eq!(w.step(false, &c), None);
        copy(&mut c, "꺼 둔 동안 복사");
        assert_eq!(w.step(true, &c), None);
        copy(&mut c, "그 다음");
        assert_eq!(w.step(true, &c), Some("그 다음".into()));
    }
}
