//! 통합 입력 U1 — 가로채기 안전 껍데기의 **순수 로직**(운영체제 호출 없음, Linux에서도 단위 시험).
//!
//! 원칙(docs/연구개발-통합입력-전용창.md A.2): **가로채기는 임대(lease)다. 임대가 끝나면 아무도 아무것도 안 해도 입력은 노트북으로 돌아온다.**
//! 훅 콜백은 이 모듈의 [`HookCore`] 한 곳으로만 판정한다. 콜백 안에서는 블로킹·로그·네트워크를 하지 않고
//! 원자 변수 읽기와 `try_send`(가득 차면 버림/해제)만 한다. **키·글자 내용은 어디에도 남기지 않는다**(숫자 통계만).
//!
//! 시간은 호출한 쪽이 단조 시계(ms)로 넘긴다. 그래서 가짜 시계로 시험할 수 있다.

use std::sync::atomic::{AtomicU64, AtomicU8, Ordering};
use std::sync::Arc;

/// 임대 길이(ms). 갱신이 이 시간 안에 없으면 콜백이 스스로 통과 모드로 돌아간다.
pub const DEFAULT_LEASE_MS: u64 = 2000;
/// 갱신 주기(ms).
pub const RENEW_EVERY_MS: u64 = 250;
/// 연속 가로채기 상한(30분).
pub const DEFAULT_MAX_TOTAL_MS: u64 = 30 * 60 * 1000;
/// 입력 없이 이 시간이 지나면 해제(5분).
pub const DEFAULT_IDLE_MS: u64 = 5 * 60 * 1000;
/// 움직임 델타를 합쳐 보내는 최소 간격(ms).
pub const REL_MIN_GAP_MS: u64 = 4;

/// 가로채기가 끝난 이유. `Active`가 아니면 입력은 이미 노트북으로 돌아와 있다.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum EndReason {
    Active = 0,
    /// 호출한 쪽이 `release()`/Drop 으로 풀었다(사용자 해제·세션 끝·연결 끊김).
    Released = 1,
    /// 긴급 단축키.
    Emergency = 2,
    /// 임대 갱신이 끊겨 만료됐다.
    LeaseExpired = 3,
    /// 연속 시간 상한.
    MaxTime = 4,
    /// 입력 없는 시간 상한.
    Idle = 5,
    /// 훅 스레드가 멈췄다고 와치독이 판단했다.
    HookLost = 6,
    /// 앞 창이 관리자 권한(UIPI)이라 훅이 입력을 못 본다.
    Elevated = 7,
    /// 이벤트 채널이 가득 차서 키·버튼 이벤트를 잃을 뻔했다(안전하게 해제).
    Overflow = 8,
    /// 콜백 안에서 예기치 않은 오류가 났다.
    Fault = 9,
}

impl EndReason {
    fn from_u8(v: u8) -> EndReason {
        match v {
            0 => EndReason::Active,
            1 => EndReason::Released,
            2 => EndReason::Emergency,
            3 => EndReason::LeaseExpired,
            4 => EndReason::MaxTime,
            5 => EndReason::Idle,
            6 => EndReason::HookLost,
            7 => EndReason::Elevated,
            8 => EndReason::Overflow,
            _ => EndReason::Fault,
        }
    }

    /// 짧은 영어 코드(프로토콜 UNI_FOCUS/UNI_STOP 의 reason 에 쓴다).
    pub fn code(self) -> &'static str {
        match self {
            EndReason::Active => "active",
            EndReason::Released => "user",
            EndReason::Emergency => "emergency",
            EndReason::LeaseExpired => "lease",
            EndReason::MaxTime => "lease",
            EndReason::Idle => "lease",
            EndReason::HookLost | EndReason::Overflow | EndReason::Fault => "error",
            EndReason::Elevated => "error",
        }
    }
}

/// 가로채기 설정.
#[derive(Clone, Debug)]
pub struct GrabConfig {
    pub lease_ms: u64,
    pub max_total_ms: u64,
    pub idle_ms: u64,
    pub emergency: Chord,
}

impl Default for GrabConfig {
    fn default() -> Self {
        GrabConfig {
            lease_ms: DEFAULT_LEASE_MS,
            max_total_ms: DEFAULT_MAX_TOTAL_MS,
            idle_ms: DEFAULT_IDLE_MS,
            emergency: Chord::default(),
        }
    }
}

/// 긴급 단축키(기본 Ctrl+Alt+Shift+F12).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Chord {
    pub ctrl: bool,
    pub alt: bool,
    pub shift: bool,
    pub win: bool,
    pub vk: u16,
}

pub const VK_F12: u16 = 0x7B;

impl Default for Chord {
    fn default() -> Self {
        Chord {
            ctrl: true,
            alt: true,
            shift: true,
            win: false,
            vk: VK_F12,
        }
    }
}

