use super::*;
use std::time::{Duration, Instant};

#[derive(Default)]
struct Sent(Mutex<Vec<Value>>, AtomicBool, Mutex<Vec<Value>>);

impl Sink for Sent {
    fn send_ctl(&self, d: &str, t: MsgType, m: Message) -> bool {
        if self.1.load(Ordering::SeqCst) {
            return false;
        }
        assert_eq!(d, "p1");
        assert!(matches!(t, MsgType::VoiceState | MsgType::VoicePic));
        if let Message::Other(_, v) = m {
            let to = if t == MsgType::VoicePic {
                &self.2
            } else {
                &self.0
            };
            lock(to).push(v);
        }
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}

/// 가짜 노트북. 시간은 `sleep`으로만 흐른다.
struct World {
    now: u64,
    /// 탐색기에서 고른 파일, 화면 지문(없으면 못 읽는다).
    picked: Vec<&'static str>,
    screen: Option<u64>,
    gate: Gate,
    /// 맨 앞이 0번.
    wins: Vec<Win>,
    front_ok: bool,
    /// (이 시각에, 이 창이 앞에 뜬다 / 제목·주소가 바뀐다).
    due: Vec<(u64, Win, String)>,
    addr: String,
    apps: Vec<App>,
    items: Vec<Item>,
    /// 번호를 붙일 것들이 `items`와 다를 때(이름 없는 것까지).
    marks: Vec<Item>,
    /// `mark_items`를 이만큼 부르고 나면 목록이 이것으로 바뀐다.
    marks_then: Option<(u32, Vec<Item>)>,
    /// 화면에 띄운 번호표.
    shown: Option<Vec<R>>,
    /// 기억한 것과 같은 것이라고 답하나.
    same_mark: bool,
    /// 네모마다 칠해진 색(없으면 흰색).
    paint: Vec<(R, [u8; 3])>,
    /// 화면에 보이는 글자(줄마다 낱말), 못 읽는 까닭, 눌린 뒤 이 글자로 바뀐다.
    text: Vec<Vec<(String, R)>>,
    /// 둘째부터의 읽는 방법이 읽는 것(비면 첫째와 같다).
    again: Vec<Vec<(String, R)>>,
    no_ocr: Option<OcrFail>,
    links: Vec<Item>,
    links_at: u64,
    /// (이 시각부터) 링크가 이것으로 바뀐다(늦게 끼는 광고).
    links_then: Option<(u64, Vec<Item>)>,
    /// 링크의 (번호, 가는 주소, 바깥 이름표)와 화면 자리.
    infos: Vec<(u64, &'static str, &'static str)>,
    spots: Vec<(u64, (i32, i32))>,
    /// 커서가 지나간 (때, 자리)와 누를 때의 자리.
    moves: Vec<(u64, (i32, i32))>,
    pressed_at: Vec<(u64, (i32, i32))>,
    /// 이 번호를 누르면 주소가 바뀐다.
    goes: Option<(u64, String)>,
    /// 화면 전체를 덮었나, 'f'를 받기 시작하는 때.
    full: Option<bool>,
    player_at: u64,
    /// 최저가 찾기가 읽을 페이지와 남긴 기록.
    tree: Option<PageTree>,
    record: String,
    tabs: Vec<&'static str>,
    sound: bool,
    ext: Vec<(i64, String)>,
    focus: Focus,
    vol: (u8, bool),
    bright: Option<u8>,
    launch_ms: Option<u64>,
    press: Acted,
    refuse_focus: bool,
    place: Place,
    class: &'static str,
    in_page: bool,
    toggle: Option<bool>,
    admin: Option<u64>,
    /// 페이지로 커서를 옮길 수 있나.
    page_focus: bool,
    /// 페이지가 커서를 안 받는 횟수(막 열렸을 때).
    page_late: u32,
    /// 다음에 앞 창을 확인할 때 한 번 하는 일.
    on_gate: Option<Box<dyn FnOnce() + Send>>,
    cursor: (i32, i32),
    seek: Acted,
    screens: usize,
    under: Option<Pointer>,
    /// 새 창 단축키를 누르면 뜨는 창.
    fresh: Option<Win>,
    /// 글을 적기 바로 전에 이 창이 앞을 가로챈다(몇 번째 `focus` 물음 뒤에).
    steal: Option<(u32, Win)>,
    /// 이 이름의 단추를 누르면 이 창이 뜬다.
    opens: Option<Win>,
    owner: (u64, u64),
    panic: bool,
    linked: bool,
    log: Vec<String>,
}

struct Fake(Mutex<World>);

fn win(id: u64, title: &str, exe: &str) -> Win {
    Win {
        id,
        title: title.into(),
        exe: exe.into(),
        minimized: false,
    }
}

fn app(name: &str, exe: &str) -> App {
    App {
        name: name.into(),
        id: format!("id:{name}"),
        exe: exe.into(),
    }
}

fn item(key: u64, name: &str, role: Role, rect: R) -> Item {
    Item {
        key,
        name: name.into(),
        role,
        rect,
        visible: true,
        enabled: true,
    }
}

impl Fake {
    fn new() -> Arc<Fake> {
        Arc::new(Fake(Mutex::new(World {
            now: 10_000,
            picked: Vec::new(),
            screen: None,
            gate: Gate::Free,
            wins: vec![win(1, "새 탭 - Chrome", "chrome.exe")],
            front_ok: true,
            due: Vec::new(),
            addr: String::new(),
            apps: vec![
                app("메모장", "notepad.exe"),
                app("Google Chrome", "chrome.exe"),
                app("한글 2022", ""),
                app("한글 2022 사전", ""),
            ],
            items: Vec::new(),
            marks: Vec::new(),
            marks_then: None,
            shown: None,
            same_mark: true,
            paint: Vec::new(),
            text: Vec::new(),
            again: Vec::new(),
            no_ocr: None,
            links: Vec::new(),
            links_at: 0,
            links_then: None,
            infos: Vec::new(),
            spots: Vec::new(),
            moves: Vec::new(),
            pressed_at: Vec::new(),
            goes: None,
            full: None,
            player_at: 0,
            tree: None,
            record: String::new(),
            tabs: vec!["고양이 - YouTube", "강아지 - YouTube", "NAVER"],
            ext: Vec::new(),
            sound: false,
            focus: Focus::Edit,
            vol: (30, false),
            bright: Some(50),
            launch_ms: Some(600),
            press: Acted::Done,
            refuse_focus: false,
            place: Place::Page,
            class: "",
            in_page: true,
            toggle: None,
            admin: None,
            page_focus: false,
            page_late: 0,
            on_gate: None,
            cursor: (100, 100),
            seek: Acted::Failed,
            screens: 1,
            under: None,
            fresh: None,
            steal: None,
            opens: None,
            owner: (0, 0),
            panic: false,
            linked: true,
            log: Vec::new(),
        })))
    }
    fn w(&self) -> MutexGuard<'_, World> {
        lock(&self.0)
    }
    fn log(&self, s: String) -> bool {
        self.w().log.push(s);
        true
    }
    fn did(&self) -> Vec<String> {
        std::mem::take(&mut self.w().log)
    }
}

impl VoiceOs for Fake {
    fn supported(&self) -> bool {
        true
    }
    fn now_ms(&self) -> u64 {
        self.w().now
    }
    fn sleep(&self, ms: u64) {
        let mut w = self.w();
        w.now += ms;
        let now = w.now;
        while let Some(i) = w.due.iter().position(|d| d.0 <= now) {
            let (_, n, a) = w.due.remove(i);
            w.wins.retain(|x| x.id != n.id);
            w.wins.insert(0, n);
            w.addr = a;
            w.front_ok = true;
        }
        drop(w);
        std::thread::yield_now();
    }
    fn gate(&self) -> Gate {
        let f = self.w().on_gate.take();
        if let Some(f) = f {
            f();
        }
        self.w().gate
    }
    fn front(&self) -> Option<Win> {
        let w = self.w();
        w.wins
            .first()
            .filter(|x| w.front_ok && w.gate != Gate::Own && !x.minimized)
            .cloned()
    }
    fn windows(&self) -> Vec<Win> {
        self.w().wins.clone()
    }
    fn sound_playing(&self) -> bool {
        self.w().sound
    }
    fn is_browser(&self, exe: &str) -> bool {
        exe == "chrome.exe"
    }
    fn address(&self, _win: u64) -> Option<String> {
        Some(self.w().addr.clone())
    }
    fn open_url(&self, url: &str) -> bool {
        self.log(format!("url {url}"));
        let mut w = self.w();
        if let Some(ms) = w.launch_ms {
            let at = w.now + ms;
            let shown = url.trim_start_matches("https://").to_string();
            w.due.push((
                at,
                win(1, &format!("{shown} - Chrome"), "chrome.exe"),
                shown,
            ));
        }
        true
    }
    fn apps(&self) -> Vec<App> {
        self.w().apps.clone()
    }
    fn launch(&self, app: &App) -> bool {
        self.log(format!("launch {}", app.name));
        let mut w = self.w();
        if let Some(ms) = w.launch_ms {
            let at = w.now + ms;
            w.due
                .push((at, win(50, &app.name, &app.exe), String::new()));
        }
        true
    }
    fn open_place(&self, t: &'static str) -> bool {
        self.log(format!("place {t}"));
        let mut w = self.w();
        let at = w.now + 200;
        w.due
            .push((at, win(60, "폴더", "explorer.exe"), String::new()));
        true
    }
    fn focus_window(&self, id: u64) -> bool {
        let mut w = self.w();
        if w.refuse_focus {
            return false;
        }
        if let Some(i) = w.wins.iter().position(|x| x.id == id) {
            let mut x = w.wins.remove(i);
            x.minimized = false;
            w.wins.insert(0, x);
            w.front_ok = true;
            w.gate = Gate::Free;
            w.log.push(format!("focus {id}"));
        }
        true
    }
    fn admin_window(&self, id: u64) -> bool {
        self.w().admin == Some(id)
    }
    fn close_window(&self, id: u64) -> bool {
        if self.admin_window(id) {
            return false;
        }
        self.w().wins.retain(|x| x.id != id);
        self.log(format!("close {id}"))
    }
    fn small_windows(&self) -> Vec<(u64, bool)> {
        vec![(1, false), (9, true)]
    }
    fn arrange(&self, id: u64, how: Arrange) -> Acted {
        self.log(format!("{how:?} {id}"));
        Acted::Done
    }
    fn monitor_count(&self) -> usize {
        self.w().screens
    }
    fn show_desktop(&self) -> bool {
        self.log("desktop".into())
    }
    fn tabs(&self, win: u64) -> Vec<Item> {
        let w = self.w();
        w.tabs
            .iter()
            .zip(win * 100..)
            .map(|(t, k)| item(k, t, Role::Other, (0, 0, 9, 9)))
            .collect()
    }
    fn items(&self, _win: u64) -> Vec<Item> {
        self.w().items.clone()
    }
    fn mark_items(&self, _win: u64) -> (Vec<Item>, Option<bool>) {
        let mut w = self.w();
        if let Some((n, v)) = w.marks_then.take() {
            if n == 0 {
                w.marks = v;
            } else {
                w.marks_then = Some((n - 1, v));
            }
        }
        (w.marks.clone(), Some(true))
    }
    fn keep_marks(&self, _keys: &[u64]) {}
    fn same_mark(&self, _old: u64, _new: u64) -> bool {
        self.w().same_mark
    }
    fn show_marks(&self, _win: u64, r: &[R]) -> bool {
        self.w().shown = Some(r.to_vec());
        true
    }
    fn hide_marks(&self) -> bool {
        self.w().shown.take().is_some()
    }
    fn sample(&self, rects: &[R]) -> Option<Vec<Vec<[u8; 3]>>> {
        let w = self.w();
        assert!(w.shown.is_none(), "번호표가 떠 있는데 색을 읽었다");
        let of = |r: &R| w.paint.iter().find(|p| p.0 == *r).map_or([255; 3], |p| p.1);
        Some(rects.iter().map(|r| vec![of(r); 100]).collect())
    }
    fn crops(&self, rects: &[R], size: usize) -> Option<Vec<Vec<u8>>> {
        assert!(self.w().shown.is_none(), "번호표가 떠 있는데 그림을 읽었다");
        Some(rects.iter().map(|_| vec![128; size * size * 3]).collect())
    }
    fn screen_text(
        &self,
        _win: u64,
        page: bool,
        pass: u8,
    ) -> Result<Vec<Vec<(String, R)>>, OcrFail> {
        let w = self.w();
        assert!(w.shown.is_none(), "번호표가 떠 있는데 글자를 읽었다");
        // 브라우저만 페이지 본문으로 좁혀 읽는다.
        assert!(!page || w.wins[0].exe == "chrome.exe");
        let lines = if pass > 0 && !w.again.is_empty() {
            &w.again
        } else {
            &w.text
        };
        w.no_ocr.map_or_else(|| Ok(lines.clone()), Err)
    }
    fn window_rect(&self, _win: u64) -> Option<R> {
        Some((0, 0, 1000, 800))
    }
    fn click_point(&self, _win: u64, x: i32, y: i32) -> bool {
        assert_eq!(self.w().cursor, (x, y), "커서가 닿기 전에 눌렀다");
        self.log(format!("click {x},{y}"))
    }
    fn page_links(&self, _win: u64) -> Vec<Item> {
        let w = self.w();
        if let Some((_, v)) = w.links_then.as_ref().filter(|t| w.now >= t.0) {
            return v.clone();
        }
        if w.now >= w.links_at {
            w.links.clone()
        } else {
            Vec::new()
        }
    }
    fn page_tree(&self, _win: u64) -> Option<PageTree> {
        self.w().tree.clone()
    }
    fn price_record(&self, text: &str) -> Option<String> {
        self.w().record = text.to_string();
        None
    }
    fn spot(&self, key: u64) -> Option<(i32, i32)> {
        self.w().spots.iter().find(|x| x.0 == key).map(|x| x.1)
    }
    fn link_info(&self, key: u64) -> Option<(String, String)> {
        let w = self.w();
        let x = w.infos.iter().find(|x| x.0 == key)?;
        Some((x.1.to_string(), x.2.to_string()))
    }
    fn fills_screen(&self, _win: u64) -> Option<bool> {
        self.w().full
    }
    fn press(&self, key: u64) -> Acted {
        self.log(format!("press {key}"));
        let mut w = self.w();
        let at = (w.now, w.cursor);
        w.pressed_at.push(at);
        if let Some((_, to)) = w.goes.take_if(|g| g.0 == key) {
            w.addr = to;
            w.player_at = w.now + 1_500;
        }
        if let Some(n) = w.opens.take() {
            w.wins.insert(0, n);
        }
        w.press
    }
    fn in_page(&self, _key: u64) -> bool {
        self.w().in_page
    }
    fn toggled(&self, _key: u64) -> Option<bool> {
        self.w().toggle
    }
    fn pointer(&self) -> Option<Pointer> {
        self.w().under.clone()
    }
    fn mouse(&self, b: Mouse, n: u8, _at: &Pointer) -> bool {
        self.log(format!("mouse {b:?} {n}"))
    }
    fn focus_page(&self, win: u64) -> bool {
        if !self.w().page_focus {
            return false;
        }
        if self.w().page_late > 0 {
            self.w().page_late -= 1;
            return false;
        }
        self.w().place = Place::Page;
        self.log(format!("page {win}"))
    }
    fn wheel_lines(&self, win: u64, n: i32) -> bool {
        self.log(format!("lines {win} {n}"))
    }
    fn cursor_at(&self) -> Option<(i32, i32)> {
        Some(self.w().cursor)
    }
    fn cursor_to(&self, x: i32, y: i32) -> Option<(i32, i32)> {
        let to = (x.clamp(0, 1919), y.clamp(0, 1079));
        let mut w = self.w();
        w.cursor = to;
        let at = w.now;
        w.moves.push((at, to));
        Some(to)
    }
    fn main_screen(&self) -> Option<(i32, i32)> {
        Some((1920, 1080))
    }
    fn media_seek(&self, d: i32) -> Acted {
        self.log(format!("seek {d}"));
        self.w().seek
    }
    fn screen_off(&self) -> bool {
        self.log("screen off".into())
    }
    fn cpu(&self) -> Option<u8> {
        Some(12)
    }
    fn memory(&self) -> Option<(u64, u64)> {
        Some((4 << 30, 16 << 30))
    }
    fn disk(&self) -> Option<(String, u64, u64)> {
        Some(("C:".into(), 100 << 30, 400 << 30))
    }
    fn uptime_s(&self) -> Option<u64> {
        Some(3_900)
    }
    fn os_name(&self) -> Option<String> {
        None
    }
    fn local_ip(&self) -> Option<String> {
        Some("192.168.0.7".into())
    }
    fn place(&self) -> Place {
        self.w().place
    }
    fn class(&self, _win: u64) -> String {
        self.w().class.into()
    }
    fn belongs(&self, win: u64, parent: u64) -> bool {
        self.w().owner == (win, parent)
    }
    fn ext_tabs(&self) -> Vec<(i64, String)> {
        self.w().ext.clone()
    }
    fn ext_select(&self, id: i64) -> bool {
        self.log(format!("ext {id}"))
    }
    fn focus(&self) -> Focus {
        let mut w = self.w();
        if let Some((n, x)) = w.steal.take() {
            if n == 0 {
                w.wins.insert(0, x);
            } else {
                w.steal = Some((n - 1, x));
            }
        }
        w.focus
    }
    fn chord(&self, keys: &[u16]) -> bool {
        self.log(format!("keys {keys:x?}"));
        let mut w = self.w();
        if keys == [u16::from(b'F')] && w.now >= w.player_at {
            w.full = w.full.map(|f| !f);
        }
        if keys.last() == Some(&u16::from(b'C')) {
            w.toggle = w.toggle.map(|t| !t);
        }
        if keys.contains(&u16::from(b'N')) || keys.contains(&u16::from(b'P')) {
            if let Some(n) = w.fresh.take() {
                w.wins.insert(0, n);
            }
        }
        if keys == [CTRL, u16::from(b'L')] {
            w.place = Place::Bar;
        }
        true
    }
    fn type_text(&self, t: &str) -> bool {
        self.log(format!("type {t}"))
    }
    fn wheel(&self, _win: Option<u64>, n: i32) -> bool {
        self.log(format!("wheel {n}"))
    }
    fn media(&self, m: Media) -> Acted {
        self.log(format!("{m:?}"));
        Acted::Sent
    }
    fn volume(&self) -> Option<(u8, bool)> {
        Some(self.w().vol)
    }
    fn set_volume(&self, l: Option<u8>, m: Option<bool>) -> bool {
        let mut w = self.w();
        w.vol = (l.unwrap_or(w.vol.0), m.unwrap_or(w.vol.1));
        true
    }
    fn brightness(&self) -> Option<u8> {
        self.w().bright
    }
    fn set_brightness(&self, l: u8) -> bool {
        self.w().bright = Some(l);
        true
    }
    fn lock_screen(&self) -> bool {
        self.w().gate = Gate::Locked;
        true
    }
    fn sleep_now(&self) -> bool {
        self.log("sleep".into())
    }
    fn screenshot(&self) -> Option<String> {
        Some("사진".into())
    }
    fn study_shot(&self) -> Option<String> {
        Some("사진 > 공부".into())
    }
    fn selected_files(&self, _win: u64) -> Option<Vec<std::path::PathBuf>> {
        Some(self.w().picked.iter().map(Into::into).collect())
    }
    fn screen_mark(&self) -> Option<u64> {
        self.w().screen
    }
    fn power_off(&self, restart: bool, s: u32) -> bool {
        self.log(format!("power {restart} {s}"))
    }
    fn power_abort(&self) -> bool {
        self.log("abort".into())
    }
    fn battery(&self) -> Option<(u8, bool)> {
        Some((80, true))
    }
    fn clock(&self) -> Option<(u8, u8)> {
        Some((15, 5))
    }
    fn network(&self) -> Option<(String, bool)> {
        assert!(!self.w().panic, "시험용 고장");
        Some(("집".into(), true))
    }
}

