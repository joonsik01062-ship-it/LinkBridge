//! 말로 조작을 진짜 Windows 화면에서 해 보는 시험(메모장에 적고 다시 읽기, 웹 페이지의 단추 누르기, 소리 크기).
//! 대화형 화면이 없거나 필요한 것이 없으면 `LIVE 건너뜀`과 `::warning::`을 남기고 끝낸다(통과로 보이지만 **확인한 것이 아니다**).
//! 실행: `cargo test -p lb-net --test voice_live -- --ignored --nocapture --test-threads=1`
//! 주의: 메모장과 기본 브라우저를 열고 글자를 넣는다. 이 시험이 연 창만 닫는다.
//! 러너는 관리자 권한으로 돌아 서비스가 늘 거절하므로, '관리자 창' 판정 하나만 '보통'으로 바꾼 [`Runner`]로 서비스를 돌린다.
#![cfg(windows)]

use lb_core::frame::MsgType;
use lb_core::message::Message;
use lb_net::screen_source::Sink;
use lb_net::voice::{
    Acted, App, Arrange, Focus, Gate, Item, Media, Place, VoiceOs, VoiceService, Win,
};
use lb_net::voice_real::RealOs;
use lb_net::voice_words::{pick, Pick};
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::os::windows::process::CommandExt;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const CTRL: u16 = 0x11;

fn skip(why: &str) {
    println!("::warning::LIVE 건너뜀: {why}");
}

/// 화면에 손댈 수 있을 때만 준다.
fn desk() -> Option<RealOs> {
    lb_os::dpi::make_thread_aware();
    let d = lb_os::input_desktop();
    if d.as_deref() != Some("Default") {
        skip(&format!("대화형 화면이 없다({d:?})"));
        return None;
    }
    let os = RealOs::new(None);
    println!("LIVE 앞 창 상태: {:?}", os.gate());
    Some(os)
}

struct Runner(RealOs);

macro_rules! same_as_real {
    ($($f:ident($($a:ident: $t:ty),*) -> $r:ty;)*) => {
        $(fn $f(&self, $($a: $t),*) -> $r { self.0.$f($($a),*) })*
    };
}

