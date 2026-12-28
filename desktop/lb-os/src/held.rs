//! 폰이 넣은 입력의 "눌린 상태"와 "막힘" 기록(순수 로직, 어느 OS에서나 시험된다).
//!
//! - 눌린 버튼(`l`·`r`·`m`)과 눌린 키(vk)를 기억해, 연결이 끊기거나 세션이 끝날 때 전부 놓는다(버튼·키가 눌린 채 남지 않게).
//! - SendInput 실패와 앞 창의 관리자 권한(UIPI)을 모아, 3번 연속일 때만 '입력이 막혔다'고 알린다.

use std::collections::VecDeque;

/// 놓아야 할 입력 하나.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Release {
    Button(char),
    Key(u16),
}

/// 기억할 눌린 키 수의 상한(비정상적으로 많이 쌓이는 것을 막는다).
const MAX_HELD_KEYS: usize = 32;
/// 연속으로 이만큼 실패·상승이면 막혔다고 본다.
pub const BLOCK_STREAK: u32 = 3;
/// 마지막 확인 뒤 이 시간(ms)이 지나면 '막힘'을 거둔다(폰이 조작을 멈춘 뒤 오래된 안내가 남지 않게).
pub const BLOCK_TTL_MS: u64 = 5_000;

#[derive(Debug, Default, Clone)]
pub struct InputTracker {
    left: bool,
    right: bool,
    middle: bool,
    keys: Vec<u16>,
    fail_streak: u32,
    elevated_streak: u32,
    last_note_ms: u64,
    /// 커서가 안 가고 앞 창에 입력이 닿지 않는 일이 잇단 수.
    stuck_streak: u32,
    /// 막는 창이 금융 보안 프로그램이면 그 안내 코드.
    security: Option<&'static str>,
}

impl InputTracker {
    pub fn new() -> Self {
        Self::default()
    }

    /// 버튼을 누르거나 뗐다고 적는다. 모르는 버튼은 무시.
    pub fn button(&mut self, b: char, down: bool) {
        match b {
            'l' => self.left = down,
            'r' => self.right = down,
            'm' => self.middle = down,
            _ => {}
        }
    }

    /// 키를 누르거나 뗐다고 적는다.
    pub fn key(&mut self, vk: u16, down: bool) {
        if down {
            if !self.keys.contains(&vk) && self.keys.len() < MAX_HELD_KEYS {
                self.keys.push(vk);
            }
        } else {
            self.keys.retain(|k| *k != vk);
        }
    }

    /// 왼쪽 버튼이 눌려 있나(끌기 중).
    pub fn left_down(&self) -> bool {
        self.left
    }

    /// 그 키가 눌려 있나.
    pub fn key_held(&self, vk: u16) -> bool {
        self.keys.contains(&vk)
    }

    /// 눌린 것이 하나라도 있나.
    pub fn any_held(&self) -> bool {
        self.left || self.right || self.middle || !self.keys.is_empty()
    }

    /// 눌린 것의 목록(지우지 않는다): 떼기에 **성공한 것만** [`Self::released`] 로 지워 실패한 것은 다시 시도한다.
    pub fn held(&self) -> Vec<Release> {
        self.clone().take_all()
    }

    pub fn released(&mut self, r: Release) {
        match r {
            Release::Button(b) => self.button(b, false),
            Release::Key(vk) => self.key(vk, false),
        }
    }

    /// 눌린 것을 전부 꺼내(기록은 비운다) 놓을 순서대로 돌려준다: 버튼 → 키(나중에 누른 키부터). 없으면 빈 목록.
    pub fn take_all(&mut self) -> Vec<Release> {
        let mut v = Vec::new();
        for (held, b) in [(self.left, 'l'), (self.right, 'r'), (self.middle, 'm')] {
            if held {
                v.push(Release::Button(b));
            }
        }
        v.extend(self.keys.iter().rev().map(|k| Release::Key(*k)));
        self.left = false;
        self.right = false;
        self.middle = false;
        self.keys.clear();
        v
    }

    /// SendInput 한 번의 결과를 적는다(성공하면 실패 연속이 끊긴다).
    pub fn note_send(&mut self, ok: bool, now_ms: u64) {
        self.last_note_ms = now_ms;
        if ok {
            self.fail_streak = 0;
        } else {
            self.fail_streak = self.fail_streak.saturating_add(1);
        }
    }

    /// 앞 창이 관리자 권한인지 확인한 결과를 적는다. `None`(프로세스를 못 열어 **읽지 못함**)은 '확인됨'이 아니므로 연속을 끊는다
    /// (읽지 못했다고 '입력이 막혔다'고 알리면 오탐이다).
    pub fn note_foreground(&mut self, elevated: Option<bool>, now_ms: u64) {
        self.last_note_ms = now_ms;
        if elevated == Some(true) {
            self.elevated_streak = self.elevated_streak.saturating_add(1);
        } else {
            self.elevated_streak = 0;
        }
    }

    /// 커서를 옮긴 결과: `blocked` = 안 갔고 앞 창이 우리 입력을 받지 않는 창. 갔으면 연속을 끊는다.
    pub fn note_reach(&mut self, blocked: bool, now_ms: u64) {
        self.last_note_ms = now_ms;
        self.stuck_streak = if blocked {
            self.stuck_streak.saturating_add(1)
        } else {
            0
        };
    }

    /// 막는 창이 금융 보안 프로그램인가(`"ahnlab"`·`"security"`, 아니면 `None`).
    pub fn note_security(&mut self, code: Option<&'static str>) {
        self.security = code;
    }