struct Rig {
    os: Arc<Fake>,
    out: Arc<Sent>,
    svc: Arc<VoiceService>,
}

fn rig() -> Rig {
    let (os, out) = (Fake::new(), Arc::new(Sent::default()));
    let l = os.clone();
    let linked: Linked = Box::new(move |_| l.w().linked);
    let svc = VoiceService::with_times(
        os.clone(),
        out.clone(),
        true,
        linked,
        Duration::from_secs(4),
        Duration::from_millis(600), // 예약의 1분
    );
    Rig { os, out, svc }
}

impl Rig {
    fn idle(&self) {
        let t = Instant::now();
        while self.svc.busy() {
            assert!(t.elapsed() < Duration::from_secs(20), "끝나지 않음");
            std::thread::sleep(Duration::from_millis(1));
        }
    }
    /// 보내고 끝까지 기다려 답을 모은다.
    fn run(&self, steps: Value) -> Vec<Value> {
        self.os.w().now += 1_000; // 속도 제한과 상관없게
        self.svc.handle("p1", &json!({"id": "a1", "steps": steps}));
        // 마지막 답은 running 을 비운 바로 뒤에 나간다.
        let t = Instant::now();
        loop {
            self.idle();
            let ended = lock(&self.out.0).last().is_some_and(|v| v["st"] != "ok");
            if ended {
                return std::mem::take(&mut *lock(&self.out.0));
            }
            assert!(t.elapsed() < Duration::from_secs(20), "답이 없음");
            std::thread::sleep(Duration::from_millis(1));
        }
    }
}

fn last(v: &[Value]) -> (&str, u64, &str) {
    let x = v.last().unwrap();
    (
        x["st"].as_str().unwrap(),
        x["i"].as_u64().unwrap(),
        x["msg"].as_str().unwrap_or(""),
    )
}

/// 둘째 일(글 적기)에서 멈춘 말.
fn stopped(why: &str) -> String {
    format!("2번째 일(글 적기)에서 멈췄어요. {why}")
}

fn step(v: Value) -> Option<Op> {
    parse_step(&v)
}

#[test]
fn parser_is_a_closed_list_with_limits() {
    let run = |steps: Value| parse(&json!({"id": "a1", "steps": steps}));
    assert!(run(json!([{"op": "lock"}])).is_ok());
    // 하나라도 이상하면 전부 거절.
    for bad in [
        json!([]),
        json!([{"op": "lock"}, {"op": "shell", "s": "dir"}]),
        json!([{"op": "open"}]),
        json!([{"op": "open", "s": "  "}]),
        json!([{"op": "open", "s": "a\nb"}]),
        json!([{"op": "open", "s": 3}]),
        json!([{"op": "open", "s": "가".repeat(501)}]),
        json!([{"op": "tab_n", "n": 0}]),
        json!([{"op": "tab_n", "n": 21}]),
        json!([{"op": "tab_n"}]),
        json!([{"op": "tab_n", "n": 1.5}]),
        json!([{"op": "key", "s": "f4"}]),
        json!([{"op": "key", "s": "enter", "n": 21}]),
        json!([{"op": "vol", "s": "set"}]),
        json!([{"op": "vol", "s": "set", "n": 101}]),
        json!([{"op": "search_on", "s": "유튜브"}]),
        json!([{"op": "search_on", "s": "유튜브\n"}]),
        json!([{"op": "url", "s": "file:///c:/x"}]),
        json!([{"op": "url", "s": "javascript:alert(1)"}]),
        json!([{"op": "url", "s": "https://a@b.com/"}]),
        json!([{"op": "url", "s": "calc"}]),
        json!([{"op": "url", "s": "naver.com"}]),
        json!([{"op": "back", "n": 2}]),
        json!([{"op": "lock", "s": "x"}]),
        json!([{"op": "lock", "x": 1}]),
        json!([{"op": "type", "s": "가\n나"}]),
        json!([{"op": "type", "s": "가\u{202E}나"}]),
        json!([{"op": "media", "s": "eject"}]),
        json!([{"op": "info", "s": "files"}]),
        json!([{"op": "OPEN", "s": "구글"}]),
        json!(["lock"]),
        json!(vec![json!({"op": "lock"}); 9]),
    ] {
        assert_eq!(run(bad.clone()), Err("a1".into()), "{bad}");
    }
    assert!(run(json!(vec![json!({"op": "lock"}); 8])).is_ok());
    for id in ["", "A1", "a-1", &"a".repeat(33)] {
        let v = json!({"id": id, "steps": [{"op": "lock"}]});
        assert_eq!(parse(&v), Err(String::new()), "{id}");
    }
    let big = json!({"id": "a1", "steps": vec![json!({"op": "type", "s": "가".repeat(400)}); 4]});
    assert_eq!(parse(&big), Err("a1".into()), "4KB 넘음");
    assert_eq!(
        parse(&json!({"id": "a1", "cancel": true})),
        Ok(Req::Cancel { id: "a1".into() })
    );
}

#[test]
fn parser_understands_every_op_in_the_spec() {
    for (op, s) in [
        ("open", "x"),
        ("url", "https://naver.com/"),
        ("search", "x"),
        ("search_on", "유튜브\nx"),
        ("tab_new", ""),
        ("tab_close", ""),
        ("tab_reopen", ""),
        ("tab_next", ""),
        ("tab_prev", ""),
        ("tab_last", ""),
        ("tab_n", ""),
        ("tab_go", "x"),
        ("back", ""),
        ("forward", ""),
        ("reload", ""),
        ("fullscreen", ""),
        ("find", "x"),
        ("win_go", "x"),
        ("win_close", ""),
        ("win_min", ""),
        ("win_max", "x"),
        ("win_left", ""),
        ("win_right", ""),
        ("win_next", ""),
        ("desktop", ""),
        ("win_other_mon", ""),
        ("click", "x"),
        ("click_n", ""),
        ("type", "x"),
        ("lock", ""),
        ("sleep", ""),
        ("screenshot", ""),
        ("shutdown", ""),
        ("restart", ""),
    ] {
        let mut v = json!({"op": op});
        if NUM_OPS.contains(&format!(" {op} ")) {
            v["n"] = 2.into();
        }
        if !s.is_empty() {
            v["s"] = s.into();
        }
        assert!(step(v).is_some(), "{op}");
    }
    for (op, all) in [
        (
            "key",
            "enter esc tab space backspace delete up down left right home end",
        ),
        ("edit", "copy paste cut undo redo all save print bold"),
        ("scroll", "up down top bottom"),
        ("zoom", "in out reset"),
        ("media", "playpause play pause next prev stop seekf seekb"),
        ("vol", "up down mute unmute set"),
        ("bright", "up down set"),
        ("info", "battery time wifi window"),
    ] {
        for s in all.split(' ') {
            let mut v = json!({"op": op, "s": s});
            if s == "set" {
                v["n"] = 3.into();
            }
            assert!(step(v).is_some(), "{op} {s}");
        }
    }
}

#[test]
fn open_google_then_search_goes_straight_to_the_results() {
    let r = rig();
    let v = r.run(json!([{"op": "open", "s": "구글"}, {"op": "search", "s": "유튜브"}]));
    assert_eq!(
        r.os.did(),
        ["url https://www.google.com/search?q=%EC%9C%A0%ED%8A%9C%EB%B8%8C"]
    );
    assert_eq!(v.len(), 3);
    assert_eq!(v[0], json!({"id": "a1", "i": 0, "st": "ok"}));
    assert_eq!(v[1]["msg"], "구글에서 검색했어요.");
    assert_eq!(
        v[2],
        json!({"id": "a1", "i": 1, "st": "done", "msg": v[1]["msg"]})
    );
}

#[test]
fn search_uses_the_site_in_front_or_google() {
    let r = rig();
    r.os.w().addr = "youtube.com/watch?v=1".into();
    r.run(json!([{"op": "search", "s": "고양이"}]));
    assert!(r.os.did()[0].starts_with("url https://www.youtube.com/results?search_query="));
    r.os.w().wins[0] = win(2, "메모", "notepad.exe");
    r.run(json!([{"op": "search", "s": "a"}]));
    assert_eq!(r.os.did(), ["url https://www.google.com/search?q=a"]);
    r.run(json!([{"op": "search_on", "s": "쿠팡\n휴지"}]));
    assert!(r.os.did()[0].starts_with("url https://www.coupang.com/np/search?q="));
    // 모르는 곳은 이름과 함께 구글로.
    r.run(json!([{"op": "search_on", "s": "zzqq\na"}]));
    assert_eq!(r.os.did(), ["url https://www.google.com/search?q=zzqq%20a"]);
}

#[test]
fn says_done_only_when_the_page_was_seen() {
    let r = rig();
    r.os.w().launch_ms = None;
    r.os.w().tabs.clear(); // 열린 네이버 탭이 있으면 새로 열지 않는다
    let v = r.run(json!([{"op": "open", "s": "네이버"}]));
    assert_eq!(v[0]["msg"], "네이버 열어 달라고 보냈어요.");
    assert_eq!(last(&v).0, "done");
    // 확인 못 한 창에는 이어서 적거나 누르지 않는다.
    r.os.did();
    let v = r.run(json!([{"op": "open", "s": "네이버"}, {"op": "type", "s": "비밀"}]));
    assert_eq!(last(&v), ("fail", 1, stopped(NOT_READY).as_str()));
    assert_eq!(r.os.did(), ["url https://www.naver.com/"]);
}

#[test]
fn an_app_is_waited_for_before_typing() {
    let r = rig();
    let v = r.run(json!([{"op": "open", "s": "메모장"}, {"op": "type", "s": "안녕"}, {"op": "key", "s": "enter"}]));
    assert_eq!(r.os.did(), ["launch 메모장", "type 안녕", "keys [d]"]);
    assert_eq!(v[0]["msg"], "프로그램을 열었어요.");
    assert_eq!(v[1]["msg"], "글을 적어 달라고 보냈어요.");
    assert_eq!((last(&v).0, last(&v).1), ("done", 2));
    // 이미 떠 있으면 새로 열지 않고 앞으로.
    r.os.w().wins.insert(0, win(9, "딴 창", "x.exe"));
    let v = r.run(json!([{"op": "open", "s": "메모장"}]));
    assert_eq!(r.os.did(), ["focus 50"]);
    assert_eq!(v[0]["msg"], "이미 열려 있어서 앞으로 가져왔어요.");
}

#[test]
fn folders_settings_and_unknown_names() {
    let r = rig();
    r.run(json!([{"op": "open", "s": "다운로드 폴더"}]));
    assert_eq!(r.os.did(), ["place shell:Downloads"]);
    r.run(json!([{"op": "open", "s": "블루투스"}]));
    assert_eq!(r.os.did(), ["place ms-settings:bluetooth"]);
    let v = r.run(json!([{"op": "open", "s": "cmd /c calc"}, {"op": "lock"}]));
    assert_eq!(last(&v).0, "fail");
    assert_eq!(last(&v).1, 0, "실패하면 거기서 멈춘다");
    assert!(r.os.did().is_empty());
    assert_ne!(r.os.w().gate, Gate::Locked);
}

#[test]
fn ties_become_choices_and_click_n_picks_one() {
    let r = rig();
    let v = r.run(json!([{"op": "open", "s": "한글"}]));
    let e = v.last().unwrap();
    assert_eq!(e["st"], "fail");
    assert_eq!(e["choices"], json!(["한글 2022", "한글 2022 사전"]));
    let v = r.run(json!([{"op": "click_n", "n": 3}]));
    assert_eq!(last(&v), ("fail", 0, "고를 것은 2개예요."));
    r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(r.os.did(), ["launch 한글 2022"]);
}

#[test]
fn tabs_by_number_and_by_name() {
    let r = rig();
    r.run(json!([{"op": "tab_go", "s": "고양이"}]));
    assert_eq!(r.os.did(), ["press 100"]);
    let v = r.run(json!([{"op": "tab_go", "s": "유튜브"}]));
    assert_eq!(v.last().unwrap()["choices"].as_array().unwrap().len(), 2);
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert_eq!(r.os.did(), ["press 101"]);
    r.run(json!([{"op": "tab_n", "n": 3}]));
    assert_eq!(r.os.did(), ["keys [11, 33]"]);
    let v = r.run(json!([{"op": "tab_n", "n": 9}]));
    assert_eq!(last(&v).0, "fail");
    // UIA 로 못 찾으면 확장이 아는 탭.
    r.os.w().ext = vec![(7, "강의실".into())];
    r.run(json!([{"op": "tab_go", "s": "강의실"}]));
    assert_eq!(r.os.did(), ["ext 7"]);
}

#[test]
fn tab_keys_go_to_the_browser_even_if_another_program_is_in_front() {
    let r = rig();
    r.os.w().wins.insert(0, win(9, "그림판", "mspaint.exe"));
    r.run(json!([{"op": "tab_close", "n": 2}]));
    assert_eq!(r.os.did(), ["focus 1", "keys [11, 57]", "keys [11, 57]"]);
    r.os.w().wins = vec![win(9, "그림판", "mspaint.exe")];
    let v = r.run(json!([{"op": "tab_new"}]));
    assert_eq!(last(&v), ("fail", 0, "열린 브라우저가 없어요."));
    // 윈도가 앞으로 가져오기를 막으면 다른 창에 키를 보내지 않는다.
    {
        let mut w = r.os.w();
        w.wins = vec![win(9, "그림판", "mspaint.exe"), win(1, "a", "chrome.exe")];
        w.refuse_focus = true;
    }
    assert_eq!(last(&r.run(json!([{"op": "tab_new"}]))).0, "fail");
    assert!(r.os.did().is_empty());
}

#[test]
fn click_by_name_with_choices_and_window_change() {
    let r = rig();
    r.os.w().items = vec![
        item(1, "로그인", Role::Other, (0, 0, 100, 20)),
        item(2, "로그인", Role::Other, (10, 2, 90, 18)), // 단추 안의 같은 글자
        item(3, "구독", Role::Other, (0, 100, 50, 120)),
        item(4, "구독", Role::Other, (0, 200, 50, 220)),
        Item {
            visible: false,
            ..item(5, "맨 아래 약관", Role::Link, (0, 9000, 50, 9020))
        },
    ];
    let v = r.run(json!([{"op": "click", "s": "로그인 버튼"}]));
    assert_eq!(r.os.did(), ["press 1"]);
    assert_eq!(v[0]["msg"], "눌렀어요.");
    r.run(json!([{"op": "click", "s": "약관"}]));
    assert_eq!(r.os.did(), ["press 5"]);
    let v = r.run(json!([{"op": "click", "s": "구독"}]));
    assert_eq!(v.last().unwrap()["choices"], json!(["구독", "구독"]));
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert_eq!(r.os.did(), ["press 4"]);
    // 고르는 사이에 앞 창이 바뀌면 누르지 않는다.
    r.run(json!([{"op": "click", "s": "구독"}]));
    r.os.w().wins.insert(0, win(9, "딴 창", "x.exe"));
    let v = r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(last(&v).0, "fail");
    assert!(r.os.did().is_empty());
    // 다른 명령을 하면 목록은 잊는다.
    let v = r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(last(&v), ("fail", 0, "몇 번째인지 고를 목록이 없어요."));
}