impl VoiceOs for Runner {
    fn gate(&self) -> Gate {
        match self.0.gate() {
            Gate::Admin => Gate::Free,
            g => g,
        }
    }
    fn sleep(&self, ms: u64) {
        self.0.sleep(ms);
    }
    same_as_real! {
        supported() -> bool;
        now_ms() -> u64;
        front() -> Option<Win>;
        windows() -> Vec<Win>;
        is_browser(exe: &str) -> bool;
        address(id: u64) -> Option<String>;
        open_url(url: &str) -> bool;
        apps() -> Vec<App>;
        launch(app: &App) -> bool;
        open_place(t: &'static str) -> bool;
        focus_window(id: u64) -> bool;
        close_window(id: u64) -> bool;
        arrange(id: u64, how: Arrange) -> Acted;
        monitor_count() -> usize;
        show_desktop() -> bool;
        tabs(id: u64) -> Vec<Item>;
        items(id: u64) -> Vec<Item>;
        page_links(id: u64) -> Vec<Item>;
        press(key: u64) -> Acted;
        ext_tabs() -> Vec<(i64, String)>;
        ext_select(id: i64) -> bool;
        in_page(key: u64) -> bool;
        focus() -> Focus;
        place() -> Place;
        class(id: u64) -> String;
        belongs(id: u64, parent: u64) -> bool;
        chord(keys: &[u16]) -> bool;
        type_text(t: &str) -> bool;
        wheel(id: Option<u64>, n: i32) -> bool;
        media(m: Media) -> Acted;
        volume() -> Option<(u8, bool)>;
        set_volume(l: Option<u8>, m: Option<bool>) -> bool;
        brightness() -> Option<u8>;
        set_brightness(l: u8) -> bool;
        lock_screen() -> bool;
        sleep_now() -> bool;
        screenshot() -> Option<String>;
        power_off(restart: bool, s: u32) -> bool;
        power_abort() -> bool;
        battery() -> Option<(u8, bool)>;
        clock() -> Option<(u8, u8)>;
        network() -> Option<(String, bool)>;
    }
}

#[derive(Default)]
struct Out(Mutex<Vec<Value>>);

impl Sink for Out {
    fn send_ctl(&self, _d: &str, _t: MsgType, m: Message) -> bool {
        if let Message::Other(_, v) = m {
            self.0.lock().unwrap().push(v);
        }
        true
    }
    fn send_data(&self, _d: &str, _b: Vec<u8>) -> bool {
        true
    }
    fn set_fast(&self, _on: bool) {}
}

/// 폰이 하듯 단계 목록을 보내고 마지막 답까지 기다린다.
struct Phone {
    out: Arc<Out>,
    svc: Arc<VoiceService>,
    n: AtomicU32,
}

impl Phone {
    fn new() -> Phone {
        let out = Arc::new(Out::default());
        let os = Arc::new(Runner(RealOs::new(None)));
        Phone {
            svc: VoiceService::new(os, out.clone(), true, Box::new(|_| true)),
            out,
            n: AtomicU32::new(0),
        }
    }
    /// (끝난 꼴, 멈춘 단계, 말).
    fn say(&self, steps: Value) -> (String, u64, String) {
        std::thread::sleep(Duration::from_millis(300)); // 1초에 넷까지
        let id = format!("t{}", self.n.fetch_add(1, Ordering::SeqCst));
        let t = Instant::now();
        self.svc
            .handle("live", &json!({"id": id, "steps": steps.clone()}));
        let end = until(60_000, || {
            let all = self.out.0.lock().unwrap();
            all.iter()
                .find(|v| v["id"] == id && v["st"] != "ok")
                .cloned()
        });
        let Some(v) = end else {
            panic!("60초 안에 답이 없다: {steps}");
        };
        let g = |k: &str| v[k].as_str().unwrap_or_default().to_string();
        println!(
            "LIVE {steps} → {} {} {} ({:?})",
            g("st"),
            v["i"],
            g("msg"),
            t.elapsed()
        );
        (g("st"), v["i"].as_u64().unwrap_or(99), g("msg"))
    }
}

fn until<T>(ms: u64, mut f: impl FnMut() -> Option<T>) -> Option<T> {
    let t = Instant::now();
    loop {
        if let Some(x) = f() {
            return Some(x);
        }
        if t.elapsed() > Duration::from_millis(ms) {
            return None;
        }
        std::thread::sleep(Duration::from_millis(150));
    }
}

/// `old`에 없던 창이 뜨기를 기다려 앞으로 가져온다.
fn new_window(os: &RealOs, old: &[Win], ms: u64, want: impl Fn(&Win) -> bool) -> Option<Win> {
    let w = until(ms, || {
        os.windows()
            .into_iter()
            .find(|w| want(w) && !old.iter().any(|o| o.id == w.id))
    })?;
    until(3_000, || {
        os.focus_window(w.id);
        os.front().filter(|f| f.id == w.id)
    })
}

fn named(items: &[Item], names: &[&str]) -> Option<u64> {
    items
        .iter()
        .find(|i| i.visible && names.iter().any(|n| i.name.starts_with(n)))
        .map(|i| i.key)
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_notepad() {
    let Some(os) = desk() else { return };
    let t = Instant::now();
    let apps = os.apps();
    println!("LIVE 프로그램 {}개, {:?}", apps.len(), t.elapsed());
    assert!(!apps.is_empty(), "시작 메뉴를 읽지 못했다");
    let Some(note) = apps
        .iter()
        .find(|a| a.exe == "notepad.exe" || a.name == "Notepad" || a.name == "메모장")
    else {
        return skip("시작 메뉴에 메모장이 없다");
    };
    let old = os.windows();
    assert!(os.launch(note), "메모장을 열지 못했다");
    let Some(w) = new_window(&os, &old, 15_000, |w| w.exe == "notepad.exe") else {
        return skip("메모장 창이 앞에 뜨지 않았다");
    };
    println!("LIVE 메모장 열기: 됨");

    let focus = until(3_000, || Some(os.focus()).filter(|f| *f == Focus::Edit));
    let text = "안녕 LinkBridge 123";
    let typed = os.type_text(text);
    let read = until(3_000, || {
        lb_os::voice_os::ui_text(w.id).filter(|t| t.contains(text))
    });
    let menu = named(&os.items(w.id), &["File", "파일"]).map(|k| os.press(k));
    os.chord(&[0x1B]);
    os.chord(&[0x1B]);
    // 저장할지 묻지 않게 비우고 닫는다.
    os.chord(&[CTRL, u16::from(b'A')]);
    os.chord(&[0x08]);
    std::thread::sleep(Duration::from_millis(300));
    os.close_window(w.id);

    println!("LIVE 글자 칸 알아보기: {focus:?}, 메뉴 누르기: {menu:?}");
    assert!(typed && read.is_some(), "적은 글을 다시 읽지 못했다");
    assert_eq!(focus, Some(Focus::Edit), "글자 칸을 알아보지 못했다");
    assert!(
        menu.is_some_and(|a| a != Acted::Failed),
        "파일 메뉴를 이름으로 누르지 못했다"
    );
    println!("LIVE 메모장에 적고 다시 읽기·이름으로 누르기: 됨");
}

const PAGE: &str = "<!doctype html><meta charset=utf-8><title>LBVOICE</title>\
<a href='#one'><h3>LBFIRST</h3></a><a href='#two'><h3>LBSECOND</h3></a>\
<button onclick=\"document.title='LBPRESSED'\">LBBUTTON</button>\
<input type=password aria-label=LBSECRET><input type=text aria-label=LBTEXT>";

/// 이 컴퓨터 안에서만 보이는 작은 페이지. `/2`의 제목은 LBPAGE2. 받은 횟수를 센다.
fn serve() -> std::io::Result<(u16, Arc<AtomicU32>)> {
    let l = std::net::TcpListener::bind("127.0.0.1:0")?;
    let port = l.local_addr()?.port();
    let hits = Arc::new(AtomicU32::new(0));
    let count = hits.clone();
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let _ = s.set_read_timeout(Some(Duration::from_secs(1)));
            let mut b = [0u8; 4096];
            let n = s.read(&mut b).unwrap_or(0);
            let ask = String::from_utf8_lossy(&b[..n]).into_owned();
            let path = ask.split(' ').nth(1).unwrap_or("/").to_string();
            let page = match path.as_str() {
                "/" => PAGE.to_string(),
                "/2" | "/3" => PAGE.replace("LBVOICE", &format!("LBPAGE{}", &path[1..])),
                _ => String::new(),
            };
            if !page.is_empty() {
                count.fetch_add(1, Ordering::SeqCst);
            }
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{page}",
                page.len()
            );
        }
    });
    Ok((port, hits))
}

