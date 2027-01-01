//! 노트북에서 복사한 글을 폰 클립보드로(`CLIP_PUSH` 0x0E25, 직접 연결 전용, 폰 features `clip_push`).
//! 기본 꺼짐. 비밀번호 관리자 등이 보호 표시를 한 복사본, 글자가 아닌 것, 32 KiB를 넘는 글은 보내지 않는다.
//! 켜기 전에 복사해 둔 것과 폰이 없을 때 복사한 것은 나중에도 보내지 않는다. 글 내용은 저장·기록하지 않는다.

use crate::link::LinkEngine;
use lb_core::frame::MsgType;
use lb_core::message::Message;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

pub const FEATURE: &str = "clip_push";
/// 글의 UTF-8 바이트 한도(폰과 같다).
pub const MAX_BYTES: usize = 32 * 1024;
/// 따옴표·줄바꿈이 늘어나도 제어 프레임(64 KiB)에 들어가야 한다.
const MAX_JSON: usize = 60 * 1024;
const EVERY: Duration = Duration::from_millis(700);

static OWN_BUSY: AtomicU64 = AtomicU64::new(0);
static OWN_DONE: AtomicU64 = AtomicU64::new(0);

/// 앱이 스스로 클립보드를 건드리는 동안 들고 있는다. 그 사이와 직후의 내용은 사용자가 복사한 것이 아니라서 보내지 않는다
/// (주소를 읽고 되돌려 놓은 옛 글, 폰에서 받은 글).
pub struct OwnWrite(());

impl OwnWrite {
    pub fn begin() -> Self {
        OWN_BUSY.fetch_add(1, Ordering::SeqCst);
        OwnWrite(())
    }
}

impl Drop for OwnWrite {
    fn drop(&mut self) {
        OWN_DONE.fetch_add(1, Ordering::SeqCst);
        OWN_BUSY.fetch_sub(1, Ordering::SeqCst);
    }
}

/// 앱이 쓰는 중이면 `None`, 아니면 지금까지 끝낸 횟수.
fn own_writes() -> Option<u64> {
    (OWN_BUSY.load(Ordering::SeqCst) == 0).then(|| OWN_DONE.load(Ordering::SeqCst))
}

/// OS에 닿는 일(시험에서는 가짜).
pub trait Clip: Send {
    /// 클립보드가 바뀔 때마다 달라지는 번호.
    fn seq(&self) -> u32;
    fn protected(&self) -> bool;
    fn text(&self) -> Option<String>;
    /// 앱 스스로 쓴 횟수(쓰는 중이면 `None`).
    fn own(&self) -> Option<u64> {
        own_writes()
    }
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

/// 마지막 복사본이 어떻게 됐는지(노트북 카드에 보인다). 글 내용은 담지 않는다.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Note {
    Sent,
    SendFailed,
    NoPhone,
    Hidden,
    NotText,
    TooLong,
}

impl Note {
    pub fn text(self) -> &'static str {
        match self {
            Note::Sent => "방금 복사한 글을 폰으로 보냈어요.",
            Note::SendFailed => "보내지 못했어요. 폰 연결을 확인해 주세요.",
            Note::NoPhone => {
                "받을 폰이 없어요. 폰이 같은 Wi-Fi로 연결됐는지, 폰 앱이 새 버전인지 확인해 주세요."
            }
            Note::Hidden => "방금 것은 숨김 표시가 있어 보내지 않았어요.",
            Note::NotText => "방금 것은 글이 아니거나 읽지 못해 보내지 않았어요.",
            Note::TooLong => "방금 글은 너무 길어 보내지 않았어요.",
        }
    }
}

static NOTE: Mutex<Option<Note>> = Mutex::new(None);

/// 가장 최근 상태. 스위치가 꺼져 있으면 `None`.
pub fn last_note() -> Option<Note> {
    *NOTE.lock().unwrap_or_else(|e| e.into_inner())
}

fn set_note(n: Option<Note>) {
    *NOTE.lock().unwrap_or_else(|e| e.into_inner()) = n;
}

/// 글을 못 읽었을 때(다른 프로그램이 클립보드를 잡고 있을 수 있다) 다시 해 보는 횟수.
const READ_TRIES: u8 = 3;

#[derive(Default)]
pub struct Watch {
    last: Option<u32>,
    own: Option<u64>,
    misses: u8,
    note: Option<Note>,
}