impl Chord {
    /// 사람이 읽는 표기(폰·화면 안내용).
    pub fn label(&self) -> String {
        let mut s = String::new();
        if self.ctrl {
            s.push_str("Ctrl+");
        }
        if self.alt {
            s.push_str("Alt+");
        }
        if self.shift {
            s.push_str("Shift+");
        }
        if self.win {
            s.push_str("Win+");
        }
        if (0x70..=0x87).contains(&self.vk) {
            s.push_str(&format!("F{}", self.vk - 0x6F));
        } else {
            s.push_str(&format!("키 0x{:02X}", self.vk));
        }
        s
    }
}

// ───────────────────────── 임대 ─────────────────────────

/// 임대. 모든 필드가 원자 변수라 어느 스레드에서 만져도 막히지 않는다.
pub struct Lease {
    lease_ms: u64,
    max_total_ms: u64,
    idle_ms: u64,
    started_ms: u64,
    until_ms: AtomicU64,
    last_input_ms: AtomicU64,
    end: AtomicU8,
}

impl Lease {
    pub fn new(cfg: &GrabConfig, now_ms: u64) -> Lease {
        let l = Lease {
            lease_ms: cfg.lease_ms.max(250),
            max_total_ms: cfg.max_total_ms.max(1000),
            idle_ms: cfg.idle_ms.max(1000),
            started_ms: now_ms,
            until_ms: AtomicU64::new(0),
            last_input_ms: AtomicU64::new(now_ms),
            end: AtomicU8::new(EndReason::Active as u8),
        };
        l.until_ms.store(l.next_until(now_ms), Ordering::SeqCst);
        l
    }

    fn next_until(&self, now_ms: u64) -> u64 {
        let cap = self.started_ms.saturating_add(self.max_total_ms);
        now_ms.saturating_add(self.lease_ms).min(cap)
    }

    /// 임대를 늘린다. 이미 끝났거나, 상한·무입력 시간을 넘었으면 늘리지 않고(이유 기록) `false`.
    pub fn renew(&self, now_ms: u64) -> bool {
        if self.reason() != EndReason::Active {
            return false;
        }
        if now_ms >= self.started_ms.saturating_add(self.max_total_ms) {
            self.end(EndReason::MaxTime);
            return false;
        }
        if now_ms.saturating_sub(self.last_input_ms.load(Ordering::SeqCst)) >= self.idle_ms {
            self.end(EndReason::Idle);
            return false;
        }
        self.until_ms
            .store(self.next_until(now_ms), Ordering::SeqCst);
        true
    }

    /// 지금 가로채도 되는가. 콜백이 매 이벤트마다 부른다(원자 읽기만). 만료를 처음 본 순간 이유를 기록한다.
    pub fn is_active(&self, now_ms: u64) -> bool {
        if self.reason() != EndReason::Active {
            return false;
        }
        if now_ms > self.until_ms.load(Ordering::SeqCst) {
            // 상한 때문에 만료됐으면 그 이유를 남긴다.
            let why = if now_ms >= self.started_ms.saturating_add(self.max_total_ms) {
                EndReason::MaxTime
            } else {
                EndReason::LeaseExpired
            };
            self.end(why);
            return false;
        }
        if now_ms.saturating_sub(self.last_input_ms.load(Ordering::SeqCst)) >= self.idle_ms {
            self.end(EndReason::Idle);
            return false;
        }
        true
    }

    /// 입력이 있었음을 기록한다(무입력 해제 판단용).
    pub fn touch(&self, now_ms: u64) {
        self.last_input_ms.store(now_ms, Ordering::Relaxed);
    }

    /// 끝낸다(처음 이유만 남는다).
    pub fn end(&self, why: EndReason) {
        let _ = self.end.compare_exchange(
            EndReason::Active as u8,
            why as u8,
            Ordering::SeqCst,
            Ordering::SeqCst,
        );
    }

    pub fn reason(&self) -> EndReason {
        EndReason::from_u8(self.end.load(Ordering::SeqCst))
    }
}

// ───────────────────────── 이벤트 ─────────────────────────

/// 훅 스레드가 위로 올리는 이벤트. 키·글자 내용은 코드값뿐이고 어디에도 기록하지 않는다.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum GrabEvent {
    /// 마우스 상대 이동(앵커 기준 델타를 합친 값).
    MouseRel { dx: i32, dy: i32 },
    /// 버튼 `l`·`r`·`m`.
    Button { b: char, down: bool },
    /// 휠(노치, 위로 = 양수).
    Wheel { notches: i32, horizontal: bool },
    /// 키(가상 키 코드·스캔 코드). `repeat`는 눌린 채 자동 반복.
    Key {
        vk: u16,
        scan: u16,
        down: bool,
        repeat: bool,
    },
    /// 긴급 단축키가 눌렸다(곧 `Ended{Emergency}`가 온다).
    EmergencyHotkey,
    /// 가로채기가 끝났다. 폰에는 아래 눌린 채인 키·버튼을 모두 떼라고 알려야 한다.
    /// 노트북에는 아무것도 하지 않는다(노트북은 그 눌림을 받은 적이 없다).
    Ended {
        reason: EndReason,
        pending_keys: Vec<u16>,
        pending_buttons: Vec<char>,
    },
}