fn titled(os: &RealOs, t: &str, ms: u64) -> Option<Win> {
    until(ms, || {
        os.windows().into_iter().find(|w| w.title.contains(t))
    })
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_browser() {
    let Some(os) = desk() else { return };
    let (port, hits) = serve().expect("시험 페이지");
    let at = |p: &str| format!("http://127.0.0.1:{port}/{p}");
    if !os.open_url(&at("")) {
        return skip("기본 브라우저를 열지 못했다");
    }
    let mut w = titled(&os, "LBVOICE", 25_000);
    if w.is_none() {
        let seen: Vec<String> = os.windows().into_iter().map(|w| w.exe).collect();
        println!(
            "LIVE 기본 브라우저로는 안 떴다. 뜬 창: {seen:?}, 받은 횟수 {}",
            hits.load(Ordering::SeqCst)
        );
        let edge = r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe";
        let _ = std::process::Command::new(edge)
            .args(["--no-first-run", "--no-default-browser-check", &at("")])
            .spawn();
        w = titled(&os, "LBVOICE", 30_000);
    }
    let Some(w) = w else {
        return skip("시험 페이지가 브라우저 창에 뜨지 않았다");
    };
    println!("LIVE 브라우저: {}", w.exe);
    let mut bad: Vec<&str> = Vec::new();
    let mut must = |ok: bool, what: &'static str| {
        println!("LIVE {what}: {}", if ok { "됨" } else { "안 됨" });
        if !ok {
            bad.push(what);
        }
    };
    until(3_000, || {
        os.focus_window(w.id);
        os.front().filter(|f| f.id == w.id)
    });
    // 탭 셋을 만든다(같은 브라우저에 뜨게 그 프로그램에 바로 넘긴다).
    for p in ["2", "3"] {
        let _ = std::process::Command::new(path_of(&w)).arg(at(p)).spawn();
        must(
            titled(&os, &format!("LBPAGE{p}"), 15_000).is_some(),
            "새 탭에 페이지 열기",
        );
    }
    let t = Instant::now();
    let tabs = until(8_000, || Some(os.tabs(w.id)).filter(|t| t.len() >= 3));
    println!(
        "LIVE 탭 읽기 {:?}: {}개",
        t.elapsed(),
        tabs.as_ref().map_or(0, Vec::len)
    );
    must(tabs.is_some(), "탭 셋 읽기");

    let me = Phone::new();
    let go = |s: &str| json!([{"op": "tab_go", "s": s}]);
    let st = me.say(go("LBPAGE2"));
    must(
        st.0 == "done" && titled(&os, "LBPAGE2", 3_000).is_some(),
        "탭을 이름으로 가기",
    );
    me.say(json!([{"op": "tab_n", "n": 1}]));
    must(
        titled(&os, "LBVOICE", 3_000).is_some(),
        "첫 번째 탭으로 가기",
    );

    let n = hits.load(Ordering::SeqCst);
    me.say(json!([{"op": "reload"}]));
    must(
        until(5_000, || (hits.load(Ordering::SeqCst) > n).then_some(())).is_some(),
        "새로 고침",
    );
    must(
        until(8_000, || {
            Some(os.page_links(w.id)).filter(|l| l.iter().any(|i| i.name.contains("LBFIRST")))
        })
        .is_some(),
        "페이지의 링크 읽기",
    );
    me.say(json!([{"op": "click_n", "n": 2}]));
    must(
        until(3_000, || os.address(w.id).filter(|a| a.contains("#two"))).is_some(),
        "두 번째 결과 누르기",
    );
    me.say(json!([{"op": "back"}]));
    must(
        until(3_000, || os.address(w.id).filter(|a| !a.contains("#two"))).is_some(),
        "뒤로 가기",
    );
    me.say(json!([{"op": "click", "s": "LBBUTTON"}]));
    must(
        titled(&os, "LBPRESSED", 3_000).is_some(),
        "단추를 이름으로 누르기",
    );

    let st = me.say(json!([{"op": "click", "s": "LBSECRET"}, {"op": "type", "s": "abc"}]));
    must(
        st.0 == "fail" && st.1 == 1 && st.2.contains("비밀번호"),
        "비밀번호 칸에 적기 거절",
    );
    let st = me.say(json!([{"op": "click", "s": "LBTEXT"}, {"op": "type", "s": "안녕"}]));
    must(st.0 == "done", "페이지의 글자 칸에 적기");

    let st = me.say(json!([{"op": "open", "s": "구글"}, {"op": "search", "s": "linkbridge"}]));
    let seen = until(8_000, || {
        let f = os.front().filter(|f| os.is_browser(&f.exe))?;
        os.address(f.id)
            .filter(|a| a.contains("google.") && a.contains("linkbridge"))
    });
    must(st.0 == "done" && seen.is_some(), "구글 열어서 검색");
    if let Some(f) = os.front().filter(|f| os.is_browser(&f.exe)) {
        os.close_window(f.id);
    }
    os.close_window(w.id);
    assert!(bad.is_empty(), "안 된 것: {bad:?}");
}