#[test]
fn first_result_waits_for_the_page_and_follows_headings() {
    let r = rig();
    {
        let mut w = r.os.w();
        let l = |k, n: &str, y| item(k, n, Role::Link, (100, y, 600, y + 30));
        w.links = vec![
            item(1, "이미지", Role::Link, (0, 0, 60, 20)),
            l(2, "첫 결과 제목 example.com", 100),
            item(0, "첫 결과 제목", Role::Heading, (100, 105, 400, 125)),
            l(3, "둘째 결과", 300),
            item(0, "둘째 결과", Role::Heading, (100, 305, 400, 325)),
        ];
        w.links_at = 14_000;
    }
    let v = r.run(json!([
        {"op": "open", "s": "구글"},
        {"op": "search", "s": "a"},
        {"op": "click_n", "n": 2}
    ]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    assert_eq!(r.os.did()[1], "press 3");
    // 제목도 줄 맞춘 링크도 없으면 짐작하지 않는다.
    r.os.w().links.truncate(1);
    let v = r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(last(&v).0, "fail");
    assert!(r.os.did().is_empty());
}

#[test]
fn lined_up_long_links_stand_in_for_headings() {
    let mut v: Vec<Item> = (0..4)
        .map(|i| {
            let y = 100 + i * 80;
            item(
                i as u64,
                "아주 긴 검색 결과의 제목 글자",
                Role::Link,
                (200, y, 700, y + 24),
            )
        })
        .collect();
    v.insert(
        0,
        item(
            9,
            "왼쪽 메뉴에 있는 긴 이름의 링크",
            Role::Link,
            (10, 90, 150, 110),
        ),
    );
    assert_eq!(main_links(&v), [1, 2, 3, 4]);
    assert!(main_links(&v[..3]).is_empty());
}

#[test]
fn passwords_terminals_and_own_window_are_refused() {
    let r = rig();
    r.os.w().focus = Focus::Password;
    let say = json!([{"op": "type", "s": "abc"}]);
    assert!(last(&r.run(say.clone())).2.contains("비밀번호"));
    assert!(last(&r.run(json!([{"op": "edit", "s": "paste"}])))
        .2
        .contains("비밀번호"));
    r.os.w().focus = Focus::Unknown;
    assert_eq!(last(&r.run(say.clone())).0, "fail");
    r.os.w().focus = Focus::Edit;
    r.os.w().wins[0] = win(3, "PowerShell", "windowsterminal.exe");
    for s in [
        say.clone(),
        json!([{"op": "key", "s": "enter"}]),
        json!([{"op": "edit", "s": "paste"}]),
        json!([{"op": "find", "s": "x"}]),
    ] {
        assert_eq!(last(&r.run(s)), ("fail", 0, SHELL));
    }
    r.os.w().gate = Gate::Own;
    assert_eq!(last(&r.run(say)), ("fail", 0, OWN));
    assert_eq!(
        last(&r.run(json!([{"op": "click", "s": "승인"}]))),
        ("fail", 0, OWN)
    );
    assert!(r.os.did().is_empty());
}

#[test]
fn nothing_happens_when_locked_or_admin() {
    let r = rig();
    let all = json!([{"op": "open", "s": "구글"}]);
    r.os.w().gate = Gate::Locked;
    assert_eq!(last(&r.run(all.clone())).0, "locked");
    for g in [Gate::Admin, Gate::Security] {
        r.os.w().gate = g;
        assert_eq!(last(&r.run(all.clone())).0, "fail");
        assert_eq!(last(&r.run(json!([{"op": "vol", "s": "mute"}]))).0, "fail");
    }
    assert!(r.os.did().is_empty());
    // 끄기·잠자기는 앞 창과 상관없어 관리자 창이 앞에 있어도 한다. 보안 프로그램 창이면 안 한다.
    r.os.w().gate = Gate::Admin;
    for op in ["shutdown", "restart", "sleep"] {
        assert_eq!(last(&r.run(json!([{"op": op}]))).0, "done", "{op}");
    }
    r.os.did();
    r.os.w().gate = Gate::Security;
    assert_eq!(last(&r.run(json!([{"op": "shutdown"}]))).0, "fail");
    assert!(r.os.did().is_empty());
    // 잠근 다음 단계는 하지 않는다.
    r.os.w().gate = Gate::Free;
    let v = r.run(json!([{"op": "lock"}, {"op": "type", "s": "a"}]));
    assert_eq!(v[0]["msg"], "화면을 잠갔어요.");
    assert_eq!((last(&v).0, last(&v).1), ("locked", 1));
}

#[test]
fn off_bad_busy_rate_and_cancel() {
    let r = rig();
    r.svc.set_enabled(false);
    assert_eq!(last(&r.run(json!([{"op": "lock"}]))).0, "off");
    r.svc.set_enabled(true);
    assert_eq!(last(&r.run(json!([{"op": "nope"}]))).0, "bad");
    // 새 창을 기다리는 동안 다른 요청은 busy, 취소하면 멈춘다.
    r.os.w().launch_ms = None;
    let body =
        |id: &str| json!({"id": id, "steps": [{"op": "open", "s": "메모장"}, {"op": "lock"}]});
    r.svc.handle("p1", &body("r1"));
    r.svc.handle("p1", &json!({"id": "r1", "cancel": true}));
    r.idle();
    std::thread::sleep(Duration::from_millis(20));
    let v = std::mem::take(&mut *lock(&r.out.0));
    assert!(
        v.iter().any(|x| x["id"] == "r1" && x["st"] == "cancelled"),
        "{v:?}"
    );
    assert_ne!(r.os.w().gate, Gate::Locked);
    // 한 번에 하나.
    lock(&r.svc.inner.st).running = Some(Running {
        id: "zz".into(),
        gen: 0,
        device: "p1".into(),
        cancel: Arc::default(),
        beat: Instant::now(),
    });
    r.svc.handle("p1", &body("r2"));
    assert_eq!(last(&lock(&r.out.0)).0, "busy");
    lock(&r.svc.inner.st).running = None;
    // 1초에 넷.
    r.os.w().now += 2_000;
    let now = r.os.w().now;
    lock(&r.svc.inner.st).recent = VecDeque::from(vec![now; RATE]);
    r.svc.handle("p1", &body("r3"));
    assert_eq!(last(&lock(&r.out.0)).0, "busy");
}

#[test]
fn shutdown_waits_ten_seconds_and_cancel_undoes_it() {
    let r = rig();
    let v = r.run(json!([{"op": "shutdown"}]));
    assert_eq!(v[0]["msg"], "10초 뒤에 꺼요. '취소'라고 하면 멈춰요.");
    r.svc.handle("p1", &json!({"id": "c1", "cancel": true}));
    assert_eq!(r.os.did(), ["power false 10", "abort"]);
    assert_eq!(last(&lock(&r.out.0)), ("cancelled", 0, "멈췄어요."));
    r.svc.handle("p1", &json!({"id": "c2", "cancel": true}));
    assert_eq!(last(&lock(&r.out.0)).2, "멈출 것이 없어요.");
    // 스위치를 꺼도 멈춘다.
    r.run_quiet(json!([{"op": "restart"}]));
    r.svc.set_enabled(false);
    assert_eq!(r.os.did(), ["power true 10", "abort"]);
}

impl Rig {
    fn run_quiet(&self, steps: Value) {
        lock(&self.out.0).clear();
        self.run(steps);
    }
}

#[test]
fn sleep_happens_after_the_answer() {
    let r = rig();
    let v = r.run(json!([{"op": "sleep"}]));
    assert_eq!(last(&v).0, "done");
    r.idle();
    assert_eq!(r.os.did(), ["sleep"]);
}

#[test]
fn sound_brightness_info_and_windows() {
    let r = rig();
    let msg = |s: Value| r.run(s)[0]["msg"].as_str().unwrap().to_string();
    assert_eq!(
        msg(json!([{"op": "vol", "s": "up", "n": 80}])),
        "소리를 100%로 했어요."
    );
    assert_eq!(
        msg(json!([{"op": "vol", "s": "set", "n": 30}])),
        "소리를 30%로 했어요."
    );
    assert_eq!(msg(json!([{"op": "vol", "s": "mute"}])), "소리를 껐어요.");
    assert_eq!(r.os.w().vol, (30, true));
    assert_eq!(
        msg(json!([{"op": "bright", "s": "down"}])),
        "밝기를 40%로 했어요."
    );
    r.os.w().bright = None;
    assert_eq!(last(&r.run(json!([{"op": "bright", "s": "up"}]))).0, "fail");
    assert_eq!(
        msg(json!([{"op": "info", "s": "battery"}])),
        "배터리는 80%예요. 전원이 꽂혀 있어요."
    );
    assert_eq!(
        msg(json!([{"op": "info", "s": "time"}])),
        "지금 오후 3시 5분이에요."
    );
    assert_eq!(
        msg(json!([{"op": "info", "s": "wifi"}])),
        "지금 집에 연결돼 있어요. 인터넷이 돼요."
    );
    assert_eq!(
        msg(json!([{"op": "screenshot"}])),
        "화면을 찍어서 사진 폴더에 저장했어요."
    );
    r.os.did();
    assert_eq!(last(&r.run(json!([{"op": "win_other_mon"}]))).0, "fail");
    r.os.w().wins.push(win(4, "보고서", "winword.exe"));
    assert_eq!(
        msg(json!([{"op": "win_go", "s": "워드"}])),
        "창을 앞으로 가져왔어요."
    );
    assert_eq!(msg(json!([{"op": "win_left"}])), "창을 왼쪽에 놓았어요.");
    assert_eq!(
        msg(json!([{"op": "win_close", "s": "크롬"}])),
        "창을 닫았어요."
    );
    assert_eq!(r.os.did(), ["focus 4", "Left 4", "close 1"]);
}

#[test]
fn youtube_fullscreen_uses_the_video_key_only_outside_text_boxes() {
    let r = rig();
    r.os.w().addr = "youtube.com/watch?v=1".into();
    r.os.w().focus = Focus::Other;
    r.run(json!([{"op": "fullscreen"}]));
    r.os.w().focus = Focus::Edit;
    r.run(json!([{"op": "fullscreen"}]));
    assert_eq!(r.os.did(), ["keys [46]", "keys [7a]"]);
}

#[test]
fn handler_takes_only_voice_run_and_is_direct_only() {
    let r = rig();
    let h = VoiceHandler(r.svc.clone());
    assert_eq!(
        h.features(),
        [
            "voice",
            "voice_look",
            "voice_ocr",
            "voice_note",
            "voice_flow"
        ]
    );
    let m = Message::Other(MsgType::CmdReq, json!({}));
    assert!(!h.on_frame("p1", MsgType::CmdReq, Flags::control(), 0, &m));
    let m = Message::Other(MsgType::VoiceRun, json!({"id": "a1", "cancel": true}));
    assert!(h.on_frame("p1", MsgType::VoiceRun, Flags::control(), 0, &m));
    assert_eq!(last(&lock(&r.out.0)).0, "cancelled");
    for (t, n) in [(MsgType::VoiceRun, 0x0E21), (MsgType::VoiceState, 0x0E22)] {
        assert_eq!((t.as_u16(), MsgType::from_u16(n)), (n, Some(t)));
        assert!(!crate::relay::engine::relay_route_allowed(t));
    }
}

/// 폰과 함께 쓰는 예시(`core/tests/vectors/voice_messages.json`)를 똑같이 받고 똑같이 거절한다.
#[test]
fn shared_examples_are_read_the_same_as_on_the_phone() {
    let files = [include_str!(
        "../../../core/tests/vectors/voice_messages.json"
    )];
    let v = files.map(|f| serde_json::from_str::<Value>(f).unwrap());
    let ok = |body: &str| {
        body.len() <= MAX_BODY && serde_json::from_str(body).is_ok_and(|b: Value| parse(&b).is_ok())
    };
    let mut wrong = Vec::new();
    for (v, list, want) in v
        .iter()
        .flat_map(|v| [(v, "run_ok", true), (v, "run_bad", false)])
    {
        let all = v[list].as_array().unwrap();
        assert!(!all.is_empty());
        for c in all {
            if ok(c["body"].as_str().unwrap()) != want {
                wrong.push(format!("{list}/{}", c["name"]));
            }
        }
    }
    assert!(wrong.is_empty(), "{wrong:?}");
}

/// 기다리면 되는지 본다(진짜 시간).
fn soon(mut f: impl FnMut() -> bool) -> bool {
    let t = Instant::now();
    while t.elapsed() < Duration::from_secs(15) {
        if f() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(5));
    }
    false
}

fn typed(log: &[String]) -> bool {
    log.iter()
        .any(|l| l.starts_with("type") || l.starts_with("keys"))
}

#[test]
fn text_never_becomes_a_command() {
    let r = rig();
    let all = [
        json!([{"op": "type", "s": "calc"}]),
        json!([{"op": "key", "s": "enter"}]),
        json!([{"op": "edit", "s": "paste"}]),
        json!([{"op": "find", "s": "calc"}]),
    ];
    for exe in [
        "explorer.exe",
        "searchhost.exe",
        "startmenuexperiencehost.exe",
        "cmd.exe",
        "python.exe",
        "pythonw.exe",
        "python3.12.exe",
        "py.exe",
        "node.exe",
        "powershell_ise.exe",
        "windowsterminalpreview.exe",
        "regedit.exe",
        "mmc.exe",
        // 편집기인데 어디에 커서가 있는지 모를 때.
        "code.exe",
        "devenv.exe",
        "idea64.exe",
        "pycharm64.exe",
    ] {
        r.os.w().wins[0] = win(3, "x", exe);
        for s in &all {
            assert_eq!(last(&r.run(s.clone())).0, "fail", "{exe} {s}");
        }
    }
    // 이름을 모르는 프로그램이라도 명령 창이면 안 된다.
    r.os.w().wins[0] = win(3, "x", "odd.exe");
    r.os.w().class = "ConsoleWindowClass";
    assert_eq!(last(&r.run(all[0].clone())).2, SHELL);
    // 편집기 안의 명령 창, 브라우저의 개발자 도구.
    r.os.w().class = "";
    r.os.w().place = Place::Terminal;
    for exe in ["code.exe", "chrome.exe", "odd.exe"] {
        r.os.w().wins[0] = win(3, "x", exe);
        assert_eq!(last(&r.run(all[0].clone())).2, SHELL);
        assert_eq!(last(&r.run(all[1].clone())).2, SHELL);
    }
    assert!(!typed(&r.os.did()));
    // 코드 칸이 확실하면 적는다.
    r.os.w().place = Place::Code;
    r.os.w().wins[0] = win(3, "x", "code.exe");
    r.run(all[0].clone());
    assert_eq!(r.os.did(), ["type calc"]);
}

#[test]
fn run_dialog_and_file_openers_are_not_clicked() {
    let r = rig();
    let names = ["확인", "열기", "setup.exe", "다운로드 폴더", "삭제"];
    r.os.w().items = (1..)
        .zip(names)
        .map(|(k, n)| {
            item(
                k,
                n,
                Role::Other,
                (0, k as i32 * 30, 50, k as i32 * 30 + 20),
            )
        })
        .collect();
    r.os.w().wins[0] = win(3, "실행", "explorer.exe");
    let click = |n: &str| last(&r.run(json!([{"op": "click", "s": n}]))).0.to_string();
    for n in ["열기", "setup.exe", "삭제"] {
        assert_eq!(click(n), "fail", "{n}");
    }
    assert_eq!(click("다운로드 폴더"), "done");
    r.os.w().class = "#32770";
    assert_eq!(click("확인"), "fail");
    let v = r.run(json!([{"op": "key", "s": "delete"}]));
    assert_eq!(last(&v).2, "파일은 말로 지우지 않아요.");
    assert_eq!(r.os.did(), ["press 4"]);
    // 브라우저: 페이지 안의 링크는 되고, 받은 파일 목록에서는 안 된다.
    r.os.w().class = "";
    r.os.w().wins[0] = win(1, "새 탭 - Chrome", "chrome.exe");
    r.os.w().addr = "example.com/a".into();
    assert_eq!(click("setup.exe"), "done");
    r.os.w().in_page = false;
    assert_eq!(click("setup.exe"), "fail");
    assert_eq!(click("열기"), "fail");
    r.os.w().in_page = true;
    r.os.w().addr = "chrome://downloads/".into();
    assert_eq!(click("setup.exe"), "fail");
    assert_eq!(r.os.did(), ["press 3"]);
}

#[test]
fn file_names_and_address_text_are_judged_strictly() {
    for n in [
        "a.exe",
        "설치.MSI 열기",
        "x.bat",
        "a.b.ps1",
        "바로가기.lnk",
        "s.js 1.2MB",
    ] {
        assert!(names_program(n), "{n}");
    }
    for n in [
        "보고서.docx",
        "example.com",
        "exe 파일이란",
        "a.jsp",
        "1.5 배속",
    ] {
        assert!(!names_program(n), "{n}");
    }
    for t in [
        "고양이",
        "아이유 노래",
        "https://a.com/",
        "a.com/x?y=1",
        "a.com:8080/x",
        "localhost:3000",
        "시간: 3시",
        "1 + 1",
    ] {
        assert!(safe_address(t), "{t}");
    }
    for t in [
        "",
        "file:///c:/x.exe",
        "JavaScript:alert(1)",
        " javascript:1",
        "javascript:1/alert(1)",
        "data:text/html,x",
        "c:\\x.exe",
        "c:/x",
        "\\\\s\\x",
        "ms-settings:display",
        "calculator:1",
        "chrome://settings",
        "view-source:https://a.com",
        "/etc",
        "a.b:x",
    ] {
        assert!(!safe_address(t), "{t}");
    }
}

#[test]
fn enter_in_the_address_bar_depends_on_what_is_written() {
    let r = rig();
    let enter = json!([{"op": "key", "s": "enter"}]);
    r.os.w().place = Place::Bar;
    r.os.w().addr = "javascript:alert(1)".into();
    assert_eq!(last(&r.run(enter.clone())).0, "fail");
    r.os.w().addr = "file:///c:/a.exe".into();
    assert_eq!(last(&r.run(enter.clone())).0, "fail");
    r.os.w().place = Place::Unknown;
    assert_eq!(last(&r.run(enter.clone())).0, "fail");
    assert!(r.os.did().is_empty());
    r.os.w().place = Place::Bar;
    r.os.w().addr = "고양이".into();
    assert_eq!(last(&r.run(enter.clone())).0, "done");
    r.os.w().place = Place::Page;
    r.os.w().addr = "naver.com/".into();
    assert_eq!(last(&r.run(enter)).0, "done");
    assert_eq!(r.os.did(), ["keys [d]", "keys [d]"]);
}

#[test]
fn reload_goes_only_to_browsers_and_explorer() {
    let r = rig();
    r.os.w().wins.insert(0, win(7, "main.py", "code.exe"));
    r.run(json!([{"op": "reload"}]));
    assert_eq!(r.os.did(), ["focus 1", "keys [74]"]);
    r.os.w().wins = vec![win(7, "main.py", "code.exe")];
    assert_eq!(last(&r.run(json!([{"op": "reload"}]))).0, "fail");
    assert!(r.os.did().is_empty());
}

#[test]
fn a_popup_never_receives_the_text() {
    let chat = || win(77, "친구", "kakaotalk.exe");
    let steps = json!([
        {"op": "open", "s": "메모장"}, {"op": "type", "s": "비밀"}, {"op": "key", "s": "enter"}
    ]);
    // 뜨는 동안 딴 창이 먼저 앞에 나온다: 그 창을 연 창으로 여기지 않는다.
    let r = rig();
    let at = r.os.w().now + 1_100;
    r.os.w().due.push((at, chat(), String::new()));
    let v = r.run(steps.clone());
    assert_eq!(last(&v).0, "done");
    let log = r.os.did();
    assert_eq!(log.last().unwrap(), "keys [d]");
    assert_eq!(r.os.w().wins[0].exe, "notepad.exe", "{log:?}");
    // 메모장이 끝내 안 뜨고 딴 창만 뜨면 아무것도 적지 않는다.
    let r = rig();
    r.os.w().launch_ms = None;
    let at = r.os.w().now + 1_100;
    r.os.w().due.push((at, chat(), String::new()));
    assert_eq!(
        last(&r.run(steps.clone())),
        ("fail", 1, stopped(NOT_READY).as_str())
    );
    assert!(!typed(&r.os.did()));
    // 적기 직전에 가로채면 한 번은 되가져오고, 못 가져오면 보내지 않는다.
    for n in 0..5 {
        let r = rig();
        {
            let mut w = r.os.w();
            w.wins.insert(0, win(5, "메모", "notepad.exe"));
            w.steal = Some((n, chat()));
            w.refuse_focus = true;
        }
        let v = r.run(json!([{"op": "type", "s": "비밀"}, {"op": "key", "s": "enter"}]));
        let w = r.os.w();
        if w.wins[0].id == 77 {
            let why = format!("1번째 일(글 적기)에서 멈췄어요. {MOVED}");
            assert_eq!(last(&v), ("fail", 0, why.as_str()), "{n}");
            assert!(!typed(&w.log), "{n} {:?}", w.log);
        }
    }
}

#[test]
fn a_hidden_target_is_pulled_back_only_once() {
    let r = rig();
    r.os.w().wins.insert(0, win(5, "메모", "notepad.exe"));
    r.os.w().steal = Some((0, win(77, "친구", "kakaotalk.exe")));
    let v = r.run(json!([{"op": "type", "s": "가"}]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    assert_eq!(r.os.did(), ["focus 5", "type 가"]);
}

#[test]
fn dialogs_of_the_same_window_are_followed_but_other_chats_are_not() {
    for (owner, want) in [((78, 77), "done"), ((0, 0), "fail")] {
        let r = rig();
        {
            let mut w = r.os.w();
            w.wins.insert(0, win(77, "친구", "kakaotalk.exe"));
            w.owner = owner;
            w.refuse_focus = true;
            w.wins.insert(0, win(78, "다른 창", "kakaotalk.exe"));
        }
        let mut c = None;
        let cancel = AtomicBool::new(false);
        let mut cx = ctx(&r.os, &cancel, &mut c);
        cx.target = Some(win(77, "친구", "kakaotalk.exe"));
        cx.moved = Moved::Key;
        let got = cx.step(&Op::Type("가".into()));
        assert_eq!(if got.is_ok() { "done" } else { "fail" }, want, "{owner:?}");
    }
}

fn ctx<'a>(os: &'a Fake, cancel: &'a AtomicBool, choices: &'a mut Option<Choices>) -> Ctx<'a> {
    Ctx {
        os,
        cancel,
        choices,
        fresh: false,
        marks: Box::leak(Box::default()),
        target: None,
        moved: Moved::No,
        pulled: false,
        here: None,
        site: None,
        loading_until: 0,
        video_next: false,
        lost: false,
        last: true,
        power: false,
        sleep_after: false,
        timers: Timers::new(Fake::new(), Duration::from_secs(60)),
        important: Box::leak(Box::default()),
        device: "p1",
        sender: Box::leak(Box::default()),
        closing: None,
        pic: None,
    }
}

#[test]
fn a_click_may_open_the_browser_but_nothing_else() {
    for (exe, want) in [("chrome.exe", "done"), ("kakaotalk.exe", "fail")] {
        let r = rig();
        {
            let mut w = r.os.w();
            w.wins = vec![win(5, "메모", "winword.exe")];
            w.items = vec![item(1, "링크", Role::Link, (0, 0, 50, 20))];
            w.opens = Some(win(8, "새 창", exe));
            w.refuse_focus = true;
        }
        let v = r.run(json!([{"op": "click", "s": "링크"}, {"op": "type", "s": "가"}]));
        assert_eq!(last(&v).0, want, "{exe} {v:?}");
    }
}

#[test]
fn text_needs_a_text_box() {
    let r = rig();
    let say = json!([{"op": "type", "s": "가"}]);
    for f in [Focus::Other, Focus::Unknown] {
        r.os.w().focus = f;
        assert_eq!(last(&r.run(say.clone())).2, NO_BOX);
    }
    assert!(r.os.did().is_empty());
    // 글 프로그램은 칸을 알려 주지 않아도 적는다. 비밀번호 칸은 늘 안 된다.
    r.os.w().wins[0] = win(3, "보고서", "winword.exe");
    r.run(say.clone());
    assert_eq!(r.os.did(), ["type 가"]);
    r.os.w().focus = Focus::Password;
    assert_eq!(last(&r.run(say)).0, "fail");
    // 앞 창이 없으면 아무것도 보내지 않는다.
    r.os.w().focus = Focus::Edit;
    r.os.w().front_ok = false;
    assert_eq!(
        last(&r.run(json!([{"op": "key", "s": "enter"}]))),
        ("fail", 0, NO_FRONT)
    );
    assert!(r.os.did().is_empty());
}

#[test]
fn faded_and_opposite_buttons_are_not_pressed() {
    let r = rig();
    r.os.w().items = vec![
        Item {
            enabled: false,
            ..item(1, "저장", Role::Other, (0, 0, 50, 20))
        },
        item(2, "저장 위치 고르기", Role::Other, (0, 30, 50, 50)),
        item(3, "저장 안 함", Role::Other, (0, 60, 50, 80)),
    ];
    let v = r.run(json!([{"op": "click", "s": "저장"}]));
    assert!(last(&v).2.contains("흐리게"), "{v:?}");
    r.os.w().items.truncate(3);
    r.os.w().items.drain(..2);
    assert_eq!(
        last(&r.run(json!([{"op": "click", "s": "저장"}]))).0,
        "fail"
    );
    assert!(r.os.did().is_empty());
    r.run(json!([{"op": "click", "s": "저장 안 함"}]));
    assert_eq!(r.os.did(), ["press 3"]);
}

#[test]
fn a_cold_browser_gets_more_time_and_no_blank_tab_is_left() {
    let r = rig();
    r.os.w().wins.clear();
    r.os.w().launch_ms = Some(9_000);
    let v = r.run(json!([{"op": "open", "s": "네이버"}, {"op": "key", "s": "end"}]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    let r = rig();
    r.run(json!([{"op": "tab_new"}, {"op": "open", "s": "네이버"}]));
    assert_eq!(r.os.did(), ["url https://www.naver.com/"]);
    r.os.w().addr = "youtube.com/".into();
    r.run(json!([{"op": "tab_new"}, {"op": "search", "s": "a"}]));
    assert_eq!(r.os.did(), ["url https://www.google.com/search?q=a"]);
    // 프로그램을 여는 것이면 새 탭도 그대로 연다.
    r.run(json!([{"op": "tab_new"}, {"op": "open", "s": "메모장"}]));
    assert_eq!(r.os.did(), ["keys [11, 54]", "launch 메모장"]);
}

#[test]
fn a_crash_or_a_hang_does_not_block_the_next_command() {
    let r = rig();
    r.os.w().panic = true;
    let v = r.run(json!([{"op": "info", "s": "wifi"}]));
    assert_eq!(last(&v), ("fail", 0, BROKEN));
    r.os.w().panic = false;
    assert_eq!(last(&r.run(json!([{"op": "info", "s": "wifi"}]))).0, "done");
    // 답이 없는 일: 자리만 차지한 채 아무도 끝내지 않는다.
    let hang = |cut: bool| {
        lock(&r.svc.inner.st).running = Some(Running {
            id: "zz".into(),
            gen: 999,
            device: "p1".into(),
            cancel: Arc::new(AtomicBool::new(cut)),
            beat: Instant::now(),
        });
    };
    hang(false);
    watch(&r.svc.inner, &r.svc.jobs);
    assert!(soon(|| !r.svc.busy()));
    assert!(soon(|| lock(&r.out.0)
        .iter()
        .any(|v| v["id"] == "zz" && v["st"] == "fail")));
    lock(&r.out.0).clear();
    assert_eq!(last(&r.run(json!([{"op": "info", "s": "time"}]))).0, "done");
    // 스위치를 껐다 켜면 바로 풀린다.
    hang(false);
    r.svc.set_enabled(false);
    r.svc.set_enabled(true);
    assert!(!r.svc.busy());
    lock(&r.out.0).clear();
    assert_eq!(last(&r.run(json!([{"op": "info", "s": "time"}]))).0, "done");
}

#[test]
fn losing_the_phone_cancels_and_tells_it_later() {
    let r = rig();
    r.run(json!([{"op": "shutdown"}]));
    r.os.w().linked = false;
    r.out.1.store(true, Ordering::SeqCst);
    assert!(soon(|| r.os.w().log.contains(&"abort".to_string())));
    r.out.1.store(false, Ordering::SeqCst);
    assert!(lock(&r.out.0).is_empty());
    r.os.w().linked = true;
    assert!(soon(|| !lock(&r.out.0).is_empty()));
    assert_eq!(last(&lock(&r.out.0)), ("cancelled", 0, CUT));
    // 하던 일도 멈춘다.
    r.os.did();
    let cancel = Arc::new(AtomicBool::new(false));
    r.os.w().linked = false;
    lock(&r.svc.inner.st).running = Some(Running {
        id: "zz".into(),
        gen: 999,
        device: "p1".into(),
        cancel: cancel.clone(),
        beat: Instant::now(),
    });
    watch(&r.svc.inner, &r.svc.jobs);
    assert!(soon(|| cancel.load(Ordering::SeqCst)));
}

#[test]
fn a_flood_gets_few_answers_but_cancel_still_works() {
    let r = rig();
    for _ in 0..500 {
        r.svc.handle("p1", &json!({"id": "a1", "steps": "x"}));
    }
    assert_eq!(lock(&r.out.0).len(), FLOOD);
    lock(&r.svc.inner.st).power = Some(Power {
        id: "s".into(),
        device: "p1".into(),
        at: Instant::now(),
    });
    r.svc.handle("p1", &json!({"id": "c1", "cancel": true}));
    assert_eq!(r.os.did(), ["abort"]);
    assert_eq!(lock(&r.out.0).len(), FLOOD);
}

fn under(id: u64, exe: &str, class: &str, names: &[&str]) -> Pointer {
    Pointer {
        at: (10, 10),
        win: id,
        exe: exe.into(),
        class: class.into(),
        gate: Gate::Free,
        place: Place::Page,
        names: names.iter().map(|n| n.to_string()).collect(),
        file: false,
        kind: String::new(),
        one_click: false,
    }
}

#[test]
fn mouse_clicks_where_the_pointer_is() {
    let r = rig();
    let go = |s: &str| last(&r.run(json!([{"op": "mouse", "s": s}]))).0.to_string();
    assert_eq!(go("left"), "fail", "마우스 자리를 모르면 안 한다");
    r.os.w().under = Some(under(1, "chrome.exe", "Chrome_WidgetWin_1", &["링크"]));
    for s in ["left", "double", "right", "middle"] {
        assert_eq!(go(s), "done", "{s}");
    }
    assert_eq!(
        r.os.did(),
        [
            "mouse Left 1",
            "mouse Left 2",
            "mouse Right 1",
            "mouse Middle 1"
        ]
    );
    // 앞 단계가 연 창이 아닌 곳은 누르지 않는다.
    let v = r.run(json!([{"op": "open", "s": "메모장"}, {"op": "mouse", "s": "left"}]));
    assert_eq!((last(&v).0, last(&v).1), ("fail", 1));
    r.os.did();
    for g in [Gate::Own, Gate::Admin, Gate::Security] {
        r.os.w().under.as_mut().unwrap().gate = g;
        assert_eq!(go("left"), "fail");
    }
    assert!(r.os.did().is_empty());
}

#[test]
fn mouse_does_not_start_programs_or_paste_into_terminals() {
    let r = rig();
    let go = |s: &str, p: Pointer| {
        r.os.w().under = Some(p);
        last(&r.run(json!([{"op": "mouse", "s": s}]))).0 == "done"
    };
    let ex = "explorer.exe";
    let file = |name: &str, kind: &str| Pointer {
        file: true,
        kind: kind.into(),
        ..under(3, ex, "CabinetWClass", &[name])
    };
    assert!(go("left", file("보고서", "")));
    assert!(go("double", file("사진", "파일 폴더")));
    assert!(go("double", file("글", "텍스트 문서")));
    for (n, k) in [
        ("setup", "응용 프로그램"),
        ("invoice.pdf", "바로 가기"),
        ("a", "Windows 배치 파일"),
        ("b", "JavaScript 파일"),
        ("모름", ""),
    ] {
        assert!(!go("double", file(n, k)), "{n} {k}");
    }
    // 한 번 눌러 여는 설정이면 한 번도 같은 규칙.
    let one = Pointer {
        one_click: true,
        ..file("setup", "")
    };
    assert!(!go("left", one));
    assert!(!go("left", file("setup.exe", "")));
    assert!(go("right", file("setup.exe", "")));
    assert!(!go("left", under(3, ex, "#32770", &["확인"])));
    assert!(!go("left", under(3, ex, "#32768", &["열기"])));
    assert!(go("left", under(3, ex, "Shell_TrayWnd", &["Chrome"])));
    assert!(!go("left", under(3, "searchhost.exe", "", &["cmd"])));
    // 명령 창: 왼쪽은 되고, 붙여 넣기가 되는 오른쪽·가운데는 안 된다.
    let cmd = || under(3, "cmd.exe", "ConsoleWindowClass", &[]);
    assert!(go("left", cmd()));
    assert!(!go("right", cmd()) && !go("middle", cmd()));
    let ide = |place| Pointer {
        place,
        ..under(3, "code.exe", "", &[])
    };
    assert!(!go("right", ide(Place::Terminal)) && !go("right", ide(Place::Unknown)));
    assert!(go("right", ide(Place::Code)));
    // 브라우저: 페이지 안의 링크는 되고 받은 파일은 안 된다.
    let web = |place| Pointer {
        place,
        ..under(1, "chrome.exe", "", &["setup.exe"])
    };
    assert!(go("left", web(Place::Page)));
    assert!(!go("left", web(Place::Bar)) && !go("left", web(Place::Unknown)));
    for a in ["edge://downloads/all", "about:downloads"] {
        r.os.w().addr = a.into();
        assert!(!go("left", web(Place::Page)));
    }
}

#[test]
fn captions_and_speed_only_on_a_youtube_video() {
    let r = rig();
    let go = |op: &str, s: &str| last(&r.run(json!([{"op": op, "s": s}]))).2.to_string();
    r.os.w().focus = Focus::Other;
    for a in ["naver.com/", "youtube.com/", "a.com/watch?u=youtube.com"] {
        r.os.w().addr = a.into();
        assert_eq!(go("caption", "on"), NOT_VIDEO, "{a}");
        assert_eq!(go("speed", "up"), NOT_VIDEO, "{a}");
    }
    r.os.w().addr = "youtube.com/watch?v=1".into();
    r.os.w().focus = Focus::Edit;
    assert!(go("caption", "on").contains("글자 칸"));
    r.os.w().focus = Focus::Other;
    r.os.w().place = Place::Bar;
    assert!(go("speed", "up").contains("커서를 옮기지 못해서"));
    assert!(r.os.did().is_empty());
    // 막 연 페이지처럼 커서가 도구 모음에 있으면 페이지로 옮기고 한다.
    r.os.w().page_focus = true;
    r.os.w().page_late = 3; // 막 열린 페이지는 몇 번 뒤에야 받는다
    go("speed", "up");
    assert_eq!(r.os.did(), ["page 1", "keys [10, be]"]);
    r.os.w().place = Place::Page;
    // 상태를 못 읽으면 바꿨다고만 말한다.
    assert!(go("caption", "on").contains("읽지 못해서"));
    assert_eq!(r.os.did(), ["keys [43]"]);
    r.os.w().items = vec![item(5, "자막(c)", Role::Other, (0, 0, 9, 9))];
    r.os.w().toggle = Some(false);
    assert_eq!(go("caption", "off"), "자막이 이미 꺼져 있어요.");
    assert!(r.os.did().is_empty());
    assert_eq!(go("caption", "on"), "자막을 켰어요.");
    assert_eq!(go("caption", "on"), "자막이 이미 켜져 있어요.");
    assert_eq!(go("caption", "toggle"), "자막을 껐어요.");
    assert_eq!(r.os.did().len(), 2);
    r.os.w().items[0].enabled = false;
    assert_eq!(go("caption", "on"), "이 영상에는 켤 자막이 없어요.");
    go("speed", "up");
    go("speed", "down");
    assert_eq!(r.os.did(), ["keys [10, be]", "keys [10, bc]"]);
    go("speed", "reset");
    let log = r.os.did();
    assert_eq!((log.len(), log[18].as_str()), (19, "keys [10, be]"));
}

#[test]
fn a_private_window_keeps_the_next_page_inside() {
    let r = rig();
    r.os.w().fresh = Some(win(2, "새 시크릿 탭", "chrome.exe"));
    let v = r.run(json!([{"op": "win_private"}, {"op": "url", "s": "https://a.com/"}]));
    assert_eq!(v[0]["msg"], "비공개 창을 열었어요.");
    assert_eq!(
        r.os.did()[..3],
        ["keys [11, 10, 4e]", "keys [11, 4c]", "type https://a.com/"]
    );
    // 새 창을 못 봤으면 보통 창에서 이어 하지 않는다.
    let r = rig();
    let v = r.run(json!([{"op": "win_private"}, {"op": "url", "s": "https://a.com/"}]));
    assert_eq!((last(&v).0, last(&v).1), ("fail", 0));
    assert_eq!(r.os.did(), ["keys [11, 10, 4e]"]);
    // 이어지는 두 번째 주소도 그 창의 새 탭에서.
    let r = rig();
    r.os.w().fresh = Some(win(2, "새 시크릿 탭", "chrome.exe"));
    r.os.w().addr = "https://a.com/".into();
    r.run(
        json!([{"op": "win_private"}, {"op": "url", "s": "https://a.com/"},
        {"op": "tab_new"}, {"op": "search", "s": "고양이"}]),
    );
    let log = r.os.did();
    assert!(!log.iter().any(|l| l.starts_with("url ")), "{log:?}");
    assert_eq!(log.iter().filter(|l| *l == "keys [11, 54]").count(), 1);
    let r = rig();
    r.os.w().wins[0] = win(1, "a", "firefox.exe");
    r.os.w().wins.push(win(4, "b", "chrome.exe"));
    r.run(json!([{"op": "win_new"}]));
    assert_eq!(r.os.did(), ["focus 4", "keys [11, 4e]"]);
    r.os.w().wins.clear();
    assert_eq!(last(&r.run(json!([{"op": "win_private"}]))).0, "fail");
    r.run(json!([{"op": "win_new"}]));
    assert_eq!(r.os.did(), ["url https://www.google.com/"]);
}

#[test]
fn closing_all_tabs_needs_a_browser_and_all_windows_is_refused() {
    let r = rig();
    r.os.w().wins.insert(0, win(9, "보고서", "winword.exe"));
    assert_eq!(last(&r.run(json!([{"op": "tab_close_all"}]))).0, "fail");
    let v = r.run(json!([{"op": "win_close_all"}]));
    assert!(last(&v).2.contains("하나씩"));
    assert!(r.os.did().is_empty());
    r.os.w().wins.remove(0);
    let v = r.run(json!([{"op": "tab_close_all"}]));
    assert_eq!(last(&v).2, "그 브라우저 창의 탭을 모두 닫았어요.");
    assert_eq!(r.os.did(), ["close 1"]);
}

#[test]
fn slideshow_keys_go_only_to_powerpoint() {
    let r = rig();
    let go = |s: &str| last(&r.run(json!([{"op": "slide", "s": s}]))).2.to_string();
    assert!(go("start").contains("파워포인트가 앞에"));
    r.os.w().wins.insert(0, win(9, "발표", "powerpnt.exe"));
    r.os.w().class = "PPTFrameClass";
    assert_eq!(go("stop"), "슬라이드쇼를 하고 있지 않아요.");
    assert!(r.os.did().is_empty());
    assert_eq!(go("start"), "슬라이드쇼를 시작해 달라고 보냈어요.");
    assert_eq!(r.os.did(), ["keys [74]"]);
    r.os.w().class = "screenClass";
    assert_eq!(go("start"), "이미 슬라이드쇼를 하고 있어요.");
    assert_eq!(go("stop"), "슬라이드쇼를 끝내 달라고 보냈어요.");
    assert_eq!(r.os.did(), ["keys [1b]"]);
}

#[test]
fn a_timer_counts_down_and_does_one_thing() {
    let r = rig();
    let told = Arc::new(Mutex::new(Vec::new()));
    let t = told.clone();
    r.svc.on_timer(Box::new(move |on| lock(&t).push(on)));
    let wait = |want: &str| {
        let t = Instant::now();
        while !r.os.w().log.iter().any(|l| l == want) {
            assert!(t.elapsed() < Duration::from_secs(10), "{want}");
            std::thread::sleep(Duration::from_millis(5));
        }
    };
    let v = r.run(json!([{"op": "timer", "s": "lock", "n": 60}]));
    assert!(last(&v).2.starts_with("1시간 뒤에 화면이 잠겨요."), "{v:?}");
    assert!(last(&v).2.contains("껐다 켜면"));
    // 새로 걸면 앞의 것은 없어진다. 폰과 연결이 끊겨도 그대로 간다.
    r.os.w().linked = false;
    let v = r.run(json!([{"op": "timer", "s": "screen", "n": 1}]));
    assert!(last(&v).2.starts_with("앞의 예약은 없앴어요."));
    wait("screen off");
    assert!(r.svc.timer().is_none());
    assert_eq!(*lock(&told), [true, true, false]);
    assert_eq!(r.os.did(), ["screen off"]);
    // 1분보다 길면 1분 남았을 때 다시 알린다(숨겨 둔 알림을 보이게).
    lock(&told).clear();
    r.run(json!([{"op": "timer", "s": "lock", "n": 2}]));
    let t = Instant::now();
    while lock(&told).len() < 3 {
        assert!(t.elapsed() < Duration::from_secs(10));
        std::thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(*lock(&told), [true, true, false]);
    let t = Instant::now();
    while r.os.w().gate != Gate::Locked {
        assert!(t.elapsed() < Duration::from_secs(10));
        std::thread::sleep(Duration::from_millis(5));
    }
    r.os.w().gate = Gate::Free;
    r.os.did();
    // 끄기는 윈도의 10초 알림을 거친다. 그동안에도 없앨 수 있다.
    r.run(json!([{"op": "timer", "s": "restart", "n": 1}]));
    let t = Instant::now();
    while r.os.w().log.is_empty() {
        assert!(t.elapsed() < Duration::from_secs(10));
        std::thread::sleep(Duration::from_millis(1));
    }
    assert!(r.svc.cancel_timer());
    let log = r.os.did();
    assert_eq!(log.len(), 2, "{log:?}");
    assert!(
        log[0].contains("true") && log[1].contains("abort"),
        "{log:?}"
    );
    // 그 10초에는 '취소'로도 멈춘다.
    r.run(json!([{"op": "timer", "s": "shutdown", "n": 1}]));
    let t = Instant::now();
    while r.os.w().log.is_empty() {
        assert!(t.elapsed() < Duration::from_secs(10));
        std::thread::sleep(Duration::from_millis(1));
    }
    r.svc.handle("p1", &json!({"id": "c1", "cancel": true}));
    assert!(r.svc.timer().is_none());
    assert_eq!(r.os.did().len(), 2);
    lock(&r.out.0).clear();
    // 저장 안 한 창 때문에 안 꺼졌으면 알림만 치운다.
    r.run(json!([{"op": "timer", "s": "shutdown", "n": 1}]));
    let t = Instant::now();
    while r.svc.timer().is_some() {
        assert!(t.elapsed() < Duration::from_secs(10));
        std::thread::sleep(Duration::from_millis(5));
    }
    assert_eq!(r.os.did().len(), 1);
}

#[test]
fn a_timer_can_be_asked_about_and_removed_even_when_locked() {
    let r = rig();
    let say = |op: Value| last(&r.run(json!([op]))).2.to_string();
    r.run(json!([{"op": "timer", "s": "shutdown", "n": 30}]));
    r.os.w().gate = Gate::Locked;
    assert!(say(json!({"op": "info", "s": "timer"})).contains("노트북이 꺼져요"));
    // '취소'는 하던 것만 멈춘다. 예약은 '예약 취소'로만 없앤다.
    r.svc.handle("p1", &json!({"id": "c1", "cancel": true}));
    let v = std::mem::take(&mut *lock(&r.out.0));
    assert!(last(&v).2.contains("예약 취소"));
    assert!(r.svc.timer().is_some());
    assert_eq!(say(json!({"op": "timer_cancel"})), "예약을 없앴어요.");
    assert_eq!(say(json!({"op": "timer_cancel"})), "걸어 둔 예약이 없어요.");
    // 잠겨 있으면 새로 걸지는 않는다.
    let v = r.run(json!([{"op": "timer", "s": "lock", "n": 1}]));
    assert_eq!(last(&v).0, "locked");
    // 허용을 끄면 예약도 없어진다.
    r.os.w().gate = Gate::Free;
    r.run(json!([{"op": "timer", "s": "shutdown", "n": 30}]));
    r.svc.set_enabled(false);
    assert!(r.svc.timer().is_none());
    assert!(r.os.did().is_empty());
}

#[test]
fn translate_builds_the_address_here() {
    let r = rig();
    r.run(json!([{"op": "translate", "s": "en\n안녕&tl=ko#"}]));
    assert_eq!(
        r.os.did(),
        ["url https://translate.google.com/?sl=auto&tl=en&text=%EC%95%88%EB%85%95%26tl%3Dko%23&op=translate"]
    );
    let v = r.run(json!([{"op": "translate", "s": format!("en\n{}", "가".repeat(495))}]));
    assert!(last(&v).2.contains("너무 길어서"), "{v:?}");
    assert!(r.os.did().is_empty());
    for bad in ["en", "xx\n안녕", "en\n ", "EN\na"] {
        assert_eq!(step(json!({"op": "translate", "s": bad})), None, "{bad}");
    }
}

#[test]
fn exact_amounts_go_only_where_they_can_be_done() {
    let r = rig();
    let say = |op: Value| last(&r.run(json!([op]))).2.to_string();
    r.os.w().focus = Focus::Other;
    // 유튜브가 아니면 재생 중인 프로그램에 부탁하고, 안 되면 안 된다고 한다.
    r.os.w().addr = "naver.com/".into();
    assert!(say(json!({"op": "seek", "s": "back", "n": 30})).contains("넘길 수 없어요"));
    r.os.w().seek = Acted::Done;
    assert_eq!(
        say(json!({"op": "seek", "s": "back", "n": 30})),
        "뒤로 넘겼어요."
    );
    assert_eq!(r.os.did(), ["seek -30", "seek -30"]);
    r.os.w().addr = "youtube.com/watch?v=1".into();
    say(json!({"op": "seek", "s": "forward", "n": 25}));
    assert_eq!(r.os.did(), ["keys [4c]", "keys [4c]", "keys [27]"]);
    say(json!({"op": "seek", "s": "forward", "n": 7}));
    assert_eq!(r.os.did(), ["seek 7"]);
    assert!(say(json!({"op": "speed_set", "n": 150})).contains("1.5배"));
    let log = r.os.did();
    assert_eq!(
        (log.len(), log[15].as_str(), log[16].as_str()),
        (21, "keys [10, bc]", "keys [10, be]")
    );
    for n in [130, 300] {
        assert!(say(json!({"op": "speed_set", "n": n})).contains("0.25배씩"));
    }
    assert!(say(json!({"op": "zoom_set", "n": 125})).starts_with("125%로"));
    assert_eq!(
        r.os.did(),
        ["keys [11, 30]", "keys [11, bb]", "keys [11, bb]"]
    );
    assert!(say(json!({"op": "zoom_set", "n": 260})).contains("가장 가까운 250%"));
    r.os.did();
    say(json!({"op": "zoom_set", "n": 90}));
    assert_eq!(r.os.did(), ["keys [11, 30]", "keys [11, bd]"]);
    say(json!({"op": "scroll_lines", "s": "down", "n": 12}));
    say(json!({"op": "scroll_pages", "s": "up", "n": 2}));
    assert_eq!(r.os.did(), ["lines 1 -12", "keys [21]", "keys [21]"]);
    r.os.w().wins.insert(0, win(9, "글", "winword.exe"));
    assert!(say(json!({"op": "zoom_set", "n": 125})).contains("브라우저에서만"));
    assert!(r.os.did().is_empty());
}

#[test]
fn the_computer_answers_about_itself() {
    let r = rig();
    let say = |s: &str| {
        let v = r.run(json!([{"op": "info", "s": s}]));
        (last(&v).0.to_string(), last(&v).2.to_string())
    };
    for (s, part) in [
        ("cpu", "12%"),
        ("ram", "16.0GB 가운데 4.0GB"),
        ("disk", "400.0GB 가운데 100.0GB"),
        ("uptime", "1시간 5분"),
        ("ip", "192.168.0.7"),
        ("timer", "예약이 없어요"),
    ] {
        let (st, msg) = say(s);
        assert!(st == "done" && msg.contains(part), "{s}: {msg}");
    }
    assert_eq!(say("os").0, "fail");
}

#[test]
fn settings_pages_come_from_the_list() {
    let r = rig();
    r.run(json!([{"op": "settings", "s": "network-vpn"}]));
    assert_eq!(r.os.did(), ["place ms-settings:network-vpn"]);
    let v = r.run(json!([{"op": "settings", "s": "no-such-page"}]));
    assert_eq!(last(&v), ("fail", 0, "그 설정 화면은 몰라요."));
    assert_eq!(step(json!({"op": "settings", "s": "about?a=b"})), None);
    assert!(r.os.did().is_empty());
}

#[test]
fn the_pointer_moves_but_not_near_a_password() {
    let r = rig();
    let go = |op: Value| last(&r.run(json!([op]))).0.to_string();
    r.os.w().focus = Focus::Other;
    assert_eq!(
        go(json!({"op": "mouse_move", "s": "right", "n": 50})),
        "done"
    );
    assert_eq!(r.os.w().cursor, (150, 100));
    let v = r.run(json!([{"op": "mouse_move", "s": "up", "n": 500}]));
    assert_eq!(last(&v).2, "화면 끝까지 옮겼어요.");
    assert_eq!(go(json!({"op": "mouse_cell", "s": "40,1"})), "done");
    assert_eq!(r.os.w().cursor, (1896, 21));
    r.os.w().focus = Focus::Password;
    assert_eq!(go(json!({"op": "mouse_cell", "s": "1,1"})), "fail");
    r.os.w().focus = Focus::Other;
    r.os.w().gate = Gate::Locked;
    assert_eq!(go(json!({"op": "mouse_move", "s": "left"})), "locked");
    r.os.w().gate = Gate::Admin;
    assert_eq!(go(json!({"op": "mouse_move", "s": "left"})), "fail");
    assert_eq!(r.os.w().cursor, (1896, 21));
}

#[test]
fn hotkeys_stay_out_of_terminals_files_and_passwords() {
    let r = rig();
    let go = |s: &str| {
        last(&r.run(json!([{"op": "hotkey", "s": s}])))
            .0
            .to_string()
    };
    assert_eq!(go("ctrl+d"), "done");
    assert_eq!(go("win+shift+s"), "done");
    assert_eq!(r.os.did(), ["keys [11, 44]", "keys [5b, 10, 53]"]);
    for no in [
        "win+r",
        "win+x",
        "ctrl+alt+delete",
        "alt+f4",
        "ctrl+v",
        "ctrl+enter",
    ] {
        assert_eq!(go(no), "fail", "{no}");
    }
    let v = r.run(json!([{"op": "hotkey", "s": "f2", "n": 3}]));
    assert!(last(&v).2.contains("한 번씩만"));
    r.os.w().focus = Focus::Password;
    assert_eq!(go("ctrl+d"), "fail");
    r.os.w().focus = Focus::Edit;
    for (exe, ok, no) in [
        ("explorer.exe", "ctrl+n", "ctrl+d"),
        ("code.exe", "shift+tab", "ctrl+n"),
        ("cmd.exe", "win+a", "pageup"),
    ] {
        r.os.w().wins.insert(0, win(9, "x", exe));
        r.os.w().place = if exe == "code.exe" {
            Place::Code
        } else {
            Place::Unknown
        };
        if exe != "code.exe" {
            assert_eq!(go(no), "fail", "{exe} {no}");
        }
        assert_eq!(go(ok), "done", "{exe} {ok}");
        r.os.w().wins.remove(0);
    }
    r.os.w().wins.insert(0, win(9, "x", "code.exe"));
    r.os.w().place = Place::Terminal;
    assert_eq!(go("shift+tab"), "fail");
    r.os.w().place = Place::Unknown;
    assert_eq!(go("pagedown"), "fail");
}

#[test]
fn a_window_goes_to_a_numbered_screen() {
    let r = rig();
    let go = |n: u8| {
        let v = r.run(json!([{"op": "win_mon", "n": n}]));
        (last(&v).0.to_string(), last(&v).2.to_string())
    };
    assert_eq!(go(2), ("fail".into(), "연결된 화면은 1개예요.".into()));
    r.os.w().screens = 2;
    assert_eq!(go(2).0, "done");
    assert_eq!(r.os.did(), ["Monitor(2) 1"]);
}

#[test]
fn an_added_site_yields_to_a_program_of_the_same_name() {
    let r = rig();
    r.run(json!([{"op": "open", "s": "스포티파이"}]));
    assert_eq!(r.os.did(), ["url https://open.spotify.com/"]);
    r.os.w().apps.push(app("Spotify", "spotify.exe"));
    r.run(json!([{"op": "open", "s": "스포티파이"}]));
    assert_eq!(r.os.did(), ["launch Spotify"]);
    r.run(json!([{"op": "tab_new"}, {"op": "open", "s": "백준"}]));
    assert_eq!(r.os.did(), ["url https://www.acmicpc.net/"]);
    r.run(json!([{"op": "open", "s": "레딧"}, {"op": "search", "s": "cat"}]));
    assert_eq!(r.os.did(), ["url https://www.reddit.com/search/?q=cat"]);
}

#[test]
fn a_window_run_as_admin_is_not_closed_and_says_why() {
    let r = rig();
    r.os.w().admin = Some(1);
    for op in ["tab_close_all", "win_close"] {
        let v = r.run(json!([{ "op": op }]));
        assert_eq!(
            last(&v),
            ("fail", 0, "관리자 권한으로 켠 창이라 닫지 않았어요."),
            "{op}"
        );
    }
    assert!(r.os.did().is_empty());
}

// ── 보안 점검에서 나온 것 ──

fn one_step(r: &Rig, op: Value) -> (String, String) {
    let v = r.run(json!([op]));
    (last(&v).0.to_string(), last(&v).2.to_string())
}

#[test]
fn a_downloaded_file_is_never_started_from_the_browser() {
    let r = rig();
    let key = |s: &str| one_step(&r, json!({"op": "key", "s": s})).0;
    assert_eq!(
        one_step(&r, json!({"op": "hotkey", "s": "ctrl+j"})).0,
        "fail"
    );
    r.os.w().focus = Focus::Other;
    for (addr, place) in [
        ("chrome://downloads", Place::Page),
        ("edge://downloads/all", Place::Page),
        ("about:downloads", Place::Page),
        ("file:///C:/Users/a/Downloads/", Place::Page),
        ("", Place::Page),
        // 도구 모음·받은 파일 알림: 주소는 보통 페이지여도 안 된다.
        ("naver.com/", Place::Bar),
        ("naver.com/", Place::Unknown),
    ] {
        r.os.w().addr = addr.into();
        r.os.w().place = place;
        for k in ["enter", "space"] {
            assert_eq!(key(k), "fail", "{addr} {place:?} {k}");
        }
    }
    assert!(r.os.did().is_empty());
    // 늘 하던 것은 된다: 페이지의 글자 칸에서 엔터, 영상에서 스페이스.
    r.os.w().place = Place::Page;
    for addr in ["youtube.com/watch?v=1", "https://a.com/", "http://a.com/"] {
        r.os.w().addr = addr.into();
        assert_eq!((key("enter"), key("space")), ("done".into(), "done".into()));
    }
    // 연 직후처럼 커서가 도구 모음에 있으면 스페이스는 페이지로 옮긴 뒤 누른다.
    r.os.did();
    r.os.w().place = Place::Bar;
    r.os.w().page_focus = true;
    assert_eq!(key("space"), "done");
    assert_eq!(r.os.did(), ["page 1", "keys [20]"]);
}

#[test]
fn addresses_of_programs_are_not_opened() {
    let r = rig();
    for u in [
        "https://a.com/setup.exe",
        "https://a.com/x/SETUP.EXE?v=1",
        "https://a.com/a.msi#x",
        "https://a.com/a%2Eexe",
        "https://a.com/a.e%78e",
        "https://a.com/a.bat/",
        "https://a.com/a.exe;x",
        "https://a.com/a.pdf.lnk",
        "https://a.com/a.cmd",
        "https://a.com/a.scr",
        "https://a.com/a.ps1",
        "https://a.com/a.vbs",
    ] {
        let (st, msg) = one_step(&r, json!({"op": "url", "s": u}));
        assert!(st == "fail" && msg.contains("프로그램 파일"), "{u}: {msg}");
        r.os.w().place = Place::Bar;
        r.os.w().addr = u.into();
        assert_eq!(
            one_step(&r, json!({"op": "key", "s": "enter"})).0,
            "fail",
            "{u}"
        );
    }
    assert!(r.os.did().is_empty());
    for u in [
        "https://a.com/",
        "https://a.com/exe",
        "https://a.com/a.exe.html",
        "https://github.com/a/b/blob/main/setup.py",
        "https://a.com/?q=a.exe",
    ] {
        assert_eq!(one_step(&r, json!({"op": "url", "s": u})).0, "done", "{u}");
    }
}

#[test]
fn file_dialogs_do_not_delete_files() {
    let r = rig();
    r.os.w().wins = vec![win(9, "다른 이름으로 저장", "winword.exe")];
    r.os.w().class = "#32770";
    r.os.w().focus = Focus::Other;
    let steps = [
        json!({"op": "hotkey", "s": "ctrl+d"}),
        json!({"op": "hotkey", "s": "ctrl+delete"}),
        json!({"op": "hotkey", "s": "shift+delete"}),
        json!({"op": "hotkey", "s": "f2"}),
        json!({"op": "key", "s": "delete"}),
    ];
    for focus in [Focus::Other, Focus::Unknown] {
        r.os.w().focus = focus;
        for s in &steps {
            assert_eq!(one_step(&r, s.clone()).0, "fail", "{s} {focus:?}");
        }
    }
    r.os.w().items = vec![item(5, "삭제(D)", Role::Other, (0, 0, 9, 9))];
    assert_eq!(
        one_step(&r, json!({"op": "click", "s": "삭제(D)"})).0,
        "fail"
    );
    assert!(r.os.did().is_empty());
    // 파일 이름 칸에서는 글자를 지운다.
    r.os.w().focus = Focus::Edit;
    assert_eq!(one_step(&r, json!({"op": "key", "s": "delete"})).0, "done");
    r.os.w().class = "OpusApp";
    r.os.w().focus = Focus::Other;
    assert_eq!(one_step(&r, json!({"op": "key", "s": "delete"})).0, "done");
}

#[test]
fn delete_buttons_in_explorer_are_recognised_by_meaning() {
    let r = rig();
    r.os.w().wins = vec![win(3, "문서", "explorer.exe")];
    let click = |n: &str| {
        r.os.w().items = vec![item(5, n, Role::Other, (0, 0, 9, 9))];
        let mut v = r.run(json!([{"op": "click", "s": n}]));
        // 지우는 뜻의 이름은 말로 누를 때 먼저 묻는다: 맞다고 한 뒤의 결과를 본다.
        if last(&v).2 == see::ASK_RISKY {
            v = r.run(json!([{"op": "click_n", "n": 1}]));
        }
        let a = last(&v).0.to_string();
        r.os.w().under = Some(under(3, "explorer.exe", "CabinetWClass", &[n]));
        let b = one_step(&r, json!({"op": "mouse", "s": "left"})).0;
        assert_eq!(a, b, "{n}");
        a
    };
    for n in [
        "삭제",
        "삭제(D)",
        "삭제(&D)...",
        "휴지통 비우기(B)",
        "Delete",
        "Delete (Del)",
        "Uninstall",
        "Uninstall…",
        "Empty Recycle Bin",
        "선택한 항목 영구 삭제",
        "휴지통으로 이동",
        "제거(U)",
    ] {
        assert_eq!(click(n), "fail", "{n}");
    }
    for n in [
        "삭제된 메일",
        "Deleted Items",
        "휴지통",
        "Recycle Bin",
        "즐겨찾기에서 제거",
        "Unpin from taskbar",
        "삭제 취소",
        "새로 만들기(N)",
    ] {
        assert_eq!(click(n), "done", "{n}");
    }
}

#[test]
fn settings_that_remove_or_reset_are_left_to_the_person() {
    let r = rig();
    for (exe, title) in [
        ("systemsettings.exe", "설정"),
        ("applicationframehost.exe", "Settings"),
    ] {
        r.os.w().wins = vec![win(4, title, exe)];
        r.os.w().focus = Focus::Other;
        let try_all = |n: &str| {
            r.os.w().items = vec![item(5, n, Role::Other, (0, 0, 9, 9))];
            let a = one_step(&r, json!({"op": "click", "s": n})).0;
            r.os.w().under = Some(under(4, exe, "", &[n]));
            let b = one_step(&r, json!({"op": "mouse", "s": "left"})).0;
            assert_eq!(a, b, "{n}");
            a
        };
        for n in [
            "제거",
            "삭제",
            "초기화",
            "PC 초기화",
            "지금 정리",
            "네트워크 재설정",
            "원격 데스크톱",
            "Uninstall",
            "Reset PC",
            "Remote Desktop",
            "Clean up now",
        ] {
            assert_eq!(try_all(n), "fail", "{n}");
        }
        for n in ["블루투스", "디스플레이", "Preset"] {
            assert_eq!(try_all(n), "done", "{n}");
        }
        r.os.did();
        for k in ["enter", "space"] {
            assert_eq!(one_step(&r, json!({"op": "key", "s": k})).0, "fail");
        }
        assert!(r.os.did().is_empty());
    }
    for p in ["remotedesktop", "developers", "recovery"] {
        let (st, _) = one_step(&r, json!({"op": "settings", "s": p}));
        assert_eq!(st, "fail", "{p}");
    }
    for s in ["원격 데스크톱 설정", "복구 설정"] {
        assert_eq!(words::place_named(s), None, "{s}");
    }
}

#[test]
fn a_timer_set_while_the_switch_goes_off_does_not_stay() {
    let r = rig();
    let svc = r.svc.clone();
    // 허용을 본 뒤, 예약을 걸기 바로 전에 사람이 스위치를 끈다.
    r.os.w().on_gate = Some(Box::new(move || svc.set_enabled(false)));
    r.svc.handle(
        "p1",
        &json!({"id": "a1", "steps": [{"op": "timer", "s": "shutdown", "n": 30}]}),
    );
    r.idle();
    assert!(r.os.w().on_gate.is_none());
    assert!(r.svc.timer().is_none());
}

// ── 번호표·옆·색 ──

const BLUE: [u8; 3] = [26, 115, 232];
const RED: [u8; 3] = [229, 57, 53];

/// 가로로 40씩 떨어진 32×32 단추.
fn at(i: i32) -> R {
    (100 + i * 40, 100, 132 + i * 40, 132)
}

/// 이름 없는 단추 `n`개.
fn icons(n: i32) -> Vec<Item> {
    (0..n)
        .map(|i| item(500 + i as u64, "", Role::Other, at(i)))
        .collect()
}

fn choices(v: &[Value]) -> Vec<String> {
    v.last().unwrap()["choices"]
        .as_array()
        .map(|a| a.iter().map(|x| x.as_str().unwrap().to_string()).collect())
        .unwrap_or_default()
}

#[test]
fn numbers_are_shown_and_the_numbered_thing_is_pressed() {
    let r = rig();
    r.os.w().marks = icons(10);
    let v = r.run(json!([{"op": "marks", "s": "show"}]));
    assert_eq!(
        last(&v),
        (
            "done",
            0,
            "10개에 번호를 붙였어요. 누를 번호를 말해 주세요."
        )
    );
    assert_eq!(r.os.w().shown.as_ref().map(Vec::len), Some(10));
    // 소리를 바꾸는 동안은 그대로 있다.
    r.run(json!([{"op": "vol", "s": "up"}]));
    assert!(r.os.w().shown.is_some());
    let v = r.run(json!([{"op": "mark", "n": 7}]));
    assert_eq!(last(&v), ("done", 0, "눌렀어요."));
    assert_eq!(r.os.did(), ["press 506"]);
    assert!(r.os.w().shown.is_none());
    // 누른 뒤에는 옛 번호를 쓰지 않는다.
    let v = r.run(json!([{"op": "mark", "n": 8}]));
    assert!(last(&v).0 == "fail" && last(&v).2.contains("번호 보여 줘"));
    assert!(r.os.did().is_empty());
}

#[test]
fn numbers_go_away_when_asked_or_stopped_or_when_something_else_is_done() {
    let r = rig();
    r.os.w().marks = icons(3);
    let show = || {
        r.run(json!([{"op": "marks", "s": "show"}]));
        assert!(r.os.w().shown.is_some());
    };
    let gone = || r.os.w().shown.is_none();
    show();
    let v = r.run(json!([{"op": "marks", "s": "hide"}]));
    assert!(last(&v) == ("done", 0, "번호를 지웠어요.") && gone());
    show();
    r.run(json!([{"op": "scroll", "s": "down"}]));
    assert!(gone());
    let v = r.run(json!([{"op": "mark", "n": 1}]));
    assert_eq!(last(&v).0, "fail");
    show();
    r.svc.handle("p1", &json!({"id": "zz", "cancel": true}));
    assert!(gone());
    show();
    r.svc.set_enabled(false);
    assert!(gone());
}

#[test]
fn a_numbered_thing_that_moved_or_changed_is_not_pressed() {
    // (누를 때 화면에 있는 것들, 정말 같은 것이라고 하나).
    let moved: Vec<Item> = icons(5)
        .into_iter()
        .map(|mut i| {
            i.rect.1 += 60;
            i.rect.3 += 60;
            i
        })
        .collect();
    let mut faded = icons(5);
    faded[2].enabled = false;
    let mut named = icons(5);
    named[2].name = "삭제".into();
    for (then, same) in [
        (moved, true),
        (icons(2), true),
        (faded, true),
        (named, true),
        (icons(5), false),
    ] {
        let r = rig();
        r.os.w().marks = icons(5);
        r.run(json!([{"op": "marks", "s": "show"}]));
        {
            let mut w = r.os.w();
            w.marks = then;
            w.same_mark = same;
        }
        let v = r.run(json!([{"op": "mark", "n": 3}]));
        assert_eq!(last(&v).0, "fail", "{v:?}");
        assert!(last(&v).2.contains("번호를 새로 붙였"), "{v:?}");
        assert!(r.os.did().is_empty());
        assert!(r.os.w().shown.is_some(), "다시 보여 줘야 한다");
    }
}

/// 줄마다 같은 이름의 단추가 있고 꼭 한 줄만큼 넘어가면 자리와 이름이 같다.
#[test]
fn a_row_scrolled_by_exactly_one_is_a_different_thing() {
    let rows = || {
        (0..5)
            .map(|i| {
                item(
                    i as u64,
                    "더보기",
                    Role::Other,
                    (0, i * 40, 60, i * 40 + 30),
                )
            })
            .collect::<Vec<_>>()
    };
    let r = rig();
    r.os.w().marks = rows();
    r.run(json!([{"op": "marks", "s": "show"}]));
    r.os.w().same_mark = false;
    let v = r.run(json!([{"op": "mark", "n": 2}]));
    assert_eq!(last(&v).0, "fail");
    assert!(r.os.did().is_empty());
}

#[test]
fn numbers_of_another_window_or_too_old_are_refused() {
    let r = rig();
    r.os.w().marks = icons(3);
    r.run(json!([{"op": "marks", "s": "show"}]));
    r.os.w().wins.insert(0, win(9, "메모", "notepad.exe"));
    let v = r.run(json!([{"op": "mark", "n": 1}]));
    assert!(last(&v).0 == "fail" && last(&v).2.contains("앞 창이 바뀌어서"));
    r.run(json!([{"op": "marks", "s": "show"}]));
    r.os.w().now += 70_000;
    let v = r.run(json!([{"op": "mark", "n": 1}]));
    assert_eq!(last(&v).0, "fail");
    r.run(json!([{"op": "marks", "s": "show"}]));
    let v = r.run(json!([{"op": "mark", "n": 9}]));
    assert_eq!(last(&v).2, "번호는 1번부터 3번까지예요.");
    assert!(r.os.did().is_empty());
    let v = r.run(json!([{"op": "mark", "n": 2}]));
    assert_eq!(last(&v).0, "done", "틀린 번호 뒤에도 다시 말할 수 있다");
}

#[test]
fn nameless_things_are_not_pressed_where_a_name_is_needed_to_be_safe() {
    let deny = |f: &dyn Fn(&mut World)| {
        let r = rig();
        r.os.w().marks = icons(3);
        f(&mut r.os.w());
        r.run(json!([{"op": "marks", "s": "show"}]));
        let v = r.run(json!([{"op": "mark", "n": 1}]));
        assert_eq!(last(&v), ("fail", 0, marks::NAMELESS));
        assert!(r.os.did().is_empty());
    };
    deny(&|w| w.in_page = false); // 도구 모음·받은 파일 알림
    deny(&|w| w.addr = "chrome://downloads/".into());
    deny(&|w| w.wins = vec![win(3, "문서", "explorer.exe")]);
    deny(&|w| w.wins = vec![win(3, "설정", "systemsettings.exe")]);
    deny(&|w| w.wins = vec![win(3, "x", "windowsterminal.exe")]);
    deny(&|w| w.class = more::DIALOG);
}

#[test]
fn numbers_keep_the_same_guards_as_names() {
    for (name, exe, class) in [
        ("삭제", "explorer.exe", ""),
        ("setup.exe", "explorer.exe", ""),
        ("삭제", "notepad.exe", more::DIALOG),
        ("이 PC 초기화", "systemsettings.exe", ""),
    ] {
        let r = rig();
        {
            let mut w = r.os.w();
            w.wins = vec![win(3, "x", exe)];
            w.class = class;
            w.marks = vec![item(1, name, Role::Other, at(0))];
            w.paint = vec![(at(0), BLUE)];
        }
        r.run(json!([{"op": "marks", "s": "show"}]));
        let v = r.run(json!([{"op": "mark", "n": 1}]));
        assert_eq!(last(&v).0, "fail", "{name}");
        r.run(json!([{"op": "click_color", "s": "blue"}]));
        r.run(json!([{"op": "click_n", "n": 1}]));
        assert!(r.os.did().is_empty(), "{name}");
    }
    for gate in [Gate::Admin, Gate::Security, Gate::Locked, Gate::Own] {
        let r = rig();
        r.os.w().marks = icons(2);
        r.os.w().gate = gate;
        for s in [
            json!([{"op": "marks", "s": "show"}]),
            json!([{"op": "click_near", "s": "next\n가"}]),
            json!([{"op": "click_color", "s": "red"}]),
        ] {
            let v = r.run(s);
            assert!(["fail", "locked"].contains(&last(&v).0));
        }
        assert!(r.os.w().shown.is_none() && r.os.did().is_empty());
    }
}

#[test]
fn only_what_can_be_seen_and_pressed_gets_a_number() {
    let i = |k, n: &str, r| item(k, n, Role::Other, r);
    let mut off = i(8, "화면 밖", (0, 0, 50, 50));
    off.visible = false;
    let mut gray = i(9, "흐림", (0, 500, 50, 550));
    gray.enabled = false;
    let v = marks::markable(vec![
        i(1, "", (0, 0, 100, 40)), // 이름 없는 겉과 이름 있는 속: 이름 있는 쪽
        i(2, "로그인", (2, 2, 98, 38)),
        i(3, "로그인", (30, 10, 70, 30)), // 단추 안의 같은 글자
        i(4, "탭", (200, 0, 400, 40)),
        i(5, "탭 닫기", (370, 10, 390, 30)), // 안에 있지만 다른 일을 하는 단추
        i(6, "본문으로", (0, 0, 1, 1)),
        i(7, "", (500, 0, 530, 30)),
        off,
        gray,
    ]);
    let keys: Vec<u64> = v.iter().map(|x| x.key).collect();
    assert_eq!(keys, [2, 4, 5, 7]);
}

#[test]
fn the_thing_beside_a_name_is_found() {
    let i = |k, n: &str, r| item(k, n, Role::Other, r);
    // 위: 검색. 가운데 줄: 도움말 [로그인] 그림 더보기. 아래: 회원가입.
    let all = vec![
        i(0, "검색", (100, 0, 160, 30)),
        i(1, "로그인", (100, 100, 160, 130)),
        i(2, "", (170, 100, 200, 130)),
        i(3, "더보기", (210, 100, 260, 130)),
        i(4, "회원가입", (100, 140, 160, 170)),
        i(5, "먼 것", (900, 100, 960, 130)),
    ];
    use marks::{near, Side::*};
    assert_eq!(near(&all, &[1], Right), [2]);
    assert_eq!(near(&all, &[1], Next), [2]);
    assert_eq!(near(&all, &[1], Up), [0]);
    assert_eq!(near(&all, &[1], Down), [4]);
    assert!(near(&all, &[1], Left).is_empty());
    assert!(
        near(&all, &[3], Right).is_empty(),
        "멀리 있는 것은 옆이 아니다"
    );
    assert_eq!(near(&all, &[2], Next), [1, 3], "양쪽에 있으면 둘 다");
    // 큰 것 하나의 오른쪽에 위아래로 둘.
    let tall = vec![
        i(0, "사진", (0, 0, 100, 100)),
        i(1, "가", (110, 0, 150, 40)),
        i(2, "나", (112, 60, 150, 100)),
    ];
    assert_eq!(near(&tall, &[0], Right), [1, 2]);
}

#[test]
fn beside_presses_one_and_asks_about_two() {
    let i = |k, n: &str, x| item(k, n, Role::Other, at(x));
    let r = rig();
    r.os.w().marks = vec![i(1, "로그인", 0), i(2, "", 1), i(3, "로그인 도움말", 5)];
    let v = r.run(json!([{"op": "click_near", "s": "next\n로그인"}]));
    assert_eq!(last(&v), ("done", 0, "눌렀어요."));
    assert_eq!(r.os.did(), ["press 2"]);

    r.os.w().marks = vec![i(1, "가", 0), i(2, "로그인", 1), i(3, "", 2)];
    let v = r.run(json!([{"op": "click_near", "s": "next\n로그인"}]));
    assert_eq!(last(&v).0, "fail");
    assert_eq!(choices(&v), ["가", "이름 없는 버튼"]);
    assert_eq!(r.os.w().shown, Some(vec![at(0), at(2)]));
    assert!(r.os.did().is_empty());
    let v = r.run(json!([{"op": "mark", "n": 2}]));
    assert_eq!(last(&v).0, "done");
    assert_eq!(r.os.did(), ["press 3"]);
    // `click_n`으로 골라도 같은 것이 눌린다.
    r.run(json!([{"op": "click_near", "s": "next\n로그인"}]));
    r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(r.os.did(), ["press 1"]);

    let v = r.run(json!([{"op": "click_near", "s": "right\n없는 이름"}]));
    assert_eq!(last(&v).0, "fail");
    assert!(r.os.did().is_empty());
}

#[test]
fn weighty_things_are_asked_about_when_found_by_place_or_color() {
    for name in [
        "삭제",
        "메일 보내기",
        "결제하기",
        "Send",
        "Buy now",
        "Pay $3",
        "주문하기",
    ] {
        let r = rig();
        {
            let mut w = r.os.w();
            w.marks = vec![
                item(1, "뒤로", Role::Other, at(0)),
                item(2, name, Role::Other, at(1)),
            ];
            w.paint = vec![(at(1), RED)];
        }
        for s in [
            json!([{"op": "click_near", "s": "right\n뒤로"}]),
            json!([{"op": "click_color", "s": "red"}]),
        ] {
            let v = r.run(s);
            assert_eq!(last(&v).0, "fail", "{name}");
            assert_eq!(choices(&v), [name]);
            assert_eq!(r.os.w().shown, Some(vec![at(1)]));
            assert!(r.os.did().is_empty(), "{name}");
        }
        // 번호를 말하면 그때 누른다.
        r.run(json!([{"op": "mark", "n": 1}]));
        assert_eq!(r.os.did(), ["press 2"]);
    }
    for name in ["다음", "로그인", "재생", "Post office map"] {
        assert_eq!(words::weighty(name), name.starts_with("Post"), "{name}");
    }
}

#[test]
fn one_color_is_pressed_and_two_are_numbered() {
    let r = rig();
    r.os.w().marks = icons(12);
    r.os.w().paint = vec![(at(3), BLUE), (at(5), RED), (at(6), RED)];
    let v = r.run(json!([{"op": "click_color", "s": "blue"}]));
    assert_eq!(last(&v).0, "done");
    assert_eq!(r.os.did(), ["press 503"]);
    let v = r.run(json!([{"op": "click_color", "s": "red"}]));
    assert_eq!(
        last(&v),
        (
            "fail",
            0,
            "2개가 있어서 번호를 붙였어요. 몇 번인지 말해 주세요."
        )
    );
    assert_eq!(r.os.w().shown, Some(vec![at(5), at(6)]));
    let v = r.run(json!([{"op": "click_color", "s": "green"}]));
    assert_eq!(last(&v).2, "초록색 버튼을 찾지 못했어요.");
    assert!(r.os.did().is_empty());
    // 다섯이 넘어도 번호로는 모두 고를 수 있다.
    r.os.w().paint = (0..9).map(|i| (at(i), BLUE)).collect();
    let v = r.run(json!([{"op": "click_color", "s": "blue"}]));
    assert_eq!(choices(&v).len(), 5);
    r.run(json!([{"op": "mark", "n": 9}]));
    assert_eq!(r.os.did(), ["press 508"]);
}

#[test]
fn colors_are_named_as_people_name_them() {
    use marks::{tint, Color::*, Tint};
    let all = [Red, Orange, Yellow, Green, Blue, Purple, Pink];
    let of = |p: [u8; 3]| -> Vec<Color> {
        all.into_iter()
            .filter(|c| tint(&[p; 50], *c) == Tint::Full)
            .collect()
    };
    for (p, want) in [
        ([255, 0, 0], Red),
        ([234, 67, 53], Red),
        ([255, 152, 0], Orange),
        ([254, 229, 0], Yellow),
        ([3, 199, 90], Green),
        ([40, 167, 69], Green),
        ([26, 115, 232], Blue),
        ([0, 188, 242], Blue),
        ([20, 30, 120], Blue),
        ([128, 0, 128], Purple),
        ([111, 66, 193], Purple),
        ([255, 192, 203], Pink),
        ([255, 64, 160], Pink),
    ] {
        assert!(of(p).contains(&want), "{p:?} {:?}", of(p));
        assert!(of(p).len() <= 2, "{p:?} {:?}", of(p));
    }
    for p in [[255, 255, 255], [0, 0, 0], [128, 128, 128], [232, 240, 254]] {
        assert!(of(p).is_empty(), "{p:?}");
    }
    // 흰 바탕의 파란 글자와 파란 바탕의 흰 글자, 여러 색 사진.
    let mix = |v: &[([u8; 3], usize)]| -> Vec<[u8; 3]> {
        v.iter().flat_map(|(p, n)| vec![*p; *n]).collect()
    };
    let white = [255; 3];
    assert_eq!(tint(&mix(&[(white, 88), (BLUE, 12)]), Blue), Tint::Thin);
    assert_eq!(tint(&mix(&[(white, 30), (BLUE, 70)]), Blue), Tint::Full);
    assert_eq!(tint(&mix(&[(RED, 50), (BLUE, 50)]), Blue), Tint::No);
    assert_eq!(tint(&[], Blue), Tint::No);
}

#[test]
fn blue_text_links_do_not_hide_the_one_blue_button() {
    use marks::{colored, Tint::*};
    let v = [
        item(1, "글 링크", Role::Link, at(0)),
        item(2, "확인", Role::Other, at(1)),
        item(3, "다른 링크", Role::Link, at(2)),
    ];
    assert_eq!(colored(&v, &[Thin, Full, Thin]), [1]);
    assert_eq!(colored(&v, &[Thin, No, No]), [0]);
    assert_eq!(colored(&v, &[Full, Thin, No]), [0, 1]);
}

#[test]
fn look_sends_only_icon_buttons_and_numbers_them() {
    let r = rig();
    r.os.w().marks = vec![
        item(1, "", Role::Other, (0, 0, 40, 40)),
        item(2, "삭제", Role::Other, (900, 0, 940, 40)),
        item(3, "아주 긴 이름의 링크", Role::Link, (0, 100, 600, 130)),
        item(4, "", Role::Other, (0, 200, 900, 700)),
    ];
    let v = r.run(json!([{"op": "look"}]));
    assert_eq!(last(&v).0, "done");
    let pic = lock(&r.out.2).pop().expect("그림");
    assert_eq!(pic["id"], "a1");
    assert_eq!(pic["at"].as_array().unwrap().len(), 2);
    assert_eq!(pic["w"], json!([2]));
    assert!(serde_json::to_vec(&pic).unwrap().len() < 60 * 1024);
    assert_eq!(r.os.w().shown.as_ref().unwrap().len(), 2);
    // 뒤이은 번호는 그 그림의 번호다.
    r.os.did();
    let v = r.run(json!([{"op": "mark", "n": 1}]));
    assert_eq!(last(&v).0, "done");
    assert!(r.os.did().iter().any(|l| l == "press 1"));
}

#[test]
fn look_without_icons_or_eyes_says_so() {
    let r = rig();
    r.os.w().marks = vec![item(
        3,
        "아주 긴 이름의 링크",
        Role::Link,
        (0, 100, 600, 130),
    )];
    let v = r.run(json!([{"op": "look"}]));
    assert_eq!(
        last(&v),
        ("fail", 0, "이 창에서 그림 단추를 찾지 못했어요.")
    );
    assert!(lock(&r.out.2).is_empty());
}

#[test]
fn a_full_sheet_of_busy_pictures_fits_one_frame() {
    // 흩뿌린 점은 가장 안 줄어드는 그림이다.
    let mut x = 1u32;
    let mut noise = || {
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        x as u8
    };
    let crops: Vec<Vec<u8>> = (0..25)
        .map(|_| (0..64 * 64 * 3).map(|_| noise()).collect())
        .collect();
    let jpg = marks::sheet(&crops, 64, 5);
    assert!(jpg.is_none_or(|j| j.len() <= 40 * 1024));
    let flat = vec![vec![200u8; 64 * 64 * 3]; 25];
    assert!(marks::sheet(&flat, 64, 5).is_some());
}

/// 상품 칸 하나짜리 목록을 가진 지어낸 화면.
fn shop(items: &[(&str, &str)]) -> PageTree {
    let text = |s: &str, link: bool| PageNode {
        name: s.into(),
        link,
        ..PageNode::default()
    };
    let cards = items
        .iter()
        .map(|(name, price)| PageNode {
            kids: vec![text(name, true), text(price, true)],
            ..text("", false)
        })
        .collect();
    PageTree {
        root: PageNode {
            kids: cards,
            ..PageNode::default()
        },
        cut: false,
    }
}

#[test]
fn the_lowest_price_on_the_screen_is_said() {
    let r = rig();
    r.os.w().tree = Some(shop(&[
        ("삼성전자 갤럭시 버즈3 프로", "199,000원"),
        ("삼성전자 갤럭시 버즈3 프로 실버", "189,000원"),
        ("갤럭시 버즈3 프로 케이스", "9,000원"),
    ]));
    let v = r.run(json!([{"op": "price", "s": "갤럭시 버즈3 프로"}]));
    let (st, _, msg) = last(&v);
    assert_eq!(st, "done", "{msg}");
    assert!(msg.starts_with("가장 싼 것은 189,000원이에요."), "{msg}");
    let did = r.os.did();
    assert!(
        did.iter()
            .any(|x| x.starts_with("url https://search.danawa.com/dsearch.php?query=")),
        "{did:?}"
    );
    // 누르거나 적지 않는다.
    assert!(!did
        .iter()
        .any(|x| x.starts_with("press") || x.starts_with("type")));
    assert!(r.os.w().record.contains("케이스"));
}

#[test]
fn an_unsure_price_is_not_said() {
    let r = rig();
    r.os.w().tree = Some(shop(&[("갤럭시 버즈3 프로 케이스", "9,000원")]));
    let v = r.run(json!([{"op": "price", "s": "갤럭시 버즈3 프로"}]));
    let (st, _, msg) = last(&v);
    assert_eq!(st, "fail");
    assert!(msg.starts_with("최저가는 확실하지 않아요."), "{msg}");
    assert!(!msg.contains("9,000"));
}

#[test]
fn a_screen_that_cannot_be_read_is_unsure() {
    let r = rig();
    let v = r.run(json!([{"op": "price", "s": "갤럭시 버즈3 프로"}]));
    let (st, _, msg) = last(&v);
    assert_eq!(st, "fail");
    assert!(msg.starts_with("최저가는 확실하지 않아요."), "{msg}");
}

/// 지어낸 유튜브 검색 결과: 채널·쇼츠·영상 셋. 광고는 1.7초 뒤에 맨 위에 낀다.
fn youtube_like(r: &Rig) {
    let row = |k: u64, n: &str, y: i32| {
        [
            item(k, n, Role::Link, (200, y, 600, y + 30)),
            item(k + 100, n, Role::Heading, (200, y, 600, y + 30)),
        ]
    };
    let mut w = r.os.w();
    let organic: Vec<Item> = [
        row(2, "지어낸 공식 채널", 200),
        row(3, "지어낸 짧은 영상", 300),
        row(4, "첫째 영상 제목", 400),
        row(5, "둘째 영상 제목", 500),
        row(6, "셋째 영상 제목", 600),
    ]
    .concat();
    let mut late = row(1, "지어낸 광고 상품", 100).to_vec();
    late.extend(organic.clone());
    w.links = organic;
    w.links_at = w.now + 2_200;
    w.links_then = Some((w.now + 2_700, late));
    w.infos = vec![
        (1, "https://www.googleadservices.com/pagead/aclk?x", ""),
        (2, "https://www.youtube.com/@iu", ""),
        (3, "https://www.youtube.com/shorts/a", ""),
        (4, "https://www.youtube.com/watch?v=1", ""),
        (5, "https://www.youtube.com/watch?v=2", ""),
        (6, "https://www.youtube.com/watch?v=3", ""),
    ];
    w.spots = vec![(5, (400, 515))];
    w.goes = Some((5, "youtube.com/watch?v=2".into()));
    w.full = Some(false);
    w.focus = Focus::Other;
}

fn sentence() -> Value {
    json!([
        {"op": "search_on", "s": "유튜브\n아이유"},
        {"op": "click_n", "n": 2},
        {"op": "fullscreen"}
    ])
}

#[test]
fn search_then_second_video_then_full_screen() {
    let r = rig();
    youtube_like(&r);
    let v = r.run(sentence());
    assert_eq!(last(&v).0, "done", "{v:?}");
    let did = r.os.did();
    // 둘째 '영상'을 한 번 누르고, 플레이어가 준비될 때까지 f를 다시 누른다.
    assert_eq!(
        did.iter()
            .filter(|x| x.starts_with("press"))
            .collect::<Vec<_>>(),
        ["press 5"]
    );
    let w = r.os.w();
    assert_eq!(w.full, Some(true), "{did:?}");
    // 누르기 전에 커서가 여러 걸음으로 0.3~0.5초 걸려 그 자리에 갔다.
    let (first, end) = (w.moves[0].0, w.moves[w.moves.len() - 1].0);
    assert!(w.moves.len() >= 8, "{}", w.moves.len());
    assert!((300..=500).contains(&(end - first)), "{}", end - first);
    assert_eq!(w.moves[w.moves.len() - 1].1, (400, 515));
    assert_eq!(w.pressed_at[0].1, (400, 515));
    assert!(w.pressed_at[0].0 > end);
}

#[test]
fn a_stop_says_which_step() {
    let r = rig();
    youtube_like(&r);
    r.os.w().links_at = u64::MAX;
    r.os.w().links_then = None;
    let v = r.run(sentence());
    let (st, i, msg) = last(&v);
    assert_eq!((st, i), ("fail", 1));
    assert!(
        msg.starts_with("2번째 일(2번째 누르기)에서 멈췄어요."),
        "{msg}"
    );
    assert!(r.os.did().iter().all(|x| !x.starts_with("press")));
}

#[test]
fn a_video_that_never_grows_is_said() {
    let r = rig();
    youtube_like(&r);
    r.os.w().goes = None;
    let v = r.run(sentence());
    let (st, i, msg) = last(&v);
    assert_eq!((st, i), ("fail", 2), "{msg}");
    assert!(msg.contains("영상 화면이 뜨지 않아서"), "{msg}");
}

#[test]
fn ads_tabs_and_menus_are_not_results() {
    let r = rig();
    {
        let mut w = r.os.w();
        let l = |k, n: &str, y| item(k, n, Role::Link, (200, y, 600, y + 30));
        let h = |n: &str, y| item(0, n, Role::Heading, (200, y, 600, y + 30));
        w.links = vec![
            l(1, "이미지", 10),
            l(2, "지어낸 광고 도구", 100),
            h("지어낸 광고 도구", 100),
            l(3, "지어낸 스폰서 가게", 200),
            h("지어낸 스폰서 가게", 200),
            l(4, "진짜 첫 결과", 300),
            h("진짜 첫 결과", 300),
            l(5, "진짜 둘째 결과", 400),
            h("진짜 둘째 결과", 400),
        ];
        w.infos = vec![
            (2, "https://www.google.com/aclk?sa=l", ""),
            (3, "https://shop.example/", "uEierd tads "),
        ];
    }
    let v = r.run(json!([{"op": "search_on", "s": "구글\n유튜브"}, {"op": "click_n", "n": 1}]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    assert_eq!(r.os.did()[1], "press 4");
}

/// 윈도우의 한국어 인식처럼 한 글자씩 나눠 준다. 띄어 쓴 곳은 글자 높이의 반만큼 띄운다.
fn line(text: &str, mut x: i32, y: i32) -> Vec<(String, R)> {
    let mut out = Vec::new();
    for c in text.chars() {
        if c == ' ' {
            x += 10;
            continue;
        }
        out.push((c.to_string(), (x, y, x + 18, y + 20)));
        x += 20;
    }
    out
}

#[test]
fn what_uia_cannot_name_is_clicked_by_the_letters_on_screen() {
    let r = rig();
    r.os.w().text = vec![
        line("새로 만들기", 40, 100),
        line("설정", 40, 200),
        line("설정", 700, 200),
        line("삭제", 40, 300),
        line("저장 안 함", 40, 400),
        line("여기에서 도움말을 볼 수 있어요", 40, 500),
    ];
    let v = r.run(json!([{"op": "click", "s": "새로 만들기"}]));
    assert_eq!(r.os.did(), ["click 94,110"]);
    assert_eq!(last(&v).0, "done");
    // 자리 말이 있으면 그쪽.
    r.run(json!([{"op": "click", "s": "설정", "at": "left"}]));
    assert_eq!(r.os.did(), ["click 59,210"]);
    r.run(json!([{"op": "click", "s": "설정", "at": "right"}]));
    assert_eq!(r.os.did(), ["click 719,210"]);
    // 여럿이면 번호로 묻고 번호표를 띄운다.
    let v = r.run(json!([{"op": "click", "s": "설정"}]));
    assert_eq!(choices(&v), ["설정", "설정"]);
    assert_eq!(r.os.w().shown.as_ref().unwrap().len(), 2);
    assert!(r.os.did().is_empty());
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert_eq!(r.os.did(), ["click 719,210"]);
    // 지우기 뜻은 하나뿐이어도 먼저 묻는다.
    let v = r.run(json!([{"op": "click", "s": "삭제"}]));
    assert_eq!(last(&v).2, see::ASK_RISKY);
    assert!(r.os.did().is_empty());
    r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(r.os.did(), ["click 59,310"]);
    // 뜻이 거꾸로이거나 글 속에만 있으면 묻는다.
    for say in ["저장", "도움말"] {
        let v = r.run(json!([{"op": "click", "s": say}]));
        assert_eq!(last(&v).0, "fail", "{say}");
        assert_eq!(choices(&v).len(), 1, "{say}");
        assert!(r.os.did().is_empty(), "{say}");
    }
    // 번호를 말하는 사이에 화면이 바뀌면 누르지 않는다.
    r.run(json!([{"op": "click", "s": "설정"}]));
    r.os.w().text = vec![line("설정", 40, 600)];
    let v = r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(last(&v).0, "fail");
    assert!(r.os.did().is_empty());
    // 화면에 없는 글자.
    let v = r.run(json!([{"op": "click", "s": "로그인"}]));
    assert_eq!(
        last(&v),
        ("fail", 0, "그 글자의 버튼이나 링크를 찾지 못했어요.")
    );
}

#[test]
fn names_come_first_and_heavy_names_are_asked() {
    let r = rig();
    r.os.w().items = vec![
        item(1, "설정", Role::Other, (700, 100, 760, 120)),
        item(2, "전원 끄기", Role::Other, (0, 0, 100, 20)),
        Item {
            visible: false,
            ..item(3, "약관", Role::Link, (0, 9000, 50, 9020))
        },
    ];
    r.os.w().text = vec![line("설정", 40, 100), line("설정", 700, 100)];
    r.run(json!([{"op": "click", "s": "설정"}]));
    assert_eq!(r.os.did(), ["press 1"]);
    // 말한 쪽에 이름이 없으면 그쪽 글자를 누른다.
    r.run(json!([{"op": "click", "s": "설정", "at": "left"}]));
    assert_eq!(r.os.did(), ["click 59,110"]);
    let v = r.run(json!([{"op": "click", "s": "전원 끄기"}]));
    assert_eq!(last(&v).2, see::ASK_RISKY);
    assert!(r.os.did().is_empty());
    r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(r.os.did(), ["press 2"]);
    // 한국어 글자 인식이 없어도 이름으로 찾은 것은 그대로 누르고, 못 찾으면 까닭을 말한다.
    r.os.w().no_ocr = Some(OcrFail::Korean);
    r.run(json!([{"op": "click", "s": "약관"}]));
    assert_eq!(r.os.did(), ["press 3"]);
    let v = r.run(json!([{"op": "click", "s": "로그인"}]));
    assert!(last(&v).2.contains("한국어 글자 인식"), "{}", last(&v).2);
    let v = r.run(json!([{"op": "read_screen"}]));
    assert!(last(&v).2.contains("한국어 글자 인식"));
}

#[test]
fn reading_the_screen_is_short() {
    let r = rig();
    r.os.w().text = vec![line("새로 만들기", 40, 100), line("설정", 40, 200)];
    let v = r.run(json!([{"op": "read_screen"}]));
    assert_eq!(last(&v), ("done", 0, "화면 글: 새로 만들기, 설정"));
    r.os.w().text = (0..40)
        .map(|i| line("긴 글이 이어져요", 40, i * 30))
        .collect();
    let v = r.run(json!([{"op": "read_screen"}]));
    assert!(last(&v).2.ends_with("더 있어요."));
    assert!(last(&v).2.chars().count() < 260);
    r.os.w().text = Vec::new();
    let v = r.run(json!([{"op": "read_screen"}]));
    assert_eq!(last(&v).2, "읽을 글자를 찾지 못했어요.");
    assert!(step(json!({"op": "read_screen"})).is_some());
    assert!(step(json!({"op": "read_screen", "s": "x"})).is_none());
    assert!(step(json!({"op": "click", "s": "a", "at": "left"})).is_some());
    for bad in [
        json!({"op": "click", "s": "a", "at": "x"}),
        json!({"op": "open", "s": "a", "at": "left"}),
    ] {
        assert!(step(bad).is_none());
    }
}

#[test]
fn an_open_site_tab_is_reused() {
    let r = rig();
    // 사용자 화면: Edge 한 창에 유튜브 영상 탭과 앞의 "Claude Code".
    r.os.w().wins = vec![win(1, "Claude Code - Microsoft Edge", "chrome.exe")];
    r.os.w().tabs = vec![
        "🔥코로나 이후 신종 전염병..!🔥 꿈… - YouTube - 오디오 재생 중",
        "Claude Code",
    ];
    for op in ["open", "win_go", "tab_go"] {
        let v = r.run(json!([{"op": op, "s": "유튜브"}]));
        assert_eq!(last(&v).0, "done", "{op} {v:?}");
        assert_eq!(r.os.did(), ["press 100"], "{op}");
    }
    // 새 탭을 시킨 뒤에는 새로 연다. 제목에 낱말만 든 것은 그 사이트가 아니다.
    r.run(json!([{"op": "tab_new"}, {"op": "open", "s": "유튜브"}]));
    assert!(r.os.did().iter().any(|x| x.starts_with("url ")));
    r.os.w().tabs = vec!["유튜브 - 나무위키"];
    r.os.w().addr = "claude.ai/code".into();
    r.run(json!([{"op": "open", "s": "유튜브"}]));
    assert!(r.os.did().iter().any(|x| x.starts_with("url ")));
    // 앞 탭이 이미 그 사이트면 주소로 안다.
    r.os.w().addr = "youtube.com/watch?v=1".into();
    let v = r.run(json!([{"op": "open", "s": "유튜브"}]));
    assert_eq!(last(&v).2, "이미 유튜브 화면이에요.");
    assert!(r.os.did().is_empty());
    // 여럿이면 번호로 묻는다.
    r.os.w().addr = String::new();
    r.os.w().tabs = vec!["a - YouTube", "b - YouTube"];
    let v = r.run(json!([{"op": "open", "s": "유튜브"}]));
    assert_eq!(choices(&v), ["a - YouTube", "b - YouTube"]);
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert_eq!(r.os.did(), ["press 101"]);
}

#[test]
fn the_note_keeps_only_the_latest_answer_and_nothing_when_off() {
    let r = rig();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    r.svc
        .on_note(Box::new(move |on| log.lock().unwrap().push(on)));
    r.svc.handle_note(&json!({"text": "첫 답"}));
    r.svc.handle_note(&json!({"text": " 둘째\u{7}\n답 "}));
    assert_eq!(r.svc.note().as_deref(), Some("둘째\n답"));
    r.svc.handle_note(&json!({"text": "x", "more": 1}));
    r.svc.handle_note(&json!({"text": 3}));
    assert_eq!(
        r.svc.note().as_deref(),
        Some("둘째\n답"),
        "모르는 꼴은 버린다"
    );
    r.svc.handle_note(&json!({"text": "가".repeat(1300)}));
    assert_eq!(r.svc.note().unwrap().chars().count(), 1201);
    r.svc.handle_note(&json!({"text": ""}));
    assert_eq!(r.svc.note(), None);
    r.svc.handle_note(&json!({"text": "셋째"}));
    r.svc.set_enabled(false);
    assert_eq!(r.svc.note(), None);
    r.svc.handle_note(&json!({"text": "넷째"}));
    assert_eq!(r.svc.note(), None, "꺼 두면 받지 않는다");
    assert_eq!(
        *seen.lock().unwrap(),
        [true, true, true, false, true, false]
    );
}

#[test]
fn a_youtube_video_with_sound_is_warned_about_once() {
    let r = rig();
    let title = "(3) 신기한 노래 - YouTube - 개인 - Google Chrome";
    r.os.w().wins = vec![win(1, title, "chrome.exe")];
    r.os.w().tabs.clear();
    assert!(!r.svc.look_for_video(), "소리가 없으면 조용히");
    r.os.w().sound = true;
    assert!(r.svc.look_for_video());
    assert_eq!(r.svc.note().as_deref(), Some(note::WARN));
    r.svc.handle_note(&json!({"text": "답"}));
    assert!(!r.svc.look_for_video(), "같은 영상은 한 번만");
    assert_eq!(r.svc.note().as_deref(), Some("답"));
    r.os.w().wins = vec![win(1, "다른 영상 - YouTube", "chrome.exe")];
    assert!(r.svc.look_for_video());
    r.os.w().wins = vec![win(1, "YouTube", "chrome.exe")];
    assert!(!r.svc.look_for_video(), "첫 화면은 영상이 아니다");
}

#[test]
fn browser_windows_are_named_by_page_not_by_program() {
    assert_eq!(page_title("뉴스 - Google Chrome"), "뉴스");
    assert_eq!(
        page_title("새 탭 - 개인 - Microsoft\u{200b} Edge"),
        "새 탭 - 개인"
    );
    assert_eq!(page_title("메모장"), "메모장");
}

#[test]
fn icon_words_reach_the_button_names() {
    for (say, name) in [
        ("엑스", "닫기"),
        ("X", "닫기"),
        ("톱니바퀴", "설정"),
        ("돋보기", "검색"),
        ("햄버거", "메뉴"),
        ("플러스", "추가"),
    ] {
        let got = words::pick_button(say, &["뒤로", name, "새로 고침"]);
        assert!(matches!(got, words::Pick::One(1)), "{say}");
    }
}

#[test]
fn next_window_brings_back_a_minimized_one() {
    let r = rig();
    let mut other = win(2, "접어 둔 창", "notepad.exe");
    other.minimized = true;
    r.os.w().wins = vec![win(1, "앞 창", "chrome.exe"), other];
    let v = r.run(json!([{"op": "win_next"}]));
    assert_eq!(last(&v).0, "done", "{}", last(&v).2);
}

#[test]
fn closing_the_google_window_does_not_take_any_chrome_window() {
    let r = rig();
    r.os.w().wins = vec![win(1, "은행 - Google Chrome", "chrome.exe")];
    r.os.w().tabs.clear();
    let v = r.run(json!([{"op": "win_close", "s": "구글"}]));
    assert_eq!(last(&v).0, "fail", "{}", last(&v).2);
}

#[test]
fn an_important_window_is_asked_about_before_it_is_closed_or_the_pc_is_turned_off() {
    let r = rig();
    r.run(json!([{"op": "important", "s": "on"}]));
    let out = r.run(json!([{"op": "win_close"}]));
    assert_eq!(last(&out).0, "fail", "{out:?}");
    assert_eq!(r.os.w().wins.len(), 1);
    let out = r.run(json!([{"op": "shutdown"}]));
    assert_eq!(last(&out).0, "fail", "{out:?}");
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert_eq!(r.os.w().wins.len(), 1, "취소");
    r.run(json!([{"op": "win_close"}]));
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert!(r.os.w().wins.is_empty(), "그냥 닫기");
}

#[test]
fn erasing_in_an_important_window_is_asked_about_first() {
    let r = rig();
    r.run(json!([{"op": "important", "s": "on"}]));
    for op in [
        json!({"op": "key", "s": "backspace"}),
        json!({"op": "key", "s": "delete"}),
        json!({"op": "edit", "s": "cut"}),
        json!({"op": "click", "s": "모두 지우기"}),
    ] {
        let out = r.run(json!([op]));
        assert_eq!(last(&out).0, "fail", "{out:?}");
        assert!(format!("{out:?}").contains("지울까요"), "{out:?}");
    }
    let out = r.run(json!([{"op": "click_n", "n": 1}]));
    assert!(!format!("{out:?}").contains("지울까요"), "{out:?}");
}

#[test]
fn a_close_button_in_an_important_window_is_asked_about_first() {
    let r = rig();
    r.run(json!([{"op": "important", "s": "on"}]));
    for name in ["닫기", "X", "Close"] {
        let out = r.run(json!([{"op": "click", "s": name}]));
        assert_eq!(last(&out).0, "fail", "{out:?}");
        assert!(format!("{out:?}").contains("닫을까요"), "{out:?}");
    }
}

#[test]
fn unmarking_closes_without_asking() {
    let r = rig();
    r.run(json!([{"op": "important", "s": "on"}]));
    r.run(json!([{"op": "important", "s": "off"}]));
    r.run(json!([{"op": "win_close"}]));
    assert!(r.os.w().wins.is_empty());
}

#[test]
fn dont_save_is_not_pressed_when_the_window_closed_without_asking() {
    let r = rig();
    let out = r.run(json!([{"op": "win_close"}, {"op": "click", "s": "저장 안 함"}]));
    assert_eq!(last(&out).0, "done", "{out:?}");
}

#[test]
fn small_windows_go_down() {
    let r = rig();
    let out = r.run(json!([{"op": "win_min", "s": "작은 창"}]));
    assert_eq!(last(&out).0, "done", "{out:?}");
}

#[test]
fn an_unnamed_close_waits_for_the_name_while_sound_plays() {
    let r = rig();
    r.os.w().sound = true;
    let say = |unnamed: bool| {
        r.os.w().now += 1_000;
        r.svc.handle(
            "p1",
            &json!({"id": "a1", "steps": [{"op": "tab_close"}], "unnamed": unnamed}),
        );
        r.idle();
        std::thread::sleep(Duration::from_millis(20));
        std::mem::take(&mut *lock(&r.out.0))
    };
    let v = say(true);
    let (st, _, msg) = last(&v);
    assert_eq!(st, "fail");
    assert!(msg.contains("이지스"), "{msg}");
    assert!(r.os.did().is_empty(), "{:?}", r.os.did());
    let v = say(false);
    assert!(!last(&v).2.contains("이지스"), "{v:?}");
    r.os.w().sound = false;
    let v = say(true);
    assert!(!last(&v).2.contains("이지스"), "{v:?}");
}

#[test]
fn an_unnamed_close_button_also_waits_for_the_name_while_sound_plays() {
    let r = rig();
    r.os.w().sound = true;
    for step in [
        json!({"op": "click", "s": "닫기"}),
        json!({"op": "click", "s": "창 닫기"}),
        json!({"op": "click", "s": "저장 안 함"}),
        json!({"op": "hotkey", "s": "ctrl+win+f4"}),
    ] {
        r.os.w().now += 1_000;
        r.svc
            .handle("p1", &json!({"id": "a1", "steps": [step], "unnamed": true}));
        r.idle();
        std::thread::sleep(Duration::from_millis(20));
        let v = std::mem::take(&mut *lock(&r.out.0));
        assert!(last(&v).2.contains("이지스"), "{step}: {v:?}");
    }
    assert!(r.os.did().is_empty(), "{:?}", r.os.did());
}

#[test]
fn magnify_uses_the_windows_magnifier_and_study_shot_has_its_folder() {
    let r = rig();
    let v = r.run(json!([{"op": "magnify", "s": "on"}]));
    assert_eq!(last(&v).0, "done");
    r.run(json!([{"op": "magnify", "s": "off"}]));
    assert_eq!(r.os.did(), ["keys [5b, bb]", "keys [5b, 1b]"]);
    let v = r.run(json!([{"op": "study_shot"}]));
    assert!(last(&v).2.contains("공부"), "{v:?}");
}

#[test]
fn scrolling_on_stops_by_itself_after_thirty_seconds() {
    let r = rig();
    let from = r.os.w().now;
    let v = r.run(json!([{"op": "scroll_auto", "s": "down"}]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    let took = r.os.w().now - from;
    assert!((31_000..32_500).contains(&took), "{took}");
    let did = r.os.did();
    assert_eq!(did.len(), 50, "{did:?}");
}

#[test]
fn a_file_goes_to_the_phone_only_after_a_number() {
    let r = rig();
    let sent: Arc<Mutex<Vec<String>>> = Arc::default();
    let s2 = sent.clone();
    r.svc.on_send_file(Box::new(move |d, p| {
        lock(&s2).push(format!("{d} {}", p.display()));
        Ok(())
    }));
    // 탐색기가 앞이 아니면 고르라고 한다.
    let v = r.run(json!([{"op": "send_file"}]));
    assert_eq!(last(&v).0, "fail");
    r.os.w().wins = vec![win(5, "다운로드", "explorer.exe")];
    r.os.w().picked = vec!["보고서.pdf"];
    let v = r.run(json!([{"op": "send_file"}]));
    assert_eq!(
        v.last().unwrap()["choices"],
        json!(["보내기: 보고서.pdf", "보내지 않기"])
    );
    assert!(lock(&sent).is_empty());
    let v = r.run(json!([{"op": "click_n", "n": 1}]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    assert_eq!(*lock(&sent), ["p1 보고서.pdf"]);
    r.run(json!([{"op": "send_file"}]));
    r.run(json!([{"op": "click_n", "n": 2}]));
    assert_eq!(lock(&sent).len(), 1);
}

#[test]
fn says_it_was_not_pressed_only_when_nothing_at_all_changed() {
    let r = rig();
    r.os.w().items = vec![item(1, "확인하기", Role::Other, (0, 0, 100, 40))];
    r.os.w().screen = Some(7);
    let v = r.run(json!([{"op": "click", "s": "확인하기"}]));
    assert_eq!(last(&v), ("done", 0, flow::NOT_PRESSED));
    // 소리가 나는 중이거나 화면을 못 읽으면 말하지 않는다.
    r.os.w().sound = true;
    let v = r.run(json!([{"op": "click", "s": "확인하기"}]));
    assert_eq!(last(&v).2, "눌렀어요.");
    r.os.w().sound = false;
    r.os.w().screen = None;
    let v = r.run(json!([{"op": "click", "s": "확인하기"}]));
    assert_eq!(last(&v).2, "눌렀어요.");
}

#[test]
fn saving_that_asks_for_a_name_is_not_called_saved() {
    let r = rig();
    r.os.w().wins = vec![win(1, "제목 없음 - 메모장", "notepad.exe")];
    let v = r.run(json!([{"op": "edit", "s": "save"}]));
    assert_eq!(last(&v).0, "done", "{v:?}");
    r.os.w().wins = vec![win(9, "다른 이름으로 저장", "notepad.exe")];
    let v = r.run(json!([{"op": "edit", "s": "save"}]));
    assert_eq!(last(&v), ("fail", 0, flow::NOT_SAVED));
}

#[test]
fn a_word_the_first_reading_missed_is_read_again() {
    let r = rig();
    r.os.w().items.clear();
    // 첫 방법은 '복사'를 '목사'로 읽고 '알림'은 빠뜨린다.
    r.os.w().text = vec![line("목사", 40, 100)];
    r.os.w().again = vec![line("복사", 40, 100), line("알림", 40, 200)];
    for (say, at) in [("복사", "click 59,110"), ("알림", "click 59,210")] {
        r.os.w().log.clear();
        let v = r.run(json!([{"op": "click", "s": say}]));
        assert_eq!(last(&v).0, "done", "{say}: {}", last(&v).2);
        assert!(r.os.w().log.iter().any(|l| l == at), "{:?}", r.os.w().log);
    }
    // 어느 방법으로도 꼭 같게 읽히지 않으면 누르지 않는다.
    r.os.w().log.clear();
    let v = r.run(json!([{"op": "click", "s": "검색"}]));
    assert_eq!(last(&v).0, "fail");
    assert!(!r.os.w().log.iter().any(|l| l.starts_with("click")));
}
