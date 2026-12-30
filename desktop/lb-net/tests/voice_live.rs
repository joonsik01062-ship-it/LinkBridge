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
    Acted, App, Arrange, Focus, Gate, Item, Media, Mouse, OcrFail, Place, Pointer, ScreenLines,
    VoiceOs, VoiceService, Win,
};
use lb_net::voice_real::RealOs;
use lb_net::voice_words::{pick, Pick};
use serde_json::{json, Value};
use std::io::{Read, Write};
use std::os::windows::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

const CTRL: u16 = 0x11;

fn skip(why: &str) {
    println!("::warning::LIVE 건너뜀: {why}");
}

/// 시험 하나는 90초까지. 넘으면 어느 시험인지 적고 전체를 실패로 끝낸다(끝없이 기다리지 않게).
fn limit(test: &'static str) -> mpsc::Sender<()> {
    let (tx, rx) = mpsc::channel::<()>();
    std::thread::spawn(move || {
        if rx.recv_timeout(Duration::from_secs(90)) == Err(mpsc::RecvTimeoutError::Timeout) {
            println!("LIVE 90초가 지나도 안 끝난 시험: {test}");
            std::process::exit(3);
        }
    });
    tx
}

/// 입출력을 물려주지 않고 띄운다(띄운 것이 남아도 시험이 끝나게).
fn quiet(exe: impl AsRef<std::ffi::OsStr>) -> Command {
    let mut c = Command::new(exe);
    c.stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    c
}

/// 창을 닫는다. 러너에서 켠 창은 모두 관리자 창이라 제품은 닫지 않는다. 그때만 제품과 같은 부탁(WM_CLOSE)을
/// 시험용 작은 프로그램이 대신 보낸다.
fn shut(os: &RealOs, id: u64) -> bool {
    if os.close_window(id) {
        return true;
    }
    println!(
        "LIVE 제품은 창을 닫지 않았다: 관리자 창 {}",
        os.admin_window(id)
    );
    static EXE: OnceLock<Option<PathBuf>> = OnceLock::new();
    let exe = EXE.get_or_init(|| compile(&temp("lbclose"), CLOSER));
    let Some(exe) = exe.as_ref().filter(|_| os.admin_window(id)) else {
        return false;
    };
    quiet(exe)
        .arg(id.to_string())
        .status()
        .is_ok_and(|s| s.success())
}

const CLOSER: &str = r#"
using System; using System.Runtime.InteropServices;
class C {
  [DllImport("user32.dll")] static extern bool PostMessage(IntPtr h, uint m, IntPtr w, IntPtr l);
  static int Main(string[] a) { return PostMessage(new IntPtr(long.Parse(a[0])), 0x10, IntPtr.Zero, IntPtr.Zero) ? 0 : 1; }
}"#;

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

struct Runner {
    os: RealOs,
    /// 글을 적기 바로 전(글자 칸인지 물을 때) 앞을 가로챌 창.
    thief: Arc<Mutex<Option<u64>>>,
    /// 닫기를 제품 규칙 그대로 한다.
    strict: Arc<AtomicBool>,
    /// 마지막으로 띄운 번호표의 자리들(1번부터).
    marks: Spots,
    /// 유튜브·구글 대신 지어낸 페이지를 여는 포트(0이면 진짜 주소 그대로).
    site: Arc<AtomicU32>,
    /// 커서를 옮긴 것과 누른 것의 기록.
    trail: Trail,
}