    /// 지금 입력이 막혀 있나: `"elevated"`(앞 창이 관리자 권한) 또는 `"failed"`(SendInput 실패: 잠금 화면 등). 막히지 않았으면 `None`.
    pub fn blocked(&self, now_ms: u64) -> Option<&'static str> {
        if now_ms.saturating_sub(self.last_note_ms) > BLOCK_TTL_MS {
            return None;
        }
        if self.stuck_streak >= 1 && self.security.is_some() {
            self.security
        } else if self.elevated_streak >= BLOCK_STREAK || self.stuck_streak >= 2 {
            Some("elevated")
        } else if self.fail_streak >= BLOCK_STREAK {
            Some("failed")
        } else {
            None
        }
    }
}

/// 앞 창 풀기(바탕화면을 앞으로) 시도의 간격 조절. 거듭 흔들면 화면·작업 표시줄이 깜빡이고 커서가 끊긴다:
/// 거절되면 간격을 두 배씩 늘리고, 풀렸는데 곧바로 다시 막히는(주고받는) 때도 늘린다. 한동안 조용했으면 처음 간격으로.
#[derive(Debug, Clone, Copy)]
pub struct Backoff {
    ok_min: u64,
    ok_max: u64,
    fail_min: u64,
    fail_max: u64,
    oks: u32,
    fails: u32,
    last_ms: u64,
    next_ms: u64,
}

/// 이 시간(ms) 동안 시도가 없었으면 연속 횟수를 잊는다.
pub const BACKOFF_FORGET_MS: u64 = 15_000;

impl Backoff {
    pub const fn new(ok_min: u64, ok_max: u64, fail_min: u64, fail_max: u64) -> Self {
        Backoff {
            ok_min,
            ok_max,
            fail_min,
            fail_max,
            oks: 0,
            fails: 0,
            last_ms: 0,
            next_ms: 0,
        }
    }

    /// 기록을 비워 지금 바로 시도할 수 있게 한다(자가 진단 시험).
    pub fn reset(&mut self) {
        *self = Backoff::new(self.ok_min, self.ok_max, self.fail_min, self.fail_max);
    }

    /// 지금 시도해도 되나.
    pub fn ready(&self, now_ms: u64) -> bool {
        now_ms >= self.next_ms
    }

    /// 시도한 결과를 적고 다음에 시도할 때를 정한다.
    pub fn done(&mut self, ok: bool, now_ms: u64) {
        if now_ms.saturating_sub(self.last_ms) > BACKOFF_FORGET_MS {
            self.oks = 0;
            self.fails = 0;
        }
        self.last_ms = now_ms;
        let wait = if ok {
            self.fails = 0;
            let w = (self.ok_min << self.oks.min(16)).min(self.ok_max);
            self.oks = self.oks.saturating_add(1);
            w
        } else {
            self.oks = 0;
            let w = (self.fail_min << self.fails.min(16)).min(self.fail_max);
            self.fails = self.fails.saturating_add(1);
            w
        };
        self.next_ms = now_ms.saturating_add(wait);
    }
}

/// 조종할 영역: 모니터 안으로 가둘지(`confine`)에 따라 모니터 또는 가상 데스크톱 전체. 모니터 크기를 모르면(0 이하) 가상 데스크톱.
pub fn move_area(
    mon: (i32, i32, i32, i32),
    virt: (i32, i32, i32, i32),
    confine: bool,
) -> (i32, i32, i32, i32) {
    if confine && mon.2 > 0 && mon.3 > 0 {
        mon
    } else {
        virt
    }
}

/// 조종할 모니터 영역이 아직 비어 있으면(너비·높이 0 이하) `probe`로 한 번 채우고, 지금 값을 돌려준다.
/// 영상 없는 세션(핸드폰 마우스·지휘봉)은 화면 캡처를 열지 않아 영역이 비어 있고, 그러면 절대 좌표 입력이 버려졌다.
pub fn ensure_mon(
    mon: &mut (i32, i32, i32, i32),
    probe: impl FnOnce() -> Option<(i32, i32, i32, i32)>,
) -> (i32, i32, i32, i32) {
    if mon.2 <= 0 || mon.3 <= 0 {
        if let Some(m) = probe().filter(|m| m.2 > 0 && m.3 > 0) {
            *mon = m;
        }
    }
    *mon
}

/// 새 세션(영상 없는 조작 세션)을 시작할 때 낡은 모니터 영역을 버리고 지금 값으로 다시 읽는다.
/// 앞 세션의 영역이 남아 있으면(모니터를 바꿨거나 해상도가 달라진 경우) 절대 좌표가 엉뚱한 곳으로 간다.
/// 읽기에 실패하면 비워 둔다(이후 `ensure_mon`이 다시 시도).
pub fn refresh_mon(
    mon: &mut (i32, i32, i32, i32),
    probe: impl FnOnce() -> Option<(i32, i32, i32, i32)>,
) -> (i32, i32, i32, i32) {
    *mon = (0, 0, 0, 0);
    ensure_mon(mon, probe)
}

/// 모니터 영역이 바뀌었나 다시 볼 때를 정한다(1초에 한 번). 보는 도중 해상도·회전·도킹이 바뀌면 옛 영역으로 셈한 커서가
/// 어긋나거나 가장자리에 박힌다.
#[derive(Debug, Default)]
pub struct AreaWatch {
    next_ms: u64,
}

impl AreaWatch {
    pub const EVERY_MS: u64 = 1_000;

    pub const fn new() -> Self {
        AreaWatch { next_ms: 0 }
    }