fn path_of(w: &Win) -> String {
    match w.exe.as_str() {
        "chrome.exe" => r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        "firefox.exe" => r"C:\Program Files\Mozilla Firefox\firefox.exe",
        _ => r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
    }
    .to_string()
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_program_names() {
    let Some(os) = desk() else { return };
    let apps = os.apps();
    let names: Vec<&str> = apps.iter().map(|a| a.name.as_str()).collect();
    println!("LIVE 시작 메뉴: {names:?}");
    let find = |q: &str| match pick(q, &names) {
        Pick::One(i) => Some(names[i]),
        _ => None,
    };
    let mut both = 0;
    for (ko, en) in [
        ("메모장", "notepad"),
        ("엣지", "edge"),
        ("크롬", "chrome"),
        ("파이어폭스", "firefox"),
        ("계산기", "calculator"),
        ("그림판", "paint"),
        ("제어판", "control panel"),
        ("작업 관리자", "task manager"),
    ] {
        let (a, b) = (find(ko), find(en));
        println!("LIVE 이름 찾기 {ko}: {a:?} / {en}: {b:?}");
        both += u32::from(a.is_some() && a == b);
    }
    assert!(find("메모장").is_some() && find("메모장") == find("notepad"));
    assert!(
        both >= 2,
        "한국어와 영어 이름이 같은 프로그램으로 이어지지 않는다"
    );
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_right_window_only() {
    let Some(os) = desk() else { return };
    let me = Phone::new();
    let old = os.windows();
    let note = |w: &Win| w.exe == "notepad.exe";
    let st = me.say(json!([{"op": "open", "s": "메모장"}, {"op": "type", "s": "첫 줄 abc"}]));
    let Some(a) = new_window(&os, &old, 3_000, note) else {
        return skip("메모장 창이 앞에 뜨지 않았다");
    };
    let read = |w: &Win| lb_os::voice_os::ui_text(w.id).unwrap_or_default();
    let first = until(3_000, || Some(read(&a)).filter(|t| t.contains("첫 줄 abc"))).is_some();

    // 다른 메모장이 끼어드는 동안 긴 글을 적는다.
    let old = os.windows();
    let _ = std::process::Command::new("notepad.exe").spawn();
    let Some(b) = new_window(&os, &old, 15_000, note) else {
        os.close_window(a.id);
        return skip("두 번째 메모장 창이 뜨지 않았다");
    };
    until(3_000, || {
        os.focus_window(a.id);
        os.front().filter(|f| f.id == a.id)
    });
    let id = b.id;
    let thief = std::thread::spawn(move || {
        for _ in 0..4 {
            std::thread::sleep(Duration::from_millis(350));
            lb_os::focus_window(id);
        }
    });
    let long = "가나다라마바사아자차".repeat(45);
    let end = me.say(json!([{"op": "type", "s": long}, {"op": "key", "s": "enter"}]));
    let _ = thief.join();
    let (ta, tb) = (read(&a), read(&b));
    println!(
        "LIVE 끼어들기: 맞는 창에 {}자, 다른 창에 {}자, 답 {}",
        ta.chars().count(),
        tb.chars().count(),
        end.0
    );
    for w in [&a, &b] {
        until(2_000, || {
            os.focus_window(w.id);
            os.front().filter(|f| f.id == w.id)
        });
        if os.front().is_some_and(|f| f.id == w.id) {
            os.chord(&[CTRL, u16::from(b'A')]);
            os.chord(&[0x08]);
            std::thread::sleep(Duration::from_millis(300));
        }
        os.close_window(w.id);
    }
    assert!(st.0 == "done" && first, "연 메모장에 적지 못했다");
    assert!(tb.trim().is_empty(), "다른 창에 글이 들어갔다");
    println!("LIVE 다른 창이 끼어들어도 그 창에는 안 적기: 됨");
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_refuses_command_windows() {
    const NEW_CONSOLE: u32 = 0x10;
    let Some(os) = desk() else { return };
    let me = Phone::new();
    let steps = [
        json!([{"op": "type", "s": "dir"}]),
        json!([{"op": "key", "s": "enter"}]),
        json!([{"op": "edit", "s": "paste"}]),
    ];
    let old = os.windows();
    let cmd = std::process::Command::new("cmd.exe")
        .args(["/k", "title LBCMD"])
        .creation_flags(NEW_CONSOLE)
        .spawn();
    if let Some(w) = new_window(&os, &old, 10_000, |w| w.title.contains("LBCMD")) {
        println!("LIVE 명령 창: {} / {}", w.exe, os.class(w.id));
        let all: Vec<String> = steps.iter().map(|s| me.say(s.clone()).0).collect();
        if let Ok(mut c) = cmd {
            let _ = c.kill();
        }
        assert!(all.iter().all(|s| s == "fail"), "{all:?}");
        println!("LIVE 명령 창에 적기 거절: 됨");
    } else {
        skip("명령 창이 앞에 뜨지 않았다");
    }
    // 실행 창(Win+R).
    os.chord(&[0x5B, u16::from(b'R')]);
    let run = until(5_000, || {
        os.front()
            .filter(|w| w.exe == "explorer.exe" && os.class(w.id) == "#32770")
    });
    if run.is_none() {
        return skip("실행 창이 뜨지 않았다");
    }
    let all: Vec<String> = steps.iter().map(|s| me.say(s.clone()).0).collect();
    os.chord(&[0x1B]);
    assert!(all.iter().all(|s| s == "fail"), "{all:?}");
    println!("LIVE 실행 창에 적기 거절: 됨");
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_system() {
    let Some(os) = desk() else { return };
    println!("LIVE 네트워크 읽기: {}", os.network().is_some());
    println!("LIVE 배터리 읽기: {}", os.battery().is_some());
    println!("LIVE 밝기 읽기: {:?}", os.brightness());
    assert!(os.clock().is_some());
    let Some((v, m)) = os.volume() else {
        return skip("소리 장치가 없다");
    };
    let want = if v >= 50 { 20 } else { 70 };
    let set = os.set_volume(Some(want), None);
    let now = os.volume();
    os.set_volume(Some(v), Some(m));
    assert!(set, "소리 크기를 바꾸지 못했다");
    assert!(now.is_some_and(|(x, _)| x.abs_diff(want) <= 1), "{now:?}");
    println!("LIVE 소리 크기 바꾸고 되돌리기: 됨");
}