impl Watch {
    /// 한 번 살핀다. `on`은 스위치가 켜져 있고 받을 폰이 있다는 뜻이다. 보낼 글이 새로 생겼으면 돌려준다.
    pub fn step(&mut self, on: bool, clip: &dyn Clip) -> Option<String> {
        let own = clip.own();
        if !on || own.is_none() || std::mem::replace(&mut self.own, own) != own {
            self.last = None;
            // 우리가 쓴 것은 기준으로만 삼는다.
            if on && own.is_some() {
                self.last = Some(clip.seq());
            }
            return None;
        }
        let seq = clip.seq();
        let before = self.last.replace(seq);
        if before.is_none_or(|p| p == seq) {
            return None;
        }
        if clip.protected() {
            self.note = Some(Note::Hidden);
            return None;
        }
        let Some(text) = clip.text() else {
            self.misses += 1;
            if self.misses < READ_TRIES {
                self.last = before; // 다음 번에 다시 읽는다
            } else {
                self.misses = 0;
                self.note = Some(Note::NotText);
            }
            return None;
        };
        self.misses = 0;
        // 읽는 사이에 바뀌었으면 이번 것은 버린다(새 것이 보호된 것일 수 있다).
        if clip.seq() != seq || clip.protected() || clip.own() != own {
            return None;
        }
        let fits = !text.is_empty()
            && text.len() <= MAX_BYTES
            && serde_json::to_string(&text).is_ok_and(|j| j.len() <= MAX_JSON);
        if !fits && !text.is_empty() {
            self.note = Some(Note::TooLong);
        }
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
                let text = watch.step(!to.is_empty(), &System);
                let Some(engine) = engine else {
                    watch.note = None;
                    set_note(None);
                    continue;
                };
                if to.is_empty() {
                    set_note(Some(Note::NoPhone));
                    continue;
                }
                if let Some(text) = text {
                    let mut sent = false;
                    for device in to {
                        let body = serde_json::json!({ "text": text });
                        sent |= engine
                            .send(
                                &device,
                                MsgType::ClipPush,
                                Message::Other(MsgType::ClipPush, body),
                            )
                            .is_ok();
                    }
                    watch.note = Some(if sent { Note::Sent } else { Note::SendFailed });
                }
                set_note(watch.note);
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
        own: Cell<Option<u64>>,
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
        fn own(&self) -> Option<u64> {
            self.own.get()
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
            own: Cell::new(Some(0)),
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
        assert_eq!(w.step(true, &c), None);
        assert_eq!(w.step(true, &c), None);
        assert_eq!(w.note, Some(Note::NotText));
        copy(&mut c, "처음엔 못 읽은 글");
        let busy = c.text.take();
        assert_eq!(w.step(true, &c), None);
        c.text = busy;
        assert_eq!(
            w.step(true, &c),
            Some("처음엔 못 읽은 글".into()),
            "다시 읽어 보낸다"
        );
    }

    #[test]
    fn what_was_copied_while_off_stays_on_the_laptop() {
        let mut c = Fake {
            seq: Cell::new(1),
            protected: Cell::new(false),
            text: None,
            own: Cell::new(Some(0)),
        };
        let mut w = Watch::default();
        w.step(true, &c);
        assert_eq!(w.step(false, &c), None);
        copy(&mut c, "꺼 둔 동안 복사");
        assert_eq!(w.step(true, &c), None);
        copy(&mut c, "그 다음");
        assert_eq!(w.step(true, &c), Some("그 다음".into()));
    }

    #[test]
    fn what_the_app_wrote_itself_is_not_sent() {
        let mut c = Fake {
            seq: Cell::new(1),
            protected: Cell::new(false),
            text: None,
            own: Cell::new(Some(0)),
        };
        let mut w = Watch::default();
        w.step(true, &c);
        w.step(true, &c);
        c.own.set(None); // 쓰는 중
        copy(&mut c, "주소를 읽느라 잠깐 쓴 것");
        assert_eq!(w.step(true, &c), None);
        copy(&mut c, "되돌려 놓은 옛 글");
        c.own.set(Some(1));
        assert_eq!(w.step(true, &c), None);
        assert_eq!(w.step(true, &c), None);
        copy(&mut c, "사용자가 새로 복사");
        assert_eq!(w.step(true, &c), Some("사용자가 새로 복사".into()));
    }
}