    /// 볼 때가 됐고 영역이 달라졌으면 새 영역. 못 읽었거나 빈 값(전환 도중)이면 그대로 두고 다음에 다시 본다.
    pub fn changed(
        &mut self,
        now_ms: u64,
        cur: (i32, i32, i32, i32),
        read: impl FnOnce() -> Option<(i32, i32, i32, i32)>,
    ) -> Option<(i32, i32, i32, i32)> {
        if now_ms < self.next_ms {
            return None;
        }
        self.next_ms = now_ms.saturating_add(Self::EVERY_MS);
        read().filter(|m| m.2 > 0 && m.3 > 0 && *m != cur)
    }
}

/// 영역(왼쪽·위·너비·높이)의 가운데.
pub fn center_of(a: (i32, i32, i32, i32)) -> (i32, i32) {
    (a.0 + a.2 / 2, a.1 + a.3 / 2)
}

/// 한 번에 하나만 도는 일의 자리. 일이 [`BusySlot::GIVE_UP_MS`] 넘게 안 끝나면(응답 없는 프로그램에 걸림) 포기하고 자리를 내준다.
#[derive(Debug, Default)]
pub struct BusySlot(std::sync::atomic::AtomicU64);

impl BusySlot {
    pub const GIVE_UP_MS: u64 = 10_000;

    /// 자리를 얻으면 표. 끝나면 [`BusySlot::done`] 에 돌려준다.
    pub fn take(&self, now_ms: u64) -> Option<u64> {
        use std::sync::atomic::Ordering::SeqCst;
        let (old, me) = (self.0.load(SeqCst), now_ms.max(1));
        let free = old == 0 || now_ms.saturating_sub(old) >= Self::GIVE_UP_MS;
        (free && self.0.compare_exchange(old, me, SeqCst, SeqCst).is_ok()).then_some(me)
    }

    /// 포기한 옛 일이 늦게 끝나도 새 일의 자리는 비우지 않는다.
    pub fn done(&self, ticket: u64) {
        use std::sync::atomic::Ordering::SeqCst;
        let _ = self.0.compare_exchange(ticket, 0, SeqCst, SeqCst);
    }
}

/// 앞 창 정보(진단용).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FrontWindow {
    pub exe: Option<String>,
    pub class: Option<String>,
    pub minimized: bool,
}

/// 입력을 넣는 순간의 커서와 앞 창.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct InputContext {
    pub cursor: Option<(i32, i32)>,
    pub window: Option<FrontWindow>,
}

/// 앞 창이 없거나 내려간 창이 앞 창으로 남은 상태인가(창을 모두 내린 뒤 입력이 안 먹는 것으로 의심되는 상태).
pub fn foreground_is_stuck(has_window: bool, minimized: bool) -> bool {
    !has_window || minimized
}

/// 커서가 가야 할 곳(`want`)에 갔는지. 읽지 못하면 막힌 것으로 본다(몇 픽셀 오차는 허용).
pub fn cursor_arrived(after: Option<(i32, i32)>, want: (i32, i32)) -> bool {
    after.is_some_and(|(x, y)| (x - want.0).abs() <= 4 && (y - want.1).abs() <= 4)
}

/// 커서가 보이는 것으로 칠까(`CURSORINFO.flags`): 1 = 보임, 2 = 터치·펜을 써서 윈도가 잠깐 감춤(`CURSOR_SUPPRESSED`).
/// 2도 보임이다: 폰으로 조종하는 중에 노트북 커서가 사라지면 어디를 가리키는지 알 수 없다. 0(프로그램이 숨김)만 숨김.
pub fn cursor_shown(flags: u32) -> bool {
    flags & 3 != 0
}

/// 이어지는 이동(절대 좌표·상대)이 먹히는지 **기다리지 않고** 본다: 다음 이동을 넣기 직전의 커서를 앞서 보낸 자리와 견준다.
/// `SendInput` 은 넣은 직후에 커서를 읽으면 아직 옛 자리일 때가 많다. 그때마다 멈춰 기다리면 그 사이 온 위치가 하나로 합쳐져
/// 커서가 순간이동하듯 튄다. 그래서 커서가 [`MOVE_STUCK_MS`] 동안 **꼼짝도 안 할 때만** 느린 확인을 하라고 알린다.
#[derive(Debug, Default)]
pub struct MoveWatch {
    want: Option<(i32, i32)>,
    /// 앞서 부른 때의 (시각, 커서).
    last: Option<(u64, Option<(i32, i32)>)>,
    /// 커서가 앞서 보낸 자리에 없는 채 꼼짝 않기 시작한 시각.
    off: Option<u64>,
}

/// 커서가 이만큼 꼼짝 않으면 막힌 것으로 의심한다(ms).
pub const MOVE_STUCK_MS: u64 = 100;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MoveSeen {
    /// 앞서 부른 뒤로 **움직여서** 보낸 자리에 갔다(먹혔다).
    Arrived,
    /// 아직 모른다(처음이거나 따라오는 중).
    Unsure,
    /// 꼼짝도 안 한다: 이번 이동은 느린 확인을 해 볼 것.
    Stuck,
}

impl MoveWatch {
    pub const fn new() -> Self {
        MoveWatch {
            want: None,
            last: None,
            off: None,
        }
    }

