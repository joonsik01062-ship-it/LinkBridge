//! 폰에서 '소리로 대답'을 끄면 답 글을 노트북의 작은 창에 보여 주기(`VOICE_NOTE` 0x0E24, 직접 연결 전용, features `voice_note`).
//! 글은 지금 것 하나만 메모리에 두고(쌓지 않는다) 저장·기록하지 않는다. 창은 앱(src-tauri)이 띄운다.
//! 말을 듣는 동안(폰이 `{"listening": true}`를 가끔 보낸다) 유튜브 영상 소리가 나면 영상마다 한 번 주의 글을 띄운다.
//! 음량은 건드리지 않는다.
//! 우리 앱의 창이라 창 목록·창 고르기("메모장 닫아")에는 잡히지 않는다(`lb_os::list_windows`가 자기 창을 뺀다).

use super::{lock, Inner, Notice};
use serde_json::Value;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

/// 이보다 긴 글은 앞부분만 보인다.
const MAX: usize = 1200;
pub(super) const WARN: &str =
    "영상 소리가 명령에 섞일 수 있어요. 이어폰을 쓰거나 영상을 멈춰 주세요.";
/// '듣고 있어요'가 이만큼 안 오면 그만 살핀다(폰이 20초마다 보낸다).
const LISTEN_MS: u64 = 60_000;
const LOOK_EVERY: Duration = Duration::from_secs(3);
/// 답 글이 없어 주의 글이 그대로면 이만큼 뒤에 치운다.
const WARN_STAYS: Duration = Duration::from_secs(20);

#[derive(Default)]
pub(super) struct Note {
    text: Mutex<Option<String>>,
    hook: OnceLock<Notice>,
    /// 이때까지 듣는 중(노트북 시계, ms).
    until: AtomicU64,
    watching: AtomicBool,
    /// 이미 주의를 준 영상(제목). 메모리에만.
    warned: Mutex<Vec<String>>,
}

impl Note {
    pub(super) fn on_change(&self, f: Notice) {
        let _ = self.hook.set(f);
    }

    pub(super) fn text(&self) -> Option<String> {
        lock(&self.text).clone()
    }

    /// `None`이면 치운다. 창에는 "있다/없다"만 알리고 글은 창이 읽어 간다.
    pub(super) fn set(&self, t: Option<String>) {
        let on = t.is_some();
        let had = std::mem::replace(&mut *lock(&self.text), t).is_some();
        if on || had {
            if let Some(f) = self.hook.get() {
                f(on);
            }
        }
    }
}

/// 창 제목·탭 이름의 유튜브 영상 제목("(3) 노래 - YouTube …" → "노래"). 첫 화면("YouTube")은 영상이 아니다.
fn video(title: &str) -> Option<&str> {
    let (mut name, _) = title.split_once(" - YouTube")?;
    if name.starts_with('(') {
        name = name.split_once(") ").map_or(name, |x| x.1);
    }
    (!name.is_empty()).then_some(name)
}

/// 소리가 나고 있고 아직 말하지 않은 유튜브 영상이 있으면 주의 글을 띄운다. 띄웠으면 `true`.
pub(super) fn look(me: &Inner) -> bool {
    if !me.os.sound_playing() {
        return false;
    }
    let mut found: Vec<String> = Vec::new();
    for w in me.os.windows() {
        if !me.os.is_browser(&w.exe) {
            continue;
        }
        found.extend(video(&w.title).map(String::from));
        // 뒤 탭에서 나는 소리.
        if !w.minimized {
            found.extend(
                me.os
                    .tabs(w.id)
                    .iter()
                    .filter_map(|t| video(&t.name))
                    .map(String::from),
            );
        }
    }
    let mut warned = lock(&me.note.warned);
    let new = found.iter().any(|v| !warned.contains(v));
    for v in found {
        if !warned.contains(&v) {
            warned.push(v);
        }
    }
    let extra = warned.len().saturating_sub(30);
    warned.drain(..extra);
    drop(warned);
    if new {
        // 답이 떠 있으면 지우지 않고 뒤에 덧붙인다. 주의 글이 이미 있으면 그대로 둔다.
        match me.note.text() {
            Some(t) if t.contains(WARN) => {}
            Some(t) => me.note.set(Some(format!("{t}\n{WARN}"))),
            None => me.note.set(Some(WARN.to_string())),
        }
    }
    new
}

/// 듣는 동안만 도는 살핌 하나.
pub(super) fn listening(me: &Arc<Inner>, on: bool) {
    let until = if on { me.os.now_ms() + LISTEN_MS } else { 0 };
    me.note.until.store(until, Ordering::SeqCst);
    if !on || me.note.watching.swap(true, Ordering::SeqCst) {
        return;
    }
    let me_failed = me;
    let me = me.clone();
    let made = std::thread::Builder::new()
        .name("lb-voice-note".into())
        .spawn(move || {
            let mut warned_for = Duration::ZERO;
            while me.enabled.load(Ordering::SeqCst)
                && me.os.now_ms() < me.note.until.load(Ordering::SeqCst)
            {
                // 명령을 하는 동안에는 창을 뒤지지 않는다(느려지지 않게).
                if lock(&me.st).running.is_none() && look(&me) {
                    warned_for = Duration::ZERO;
                }
                std::thread::sleep(LOOK_EVERY);
                warned_for += LOOK_EVERY;
                if warned_for >= WARN_STAYS && me.note.text().as_deref() == Some(WARN) {
                    me.note.set(None);
                }
            }
            if me.note.text().as_deref() == Some(WARN) {
                me.note.set(None);
            }
            me.note.watching.store(false, Ordering::SeqCst);
        });
    if made.is_err() {
        me_failed.note.watching.store(false, Ordering::SeqCst);
    }
}

pub(super) enum Msg {
    /// 보일 답 글. `None` = 치워라.
    Text(Option<String>),
    Listening(bool),
}

/// `{"text": "..."}` 또는 `{"listening": true}`만 받는다. 모르는 꼴은 버린다(`None`).
pub(super) fn parse(body: &Value) -> Option<Msg> {
    let o = body.as_object()?;
    if o.len() != 1 {
        return None;
    }
    if let Some(on) = o.get("listening") {
        return on.as_bool().map(Msg::Listening);
    }
    let t: String = o
        .get("text")?
        .as_str()?
        .chars()
        .filter(|c| *c == '\n' || !c.is_control())
        .collect();
    let t = t.trim();
    if t.is_empty() {
        return Some(Msg::Text(None));
    }
    let mut short: String = t.chars().take(MAX).collect();
    if short.len() < t.len() {
        short.push('…');
    }
    Some(Msg::Text(Some(short)))
}