/// 콜백이 이벤트를 내보내는 곳. `false`면 못 보냈다(가득 참). 절대 막히면 안 된다.
pub trait Sink {
    fn offer(&mut self, ev: GrabEvent) -> bool;
}

// ───────────────────────── 눌린 키 정리 ─────────────────────────

#[derive(Clone, Copy, Default, Debug, PartialEq, Eq)]
struct Bits256([u64; 4]);

impl Bits256 {
    fn has(&self, i: u16) -> bool {
        let i = (i & 0xFF) as usize;
        self.0[i / 64] >> (i % 64) & 1 == 1
    }
    fn set(&mut self, i: u16) {
        let i = (i & 0xFF) as usize;
        self.0[i / 64] |= 1 << (i % 64);
    }
    fn clear(&mut self, i: u16) {
        let i = (i & 0xFF) as usize;
        self.0[i / 64] &= !(1u64 << (i % 64));
    }
    fn list(&self) -> Vec<u16> {
        (0u16..256).filter(|&i| self.has(i)).collect()
    }
}

/// 시작 시점에 눌려 있던 키(가상 키 코드 목록)로 만든 집합.
pub fn bits_from_keys(keys: &[u16]) -> [u64; 4] {
    let mut b = Bits256::default();
    for &k in keys {
        b.set(k);
    }
    b.0
}

const M_LSHIFT: u16 = 1;
const M_RSHIFT: u16 = 2;
const M_LCTRL: u16 = 4;
const M_RCTRL: u16 = 8;
const M_LALT: u16 = 16;
const M_RALT: u16 = 32;
const M_LWIN: u16 = 64;
const M_RWIN: u16 = 128;

fn mod_bit(vk: u16) -> u16 {
    match vk {
        0xA0 | 0x10 => M_LSHIFT,
        0xA1 => M_RSHIFT,
        0xA2 | 0x11 => M_LCTRL,
        0xA3 => M_RCTRL,
        0xA4 | 0x12 => M_LALT,
        0xA5 => M_RALT,
        0x5B => M_LWIN,
        0x5C => M_RWIN,
        _ => 0,
    }
}

/// 키 판정 결과.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum KeyVerdict {
    /// 그대로 노트북에 통과.
    Pass,
    /// 노트북에서 삼키되 폰에도 보내지 않는다(임대가 끝난 뒤 이미 삼킨 키의 뗌 등).
    Swallow,
    /// 삼키고 폰으로 보낸다.
    Forward { down: bool, repeat: bool },
    /// 긴급 단축키(삼킨다).
    Emergency,
}

/// 키 눌림 짝 맞추기 + 긴급 조합 감지(modifier 를 콜백 안에서 직접 추적).
pub struct KeyTracker {
    chord: Chord,
    mods: u16,
    held_at_start: Bits256,
    swallowed: Bits256,
}

impl KeyTracker {
    pub fn new(chord: Chord, held_at_start: [u64; 4]) -> KeyTracker {
        let held = Bits256(held_at_start);
        let mut mods = 0;
        for k in held.list() {
            mods |= mod_bit(k);
        }
        KeyTracker {
            chord,
            mods,
            held_at_start: held,
            swallowed: Bits256::default(),
        }
    }

    fn chord_active(&self, vk: u16) -> bool {
        // 요구한 modifier 는 모두 눌려 있어야 한다(추가로 더 눌려 있어도 긴급키는 동작한다).
        let c = &self.chord;
        vk == c.vk
            && (!c.ctrl || self.mods & (M_LCTRL | M_RCTRL) != 0)
            && (!c.alt || self.mods & (M_LALT | M_RALT) != 0)
            && (!c.shift || self.mods & (M_LSHIFT | M_RSHIFT) != 0)
            && (!c.win || self.mods & (M_LWIN | M_RWIN) != 0)
    }