    /// 이동을 넣기 직전에 부른다. `cursor`: 지금 커서, `want`: 이번에 보낼 자리.
    pub fn next(&mut self, cursor: Option<(i32, i32)>, want: (i32, i32), now_ms: u64) -> MoveSeen {
        let last = self.last.replace((now_ms, cursor));
        let (Some(prev), Some((last_ms, last_at))) = (self.want.replace(want), last) else {
            return MoveSeen::Unsure;
        };
        let near = cursor_arrived(cursor, prev);
        if cursor != last_at {
            self.off = (!near).then_some(now_ms);
            return if near {
                MoveSeen::Arrived
            } else {
                MoveSeen::Unsure
            };
        }
        if near {
            // 제자리에서 쉬는 것인지, 박힌 커서 곁을 손가락이 지나는 것인지 모른다: 먹혔다고 하지 않고, 재던 시간도 멈춰만 둔다.
            self.off = self.off.map(|since| since + now_ms.saturating_sub(last_ms));
            return MoveSeen::Unsure;
        }
        // 앞서 부른 때 이미 이 자리였고 그 뒤로 이동을 넣었는데도 그대로다: 그때부터 박혀 있던 것으로 센다(드문드문 온 이동도 놓치지 않게).
        let since = *self.off.get_or_insert(last_ms);
        if now_ms.saturating_sub(since) < MOVE_STUCK_MS {
            return MoveSeen::Unsure;
        }
        self.off = None;
        MoveSeen::Stuck
    }
}

fn front_text(ctx: &InputContext) -> String {
    match &ctx.window {
        None => "앞 창 없음".to_string(),
        Some(w) => format!(
            "앞 창 {}{}",
            w.exe.as_deref().unwrap_or("읽을 수 없음"),
            if w.minimized { "(내려감)" } else { "" }
        ),
    }
}

/// 폰 입력이 노트북에서 어떻게 됐는지 기억한다. 사용자가 노트북 화면에서 읽어 알려 줄 수 있게 한 줄 글로 만든다.
#[derive(Debug, Default)]
pub struct InputDiag {
    last_input_ms: Option<u64>,
    problem: Option<(u64, &'static str, InputContext)>,
    /// 주입(SendInput·SetCursorPos) 성공·실패 수.
    ok: u64,
    failed: u64,
    /// 마지막 조작을 넣은 직후의 커서·앞 창·입력 데스크톱(진단 줄을 읽는 때가 아니라 **조작하던 때**의 상태).
    last_ctx: Option<(InputContext, Option<String>)>,
    last_ctx_ms: u64,
    /// 앞 창이 없거나 내려가 있어 바탕화면으로 넘기려 한 수 / 윈도가 거절한 수.
    unstick_tries: u64,
    unstick_refused: u64,
    /// 마지막으로 확인한 앞 창이 관리자 권한인가(그러면 SendInput 은 성공처럼 보여도 버려진다).
    elevated: bool,
    /// 입력이 안 됐던 때의 최근 기록(자가 진단 글에 싣는다): (시각, 무엇, 상태, 관리자 권한 창이었나).
    history: VecDeque<(u64, String, InputContext, bool)>,
    /// 마지막 '막힘 풀기' 결과.
    escape: Option<String>,
    /// 최근 2분 이력.
    pub timeline: crate::timeline::Timeline,
}

/// 남기는 실패 기록 수.
const HISTORY: usize = 8;

/// 조작하던 때의 상태를 다시 찍는 최소 간격(ms).
pub const CTX_GAP_MS: u64 = 200;

impl InputDiag {
    pub const fn new() -> Self {
        InputDiag {
            last_input_ms: None,
            problem: None,
            ok: 0,
            failed: 0,
            last_ctx: None,
            last_ctx_ms: 0,
            unstick_tries: 0,
            unstick_refused: 0,
            elevated: false,
            history: VecDeque::new(),
            escape: None,
            timeline: crate::timeline::Timeline::new(),
        }
    }

    pub fn unstick(&mut self, ok: bool) {
        self.unstick_tries += 1;
        if !ok {
            self.unstick_refused += 1;
        }
    }

    /// 앞 창 권한 확인 결과(`None`=읽지 못함: 바꾸지 않는다).
    pub fn elevated(&mut self, v: Option<bool>) {
        if let Some(v) = v {
            self.elevated = v;
        }
    }

    /// 주입 한 번의 결과.
    pub fn injected(&mut self, ok: bool) {
        if ok {
            self.ok += 1;
        } else {
            self.failed += 1;
        }
    }

    /// 조작하던 때의 상태를 찍을 때인가.
    pub fn ctx_due(&self, now_ms: u64) -> bool {
        self.last_ctx.is_none() || now_ms.saturating_sub(self.last_ctx_ms) >= CTX_GAP_MS
    }

    pub fn context(&mut self, ctx: InputContext, desktop: Option<String>, now_ms: u64) {
        self.last_ctx = Some((ctx, desktop));
        self.last_ctx_ms = now_ms;
    }

    /// 주입 수와 마지막 조작 때의 상태 한 줄.
    pub fn detail(&self) -> String {
        let mut s = format!("주입 성공 {} · 실패 {}", self.ok, self.failed);
        if self.unstick_tries > 0 {
            s.push_str(&format!(
                " · 바탕화면 전환 {}(거절 {})",
                self.unstick_tries, self.unstick_refused
            ));
        }
        if self.elevated {
            s.push_str(" · 앞 창이 관리자 권한(입력이 버려짐)");
        }
        if let Some((ctx, desktop)) = &self.last_ctx {
            let at = ctx
                .cursor
                .map_or("읽을 수 없음".to_string(), |(x, y)| format!("{x},{y}"));
            s.push_str(&format!(
                " · 조작 때 커서 {at} · {} · 데스크톱 {}",
                front_text(ctx),
                desktop.as_deref().unwrap_or("열 수 없음(잠금·관리자 확인)")
            ));
        }
        s
    }

