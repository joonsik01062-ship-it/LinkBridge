//! 말로 조작을 진짜 Windows 화면에서 해 보는 시험(메모장에 적고 다시 읽기, 웹 페이지의 단추 누르기, 소리 크기).
//! 대화형 화면이 없거나 필요한 것이 없으면 `LIVE 건너뜀`과 `::warning::`을 남기고 끝낸다(통과로 보이지만 **확인한 것이 아니다**).
//! 실행: `cargo test -p lb-net --test voice_live -- --ignored --nocapture --test-threads=1`
//! 주의: 메모장과 기본 브라우저를 열고 글자를 넣는다. 이 시험이 연 창만 닫는다.
//! 러너는 관리자 권한으로 돌아 서비스가 거절하므로(관리자 창), 서비스 아래의 `RealOs`를 바로 부른다.
#![cfg(windows)]

use lb_net::voice::{Acted, Focus, Item, VoiceOs, Win};
use lb_net::voice_real::RealOs;
use std::io::{Read, Write};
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
<input type=password aria-label=LBSECRET>";

/// 이 컴퓨터 안에서만 보이는 작은 페이지.
fn serve() -> std::io::Result<u16> {
    let l = std::net::TcpListener::bind("127.0.0.1:0")?;
    let port = l.local_addr()?.port();
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let _ = s.set_read_timeout(Some(Duration::from_secs(1)));
            let _ = s.read(&mut [0u8; 4096]);
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{PAGE}",
                PAGE.len()
            );
        }
    });
    Ok(port)
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_browser() {
    let Some(os) = desk() else { return };
    let port = serve().expect("시험 페이지");
    let old = os.windows();
    if !os.open_url(&format!("http://127.0.0.1:{port}/")) {
        return skip("기본 브라우저를 열지 못했다");
    }
    let Some(w) = new_window(&os, &old, 30_000, |w| w.title.contains("LBVOICE")) else {
        return skip("시험 페이지가 새 브라우저 창에 뜨지 않았다");
    };
    let t = Instant::now();
    let links = until(8_000, || {
        Some(os.page_links(w.id)).filter(|l| l.iter().any(|i| i.name.contains("LBFIRST")))
    });
    println!(
        "LIVE 링크 읽기 {:?}: {}개",
        t.elapsed(),
        links.map_or(0, |l| l.len())
    );
    let tabs = os.tabs(w.id);
    let tab = tabs.iter().any(|t| t.name.contains("LBVOICE"));
    println!(
        "LIVE 탭 {}개, 시험 탭 찾음: {tab}, 주소: {}",
        tabs.len(),
        os.address(w.id).is_some()
    );

    let t = Instant::now();
    let items = os.items(w.id);
    println!("LIVE 누를 것 {}개, {:?}", items.len(), t.elapsed());
    let secret = named(&items, &["LBSECRET"]).map(|k| os.press(k));
    let focus = until(3_000, || Some(os.focus()).filter(|f| *f == Focus::Password));
    let button = named(&os.items(w.id), &["LBBUTTON"]).map(|k| os.press(k));
    let pressed = until(3_000, || {
        os.windows()
            .into_iter()
            .find(|x| x.id == w.id && x.title.contains("LBPRESSED"))
    });
    os.close_window(w.id);

    println!("LIVE 비밀번호 칸 누르기 {secret:?} → {focus:?}, 단추 {button:?}");
    assert!(tab, "탭 줄을 읽지 못했다");
    assert!(pressed.is_some(), "단추를 이름으로 누르지 못했다");
    assert_eq!(
        focus,
        Some(Focus::Password),
        "비밀번호 칸을 알아보지 못했다"
    );
    println!("LIVE 브라우저 탭·단추·비밀번호 칸: 됨");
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