    /// `injected`: 다른 프로그램(우리 포함)이 SendInput 으로 넣은 이벤트 — 항상 통과, 추적 안 함.
    /// `active`: 임대가 살아 있는가.
    pub fn on_key(&mut self, vk: u16, down: bool, injected: bool, active: bool) -> KeyVerdict {
        if injected {
            return KeyVerdict::Pass;
        }
        // modifier 추적은 임대와 상관없이 항상(긴급키 판정이 정확하도록).
        let mb = mod_bit(vk);
        if mb != 0 {
            if down {
                self.mods |= mb;
            } else {
                self.mods &= !mb;
            }
        }
        if !down {
            if self.swallowed.has(vk) {
                self.swallowed.clear(vk);
                return if active {
                    KeyVerdict::Forward {
                        down: false,
                        repeat: false,
                    }
                } else {
                    KeyVerdict::Swallow
                };
            }
            self.held_at_start.clear(vk);
            return KeyVerdict::Pass;
        }
        if !active {
            // 임대가 끝난 뒤의 눌림은 통과. 이미 삼킨 키의 자동 반복이 여기로 오면 짝을 풀어 뗌도 통과시킨다(키가 굳는 것 방지).
            self.swallowed.clear(vk);
            return KeyVerdict::Pass;
        }
        if self.held_at_start.has(vk) {
            return KeyVerdict::Pass; // 시작 전에 이미 눌려 있던 키의 반복
        }
        if self.chord_active(vk) {
            // 긴급키 자신과, 그 순간 눌려 있던 modifier 는 삼킨 상태로 기록한다(뗌도 삼킨다).
            self.swallowed.set(vk);
            return KeyVerdict::Emergency;
        }
        let repeat = self.swallowed.has(vk);
        self.swallowed.set(vk);
        KeyVerdict::Forward { down: true, repeat }
    }

    /// 삼킨 채 아직 안 뗀 키(폰에 뗌을 보내야 한다).
    pub fn pending(&self) -> Vec<u16> {
        self.swallowed.list()
    }
}

// ───────────────────────── 마우스 ─────────────────────────

/// 마우스 단추 번호.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Btn {
    L = 0,
    R = 1,
    M = 2,
    X1 = 3,
    X2 = 4,
}