    pub fn received(&mut self, now_ms: u64) {
        self.last_input_ms = Some(now_ms);
    }

    pub fn failed(&mut self, what: &'static str, ctx: InputContext, now_ms: u64) {
        self.timeline.stuck(now_ms);
        self.remember(what, ctx.clone(), now_ms);
        self.problem = Some((now_ms, what, ctx));
    }

    pub fn escaped(&mut self, line: String) {
        self.escape = Some(line);
    }

    pub fn take_escape(&mut self) -> Option<String> {
        self.escape.take()
    }

    /// 같은 일이 2초 안에 거듭되면 하나만 남긴다.
    pub fn remember(&mut self, what: impl Into<String>, ctx: InputContext, now_ms: u64) {
        let what = what.into();
        let admin = self.elevated;
        if self.history.back().is_some_and(|(t, w, c, a)| {
            now_ms.saturating_sub(*t) < 2000 && *w == what && c.window == ctx.window && *a == admin
        }) {
            return;
        }
        if self.history.len() >= HISTORY {
            self.history.pop_front();
        }
        self.history.push_back((now_ms, what, ctx, admin));
    }

    /// 최근 실패 기록(오래된 것부터)과, 그중 관리자 권한 앞 창이 있었는지.
    pub fn history(&self, now_ms: u64) -> (Vec<String>, bool) {
        let lines = self
            .history
            .iter()
            .map(|(t, what, ctx, admin)| {
                format!(
                    "{}초 전: {what} · {}{}{}",
                    now_ms.saturating_sub(*t) / 1000,
                    front_text(ctx),
                    ctx.window
                        .as_ref()
                        .and_then(|w| w.class.as_deref())
                        .map(|c| format!(" · 종류 {c}"))
                        .unwrap_or_default(),
                    if *admin {
                        " · 관리자 권한 창"
                    } else {
                        ""
                    }
                )
            })
            .collect();
        (lines, self.history.iter().any(|h| h.3))
    }