/// (언제, 무엇, 자리).
type Trail = Arc<Mutex<Vec<(Instant, &'static str, (i32, i32))>>>;

/// 진짜 주소 ↔ 지어낸 페이지의 길.
const FAKES: [(&str, &str); 2] = [("www.youtube.com/", "yt/"), ("www.google.com/", "g/")];

fn edge(url: &str) -> bool {
    let edge = r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe";
    quiet(edge)
        .args(["--no-first-run", "--no-default-browser-check", url])
        .spawn()
        .is_ok()
}

type R = (i32, i32, i32, i32);
type Spots = Arc<Mutex<Vec<R>>>;

fn not_admin(g: Gate) -> Gate {
    match g {
        Gate::Admin => Gate::Free,
        g => g,
    }
}

macro_rules! same_as_real {
    ($($f:ident($($a:ident: $t:ty),*) -> $r:ty;)*) => {
        $(fn $f(&self, $($a: $t),*) -> $r { self.os.$f($($a),*) })*
    };
}

impl VoiceOs for Runner {
    fn open_url(&self, url: &str) -> bool {
        let port = self.site.load(Ordering::SeqCst);
        if port == 0 {
            return self.os.open_url(url);
        }
        let fake = FAKES.iter().fold(url.to_string(), |u, (real, path)| {
            u.replace(
                &format!("https://{real}"),
                &format!("http://127.0.0.1:{port}/{path}"),
            )
        });
        edge(&fake)
    }
    fn address(&self, id: u64) -> Option<String> {
        let a = self.os.address(id)?;
        let port = self.site.load(Ordering::SeqCst);
        if port == 0 {
            return Some(a);
        }
        let a = a.trim_start_matches("http://");
        Some(FAKES.iter().fold(a.to_string(), |u, (real, path)| {
            u.replace(&format!("127.0.0.1:{port}/{path}"), real)
        }))
    }
    fn cursor_to(&self, x: i32, y: i32) -> Option<(i32, i32)> {
        let got = self.os.cursor_to(x, y);
        if let Some(at) = got {
            self.trail
                .lock()
                .unwrap()
                .push((Instant::now(), "move", at));
        }
        got
    }
    fn press(&self, key: u64) -> Acted {
        let at = self.os.cursor_at().unwrap_or((-1, -1));
        self.trail
            .lock()
            .unwrap()
            .push((Instant::now(), "press", at));
        self.os.press(key)
    }
    fn close_window(&self, id: u64) -> bool {
        if self.strict.load(Ordering::SeqCst) {
            return self.os.close_window(id);
        }
        shut(&self.os, id)
    }
    fn page_tree(&self, id: u64) -> Option<lb_net::voice::PageTree> {
        self.os.page_tree(id)
    }
    fn show_marks(&self, id: u64, r: &[R]) -> bool {
        *self.marks.lock().unwrap() = r.to_vec();
        self.os.show_marks(id, r)
    }
    fn gate(&self) -> Gate {
        not_admin(self.os.gate())
    }
    fn sleep(&self, ms: u64) {
        self.os.sleep(ms);
    }
    fn pointer(&self) -> Option<Pointer> {
        let mut p = self.os.pointer()?;
        p.gate = not_admin(p.gate);
        Some(p)
    }
    fn focus(&self) -> Focus {
        if let Some(id) = self.thief.lock().unwrap().take() {
            let came = until(2_000, || {
                lb_os::focus_window(id);
                self.os.front().filter(|f| f.id == id)
            });
            println!("LIVE 다른 창이 앞을 가로챔: {}", came.is_some());
            assert!(came.is_some(), "가로채지 못해서 시험이 안 된다");
        }
        self.os.focus()
    }
    same_as_real! {
        supported() -> bool;
        now_ms() -> u64;
        front() -> Option<Win>;
        windows() -> Vec<Win>;
        is_browser(exe: &str) -> bool;
        apps() -> Vec<App>;
        launch(app: &App) -> bool;
        open_place(t: &'static str) -> bool;
        focus_window(id: u64) -> bool;
        admin_window(id: u64) -> bool;
        focus_page(id: u64) -> bool;
        wheel_lines(id: u64, n: i32) -> bool;
        cursor_at() -> Option<(i32, i32)>;
        main_screen() -> Option<(i32, i32)>;
        media_seek(d: i32) -> Acted;
        screen_off() -> bool;
        cpu() -> Option<u8>;
        memory() -> Option<(u64, u64)>;
        disk() -> Option<(String, u64, u64)>;
        uptime_s() -> Option<u64>;
        os_name() -> Option<String>;
        local_ip() -> Option<String>;
        arrange(id: u64, how: Arrange) -> Acted;
        monitor_count() -> usize;
        show_desktop() -> bool;
        tabs(id: u64) -> Vec<Item>;
        items(id: u64) -> Vec<Item>;
        spot(key: u64) -> Option<(i32, i32)>;
        link_info(key: u64) -> Option<(String, String)>;
        fills_screen(id: u64) -> Option<bool>;
        page_links(id: u64) -> Vec<Item>;
        mark_items(id: u64) -> (Vec<Item>, Option<bool>);
        keep_marks(keys: &[u64]) -> ();
        same_mark(old: u64, new: u64) -> bool;
        hide_marks() -> bool;
        sample(r: &[(i32, i32, i32, i32)]) -> Option<Vec<Vec<[u8; 3]>>>;
        ext_tabs() -> Vec<(i64, String)>;
        ext_select(id: i64) -> bool;
        in_page(key: u64) -> bool;
        toggled(key: u64) -> Option<bool>;
        mouse(b: Mouse, n: u8, at: &Pointer) -> bool;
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
        screen_text(id: u64, page: bool, pass: u8) -> Result<ScreenLines, OcrFail>;
        window_rect(id: u64) -> Option<(i32, i32, i32, i32)>;
        click_point(id: u64, x: i32, y: i32) -> bool;
        sound_playing() -> bool;
        shell_windows() -> Vec<u64>;
        shell_items(ids: &[u64]) -> Vec<Item>;
        shell_press(key: u64) -> Acted;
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
    thief: Arc<Mutex<Option<u64>>>,
    strict: Arc<AtomicBool>,
    marks: Spots,
    site: Arc<AtomicU32>,
    trail: Trail,
}

impl Phone {
    fn new() -> Phone {
        let out = Arc::new(Out::default());
        let thief = Arc::new(Mutex::new(None));
        let strict = Arc::new(AtomicBool::new(false));
        let marks = Spots::default();
        let site = Arc::new(AtomicU32::new(0));
        let trail = Trail::default();
        let os = Arc::new(Runner {
            os: RealOs::new(None),
            thief: thief.clone(),
            strict: strict.clone(),
            marks: marks.clone(),
            site: site.clone(),
            trail: trail.clone(),
        });
        Phone {
            svc: VoiceService::new(os, out.clone(), true, Box::new(|_| true)),
            out,
            n: AtomicU32::new(0),
            thief,
            strict,
            marks,
            site,
            trail,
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
    let _limit = limit("voice_live_notepad");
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
    shut(&os, w.id);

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

/// 다나와 목록처럼 꾸민 지어낸 화면(진짜 다나와가 아니다): 사진·이름 링크, 사양, 값 줄.
const SHOP: &str = "<!doctype html><meta charset=utf-8><title>LBSHOP</title>\
<h1>검색 결과</h1><p>월 9,900원 요금제</p><ul>\
<li><div><a href='#a'><img alt='LB전자 버즈3 프로 화이트' width=60 height=60></a></div>\
<div><p><a href='#a'>LB전자 버즈3 프로 화이트</a></p><div><a href='#s'>블루투스</a> / 무게: 5g</div></div>\
<div><ul><li><span>일반</span> <p><a href='#p'><strong>219,000</strong>원</a></p></li>\
<li><span>해외</span> <p><a href='#p'><strong>199,000</strong>원</a></p></li>\
<li><span>중고</span> <p><a href='#p'><strong>99,000</strong>원</a></p></li></ul></div></li>\
<li><div><p><a href='#b'>LB전자 버즈3 프로 케이스</a></p></div><div><em>9,000</em>원</div></li>\
<li><div><p><a href='#c'>LB전자 버즈3 프로 실버</a></p></div><div><span>배송비 3,000원</span> <em>205,000</em>원</div></li></ul>";

const LONG: &str = "<!doctype html><meta charset=utf-8><title>LBLONG</title>\
<body style='height:90000px'><script>setInterval(()=>{document.title=\
'LBLONG y='+Math.round(scrollY)+' z='+Math.round(devicePixelRatio*100)},100)</script>";

/// 이름 없는 단추 열 개(두 줄), 이름 있는 단추와 그 옆의 이름 없는 단추, 뒤로와 그 옆의 결제.
/// 눌린 것과 눌린 수를 제목에 적는다. 'm'을 누르면 열 개가 꼭 한 칸씩 자리를 바꾼다.
const ICONS: &str = "<!doctype html><meta charset=utf-8><title>LBICON 0</title>\
<style>body{height:9000px;margin:0;font:16px sans-serif}button{position:absolute;width:44px;height:44px;border:0}\
.t{width:120px;background:#eee}</style><div id=g></div>\
<button class=t style='left:40px;top:260px' onclick=p('login')>LBLOGIN</button>\
<button style='left:170px;top:260px;background:#28a745' onclick=p('beside')></button>\
<button class=t style='left:40px;top:340px' onclick=p('back')>LBBACK</button>\
<button class=t style='left:170px;top:340px;background:#8e44ad;color:#fff' onclick=p('pay')>결제</button>\
<script>let k=0,s=0;function p(x){k++;document.title='LBICON '+k+' ['+x+']'}\
const c=['#1a73e8','#ddd','#e53935','#999','#ddd','#ddd','#e53935','#999','#ddd','#999'];\
function d(){g.innerHTML='';for(let i=0;i<10;i++){const b=document.createElement('button');b.style.background=c[i];\
const j=(i+s)%10;b.style.left=40+(j%5)*90+'px';b.style.top=60+(j/5|0)*90+'px';b.onclick=()=>p(i);g.append(b)}}\
function v(){s++;[...g.children].forEach((b,i)=>{const j=(i+s)%10;b.style.left=40+(j%5)*90+'px';\
b.style.top=60+(j/5|0)*90+'px'})}d();onkeydown=e=>{if(e.key=='m')v()}</script>";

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
                "/long" => LONG.to_string(),
                "/shop" => SHOP.to_string(),
                "/icons" => ICONS.to_string(),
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
fn voice_live_price() {
    let _limit = limit("voice_live_price");
    let Some(os) = desk() else { return };
    let (port, _) = serve().expect("시험 페이지");
    let url = format!("http://127.0.0.1:{port}/shop");
    if !os.open_url(&url) {
        return skip("기본 브라우저를 열지 못했다");
    }
    let mut w = titled(&os, "LBSHOP", 25_000);
    if w.is_none() {
        let edge = r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe";
        let _ = quiet(edge)
            .args(["--no-first-run", "--no-default-browser-check", &url])
            .spawn();
        w = titled(&os, "LBSHOP", 30_000);
    }
    let Some(w) = w else {
        return skip("시험 페이지가 브라우저 창에 뜨지 않았다");
    };
    let mut last = String::new();
    let got = until(10_000, || {
        let tree = os.page_tree(w.id)?;
        match lb_net::voice::lowest("버즈3 프로", &tree) {
            Ok(a) => Some(a),
            Err(why) => {
                last = format!("{why} {tree:?}");
                None
            }
        }
    });
    println!("LIVE 최저가 읽기({}): {got:?}", w.exe);
    // 틀리면 고칠 수 있게 읽은 나무를 적는다(지어낸 화면이라 개인정보가 없다).
    if let Some(t) = os.page_tree(w.id) {
        fn show(n: &lb_net::voice::PageNode, d: usize) {
            let link = if n.link { "[링크] " } else { "" };
            println!("LIVE 나무 {}{link}{:?}", "  ".repeat(d), n.name);
            n.kids.iter().for_each(|k| show(k, d + 1));
        }
        show(&t.root, 0);
    }
    shut(&os, w.id);
    assert!(
        got.as_ref()
            .is_some_and(|a| a.starts_with("가장 싼 것은 199,000원") && a.contains("해외")),
        "지어낸 가게 화면에서 최저가를 못 골랐다: {got:?} {last:.3000}"
    );
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_browser() {
    let _limit = limit("voice_live_browser");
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
        let _ = quiet(edge)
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
        let _ = quiet(path_of(&w)).arg(at(p)).spawn();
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

    let front = || os.front().filter(|f| os.is_browser(&f.exe));
    for op in ["win_new", "win_private"] {
        let st = me.say(json!([{"op": op}, {"op": "url", "s": at("2")}]));
        let new = front().filter(|f| f.id != w.id);
        let there = new.as_ref().and_then(|f| os.address(f.id));
        println!("LIVE {op}: 창 제목 {:?}", new.as_ref().map(|f| &f.title));
        must(
            st.0 == "done" && there.is_some_and(|a| a.ends_with("/2")),
            "새 창(비공개 창)을 열어 그 안에서 페이지 열기",
        );
        if new.is_some() {
            // 탭을 하나 더 열어 두 개를 한꺼번에 닫는다.
            me.say(json!([{"op": "tab_new"}]));
            let st = me.say(json!([{"op": "tab_close_all"}]));
            let left = os.windows();
            must(
                st.0 == "done"
                    && !left
                        .iter()
                        .any(|x| Some(x.id) == new.as_ref().map(|n| n.id))
                    && left.iter().any(|x| x.id == w.id),
                "탭 모두 닫기(그 창만)",
            );
        }
    }
    me.strict.store(true, Ordering::SeqCst);
    let admin = os.front().is_some_and(|f| os.admin_window(f.id));
    if admin {
        let st = me.say(json!([{"op": "tab_close_all"}]));
        must(
            st.0 == "fail" && st.2.contains("관리자 권한"),
            "제품은 관리자 창을 닫지 않고 까닭을 말하기",
        );
    }
    me.strict.store(false, Ordering::SeqCst);
    let st = me.say(json!([{"op": "win_close_all"}]));
    must(st.0 == "fail", "창 모두 닫기는 안 하기");
    let st = me.say(json!([{"op": "caption", "s": "on"}]));
    must(st.0 == "fail", "유튜브가 아니면 자막 키를 안 보내기");
    until(3_000, || {
        os.focus_window(w.id);
        os.front().filter(|f| f.id == w.id)
    });
    let st = me.say(json!([{"op": "open", "s": "구글"}, {"op": "search", "s": "linkbridge"}]));
    let seen = until(8_000, || {
        let f = os.front().filter(|f| os.is_browser(&f.exe))?;
        os.address(f.id)
            .filter(|a| a.contains("google.") && a.contains("linkbridge"))
    });
    must(st.0 == "done" && seen.is_some(), "구글 열어서 검색");
    if let Some(f) = os.front().filter(|f| os.is_browser(&f.exe)) {
        shut(&os, f.id);
    }
    shut(&os, w.id);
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
    let _limit = limit("voice_live_program_names");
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

/// 시험용 작은 창: 위는 글자 칸, 아래는 눌린 단추를 제목에 적는 자리. 앞에 오면 마우스를 아래 자리에 놓는다.
const WINDOW: &str = r#"
using System; using System.Drawing; using System.Windows.Forms;
class T : Form {
  Panel p = new Panel(); string n;
  T(string name) {
    n = name; Text = n; ClientSize = new Size(500, 300); StartPosition = FormStartPosition.CenterScreen;
    p.Dock = DockStyle.Fill; Controls.Add(p);
    var b = new TextBox(); b.Multiline = true; b.Dock = DockStyle.Top; b.Height = 120; Controls.Add(b);
    p.MouseDown += (o, e) => { Text = n + " " + e.Button + e.Clicks; };
    Activated += (o, e) => { Cursor.Position = p.PointToScreen(new Point(200, 80)); b.Focus(); };
  }
  [STAThread] static void Main(string[] a) { Application.Run(new T(a.Length > 0 ? a[0] : "LBRAN")); }
}"#;

/// 시험용 창 프로그램을 만든다.
fn window_exe(dir: &Path) -> Option<PathBuf> {
    compile(dir, WINDOW)
}

/// 시험용 작은 프로그램을 만든다(윈도우에 들어 있는 C# 도구로).
fn compile(dir: &Path, code: &str) -> Option<PathBuf> {
    let csc = r"C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe";
    let (src, exe) = (dir.join("w.cs"), dir.join("lbwindow.exe"));
    std::fs::create_dir_all(dir).ok()?;
    std::fs::write(&src, code).ok()?;
    let out = Command::new(csc)
        .args(["/nologo", "/target:winexe"])
        .arg(format!("/out:{}", exe.display()))
        .arg(&src)
        .stdin(Stdio::null())
        .output()
        .ok()?;
    println!("{}", String::from_utf8_lossy(&out.stdout));
    out.status.success().then_some(exe)
}

/// 이 시험이 띄운 프로그램: 시험이 끝나면 끈다.
struct Mine(std::process::Child);

impl Drop for Mine {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

fn show(os: &RealOs, exe: &Path, title: &str) -> (Mine, Win) {
    let c = Mine(quiet(exe).arg(title).spawn().expect("시험 창"));
    let w = titled(os, title, 15_000).expect("시험 창이 뜨지 않았다");
    until(3_000, || {
        os.focus_window(w.id);
        os.front().filter(|f| f.id == w.id)
    })
    .expect("시험 창이 앞에 오지 않았다");
    (c, w)
}

fn temp(name: &str) -> PathBuf {
    std::env::temp_dir().join(format!("{name}{}", std::process::id()))
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_right_window_only() {
    let _limit = limit("voice_live_right_window_only");
    let Some(os) = desk() else { return };
    let Some(exe) = window_exe(&temp("lbright")) else {
        return skip("시험 창을 만들지 못했다");
    };
    let me = Phone::new();
    let read = |w: &Win| lb_os::voice_os::ui_text(w.id).unwrap_or_default();
    let (_b, b) = show(&os, &exe, "LBTHIEF");
    let (_a, a) = show(&os, &exe, "LBMINE");

    // 끼어드는 창이 없으면 적힌다(이것이 되어야 아래의 '안 적기'가 뜻이 있다).
    println!("LIVE 시험 창의 글자 칸: {:?}", os.focus());
    let st = me.say(json!([{"op": "type", "s": "시작"}]));
    let wrote = until(3_000, || Some(read(&a)).filter(|t| t.contains("시작")));
    if st.0 != "done" || wrote.is_none() {
        skip("시험 창의 글자 칸에 적지 못해서, 끼어들기 시험은 '안 적는다'만 본 것이다");
    }

    // 창을 부른 뒤 적기 바로 전에 다른 창이 앞을 가로챈다.
    *me.thief.lock().unwrap() = Some(b.id);
    let st = me.say(json!([{"op": "win_go", "s": "LBMINE"}, {"op": "type", "s": "첫 줄 abc"}]));
    assert!(
        me.thief.lock().unwrap().is_none(),
        "가로채기가 일어나지 않았다"
    );
    std::thread::sleep(Duration::from_millis(500));
    let (ta, tb) = (read(&a), read(&b));
    println!("LIVE 적기 전 가로채기: 답 {}, 맞는 창 {ta:?}", st.0);
    assert!(tb.trim().is_empty(), "가로챈 창에 글이 들어갔다");
    assert!(
        st.0 == "fail" || ta.contains("첫 줄 abc"),
        "적지 않았는데 적었다고 했다"
    );
    println!("LIVE 부르기와 적기 사이에 끼어든 창에는 안 적기: 됨");

    // 긴 글을 적는 동안 끼어든다.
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
        "LIVE 적는 중 끼어들기: 맞는 창에 {}자, 다른 창에 {}자, 답 {}",
        ta.chars().count(),
        tb.chars().count(),
        end.0
    );
    assert!(tb.trim().is_empty(), "다른 창에 글이 들어갔다");
    println!("LIVE 다른 창이 끼어들어도 그 창에는 안 적기: 됨");
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_open_then_type() {
    let _limit = limit("voice_live_open_then_type");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    let st = me.say(json!([{"op": "open", "s": "메모장"}, {"op": "type", "s": "첫 줄 abc"}]));
    let Some(a) = os.front().filter(|w| w.exe == "notepad.exe") else {
        return skip(&format!("메모장이 앞에 없다: {:?}", os.front()));
    };
    let text = until(3_000, || {
        lb_os::voice_os::ui_text(a.id).filter(|t| t.contains("첫 줄 abc"))
    });
    os.chord(&[CTRL, u16::from(b'A')]);
    os.chord(&[0x08]);
    std::thread::sleep(Duration::from_millis(300));
    shut(&os, a.id);
    assert!(st.0 == "done" && text.is_some(), "연 메모장에 적지 못했다");
    println!("LIVE 메모장 열어서 적기: 됨");
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_mouse() {
    let _limit = limit("voice_live_mouse");
    let Some(os) = desk() else { return };
    let dir = temp("lbmouse");
    let Some(exe) = window_exe(&dir) else {
        return skip("시험 창을 만들지 못했다");
    };
    let me = Phone::new();
    let click = |s: &str| me.say(json!([{"op": "mouse", "s": s}]));
    let (one, w) = show(&os, &exe, "LBCLICK");
    for (s, want) in [
        ("left", "Left1"),
        ("right", "Right1"),
        ("middle", "Middle1"),
        ("double", "Left2"),
    ] {
        std::thread::sleep(Duration::from_millis(900)); // 앞의 누르기와 이어진 두 번 누르기가 되지 않게
        let st = click(s);
        let seen = titled(&os, &format!("LBCLICK {want}"), 3_000).is_some();
        assert!(st.0 == "done" && seen, "{s}: {st:?} {:?}", os.front());
        println!("LIVE 마우스 {s}: 됨");
    }
    drop(one);
    until(3_000, || {
        (!os.windows().iter().any(|x| x.id == w.id)).then_some(())
    });

    // 탐색기: 폴더는 두 번 눌러 열리고, 프로그램은 거절한다.
    let shown = dir.join("LBSHOW");
    std::fs::create_dir_all(shown.join("LBFOLDER")).expect("폴더");
    std::fs::copy(&exe, shown.join("LBPROGRAM.exe")).expect("시험 프로그램");
    let _ = quiet("explorer.exe").arg(&shown).spawn();
    let Some(w) = titled(&os, "LBSHOW", 15_000) else {
        return skip("탐색기 창이 뜨지 않았다");
    };
    until(3_000, || {
        os.focus_window(w.id);
        os.front().filter(|f| f.id == w.id)
    });
    let over = |name: &str| {
        let r = until(8_000, || {
            let all = os.items(w.id);
            let i = all.iter().find(|i| i.visible && i.name.starts_with(name))?;
            Some(i.rect)
        })?;
        lb_os::grab::warp_cursor(r.0 + 20, (r.1 + r.3) / 2);
        std::thread::sleep(Duration::from_millis(300));
        let p = os.pointer()?;
        println!(
            "LIVE {name} 위: {:?} / 항목 {} / 유형 {:?}",
            p.names, p.file, p.kind
        );
        Some(p)
    };
    let program = over("LBPROGRAM").map(|_| click("double"));
    let ran = titled(&os, "LBRAN", 2_500);
    let folder = over("LBFOLDER").map(|_| click("double"));
    let opened = titled(&os, "LBFOLDER", 5_000);
    for x in [&ran, &opened].into_iter().flatten() {
        shut(&os, x.id);
    }
    shut(&os, w.id);
    assert!(ran.is_none(), "탐색기에서 프로그램이 실행됐다");
    if let Some(p) = program {
        assert_eq!(p.0, "fail", "탐색기의 프로그램을 두 번 눌렀다");
        println!("LIVE 탐색기의 프로그램 두 번 누르기 거절: 됨");
    } else {
        skip("탐색기의 항목을 찾지 못했다");
    }
    println!(
        "LIVE 탐색기의 폴더 두 번 눌러 열기: 답 {:?}, 열림 {}",
        folder.map(|f| f.0),
        opened.is_some()
    );
}

/// 화면 전체를 작게 줄여 기록에 남긴다(PICDATA 줄을 이어 base64를 풀면 사진).
fn picture(name: &str) {
    let Some((w, h, px)) = lb_os::voice_os::grab_desktop() else {
        return skip("화면을 찍지 못했다");
    };
    let k = (w as usize).div_ceil(600).max(1);
    let (sw, sh) = (w as usize / k, h as usize / k);
    let mut rgb = Vec::with_capacity(sw * sh * 3);
    for y in 0..sh {
        for x in 0..sw {
            // k×k 칸의 평균(색 차례는 파랑·초록·빨강).
            for c in [2usize, 1, 0] {
                let sum: usize = (0..k * k)
                    .map(|i| {
                        usize::from(px[((y * k + i / k) * w as usize + x * k + i % k) * 4 + c])
                    })
                    .sum();
                rgb.push(u8::try_from(sum / (k * k)).unwrap_or(255));
            }
        }
    }
    let mut jpg = Vec::new();
    let size = (sw as u16, sh as u16);
    let made = jpeg_encoder::Encoder::new(&mut jpg, 60).encode(
        &rgb,
        size.0,
        size.1,
        jpeg_encoder::ColorType::Rgb,
    );
    if made.is_err() {
        return skip("사진을 만들지 못했다");
    }
    use base64::Engine as _;
    let text = base64::engine::general_purpose::STANDARD.encode(&jpg);
    println!("PIC {name} {sw}x{sh}");
    for line in text.as_bytes().chunks(3_000) {
        println!("PICDATA {}", String::from_utf8_lossy(line));
    }
}

/// 커서를 웹 페이지로 옮기는 세 가지 길을 시험 페이지·보통 페이지·유튜브에서 똑같이 해 보고 본 대로 적는다.
/// 무엇이 맞는지 정하려는 것이라 결과로 실패시키지 않는다.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_focus_report() {
    use lb_os::voice_os::{ui_report, FocusTry};
    let _limit = limit("voice_live_focus_report");
    let Some(os) = desk() else { return };
    let (port, _) = serve().expect("시험 페이지");
    let me = Phone::new();
    let start = Instant::now();
    let look = |tag: &str, w: &Win, full: bool| {
        println!(
            "LIVE [{tag}] 제목 {:?} 주소 {:?} 앞 창 {:?} 자리 {:?} {:?} ({:?})",
            os.windows()
                .into_iter()
                .find(|x| x.id == w.id)
                .map(|x| x.title),
            os.address(w.id),
            os.front(),
            os.place(),
            os.focus(),
            start.elapsed()
        );
        for l in ui_report(w.id, FocusTry::Look) {
            println!("LIVE [{tag}] {l}");
        }
        if full {
            let t = Instant::now();
            let all = os.items(w.id);
            println!("LIVE [{tag}] 누를 것 {}개 {:?}", all.len(), t.elapsed());
            for i in all.iter().take(40) {
                let name: String = i.name.chars().take(60).collect();
                println!("LIVE [{tag}]   {:?} {name:?} {:?}", i.role, i.rect);
            }
        }
    };
    // 매번 주소창에 커서를 두고 시작한다.
    let bar = || {
        os.chord(&[CTRL, u16::from(b'L')]);
        std::thread::sleep(Duration::from_millis(400));
        (os.place(), os.focus())
    };
    let tries = |tag: &str, w: &Win| {
        for go in [FocusTry::Page, FocusTry::Player] {
            println!("LIVE [{tag}] {go:?} 앞: {:?}", bar());
            for l in ui_report(w.id, go)
                .iter()
                .filter(|l| !l.starts_with("문서") && !l.starts_with("첫 문서"))
            {
                println!("LIVE [{tag}]   {l}");
            }
            println!("LIVE [{tag}] {go:?} 뒤: {:?} {:?}", os.place(), os.focus());
        }
        println!("LIVE [{tag}] F6 앞: {:?}", bar());
        for n in 1..=4 {
            os.chord(&[0x75]);
            std::thread::sleep(Duration::from_millis(400));
            println!(
                "LIVE [{tag}] F6 {n}번 뒤: {:?} {:?}",
                os.place(),
                os.focus()
            );
            if os.place() == Place::Page {
                break;
            }
        }
    };
    for (tag, url) in [
        ("시험 페이지", format!("http://127.0.0.1:{port}/2")),
        ("보통 페이지", "https://www.wikipedia.org/".to_string()),
        (
            "유튜브",
            "https://www.youtube.com/watch?v=jNQXAC9IVRw".to_string(),
        ),
    ] {
        me.say(json!([{"op": "url", "s": url}]));
        let opened = Instant::now();
        let Some(w) = until(10_000, || os.front().filter(|f| os.is_browser(&f.exe))) else {
            skip(&format!("{tag}: 브라우저가 앞에 없다 {:?}", os.front()));
            continue;
        };
        let video = tag == "유튜브";
        for at in [3u64, 12] {
            if at == 12 && !video {
                continue;
            }
            std::thread::sleep(Duration::from_secs(at).saturating_sub(opened.elapsed()));
            let tag = format!("{tag} {at}초");
            picture(&tag);
            look(&tag, &w, video);
        }
        tries(tag, &w);
        if video {
            picture("유튜브 끝");
        }
        shut(&os, w.id);
        until(3_000, || {
            (!os.windows().iter().any(|x| x.id == w.id)).then_some(())
        });
    }
}

/// 유튜브 영상에서 자막·빠르기(인터넷과 유튜브 화면에 달려 있어서 결과만 적는다).
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_youtube() {
    let _limit = limit("voice_live_youtube");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    me.say(json!([{"op": "url", "s": "https://www.youtube.com/watch?v=jNQXAC9IVRw"}]));
    let Some(w) = titled(&os, "YouTube", 20_000) else {
        return skip("유튜브가 뜨지 않았다");
    };
    std::thread::sleep(Duration::from_secs(5));
    let names: Vec<String> = os
        .items(w.id)
        .into_iter()
        .filter(|i| {
            let n = i.name.to_lowercase();
            n.contains("captions") || n.contains("subtitles") || n.contains("speed")
        })
        .map(|i| format!("{} / 켜짐 {:?} / {}", i.name, os.toggled(i.key), i.enabled))
        .collect();
    println!("LIVE 유튜브 자막 단추: {names:?}");
    println!("LIVE 유튜브 앞 자리: {:?} {:?}", os.place(), os.focus());
    println!(
        "LIVE 페이지로 옮기기: {} → {:?} {:?}",
        os.focus_page(w.id),
        os.place(),
        os.focus()
    );
    let mut all = Vec::new();
    for (op, s) in [
        ("caption", "on"),
        ("caption", "off"),
        ("speed", "up"),
        ("speed", "reset"),
    ] {
        all.push(me.say(json!([{"op": op, "s": s}])).0);
    }
    all.push(me.say(json!([{"op": "speed_set", "n": 150}])).0);
    all.push(me.say(json!([{"op": "seek", "s": "forward", "n": 5}])).0);
    shut(&os, w.id);
    if all.iter().any(|s| s != "done") {
        skip(&format!("유튜브 단축키를 다 보내지는 못했다 {all:?}"));
    }
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_refuses_command_windows() {
    let _limit = limit("voice_live_refuses_command_windows");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    let steps = [
        json!([{"op": "type", "s": "dir"}]),
        json!([{"op": "key", "s": "enter"}]),
        json!([{"op": "edit", "s": "paste"}]),
    ];
    let old = os.windows();
    // 새 콘솔을 가진 진짜 명령 창. 안쪽 cmd는 그 콘솔에서 읽고 쓴다(글은 이 시험에 적힌 것뿐이다).
    const CREATE_NEW_CONSOLE: u32 = 0x10;
    let _cmd = Mine(
        quiet("cmd.exe")
            .raw_arg("/c \"title LBCMD & cmd.exe /k <CON >CON 2>&1\"")
            .creation_flags(CREATE_NEW_CONSOLE)
            .spawn()
            .expect("명령 창"),
    );
    let Some(w) = new_window(&os, &old, 15_000, |w| w.title.contains("LBCMD")) else {
        panic!("명령 창이 앞에 뜨지 않았다: {:?}", os.windows());
    };
    println!("LIVE 명령 창: {} / {}", w.exe, os.class(w.id));
    let all: Vec<String> = steps.iter().map(|s| me.say(s.clone()).0).collect();
    shut(&os, w.id);
    assert!(all.iter().all(|s| s == "fail"), "{all:?}");
    println!("LIVE 명령 창에 적기 거절: 됨");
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
    let _limit = limit("voice_live_system");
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

/// 예약: 걸고 묻고 없앤다. 화면 끄기만 진짜로 1분을 기다려 본다(끄기·잠자기·잠금은 러너를 멈추게 해서 못 한다).
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_timer() {
    let _limit = limit("voice_live_timer");
    let Some(_os) = desk() else { return };
    let me = Phone::new();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let s = seen.clone();
    me.svc
        .on_timer(Box::new(move |on| s.lock().unwrap().push(on)));
    let st = me.say(json!([{"op": "timer", "s": "shutdown", "n": 30}]));
    assert!(st.0 == "done" && st.2.contains("30분 뒤에"), "{st:?}");
    let st = me.say(json!([{"op": "info", "s": "timer"}]));
    assert!(st.2.contains("노트북이 꺼져요"), "{st:?}");
    let st = me.say(json!([{"op": "timer_cancel"}]));
    assert!(
        st.2.contains("없앴어요") && me.svc.timer().is_none(),
        "{st:?}"
    );
    me.say(json!([{"op": "timer", "s": "screen", "n": 1}]));
    let end = until(65_000, || me.svc.timer().is_none().then_some(()));
    assert!(end.is_some(), "1분 뒤 예약이 끝나지 않았다");
    assert_eq!(*seen.lock().unwrap(), [true, false, true, false]);
    println!("LIVE 예약 걸기·묻기·없애기·1분 뒤 화면 끄기 보내기: 됨");
}

/// 컴퓨터 사정·설정 화면·마우스 옮기기·윈도우 단축키.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_new_ops() {
    let _limit = limit("voice_live_new_ops");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    let mut bad: Vec<&str> = Vec::new();
    let mut must = |ok: bool, what: &'static str| {
        println!("LIVE {what}: {}", if ok { "됨" } else { "안 됨" });
        if !ok {
            bad.push(what);
        }
    };
    for s in ["cpu", "ram", "disk", "uptime", "os", "ip"] {
        let st = me.say(json!([{"op": "info", "s": s}]));
        must(st.0 == "done", "컴퓨터 사정 읽기");
    }

    let dir = temp("lbnew");
    let Some(exe) = window_exe(&dir) else {
        return skip("시험 창을 만들지 못했다");
    };
    let (_w, _) = show(&os, &exe, "LBNEW");
    must(
        lb_os::grab::warp_cursor(300, 300) && os.cursor_at() == Some((300, 300)),
        "마우스 자리 읽기",
    );
    let st = me.say(json!([{"op": "mouse_move", "s": "right", "n": 50}]));
    must(
        st.0 == "done" && os.cursor_at() == Some((350, 300)),
        "마우스 옮기기",
    );
    let st = me.say(json!([{"op": "mouse_cell", "s": "20,13"}]));
    let mid = os
        .main_screen()
        .zip(os.cursor_at())
        .is_some_and(|(s, c)| c.0.abs_diff(s.0 * 39 / 80) <= 1 && c.1.abs_diff(s.1 / 2) <= 1);
    must(st.0 == "done" && mid, "마우스를 칸으로 옮기기");

    drop(_w);
    let st = me.say(
        json!([{"op": "open", "s": "메모장"}, {"op": "type", "s": "abc def"},
        {"op": "hotkey", "s": "ctrl+left"}, {"op": "type", "s": "X"}]),
    );
    if let Some(n) = os.front().filter(|f| f.exe == "notepad.exe") {
        let text = until(3_000, || {
            lb_os::voice_os::ui_text(n.id).filter(|t| t.contains("abc Xdef"))
        });
        must(
            st.0 == "done" && text.is_some(),
            "단축키로 낱말 앞으로 가기",
        );
        os.chord(&[CTRL, u16::from(b'A')]);
        os.chord(&[0x08]);
        std::thread::sleep(Duration::from_millis(300));
        shut(&os, n.id);
    } else {
        skip("메모장이 앞에 없다");
    }
    let (_w, _) = show(&os, &exe, "LBNEW2");
    let st = me.say(json!([{"op": "hotkey", "s": "win+r"}]));
    must(st.0 == "fail", "실행 창 단축키 거절");
    let st = me.say(json!([{"op": "win_mon", "n": 9}]));
    must(st.0 == "fail", "없는 화면 번호 거절");
    let st = me.say(json!([{"op": "win_mon", "n": 1}]));
    must(st.0 == "done", "첫째 화면으로");

    let st = me.say(json!([{"op": "settings", "s": "about"}]));
    let page = until(10_000, || {
        os.front().filter(|f| {
            matches!(
                f.exe.as_str(),
                "systemsettings.exe" | "applicationframehost.exe"
            )
        })
    });
    println!("LIVE 설정 화면: {page:?}");
    must(st.0 == "done", "설정 화면 열기");
    if let Some(p) = page {
        shut(&os, p.id);
    } else {
        skip("설정 화면이 앞에 뜨지 않았다");
    }
    assert!(bad.is_empty(), "안 된 것: {bad:?}");
}

/// 브라우저에서: 줄·화면 넘기기, 몇 %로 맞추기, 번역 화면. 페이지가 제 크기와 자리를 제목에 적는다.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_exact_page() {
    let _limit = limit("voice_live_exact_page");
    let Some(os) = desk() else { return };
    let (port, _) = serve().expect("시험 페이지");
    let me = Phone::new();
    let st = me.say(json!([{"op": "url", "s": format!("http://127.0.0.1:{port}/long")}]));
    let Some(w) = titled(&os, "LBLONG", 25_000).filter(|_| st.0 == "done") else {
        return skip("시험 페이지가 뜨지 않았다");
    };
    // "LBLONG y=120 z=100": 넘긴 자리와 크기(%).
    let read = |k: &str| {
        let all = os.windows();
        let t = &all.iter().find(|x| x.id == w.id)?.title;
        let v = t.split(k).nth(1)?;
        v.split(|c: char| !c.is_ascii_digit())
            .next()?
            .parse::<u32>()
            .ok()
    };
    let mut bad: Vec<&str> = Vec::new();
    let mut must = |ok: bool, what: &'static str| {
        println!(
            "LIVE {what}: {} (자리 {:?}, 크기 {:?})",
            if ok { "됨" } else { "안 됨" },
            read("y="),
            read("z=")
        );
        if !ok {
            bad.push(what);
        }
    };
    let base = read("z=").unwrap_or(100);
    println!(
        "LIVE 마우스 {:?}, 창 {:?}",
        os.cursor_at(),
        lb_os::window_rect(w.id)
    );
    // 마우스가 탭 줄 위에 있어도 페이지가 넘어가야 한다.
    if let Some(r) = lb_os::window_rect(w.id) {
        lb_os::grab::warp_cursor((r.left + r.right) / 2, r.top + 12);
    }
    me.say(json!([{"op": "scroll_lines", "s": "down", "n": 6}]));
    let some = until(4_000, || read("y=").filter(|y| *y > 0));
    must(some.is_some(), "줄 단위로 넘기기");
    std::thread::sleep(Duration::from_millis(700));
    let y = read("y=").unwrap_or(0);
    me.say(json!([{"op": "scroll", "s": "down", "n": 2}]));
    must(
        until(4_000, || read("y=").filter(|n| *n > y)).is_some(),
        "칸 단위로 넘기기",
    );
    std::thread::sleep(Duration::from_millis(700));
    let y = read("y=").unwrap_or(0);
    me.say(json!([{"op": "scroll_pages", "s": "down", "n": 2}]));
    must(
        until(4_000, || read("y=").filter(|n| *n > y + 400)).is_some(),
        "화면 단위로 넘기기",
    );
    for n in [150u32, 67, 100] {
        me.say(json!([{"op": "zoom_set", "n": n}]));
        let near = |z: &u32| z.abs_diff(base * n / 100) <= 3;
        must(
            until(4_000, || read("z=").filter(near)).is_some(),
            "몇 %로 맞추기",
        );
    }
    let st = me.say(json!([{"op": "translate", "s": "en\n안녕하세요 & 반가워요"}]));
    let seen = until(8_000, || {
        let f = os.front().filter(|f| os.is_browser(&f.exe))?;
        os.address(f.id)
            .filter(|a| a.contains("translate.google.") && a.contains("tl=en"))
    });
    println!("LIVE 번역 화면 주소: {seen:?}");
    must(st.0 == "done" && seen.is_some(), "번역 화면 열기");
    shut(&os, w.id);
    assert!(bad.is_empty(), "안 된 것: {bad:?}");
}

/// 번호표: 이름 없는 단추 열 개를 번호로, 옆으로, 색으로 누른다. 잘못 누른 것은 하나도 없어야 한다.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_marks() {
    let _limit = limit("voice_live_marks");
    let Some(os) = desk() else { return };
    let (port, _) = serve().expect("시험 페이지");
    let me = Phone::new();
    me.say(json!([{"op": "url", "s": format!("http://127.0.0.1:{port}/icons")}]));
    let Some(w) = titled(&os, "LBICON", 30_000) else {
        return skip("시험 페이지가 뜨지 않았다");
    };
    let front = || {
        until(3_000, || {
            os.focus_window(w.id);
            os.front().filter(|f| f.id == w.id)
        })
    };
    front();
    let mut bad: Vec<String> = Vec::new();
    let mut must = |ok: bool, what: &str| {
        println!("LIVE {what}: {}", if ok { "됨" } else { "안 됨" });
        if !ok {
            bad.push(what.to_string());
        }
    };
    let title = || {
        os.windows()
            .into_iter()
            .find(|x| x.id == w.id)
            .map_or_else(String::new, |x| x.title)
    };
    // 제목에 적힌 (눌린 수, 눌린 것).
    let hits = || -> (u32, String) {
        let t = title();
        let rest = t.split("LBICON ").nth(1).unwrap_or("");
        let n = rest.split(|c: char| !c.is_ascii_digit()).next();
        let what = rest.split(['[', ']']).nth(1).unwrap_or("");
        (n.and_then(|n| n.parse().ok()).unwrap_or(0), what.into())
    };
    let show = || me.say(json!([{"op": "marks", "s": "show"}]));
    // 이름 없는 페이지 단추들을 위에서 아래로, 왼쪽에서 오른쪽으로.
    let grid = |os: &RealOs| -> Vec<R> {
        let mut v: Vec<R> = os
            .mark_items(w.id)
            .0
            .iter()
            .filter(|i| i.name.trim().is_empty() && i.visible && os.in_page(i.key))
            .map(|i| i.rect)
            .collect();
        v.sort_by_key(|r| (r.1, r.0));
        v
    };
    let st = show();
    println!("LIVE 번호표 {}개", me.marks.lock().unwrap().len());
    std::thread::sleep(Duration::from_millis(300));
    picture("marks");
    must(st.0 == "done", "번호 보여 줘");
    must(
        os.front().is_some_and(|f| f.id == w.id),
        "번호표가 앞 창을 빼앗지 않기",
    );
    let ten = grid(&os);
    println!("LIVE 이름 없는 단추 {}개: {ten:?}", ten.len());
    must(
        ten.len() == 11,
        "이름 없는 단추를 모두 찾기(열 개 + 로그인 옆)",
    );
    let number = |r: R| me.marks.lock().unwrap().iter().position(|m| *m == r);
    let (mut right, mut wrong) = (0, 0);
    for (i, r) in ten.iter().take(10).enumerate() {
        if i > 0 {
            show();
        }
        let before = hits().0;
        let Some(n) = number(*r) else {
            println!("LIVE {i}번째 단추에 번호가 없다");
            continue;
        };
        me.say(json!([{"op": "mark", "n": n + 1}]));
        let now = until(1_500, || Some(hits()).filter(|h| h.0 > before));
        match now {
            Some((k, what)) if k == before + 1 && what == i.to_string() => right += 1,
            Some(h) => {
                println!("LIVE 잘못 누름: {i}번째 대신 {h:?}");
                wrong += 1;
            }
            None => println!("LIVE {i}번째 단추: 안 눌림"),
        }
    }
    println!("LIVE 이름 없는 단추 10개: 맞음 {right}, 잘못 누름 {wrong}");
    must(right >= 9 && wrong == 0, "이름 없는 단추를 번호로 누르기");

    // 번호표 위에서 마우스를 누르면 밑의 창이 눌리고 번호표는 사라진다.
    show();
    // 번호를 먼저 찾는다: 한 줄에서 marks 를 두 번 잠그면 끝없이 기다린다.
    let first = number(ten[0]).unwrap_or(0);
    let label = me.marks.lock().unwrap()[first];
    os.cursor_to(label.0 + 3, label.1 + 3);
    std::thread::sleep(Duration::from_millis(200));
    println!("LIVE 번호표 위에서 마우스 밑을 묻는다");
    let t = Instant::now();
    let p = os.pointer();
    println!("LIVE 마우스 밑을 아는 데 {:?}", t.elapsed());
    must(
        p.as_ref().is_some_and(|p| p.win == w.id),
        "마우스가 번호표를 지나가기",
    );
    let before = hits().0;
    let clicked = p.is_some_and(|p| os.mouse(Mouse::Left, 1, &p));
    let now = until(1_500, || Some(hits()).filter(|h| h.0 > before));
    must(
        clicked && now.is_some_and(|h| h.1 == "0"),
        "번호표 위를 눌러도 밑의 단추가 눌리기",
    );
    std::thread::sleep(Duration::from_millis(400));
    must(!os.hide_marks(), "마우스를 누르면 번호표가 사라지기");

    // 단추들이 꼭 한 칸씩 자리를 바꾸면 자리와 크기는 같지만 다른 단추다.
    show();
    let before = hits().0;
    os.chord(&[u16::from(b'M')]);
    std::thread::sleep(Duration::from_millis(900));
    let st = me.say(json!([{"op": "mark", "n": number(ten[2]).unwrap_or(0) + 1}]));
    std::thread::sleep(Duration::from_millis(300));
    must(
        st.0 == "fail" && st.2.contains("새로") && hits().0 == before,
        "자리를 바꾼 단추는 누르지 않고 번호를 새로 붙이기",
    );
    must(os.hide_marks(), "새로 붙인 번호표가 보이기");

    let press = |steps: Value| {
        let before = hits().0;
        let st = me.say(steps);
        let now = until(1_000, || Some(hits()).filter(|h| h.0 > before));
        (st, now.map(|h| h.1))
    };
    let (_, got) = press(json!([{"op": "click_near", "s": "next\nLBLOGIN"}]));
    must(
        got.as_deref() == Some("beside"),
        "로그인 옆에 있는 것 누르기",
    );
    let (st, got) = press(json!([{"op": "click_near", "s": "right\nLBBACK"}]));
    must(
        st.0 == "fail" && got.is_none(),
        "옆이 결제면 누르지 않고 묻기",
    );
    let (_, got) = press(json!([{"op": "click_color", "s": "blue"}]));
    must(got.as_deref() == Some("0"), "파란색 버튼 누르기");
    let (st, got) = press(json!([{"op": "click_color", "s": "purple"}]));
    must(
        st.0 == "fail" && got.is_none(),
        "보라색이 결제면 누르지 않고 묻기",
    );
    let (st, got) = press(json!([{"op": "click_color", "s": "red"}]));
    must(
        st.0 == "fail" && got.is_none() && me.marks.lock().unwrap().len() == 2,
        "빨간색이 둘이면 둘에만 번호 붙이기",
    );
    picture("marks-red");
    let (_, got) = press(json!([{"op": "mark", "n": 2}]));
    must(
        got.as_deref().is_some_and(|g| ["2", "6"].contains(&g)),
        "둘 가운데 하나를 번호로 누르기",
    );

    show();
    os.wheel(Some(w.id), -5);
    std::thread::sleep(Duration::from_millis(1_500));
    must(!os.hide_marks(), "화면을 넘기면 번호표가 사라지기");
    show();
    std::thread::sleep(Duration::from_millis(20_800));
    must(!os.hide_marks(), "20초 뒤 번호표가 사라지기");
    shut(&os, w.id);
    assert!(bad.is_empty(), "안 된 것: {bad:?}");
}

/// 보통 웹 페이지 하나에서 번호를 붙이고 글 속의 링크 하나를 번호로 누른다.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_marks_public_page() {
    let _limit = limit("voice_live_marks_public_page");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    me.say(json!([{"op": "url", "s": "https://en.wikipedia.org/wiki/Cat"}]));
    let Some(w) = titled(&os, "Cat - Wikipedia", 30_000) else {
        picture("public-missing");
        return skip("위키백과가 뜨지 않았다");
    };
    until(3_000, || {
        os.focus_window(w.id);
        os.front().filter(|f| f.id == w.id)
    });
    std::thread::sleep(Duration::from_secs(2));
    let st = me.say(json!([{"op": "marks", "s": "show"}]));
    let all = me.marks.lock().unwrap().clone();
    println!("LIVE 보통 페이지 번호표 {}개", all.len());
    std::thread::sleep(Duration::from_millis(300));
    picture("marks-public");
    assert!(st.0 == "done" && all.len() > 20, "번호가 너무 적다");
    // 이 문서 밖으로 가는, 이름이 뚜렷한 링크.
    let links = os.page_links(w.id);
    let link = links.iter().find(|l| {
        l.visible
            && l.name.len() > 4
            && l.name.is_ascii()
            && l.name.chars().next().is_some_and(char::is_lowercase)
            && all.contains(&l.rect)
    });
    // 기부 안내가 글을 가렸을 때.
    let link = link.or_else(|| {
        links
            .iter()
            .find(|l| l.visible && l.name == "Create account" && all.contains(&l.rect))
    });
    let Some(link) = link else {
        shut(&os, w.id);
        return skip("누를 링크를 고르지 못했다");
    };
    let n = all.iter().position(|r| *r == link.rect).unwrap() + 1;
    println!("LIVE {n}번 = {:?}", link.name);
    let was = os.address(w.id);
    let st = me.say(json!([{"op": "mark", "n": n}]));
    let now = until(8_000, || {
        os.address(w.id).filter(|a| Some(a) != was.as_ref())
    });
    println!("LIVE 주소 {was:?} → {now:?}");
    shut(&os, w.id);
    assert!(
        st.0 == "done" && now.is_some(),
        "번호로 링크를 누르지 못했다"
    );
}

// ───────────── 대표 문장: "유튜브 열고 아이유 검색해서 두 번째 영상 틀고 전체 화면" ─────────────

/// 지어낸 유튜브 검색 결과(진짜 유튜브가 아니다): 위 메뉴·칩, 늦게 뜨는 결과, 더 늦게 맨 위에 끼는 광고,
/// 채널 결과, 쇼츠 줄, 영상(그림 링크와 제목 링크).
const YT_RESULTS: &str = r#"<!doctype html><meta charset=utf-8><title>아이유 - YouTube</title>
<style>body{margin:0;font:16px sans-serif}nav{position:fixed;left:0;top:60px;width:150px}nav a{display:block;margin:12px}
header a,header button{margin:8px}#r{margin-left:170px;width:620px}.v{display:flex;gap:10px;margin:6px 0}
.t{display:block;width:120px;height:66px;background:#bbb}h3{margin:4px 0;font-size:16px}</style>
<header><a href="home">YouTube 홈</a><button>검색</button><a href="login">로그인</a></header>
<nav><a href="home">홈</a><a href="shorts/menu">Shorts</a><a href="subs">구독 중인 채널 모음 보기</a></nav>
<div id=r><p>불러오는 중</p></div>
<script>
const q=s=>document.querySelector(s);
const row=(href,title)=>`<div class=v><a class=t href="${href}" aria-label="${title}"></a><h3><a href="${href}">${title}</a></h3></div>`;
setTimeout(()=>{q('#r').innerHTML=
 `<h3><a href="@iu">지어낸 아이유 공식 채널 바로 가기</a></h3>`+
 `<h3><a href="shorts/s1">지어낸 짧은 영상 모음 첫째</a></h3>`+
 [1,2,3,4].map(n=>row('watch?v='+n,'지어낸 아이유 영상 '+n+'번 제목입니다')).join('')},1200);
setTimeout(()=>q('#r').insertAdjacentHTML('afterbegin',
 `<div><span>광고</span><h3><a href="/pagead/aclk?ad=1">지어낸 광고 상품 지금 만나 보세요</a></h3></div>`),1700);
</script>"#;

/// 지어낸 영상 화면: 플레이어가 늦게 준비되고, 준비된 뒤에만 f 로 전체 화면이 된다. 일어난 일은 서버에 알린다.
const YT_WATCH: &str = r#"<!doctype html><meta charset=utf-8><title>YouTube</title>
<div id=movie_player style="width:640px;height:360px;background:#222;color:#fff">불러오는 중</div>
<script>
const v=new URLSearchParams(location.search).get('v'),p=document.getElementById('movie_player');
const log=w=>fetch('/log?'+w+'='+v);
log('watch');
let ready=false;
setTimeout(()=>{document.title='지어낸 영상 '+v+' - YouTube'},700);
setTimeout(()=>{ready=true;p.textContent='재생 중';log('ready')},1500);
addEventListener('keydown',e=>{if(e.key=='f'&&ready){document.fullscreenElement?document.exitFullscreen():p.requestFullscreen()}});
addEventListener('fullscreenchange',()=>log(document.fullscreenElement?'fs':'unfs'));
</script>"#;

/// 지어낸 구글 결과: 위 탭, 광고, 늦게 뜨는 결과.
const G_RESULTS: &str = r#"<!doctype html><meta charset=utf-8><title>유튜브 - Google 검색</title>
<style>body{font:16px sans-serif}nav a{margin:8px}h3{margin:2px 0}div{margin:8px 0;width:600px}</style>
<nav><a href="img">이미지</a><a href="vid">동영상</a><a href="news">뉴스</a><a href="login">로그인</a></nav>
<div id=tads><span>스폰서</span><a href="/aclk?ad=1"><h3>지어낸 광고 유튜브 저장 도구</h3></a></div>
<div id=rso></div>
<script>setTimeout(()=>{document.getElementById('rso').innerHTML=[1,2,3].map(n=>
 `<div><a href="hit?n=${n}"><h3>지어낸 검색 결과 ${n}번 유튜브</h3></a><span>설명 글</span></div>`).join('')},900)</script>"#;

/// 지어낸 유튜브·구글만 주는 서버. 받은 길을 모두 적는다.
fn serve_sites() -> std::io::Result<(u16, Arc<Mutex<Vec<String>>>)> {
    let l = std::net::TcpListener::bind("127.0.0.1:0")?;
    let port = l.local_addr()?.port();
    let seen: Arc<Mutex<Vec<String>>> = Arc::default();
    let log = seen.clone();
    std::thread::spawn(move || {
        for s in l.incoming().flatten() {
            let log = log.clone();
            std::thread::spawn(move || {
                let mut s = s;
                let _ = s.set_read_timeout(Some(Duration::from_secs(2)));
                let mut b = [0u8; 4096];
                let n = s.read(&mut b).unwrap_or(0);
                let ask = String::from_utf8_lossy(&b[..n]).into_owned();
                let path = ask.split(' ').nth(1).unwrap_or("/").to_string();
                let page = if path.starts_with("/yt/results") {
                    YT_RESULTS
                } else if path.starts_with("/yt/watch") {
                    YT_WATCH
                } else if path.starts_with("/g/search") {
                    G_RESULTS
                } else if path.starts_with("/favicon") || path.starts_with("/log") {
                    ""
                } else {
                    "<!doctype html><title>LBOTHER</title>other"
                };
                if n > 0 {
                    log.lock().unwrap().push(path);
                }
                let _ = write!(
                    s,
                    "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{page}",
                    page.len()
                );
            });
        }
    });
    Ok((port, seen))
}

/// 마지막 누르기 앞에서 커서가 눈에 보이게 움직였나: (옮긴 횟수, 걸린 ms, 누를 때 마지막 자리에 있었나).
fn glide(trail: &Trail) -> Option<(usize, u128, bool)> {
    let t = trail.lock().unwrap();
    let p = t.iter().rposition(|x| x.1 == "press")?;
    let moves: Vec<_> = t[..p].iter().rev().take_while(|x| x.1 == "move").collect();
    let (last, first) = (moves.first()?, moves.last()?);
    let ms = last.0.duration_since(first.0).as_millis();
    Some((moves.len(), ms, last.2 == t[p].2))
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_sentence() {
    let (_tx, rx) = mpsc::channel::<()>();
    let _keep = _tx;
    std::thread::spawn(move || {
        if rx.recv_timeout(Duration::from_secs(600)) == Err(mpsc::RecvTimeoutError::Timeout) {
            println!("LIVE 600초가 지나도 안 끝난 시험: voice_live_sentence");
            std::process::exit(3);
        }
    });
    let Some(os) = desk() else { return };
    let (port, seen) = serve_sites().expect("시험 페이지");
    if !edge(&format!("http://127.0.0.1:{port}/start")) || titled(&os, "LBOTHER", 30_000).is_none()
    {
        return skip("시험 페이지가 엣지 창에 뜨지 않았다");
    }
    let me = Phone::new();
    me.site.store(u32::from(port), Ordering::SeqCst);
    let has = |w: &str| seen.lock().unwrap().iter().any(|p| p == w);
    let close_tab = || {
        if let Some(f) = os.front().filter(|f| os.is_browser(&f.exe)) {
            os.focus_window(f.id);
            os.chord(&[CTRL, u16::from(b'W')]);
            std::thread::sleep(Duration::from_millis(500));
        }
    };
    let say = json!([
        {"op": "search_on", "s": "유튜브\n아이유"},
        {"op": "click_n", "n": 2},
        {"op": "fullscreen"}
    ]);
    let (mut good, mut moved) = (0, 0);
    for i in 1..=10 {
        seen.lock().unwrap().clear();
        me.trail.lock().unwrap().clear();
        // 커서를 먼 곳에 두고 시작한다.
        os.cursor_to(5, 500);
        let st = me.say(say.clone());
        let full = until(4_000, || has("/log?fs=2").then_some(())).is_some();
        let g = glide(&me.trail);
        let ok = st.0 == "done" && full;
        let slid = g.is_some_and(|(n, ms, at)| n >= 8 && ms >= 250 && at);
        good += u32::from(ok);
        moved += u32::from(slid);
        println!(
            "LIVE 대표 문장 {i}번째: {} / 커서 {g:?} / 서버가 본 것 {:?}",
            if ok { "끝까지 됨" } else { "안 됨" },
            seen.lock().unwrap()
        );
        if full {
            os.chord(&[0x1B]);
            std::thread::sleep(Duration::from_millis(500));
        }
        close_tab();
    }
    println!("LIVE 대표 문장 끝까지 {good}/10, 커서가 움직인 뒤 누름 {moved}/10");

    let mut google = 0;
    for i in 1..=5 {
        seen.lock().unwrap().clear();
        let st =
            me.say(json!([{"op": "search_on", "s": "구글\n유튜브"}, {"op": "click_n", "n": 1}]));
        let hit = until(4_000, || has("/g/hit?n=1").then_some(())).is_some();
        google += u32::from(st.0 == "done" && hit);
        println!(
            "LIVE 구글 검색 1번째 {i}번째: {hit} / 서버가 본 것 {:?}",
            seen.lock().unwrap()
        );
        close_tab();
    }
    println!("LIVE 구글 검색 1번째(광고·탭 아닌 첫 결과) {google}/5");
    assert!(good >= 8, "대표 문장이 10번 중 {good}번만 끝까지 됐다");
    assert!(moved >= 8, "커서가 움직인 뒤 누른 것이 10번 중 {moved}번");
    assert!(google >= 4, "구글 첫 결과가 5번 중 {google}번");
}

// ── 화면 글자로 누르기·읽기 ──
// 글자를 그림(canvas)으로만 그린 지어낸 화면이라 UI Automation 에는 아무 이름도 없다. 그래서 글자 인식만으로 눌러야 한다.
// 누른 것은 창 제목에 적힌다: "LBOCR1 3 [설정]" = 세 번 눌렸고 마지막은 '설정'.

/// (번호, 바탕색, 글자색, 글자 크기, (글, x, y)).
type Screen = (
    u32,
    &'static str,
    &'static str,
    u32,
    &'static [(&'static str, u32, u32)],
);

/// 클로드 코드 같은 어두운 화면.
const DARK: Screen = (
    1,
    "#1f1e1d",
    "#ececea",
    15,
    &[
        ("새로 만들기", 30, 30),
        ("최근 대화", 30, 80),
        ("프로젝트", 30, 130),
        ("환경 설정", 30, 180),
        ("도움말", 30, 230),
        ("검색", 420, 30),
        ("파일 첨부", 420, 80),
        ("모델 선택", 420, 130),
        ("Artifacts", 420, 180),
        ("New session", 420, 230),
    ],
);
/// 밝은 화면.
const LIGHT: Screen = (
    2,
    "#ffffff",
    "#1a1a1a",
    16,
    &[
        ("홈 화면", 30, 30),
        ("받은 편지함", 30, 80),
        ("즐겨찾기", 30, 130),
        ("알림", 30, 180),
        ("저장하기", 30, 230),
        ("공유하기", 420, 30),
        ("다음 단계", 420, 80),
        ("자세히 보기", 420, 130),
        ("로그인", 420, 180),
        ("내 계정", 420, 230),
    ],
);
/// 작은 글씨, 옅은 글자.
const SMALL: Screen = (
    3,
    "#262624",
    "#b8b5a9",
    13,
    &[
        ("코드 탐색", 30, 30),
        ("터미널 열기", 30, 70),
        ("변경 내용", 30, 110),
        ("브랜치", 30, 150),
        ("검토 요청", 30, 190),
        ("복사", 420, 30),
        ("미리보기", 420, 70),
        ("이전 기록", 420, 110),
        ("바로 가기", 420, 150),
        ("사용량", 420, 190),
    ],
);
/// 자리 말과 지우기 뜻.
const SIDES: Screen = (
    4,
    "#1f1e1d",
    "#ececea",
    15,
    &[
        ("설정", 30, 100),
        ("설정", 620, 100),
        ("삭제", 30, 200),
        ("오늘 날씨가 맑아요", 250, 300),
    ],
);

fn drawing(s: &Screen) -> String {
    let (n, back, ink, size, labels) = s;
    let list: Vec<Value> = labels.iter().map(|(t, x, y)| json!([t, x, y])).collect();
    format!(
        r#"<!doctype html><meta charset=utf-8><title>LBOCR{n} 0 []</title><body style="margin:0;overflow:hidden;background:{back}"><canvas id=c></canvas><script>
const L={list};let n=0,B=[];
function draw(){{const d=devicePixelRatio,w=innerWidth,h=innerHeight;c.width=w*d;c.height=h*d;c.style.width=w+'px';c.style.height=h+'px';
const g=c.getContext('2d');g.scale(d,d);g.fillStyle='{back}';g.fillRect(0,0,w,h);g.fillStyle='{ink}';g.font='{size}px "Malgun Gothic",sans-serif';g.textBaseline='top';
B=L.map(([t,x,y])=>{{g.fillText(t,x,y);return [t,x-8,y-8,x+g.measureText(t).width+8,y+{size}+8]}})}}
c.onclick=e=>{{const hit=B.find(b=>e.clientX>=b[1]&&e.clientX<=b[3]&&e.clientY>=b[2]&&e.clientY<=b[4]);n++;
document.title='LBOCR{n} '+n+' ['+(hit?hit[0]+'@'+Math.round(hit[1]):'빈 곳')+']'}};
onresize=draw;document.fonts.ready.then(draw);draw()</script>"#,
        list = Value::Array(list),
    )
}

fn serve_drawing(page: String) -> std::io::Result<u16> {
    let l = std::net::TcpListener::bind("127.0.0.1:0")?;
    let port = l.local_addr()?.port();
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let _ = s.set_read_timeout(Some(Duration::from_secs(1)));
            let mut b = [0u8; 4096];
            let _ = s.read(&mut b);
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{page}",
                page.len()
            );
        }
    });
    Ok(port)
}

/// 그림 화면을 띄운 창. 제목에서 (눌린 수, 눌린 것)을 읽는다.
struct Drawn {
    os: RealOs,
    me: Phone,
    win: Win,
    mark: String,
}

impl Drawn {
    fn open(screen: &Screen) -> Option<Drawn> {
        let os = desk()?;
        let port = serve_drawing(drawing(screen)).expect("시험 페이지");
        let url = format!("http://127.0.0.1:{port}/");
        let mark = format!("LBOCR{}", screen.0);
        edge(&url);
        let Some(win) = titled(&os, &mark, 30_000) else {
            skip("시험 페이지가 브라우저 창에 뜨지 않았다");
            return None;
        };
        let front = until(3_000, || {
            os.focus_window(win.id);
            os.front().filter(|f| f.id == win.id)
        });
        if front.is_none() {
            skip("시험 창을 앞으로 가져오지 못했다");
            return None;
        }
        os.arrange(win.id, Arrange::Max);
        std::thread::sleep(Duration::from_secs(2));
        if let Err(why) = os.screen_text(win.id, true, 0) {
            skip(&format!("화면 글자를 읽을 수 없다: {why:?}"));
            shut(&os, win.id);
            return None;
        }
        Some(Drawn {
            os,
            me: Phone::new(),
            win,
            mark,
        })
    }

    fn hits(&self) -> (u32, String) {
        let t = self
            .os
            .windows()
            .into_iter()
            .find(|x| x.id == self.win.id)
            .map_or_else(String::new, |x| x.title);
        let rest = t.split(&format!("{} ", self.mark)).nth(1).unwrap_or("");
        let n = rest.split(|c: char| !c.is_ascii_digit()).next();
        let what = rest.split(['[', ']']).nth(1).unwrap_or("");
        (n.and_then(|n| n.parse().ok()).unwrap_or(0), what.into())
    }

    /// 말해서 누른다. (답, 새로 눌린 것).
    fn press(&self, step: Value) -> ((String, u64, String), Option<String>) {
        let before = self.hits().0;
        let st = self.me.say(json!([step]));
        let new = until(2_000, || Some(self.hits()).filter(|h| h.0 > before));
        (st, new.map(|h| h.1))
    }
}

/// 열 글자를 말로 눌러 본다. 아홉 이상이 묻지 않고 눌려야 하고, 엉뚱한 것은 하나도 눌리면 안 된다.
fn accuracy(screen: &Screen) {
    let Some(d) = Drawn::open(screen) else { return };
    let (mut direct, mut asked, mut wrong) = (0, 0, 0);
    let mut missed = Vec::new();
    for (label, x, _) in screen.4 {
        // 누른 것 = "글@왼쪽 끝".
        let want = format!("{label}@{}", x - 8);
        let (st, mut got) = d.press(json!({"op": "click", "s": label}));
        let mut had_to_ask = false;
        if got.is_none() && st.2.contains("1번이라고") {
            had_to_ask = true;
            got = d.press(json!({"op": "click_n", "n": 1})).1;
        }
        match got {
            Some(g) if g == want && had_to_ask => asked += 1,
            Some(g) if g == want => direct += 1,
            Some(g) => {
                wrong += 1;
                missed.push(format!("{label}: {g} 를 눌렀다"));
            }
            None => missed.push(format!("{label}: {}", st.2)),
        }
    }
    println!(
        "LIVE 정확도 화면 {}: 10개 중 바로 {direct}, 물은 뒤 {asked}, 엉뚱한 것 {wrong}, 못 누름 {missed:?}",
        screen.0
    );
    let read = d.me.say(json!([{"op": "read_screen"}]));
    println!("LIVE 읽기 화면 {}: {}", screen.0, read.2);
    // 읽는 방법마다 무엇이 읽히는지(지어낸 화면이라 개인정보가 없다). 못 누른 까닭을 보려고 남긴다.
    for pass in 0..5 {
        let seen = d.os.screen_text(d.win.id, true, pass).map(|lines| {
            lines
                .iter()
                .map(|l| l.iter().map(|w| w.0.as_str()).collect::<String>())
                .collect::<Vec<_>>()
        });
        println!("LIVE 화면 {} 방법 {pass}: {seen:?}", screen.0);
    }
    shut(&d.os, d.win.id);
    assert!(
        direct >= 9 && wrong == 0,
        "바로 {direct}, 엉뚱한 것 {wrong}: {missed:?}"
    );
    assert!(read.2.starts_with("화면 글: "), "{}", read.2);
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_ocr_dark() {
    let _limit = limit("voice_live_ocr_dark");
    accuracy(&DARK);
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_ocr_light() {
    let _limit = limit("voice_live_ocr_light");
    accuracy(&LIGHT);
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_ocr_small() {
    let _limit = limit("voice_live_ocr_small");
    accuracy(&SMALL);
}

#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_ocr_sides_and_risky() {
    let _limit = limit("voice_live_ocr_sides_and_risky");
    let Some(d) = Drawn::open(&SIDES) else { return };
    let left = d.press(json!({"op": "click", "s": "설정", "at": "left"})).1;
    let right = d
        .press(json!({"op": "click", "s": "설정", "at": "right"}))
        .1;
    let (two, none) = d.press(json!({"op": "click", "s": "설정"}));
    let (ask, early) = d.press(json!({"op": "click", "s": "삭제"}));
    let yes = d.press(json!({"op": "click_n", "n": 1})).1;
    println!("LIVE 자리·지우기: {left:?} {right:?} {none:?} {two:?} {early:?} {ask:?} {yes:?}");
    shut(&d.os, d.win.id);
    assert_eq!(left.as_deref(), Some("설정@22"));
    assert_eq!(right.as_deref(), Some("설정@612"));
    assert!(none.is_none(), "둘인데 묻지 않고 눌렀다");
    assert!(early.is_none(), "지우기를 묻지 않고 눌렀다");
    assert_eq!(yes.as_deref(), Some("삭제@22"));
}

/// 우클릭 메뉴처럼 따로 뜬 창의 항목도 눌린다.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_popup_menu() {
    let _limit = limit("voice_live_popup_menu");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    let st = me.say(json!([{"op": "open", "s": "메모장"}, {"op": "type", "s": "abc"}]));
    let Some(w) = os.front().filter(|w| w.exe == "notepad.exe") else {
        return skip(&format!("메모장이 앞에 없다: {st:?}"));
    };
    // Shift+F10 = 우클릭 메뉴.
    os.chord(&[0x10, 0x79]);
    std::thread::sleep(Duration::from_secs(1));
    let mut got = me.say(json!([{"op": "click", "s": "모두 선택"}]));
    if got.0 != "done" {
        got = me.say(json!([{"op": "click", "s": "select all"}]));
    }
    os.chord(&[0x1B]);
    shut(&os, w.id);
    assert_eq!(got.0, "done", "{}", got.2);
}

/// 바탕화면·작업 표시줄이 앞일 때 '시작'을 누를 수 있다.
#[test]
#[ignore = "진짜 화면에서만"]
fn voice_live_taskbar_start() {
    let _limit = limit("voice_live_taskbar_start");
    let Some(os) = desk() else { return };
    let me = Phone::new();
    me.say(json!([{"op": "desktop"}]));
    std::thread::sleep(Duration::from_secs(1));
    if os.front().is_some() || os.shell_windows().is_empty() {
        return skip(&format!("바탕화면이 앞이 아니다: {:?}", os.front()));
    }
    let mut got = me.say(json!([{"op": "click", "s": "시작"}]));
    if got.0 != "done" {
        got = me.say(json!([{"op": "click", "s": "start"}]));
    }
    std::thread::sleep(Duration::from_secs(1));
    os.chord(&[0x1B]);
    assert_eq!(got.0, "done", "{}", got.2);
}