impl Btn {
    fn ch(self) -> Option<char> {
        match self {
            Btn::L => Some('l'),
            Btn::R => Some('r'),
            Btn::M => Some('m'),
            _ => None,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum MouseVerdict {
    Pass,
    Swallow,
    Rel { dx: i32, dy: i32 },
    Button { b: Btn, down: bool },
    Wheel { notches: i32, horizontal: bool },
}

pub struct MouseTracker {
    anchor: (i32, i32),
    held_at_start: u8,
    swallowed: u8,
    wheel_v: i32,
    wheel_h: i32,
}

impl MouseTracker {
    /// `held_at_start`: 시작 때 눌려 있던 단추 비트(L=1,R=2,M=4,X1=8,X2=16).
    pub fn new(anchor: (i32, i32), held_at_start: u8) -> MouseTracker {
        MouseTracker {
            anchor,
            held_at_start,
            swallowed: 0,
            wheel_v: 0,
            wheel_h: 0,
        }
    }

    pub fn on_move(&mut self, pt: (i32, i32), injected: bool, active: bool) -> MouseVerdict {
        if injected || !active {
            return MouseVerdict::Pass;
        }
        let dx = pt.0.saturating_sub(self.anchor.0);
        let dy = pt.1.saturating_sub(self.anchor.1);
        if dx == 0 && dy == 0 {
            return MouseVerdict::Swallow;
        }
        MouseVerdict::Rel { dx, dy }
    }

    pub fn on_button(&mut self, b: Btn, down: bool, injected: bool, active: bool) -> MouseVerdict {
        if injected {
            return MouseVerdict::Pass;
        }
        let bit = 1u8 << (b as u8);
        if down {
            if !active {
                self.swallowed &= !bit; // 짝을 풀어 뗌도 통과
                return MouseVerdict::Pass;
            }
            if self.held_at_start & bit != 0 {
                return MouseVerdict::Pass;
            }
            self.swallowed |= bit;
            MouseVerdict::Button { b, down: true }
        } else {
            if self.swallowed & bit != 0 {
                self.swallowed &= !bit;
                return if active {
                    MouseVerdict::Button { b, down: false }
                } else {
                    MouseVerdict::Swallow
                };
            }
            self.held_at_start &= !bit;
            MouseVerdict::Pass
        }
    }

    /// `delta`: 휠 원시값(노치 = 120, 고해상도 휠은 더 작게 온다).
    pub fn on_wheel(
        &mut self,
        delta: i32,
        horizontal: bool,
        injected: bool,
        active: bool,
    ) -> MouseVerdict {
        if injected || !active {
            return MouseVerdict::Pass;
        }
        let acc = if horizontal {
            &mut self.wheel_h
        } else {
            &mut self.wheel_v
        };
        *acc += delta;
        let notches = *acc / 120;
        *acc -= notches * 120;
        if notches == 0 {
            MouseVerdict::Swallow
        } else {
            MouseVerdict::Wheel {
                notches,
                horizontal,
            }
        }
    }

    pub fn pending(&self) -> Vec<char> {
        [Btn::L, Btn::R, Btn::M]
            .iter()
            .filter(|b| self.swallowed & (1 << (**b as u8)) != 0)
            .filter_map(|b| b.ch())
            .collect()
    }
}

// ───────────────────────── 콜백 판정 한 곳 ─────────────────────────

/// 훅 콜백이 부르는 전체 판정. 반환값 `true` = 이 이벤트를 삼킨다.
pub struct HookCore<S: Sink> {
    lease: Arc<Lease>,
    keys: KeyTracker,
    mouse: MouseTracker,
    sink: S,
    acc: (i32, i32),
    last_rel_ms: u64,
    /// 콜백이 이벤트를 못 보내 버린 횟수(숫자 통계).
    pub dropped: u64,
}

impl<S: Sink> HookCore<S> {
    pub fn new(
        lease: Arc<Lease>,
        chord: Chord,
        anchor: (i32, i32),
        held_keys: [u64; 4],
        held_buttons: u8,
        sink: S,
    ) -> HookCore<S> {
        HookCore {
            lease,
            keys: KeyTracker::new(chord, held_keys),
            mouse: MouseTracker::new(anchor, held_buttons),
            sink,
            acc: (0, 0),
            last_rel_ms: 0,
            dropped: 0,
        }
    }

    fn flush_rel(&mut self, now: u64) {
        if self.acc == (0, 0) {
            return;
        }
        let ev = GrabEvent::MouseRel {
            dx: self.acc.0,
            dy: self.acc.1,
        };
        if self.sink.offer(ev) {
            self.acc = (0, 0);
            self.last_rel_ms = now;
        } else {
            self.dropped += 1; // 델타는 쌓아 두고 다음에 다시 시도(움직임은 잃지 않는다)
        }
    }

    /// 키·버튼·휠은 잃으면 폰 상태가 어긋난다 → 못 보내면 안전하게 해제한다.
    fn offer_must(&mut self, now: u64, ev: GrabEvent) {
        self.flush_rel(now);
        if !self.sink.offer(ev) {
            self.dropped += 1;
            self.lease.end(EndReason::Overflow);
        }
    }

    pub fn on_key(&mut self, now: u64, vk: u16, scan: u16, down: bool, injected: bool) -> bool {
        let active = self.lease.is_active(now);
        match self.keys.on_key(vk, down, injected, active) {
            KeyVerdict::Pass => false,
            KeyVerdict::Swallow => true,
            KeyVerdict::Emergency => {
                self.lease.end(EndReason::Emergency);
                let _ = self.sink.offer(GrabEvent::EmergencyHotkey);
                true
            }
            KeyVerdict::Forward { down, repeat } => {
                self.lease.touch(now);
                self.offer_must(
                    now,
                    GrabEvent::Key {
                        vk,
                        scan,
                        down,
                        repeat,
                    },
                );
                true
            }
        }
    }

    pub fn on_mouse_move(&mut self, now: u64, pt: (i32, i32), injected: bool) -> bool {
        let active = self.lease.is_active(now);
        match self.mouse.on_move(pt, injected, active) {
            MouseVerdict::Rel { dx, dy } => {
                self.lease.touch(now);
                self.acc.0 = self.acc.0.saturating_add(dx);
                self.acc.1 = self.acc.1.saturating_add(dy);
                if now.saturating_sub(self.last_rel_ms) >= REL_MIN_GAP_MS {
                    self.flush_rel(now);
                }
                true
            }
            MouseVerdict::Swallow => true,
            _ => false,
        }
    }

    pub fn on_mouse_button(&mut self, now: u64, b: Btn, down: bool, injected: bool) -> bool {
        let active = self.lease.is_active(now);
        match self.mouse.on_button(b, down, injected, active) {
            MouseVerdict::Pass => false,
            MouseVerdict::Swallow => true,
            MouseVerdict::Button { b, down } => {
                self.lease.touch(now);
                if let Some(c) = b.ch() {
                    self.offer_must(now, GrabEvent::Button { b: c, down });
                }
                true // X 단추는 삼키기만(뒤로 가기 등이 노트북에 먹지 않게)
            }
            _ => false,
        }
    }

    pub fn on_wheel(&mut self, now: u64, delta: i32, horizontal: bool, injected: bool) -> bool {
        let active = self.lease.is_active(now);
        match self.mouse.on_wheel(delta, horizontal, injected, active) {
            MouseVerdict::Pass => false,
            MouseVerdict::Wheel {
                notches,
                horizontal,
            } => {
                self.lease.touch(now);
                self.offer_must(
                    now,
                    GrabEvent::Wheel {
                        notches,
                        horizontal,
                    },
                );
                true
            }
            _ => true,
        }
    }

    /// 타이머가 부른다(남은 움직임 델타 내보내기).
    pub fn flush(&mut self, now: u64) {
        if self.lease.reason() == EndReason::Active {
            self.flush_rel(now);
        }
    }

    pub fn lease(&self) -> &Arc<Lease> {
        &self.lease
    }

    /// 끝낼 때: 눌린 채인 키·버튼(폰에 뗌을 보낼 목록).
    pub fn pending(&self) -> (Vec<u16>, Vec<char>) {
        (self.keys.pending(), self.mouse.pending())
    }

    pub fn sink_mut(&mut self) -> &mut S {
        &mut self.sink
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct VecSink {
        v: Vec<GrabEvent>,
        full: bool,
    }
    impl Sink for VecSink {
        fn offer(&mut self, ev: GrabEvent) -> bool {
            if self.full {
                return false;
            }
            self.v.push(ev);
            true
        }
    }

    fn core(now: u64) -> HookCore<VecSink> {
        let lease = Arc::new(Lease::new(&GrabConfig::default(), now));
        HookCore::new(
            lease,
            Chord::default(),
            (100, 100),
            [0; 4],
            0,
            VecSink::default(),
        )
    }

    const A: u16 = 0x41;
    const SHIFT: u16 = 0xA0;
    const CTRL: u16 = 0xA2;
    const ALT: u16 = 0xA4;

    // ── 임대 ──
    #[test]
    fn lease_expires_without_renew_and_callback_passes_through() {
        let mut c = core(1000);
        assert!(c.on_key(1500, A, 0, true, false)); // 임대 안: 삼킴
        assert!(!c.on_key(3001, A, 0, true, false)); // 2초 뒤: 통과
        assert_eq!(c.lease().reason(), EndReason::LeaseExpired);
        assert!(!c.on_mouse_move(3002, (150, 150), false));
        assert!(!c.on_wheel(3002, 120, false, false));
    }

    #[test]
    fn renew_extends_but_never_beyond_max_total() {
        let cfg = GrabConfig {
            max_total_ms: 5000,
            ..GrabConfig::default()
        };
        let l = Lease::new(&cfg, 0);
        let mut t = 0;
        while t + RENEW_EVERY_MS < 5000 {
            t += RENEW_EVERY_MS;
            assert!(l.renew(t));
        }
        // 상한 직전까지 갱신해도 임대는 상한(5000)을 넘지 않는다
        assert!(l.is_active(5000));
        assert!(!l.is_active(5001));
        assert_eq!(l.reason(), EndReason::MaxTime);
        assert!(!l.renew(5100));
    }

    #[test]
    fn idle_limit_ends_lease() {
        let cfg = GrabConfig {
            idle_ms: 3000,
            ..GrabConfig::default()
        };
        let l = Lease::new(&cfg, 0);
        assert!(l.renew(1000));
        assert!(l.renew(2000));
        assert!(!l.renew(3000)); // 입력이 한 번도 없었다
        assert_eq!(l.reason(), EndReason::Idle);
        let l = Lease::new(&cfg, 0);
        l.touch(2500);
        assert!(l.renew(3000));
    }

    #[test]
    fn first_end_reason_wins() {
        let l = Lease::new(&GrabConfig::default(), 0);
        l.end(EndReason::Emergency);
        l.end(EndReason::Released);
        assert_eq!(l.reason(), EndReason::Emergency);
        assert!(!l.renew(10));
        assert!(!l.is_active(10));
    }

    // ── 긴급 단축키 ──
    #[test]
    fn emergency_only_on_full_chord() {
        let mut c = core(0);
        assert!(c.on_key(1, CTRL, 0, true, false));
        assert!(c.on_key(2, ALT, 0, true, false));
        // 일부만 눌렀을 땐 F12 도 그냥 폰으로
        assert!(c.on_key(3, VK_F12, 0, true, false));
        assert_eq!(c.lease().reason(), EndReason::Active);
        assert!(c.on_key(4, VK_F12, 0, false, false));
        assert!(c.on_key(5, SHIFT, 0, true, false));
        // 이제 전부
        assert!(c.on_key(6, VK_F12, 0, true, false));
        assert_eq!(c.lease().reason(), EndReason::Emergency);
        // 이후 모든 입력은 통과
        assert!(!c.on_key(7, A, 0, true, false));
        assert!(!c.on_mouse_move(7, (200, 200), false));
    }

    #[test]
    fn emergency_works_when_modifiers_pressed_in_any_order_and_repressed() {
        let mut c = core(0);
        for vk in [SHIFT, CTRL, ALT] {
            c.on_key(1, vk, 0, true, false);
        }
        c.on_key(2, SHIFT, 0, false, false); // 하나 뗐다
        c.on_key(3, VK_F12, 0, true, false);
        assert_eq!(c.lease().reason(), EndReason::Active);
        c.on_key(4, VK_F12, 0, false, false);
        c.on_key(5, SHIFT, 0, true, false); // 다시 누름
        assert!(c.on_key(6, VK_F12, 0, true, false));
        assert_eq!(c.lease().reason(), EndReason::Emergency);
    }

    #[test]
    fn emergency_key_is_not_forwarded_to_phone_and_its_release_is_eaten() {
        let mut c = core(0);
        for vk in [CTRL, ALT, SHIFT] {
            c.on_key(1, vk, 0, true, false);
        }
        assert!(c.on_key(2, VK_F12, 0, true, false));
        let keys: Vec<_> = c
            .sink_mut()
            .v
            .iter()
            .filter(|e| matches!(e, GrabEvent::Key { vk, .. } if *vk == VK_F12))
            .collect();
        assert!(keys.is_empty(), "긴급키가 폰으로 새면 안 된다");
        assert!(c.sink_mut().v.contains(&GrabEvent::EmergencyHotkey));
        // F12 뗌은 삼킨다(노트북은 눌림을 본 적이 없다), 그 뒤 일반 키는 통과
        assert!(c.on_key(3, VK_F12, 0, false, false));
        assert!(!c.on_key(4, A, 0, true, false));
    }

    #[test]
    fn emergency_works_even_if_modifiers_were_held_before_start() {
        let lease = Arc::new(Lease::new(&GrabConfig::default(), 0));
        let held = bits_from_keys(&[CTRL, ALT, SHIFT]);
        let mut c = HookCore::new(lease, Chord::default(), (0, 0), held, 0, VecSink::default());
        assert!(c.on_key(1, VK_F12, 0, true, false));
        assert_eq!(c.lease().reason(), EndReason::Emergency);
        // 시작 전에 눌려 있던 modifier 의 뗌은 통과(노트북에서 눌림이 풀리게)
        assert!(!c.on_key(2, CTRL, 0, false, false));
    }

    // ── 눌린 키 정리 ──
    #[test]
    fn swallowed_down_gets_up_forwarded_and_swallowed() {
        let mut c = core(0);
        assert!(c.on_key(1, A, 30, true, false));
        assert!(c.on_key(2, A, 30, true, false)); // 자동 반복
        assert!(c.on_key(3, A, 30, false, false));
        let v = &c.sink_mut().v;
        assert_eq!(
            v[0],
            GrabEvent::Key {
                vk: A,
                scan: 30,
                down: true,
                repeat: false
            }
        );
        assert!(matches!(v[1], GrabEvent::Key { repeat: true, .. }));
        assert!(matches!(v[2], GrabEvent::Key { down: false, .. }));
    }

    #[test]
    fn key_held_before_start_passes_its_release_and_repeats() {
        let lease = Arc::new(Lease::new(&GrabConfig::default(), 0));
        let held = bits_from_keys(&[SHIFT]);
        let mut c = HookCore::new(lease, Chord::default(), (0, 0), held, 0, VecSink::default());
        assert!(!c.on_key(1, SHIFT, 0, true, false)); // 반복
        assert!(!c.on_key(2, SHIFT, 0, false, false)); // 뗌은 통과
        assert!(c.sink_mut().v.is_empty());
        // 뗀 뒤 다시 누르면 이제는 삼킨다
        assert!(c.on_key(3, SHIFT, 0, true, false));
    }

    #[test]
    fn release_with_keys_still_down_reports_pending_and_laptop_sees_nothing() {
        let mut c = core(0);
        c.on_key(1, A, 0, true, false);
        c.on_key(1, SHIFT, 0, true, false);
        c.lease().end(EndReason::Released);
        let (keys, buttons) = c.pending();
        assert_eq!(keys, vec![A, SHIFT]);
        assert!(buttons.is_empty());
        // 사용자가 손을 뗄 때 그 뗌은 삼킨다(노트북은 눌림을 받은 적이 없음)
        assert!(c.on_key(2, A, 0, false, false));
        assert!(c.on_key(2, SHIFT, 0, false, false));
        // 한 번 삼킨 뒤에는 짝이 풀려 다음 뗌은 통과
        assert!(!c.on_key(3, A, 0, false, false));
    }

    #[test]
    fn swallowed_key_repeat_after_end_cannot_stick_on_laptop() {
        let mut c = core(0);
        assert!(c.on_key(1, A, 0, true, false));
        assert!(!c.on_key(5000, A, 0, true, false)); // 임대 만료 후 반복 → 통과(노트북이 눌림을 봄)
        assert!(!c.on_key(5001, A, 0, false, false)); // 그러므로 뗌도 통과해야 안 굳는다
    }

    #[test]
    fn injected_events_always_pass_and_are_not_tracked() {
        let mut c = core(0);
        assert!(!c.on_key(1, A, 0, true, true));
        assert!(!c.on_mouse_move(1, (500, 500), true));
        assert!(!c.on_mouse_button(1, Btn::L, true, true));
        assert!(!c.on_wheel(1, 120, false, true));
        assert!(c.sink_mut().v.is_empty());
        // 주입된 modifier 는 긴급 조합에 안 센다
        for vk in [CTRL, ALT, SHIFT] {
            c.on_key(1, vk, 0, true, true);
        }
        c.on_key(2, VK_F12, 0, true, false);
        assert_eq!(c.lease().reason(), EndReason::Active);
    }

    // ── 마우스 ──
    #[test]
    fn mouse_moves_are_delta_from_anchor_and_coalesced() {
        let mut c = core(0);
        assert!(c.on_mouse_move(10, (103, 98), false)); // 첫 이벤트 즉시
        assert!(c.on_mouse_move(11, (105, 100), false)); // 4ms 안: 쌓기
        assert!(c.on_mouse_move(12, (101, 100), false));
        c.flush(20);
        let v = c.sink_mut().v.clone();
        assert_eq!(v[0], GrabEvent::MouseRel { dx: 3, dy: -2 });
        assert_eq!(v[1], GrabEvent::MouseRel { dx: 6, dy: 0 });
        assert_eq!(v.len(), 2);
        // 앵커와 같은 위치는 삼키기만
        assert!(c.on_mouse_move(30, (100, 100), false));
        assert_eq!(c.sink_mut().v.len(), 2);
    }

    #[test]
    fn button_pairs_and_pending_buttons() {
        let mut c = core(0);
        assert!(c.on_mouse_button(1, Btn::L, true, false));
        assert!(c.on_mouse_button(2, Btn::X1, true, false)); // 삼키기만
        let (_, pend) = c.pending();
        assert_eq!(pend, vec!['l']);
        assert!(c.on_mouse_button(3, Btn::L, false, false));
        assert_eq!(c.sink_mut().v.len(), 2);
        assert!(!c.on_mouse_button(4, Btn::R, false, false)); // 짝 없는 뗌은 통과
    }

    #[test]
    fn button_held_before_start_passes_through() {
        let lease = Arc::new(Lease::new(&GrabConfig::default(), 0));
        let mut c = HookCore::new(
            lease,
            Chord::default(),
            (0, 0),
            [0; 4],
            1,
            VecSink::default(),
        );
        assert!(!c.on_mouse_button(1, Btn::L, true, false));
        assert!(!c.on_mouse_button(2, Btn::L, false, false));
        assert!(c.on_mouse_button(3, Btn::L, true, false));
    }

    #[test]
    fn button_down_swallowed_then_lease_ends_up_is_eaten_once() {
        let mut c = core(0);
        assert!(c.on_mouse_button(1, Btn::L, true, false));
        assert!(c.on_mouse_button(9000, Btn::L, false, false)); // 만료 후 뗌: 삼킴(노트북은 눌림 모름)
        assert!(!c.on_mouse_button(9001, Btn::L, false, false));
    }

    #[test]
    fn hi_res_wheel_accumulates_to_notches() {
        let mut c = core(0);
        assert!(c.on_wheel(1, 40, false, false));
        assert!(c.on_wheel(2, 40, false, false));
        assert!(c.sink_mut().v.is_empty());
        assert!(c.on_wheel(3, 40, false, false));
        assert_eq!(
            c.sink_mut().v[0],
            GrabEvent::Wheel {
                notches: 1,
                horizontal: false
            }
        );
        assert!(c.on_wheel(4, -240, true, false));
        assert_eq!(
            c.sink_mut().v[1],
            GrabEvent::Wheel {
                notches: -2,
                horizontal: true
            }
        );
    }

    // ── 채널 포화 ──
    #[test]
    fn full_channel_never_blocks_and_ends_lease_on_key_loss() {
        let mut c = core(0);
        c.sink_mut().full = true;
        let t0 = std::time::Instant::now();
        for i in 0..1_000_000u64 {
            c.on_mouse_move(i / 1000, (101 + (i % 7) as i32, 100), false);
        }
        assert!(t0.elapsed().as_secs() < 5);
        assert!(c.dropped > 0);
        assert_eq!(c.lease().reason(), EndReason::Active); // 움직임은 잃지 않고 쌓는다
        c.on_key(2000, A, 0, true, false); // 키는 잃을 수 없다 → 안전하게 해제
        assert_eq!(c.lease().reason(), EndReason::Overflow);
        assert!(!c.on_key(2001, A, 0, true, false));
    }

    #[test]
    fn million_events_with_healthy_sink_stay_fast() {
        let mut c = core(0);
        let t0 = std::time::Instant::now();
        for i in 0..1_000_000u64 {
            c.on_mouse_move(i, (100 + (i % 3) as i32 + 1, 100), false);
            if i % 1000 == 0 {
                c.lease().renew(i);
            }
            c.sink_mut().v.clear();
        }
        assert!(t0.elapsed().as_secs() < 5);
    }

    #[test]
    fn chord_label() {
        assert_eq!(Chord::default().label(), "Ctrl+Alt+Shift+F12");
    }

    #[test]
    fn end_reason_codes_are_protocol_words() {
        for r in [
            EndReason::Released,
            EndReason::Emergency,
            EndReason::LeaseExpired,
            EndReason::HookLost,
        ] {
            assert!(["user", "emergency", "lease", "error"].contains(&r.code()));
        }
    }
}