    pub fn line(&self, now_ms: u64) -> String {
        let ago = |t: u64| now_ms.saturating_sub(t) / 1000;
        let Some(last) = self.last_input_ms else {
            return "폰에서 받은 입력이 아직 없어요.".into();
        };
        let Some((t, what, ctx)) = &self.problem else {
            return format!("마지막 입력 {}초 전 · 막힌 기록 없음", ago(last));
        };
        let front = front_text(ctx);
        format!(
            "마지막 입력 {}초 전 · 막힘 {}초 전: {} · {}",
            ago(last),
            ago(*t),
            what,
            front
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keys::offset_clamped;

    #[test]
    fn refresh_mon_drops_stale_area_between_sessions() {
        let mut mon = (0, 0, 1920, 1080); // 앞 세션이 남긴 값
        let got = refresh_mon(&mut mon, || Some((1920, 0, 2560, 1440)));
        assert_eq!(got, (1920, 0, 2560, 1440));
        // 읽기에 실패하면 낡은 값을 쓰지 않고 비운다.
        let got = refresh_mon(&mut mon, || None);
        assert_eq!(got, (0, 0, 0, 0));
    }

    #[test]
    fn backoff_grows_while_refused_or_ping_ponging_and_resets_when_quiet() {
        let mut b = Backoff::new(300, 2_000, 1_000, 8_000);
        assert!(b.ready(0));
        // 거절: 1초, 2초, 4초, 8초, 8초.
        let mut now = 100_000;
        for wait in [1_000, 2_000, 4_000, 8_000, 8_000] {
            b.done(false, now);
            assert!(!b.ready(now + wait - 1) && b.ready(now + wait), "{wait}");
            now += wait;
        }
        // 풀림: 처음에는 짧게(커서가 2초씩 멎지 않게), 곧바로 다시 막히면 늘린다.
        for wait in [300, 600, 1_200, 2_000, 2_000] {
            b.done(true, now);
            assert!(!b.ready(now + wait - 1) && b.ready(now + wait), "{wait}");
            now += wait;
        }
        // 한동안 조용했으면 처음부터.
        now += BACKOFF_FORGET_MS + 1;
        b.done(true, now);
        assert!(b.ready(now + 300));
    }

    #[test]
    fn nothing_held_releases_nothing() {
        let mut t = InputTracker::new();
        assert!(!t.any_held());
        assert!(t.take_all().is_empty());
        t.button('l', true);
        t.button('l', false);
        t.key(0x41, true);
        t.key(0x41, false);
        assert!(t.take_all().is_empty());
    }

    #[test]
    fn all_buttons_and_keys_are_released_once() {
        let mut t = InputTracker::new();
        t.button('l', true);
        t.button('r', true);
        t.button('m', true);
        t.button('x', true); // 모르는 버튼은 무시
        t.key(0x10, true);
        t.key(0x41, true);
        t.key(0x41, true); // 중복 누름은 한 번만
        assert!(t.left_down());
        let v = t.take_all();
        assert_eq!(
            v,
            vec![
                Release::Button('l'),
                Release::Button('r'),
                Release::Button('m'),
                Release::Key(0x41),
                Release::Key(0x10)
            ]
        );
        assert!(!t.any_held() && !t.left_down());
        assert!(t.take_all().is_empty(), "두 번째는 보낼 게 없다");
    }

    #[test]
    fn failed_releases_stay_held_for_retry() {
        let mut t = InputTracker::new();
        t.button('l', true);
        t.key(0x10, true);
        let all = t.held();
        assert_eq!(all.len(), 2);
        t.released(all[1]); // 키만 성공, 버튼 떼기는 실패
        assert_eq!(t.held(), vec![Release::Button('l')]);
    }

    #[test]
    fn released_items_are_forgotten_individually() {
        let mut t = InputTracker::new();
        t.button('r', true);
        t.key(0x20, true);
        t.key(0x11, true);
        t.button('r', false);
        t.key(0x20, false);
        assert_eq!(t.take_all(), vec![Release::Key(0x11)]);
    }

    #[test]
    fn held_keys_are_capped() {
        let mut t = InputTracker::new();
        for vk in 0..100u16 {
            t.key(vk, true);
        }
        assert_eq!(t.take_all().len(), MAX_HELD_KEYS);
    }

    #[test]
    fn a_lagging_cursor_never_asks_for_the_slow_check_but_a_frozen_one_does() {
        // 커서가 늘 한참 뒤처져 따라와도(움직이고는 있다) 멈춰서 확인하지 않는다.
        let mut w = MoveWatch::new();
        for i in 0..200i32 {
            let seen = w.next(Some((i * 10 - 60, 0)), (i * 10, 0), i as u64 * 8);
            assert_ne!(seen, MoveSeen::Stuck, "{i}");
        }
        // 바로 앞 자리에 있으면 먹힌 것이다.
        let mut w = MoveWatch::new();
        w.next(Some((0, 0)), (50, 0), 0);
        assert_eq!(w.next(Some((50, 0)), (90, 0), 8), MoveSeen::Arrived);
        // 입력이 막혀 커서가 박혀 있으면 0.1초 뒤에 알리고, 계속 막혀 있으면 또 알린다.
        for frozen in [Some((5, 5)), None] {
            let mut w = MoveWatch::new();
            let hits: Vec<u64> = (0..40u64)
                .filter(|i| w.next(frozen, (300 + *i as i32 * 10, 0), i * 8) == MoveSeen::Stuck)
                .map(|i| i * 8)
                .collect();
            assert!(hits.len() >= 2 && hits[0] <= 120, "{hits:?}");
        }
    }

    #[test]
    fn a_finger_passing_over_a_frozen_cursor_is_not_an_arrival() {
        // 박힌 커서(300,300) 위를 여러 빠르기로 지나간다: 한 번도 '도착'이 아니고 0.1초쯤에 막힘을 알린다.
        for step in [1, 3, 10, 40] {
            let mut w = MoveWatch::new();
            let mut hits = vec![];
            for i in 0..60i32 {
                let now = i as u64 * 8;
                let want = (300 + (i - 8) * step, 300);
                let seen = w.next(Some((300, 300)), want, now);
                assert_ne!(seen, MoveSeen::Arrived, "{step} {i}");
                if seen == MoveSeen::Stuck {
                    hits.push(now);
                }
            }
            // 가장 느린 것(1픽셀씩)은 곁에 있는 동안(약 0.07초)만큼만 늦다.
            assert!(
                hits.first().is_some_and(|t| (100..=200).contains(t)),
                "{step} {hits:?}"
            );
        }
        // 제자리에 오래 쉬는 것은 막힘이 아니고, 다시 움직이기 시작할 때도 느린 확인을 부르지 않는다.
        let mut w = MoveWatch::new();
        w.next(Some((0, 0)), (50, 0), 0);
        assert_eq!(w.next(Some((50, 0)), (50, 0), 8), MoveSeen::Arrived);
        for i in 2..500u64 {
            assert_eq!(w.next(Some((50, 0)), (50, 0), i * 8), MoveSeen::Unsure);
        }
        w.next(Some((50, 0)), (200, 0), 4_000);
        assert_eq!(w.next(Some((50, 0)), (210, 0), 4_008), MoveSeen::Unsure);
        assert_eq!(w.next(Some((210, 0)), (220, 0), 4_016), MoveSeen::Arrived);
    }

    #[test]
    fn a_changed_monitor_is_noticed_once_a_second() {
        let (old, new) = ((0, 0, 1920, 1080), (0, 0, 1080, 1920));
        let mut w = AreaWatch::new();
        assert_eq!(w.changed(0, old, || Some(old)), None);
        assert_eq!(w.changed(999, old, || panic!("아직 볼 때가 아니다")), None);
        // 전환 도중의 빈 값은 믿지 않고 다음에 다시 본다.
        assert_eq!(w.changed(1_000, old, || None), None);
        assert_eq!(w.changed(2_000, old, || Some((0, 0, 0, 0))), None);
        assert_eq!(w.changed(3_000, old, || Some(new)), Some(new));
        // 부른 쪽이 못 바꿨으면(옛 영역 그대로) 1초 뒤 또 알린다.
        assert_eq!(w.changed(4_000, old, || Some(new)), Some(new));
        assert_eq!(w.changed(5_000, new, || Some(new)), None);
    }

    #[test]
    fn center_is_inside_the_given_monitor() {
        assert_eq!(center_of((1920, -200, 1280, 800)), (2560, 200));
        assert_eq!(center_of((-1920, 0, 1920, 1080)), (-960, 540));
    }

    #[test]
    fn a_hung_lookup_gives_up_its_place() {
        let b = BusySlot::default();
        let old = b.take(100).unwrap();
        assert!(b.take(100 + BusySlot::GIVE_UP_MS - 1).is_none());
        let new = b.take(100 + BusySlot::GIVE_UP_MS).unwrap();
        b.done(old); // 걸려 있던 일이 뒤늦게 끝났다
        assert!(b.take(100 + BusySlot::GIVE_UP_MS + 1).is_none());
        b.done(new);
        assert!(b.take(100 + BusySlot::GIVE_UP_MS + 2).is_some());
    }

    #[test]
    fn an_unknown_front_window_ends_the_blocked_notice() {
        let mut t = InputTracker::new();
        for i in 0..3 {
            t.note_foreground(Some(true), i);
        }
        assert_eq!(t.blocked(3), Some("elevated"));
        t.note_foreground(None, 4);
        assert_eq!(t.blocked(5), None);
    }

    #[test]
    fn a_suppressed_cursor_counts_as_visible() {
        assert!(cursor_shown(1) && cursor_shown(2) && cursor_shown(3));
        assert!(!cursor_shown(0));
    }

    #[test]
    fn relative_moves_are_watched_without_waiting() {
        // 상대 이동은 갈 자리 = 지금 커서 + 이동. 먹히는 동안에는 느린 확인을 부르지 않는다.
        let mut w = MoveWatch::new();
        let mut at = 0;
        for i in 0..300u64 {
            let seen = w.next(Some((at, 0)), (at + 20, 0), i * 8);
            assert!(i == 0 || seen == MoveSeen::Arrived, "{i}");
            at += 20;
        }
        // 화면 끝에 붙어 더 못 가는 것은 막힘이 아니다(갈 자리도 끝이다).
        for i in 300..600u64 {
            assert_ne!(w.next(Some((at, 0)), (at, 0), i * 8), MoveSeen::Stuck);
        }
        // 막혀서 꼼짝 않으면 0.1초쯤에 알리고, 막힌 동안 되풀이해 알린다(안내에는 두 번이 필요하다).
        let mut w = MoveWatch::new();
        let hits: Vec<u64> = (0..60u64)
            .map(|i| i * 8)
            .filter(|t| w.next(Some((5, 5)), (25, 5), *t) == MoveSeen::Stuck)
            .collect();
        assert!(hits.len() >= 2 && hits[0] <= 120, "{hits:?}");
        // 한 번씩 드문드문 움직여도(자가 진단이 이렇게 보낸다) 두 번째에는 알아챈다.
        let mut w = MoveWatch::new();
        w.next(Some((5, 5)), (900, 500), 0);
        assert_eq!(w.next(Some((5, 5)), (65, 45), 170), MoveSeen::Stuck);
    }

    #[test]
    fn blocked_needs_three_in_a_row() {
        let mut t = InputTracker::new();
        t.note_send(false, 0);
        t.note_send(false, 1);
        assert_eq!(t.blocked(2), None);
        t.note_send(false, 2);
        assert_eq!(t.blocked(3), Some("failed"));
        t.note_send(true, 4);
        assert_eq!(t.blocked(5), None, "성공하면 풀린다");
        // 중간에 성공이 끼면 연속이 끊긴다.
        t.note_send(false, 6);
        t.note_send(false, 7);
        t.note_send(true, 8);
        t.note_send(false, 9);
        assert_eq!(t.blocked(10), None);
    }

    #[test]
    fn elevated_foreground_wins_and_clears() {
        let mut t = InputTracker::new();
        for i in 0..3 {
            t.note_send(false, i);
            t.note_foreground(Some(true), i);
        }
        assert_eq!(t.blocked(3), Some("elevated"));
        t.note_foreground(Some(false), 4);
        assert_eq!(t.blocked(5), Some("failed"), "상승은 풀렸고 실패만 남음");
        t.note_send(true, 6);
        assert_eq!(t.blocked(7), None);
        t.note_foreground(Some(true), 8);
        t.note_foreground(Some(true), 9);
        assert_eq!(t.blocked(10), None, "두 번은 아직 아님");
    }

    #[test]
    fn unreadable_foreground_is_not_reported_as_elevated() {
        let mut t = InputTracker::new();
        for i in 0..10 {
            t.note_foreground(None, i);
        }
        assert_eq!(t.blocked(10), None, "읽지 못함은 '관리자 확인'이 아니다");
        // 확인된 상승 2번 뒤 읽지 못함이 끼면 연속이 끊긴다.
        t.note_foreground(Some(true), 11);
        t.note_foreground(Some(true), 12);
        t.note_foreground(None, 13);
        t.note_foreground(Some(true), 14);
        assert_eq!(t.blocked(15), None);
    }

    #[test]
    fn stale_block_expires() {
        let mut t = InputTracker::new();
        for i in 0..3 {
            t.note_foreground(Some(true), i);
        }
        assert_eq!(t.blocked(100), Some("elevated"));
        assert_eq!(t.blocked(2 + BLOCK_TTL_MS), Some("elevated"));
        assert_eq!(t.blocked(3 + BLOCK_TTL_MS), None);
    }

    #[test]
    fn unset_monitor_is_filled_before_converting_absolute_coordinates() {
        use crate::keys::abs_from_norm;
        let virt = (0, 0, 3840, 1080);
        let mut mon = (0, 0, 0, 0);
        // 채우기 전에는 절대 좌표가 버려진다(옛 결함).
        assert_eq!(abs_from_norm(5_000, 5_000, mon, virt), None);
        let got = ensure_mon(&mut mon, || Some((1920, 0, 1920, 1080)));
        assert_eq!(got, (1920, 0, 1920, 1080));
        assert!(abs_from_norm(5_000, 5_000, got, virt).is_some());
        // 이미 알면 다시 묻지 않는다.
        let got = ensure_mon(&mut mon, || panic!("다시 읽으면 안 된다"));
        assert_eq!(got, (1920, 0, 1920, 1080));
        // 읽기에 실패하거나 0 크기를 주면 그대로 비어 있다.
        let mut empty = (0, 0, 0, 0);
        assert_eq!(ensure_mon(&mut empty, || None), (0, 0, 0, 0));
        assert_eq!(ensure_mon(&mut empty, || Some((0, 0, 0, 5))), (0, 0, 0, 0));
    }

    #[test]
    fn move_area_picks_monitor_or_virtual_desktop() {
        let virt = (-1920, 0, 3840, 1080);
        let mon = (0, 0, 1920, 1080);
        assert_eq!(move_area(mon, virt, true), mon);
        assert_eq!(move_area(mon, virt, false), virt);
        assert_eq!(
            move_area((0, 0, 0, 0), virt, true),
            virt,
            "모니터를 모르면 전체"
        );
    }

    #[test]
    fn confined_move_stays_inside_the_monitor() {
        // 왼쪽 모니터(음수 원점)를 보내는 중, 오른쪽으로 크게 밀어도 그 모니터 끝에서 멈춘다.
        let virt = (-1920, 0, 3840, 1080);
        let mon = (-1920, 0, 1920, 1080);
        let area = move_area(mon, virt, true);
        assert_eq!(offset_clamped((-10, 500), (200, 0), area), (-1, 500));
        assert_eq!(offset_clamped((-1915, 500), (-200, -900), area), (-1920, 0));
        // 가두지 않으면 지금처럼 이웃 모니터로 넘어간다.
        let free = move_area(mon, virt, false);
        assert_eq!(offset_clamped((-10, 500), (200, 0), free), (190, 500));
        // 경계: 마지막 픽셀(right-1, bottom-1)까지는 갈 수 있다.
        let m2 = (100, 50, 1920, 1080);
        assert_eq!(offset_clamped((2000, 1100), (500, 500), m2), (2019, 1129));
        assert_eq!(offset_clamped((101, 51), (-5, -5), m2), (100, 50));
    }

    #[test]
    fn confined_area_matches_phone_cursor_normalisation() {
        // 가둔 커서는 항상 normalize_cursor 범위 안(가장자리로 잘리지 않음)에 있다.
        let mon = (-1920, 0, 1920, 1080);
        let area = move_area(mon, (-1920, 0, 3840, 1080), true);
        for d in [(-5000, 0), (5000, 0), (0, -5000), (0, 5000)] {
            let (x, y) = offset_clamped((-500, 500), d, area);
            assert!(x >= mon.0 && x < mon.0 + mon.2 && y >= mon.1 && y < mon.1 + mon.3);
        }
    }

    #[test]
    fn minimized_or_missing_front_window_counts_as_stuck() {
        assert!(foreground_is_stuck(false, false));
        assert!(foreground_is_stuck(true, true));
        assert!(!foreground_is_stuck(true, false));
    }

    #[test]
    fn diag_line_tells_nothing_received_fine_or_blocked() {
        let mut d = InputDiag::new();
        assert!(d.line(0).contains("아직 없어요"));
        d.received(1_000);
        assert!(d.line(3_000).contains("막힌 기록 없음"));
        d.failed(
            "커서가 안 움직임",
            InputContext {
                cursor: None,
                window: Some(FrontWindow {
                    exe: Some("chrome.exe".into()),
                    class: None,
                    minimized: true,
                }),
            },
            2_000,
        );
        let line = d.line(5_000);
        assert!(line.contains("커서가 안 움직임") && line.contains("chrome.exe(내려감)"));
        d.unstick(false);
        d.elevated(Some(true));
        d.elevated(None);
        assert!(d.detail().contains("거절 1") && d.detail().contains("관리자"));
        d.injected(true);
        d.injected(false);
        assert!(d.ctx_due(0));
        d.context(
            InputContext {
                cursor: Some((10, 20)),
                window: None,
            },
            Some("Default".into()),
            100,
        );
        assert!(!d.ctx_due(150) && d.ctx_due(100 + CTX_GAP_MS));
        // 자가 진단에 싣는 최근 실패 기록: 잇단 같은 일은 한 줄, 관리자 권한 창이었는지 함께.
        let ctx = InputContext {
            cursor: None,
            window: None,
        };
        d.remember("x", ctx.clone(), 10_000);
        d.remember("x", ctx.clone(), 10_500);
        let (lines, admin) = d.history(20_000);
        assert_eq!(lines.len(), 2, "{lines:?}");
        assert!(admin && lines[1].starts_with("10초 전: x"), "{lines:?}");
        for i in 0..20u64 {
            d.remember("y", ctx.clone(), 30_000 + i * 3_000);
        }
        assert_eq!(d.history(100_000).0.len(), 8);
        let t = d.detail();
        assert!(t.contains("성공 1 · 실패 1") && t.contains("10,20") && t.contains("Default"));
        assert!(!cursor_arrived(None, (0, 0)));
        assert!(cursor_arrived(Some((10, 10)), (12, 8)));
        assert!(!cursor_arrived(Some((10, 10)), (100, 10)));
    }
}

#[cfg(test)]
mod reach_tests {
    use super::*;

    #[test]
    fn two_unreachable_moves_tell_the_phone_and_one_arrival_clears() {
        let mut t = InputTracker::new();
        t.note_reach(true, 10);
        assert_eq!(t.blocked(10), None);
        t.note_reach(true, 20);
        // 앞 창 권한을 못 읽어 `note_foreground(None)` 이 와도 유지된다.
        t.note_foreground(None, 30);
        assert_eq!(t.blocked(30), Some("elevated"));
        t.note_reach(false, 40);
        assert_eq!(t.blocked(40), None);
        t.note_security(Some("ahnlab"));
        t.note_reach(true, 50);
        assert_eq!(t.blocked(50), Some("ahnlab"));
    }
}
