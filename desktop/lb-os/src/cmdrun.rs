//! 글과 명령 실행(규격 2.21)용 프로세스 실행기. 폰이 보낸 명령을 **자식 프로세스**로 돌리고, 시간 제한·출력 상한·취소를 지킨다.
//! 이 모듈은 `unsafe`를 쓰지 않는다(Windows의 "관리자 권한인가" 조회만 안쪽 `imp`에서 Win32를 직접 부른다).
//!
//! - 셸을 거치는 것은 [`shell_spec`]이 만든 명세뿐이다. 안전형 동작은 [`program_spec`]으로 **셸 없이** 프로그램과 인자를 따로 넘긴다.
//! - 표준입력은 막고(`null`), 표준출력·표준오류는 합쳐서 앞쪽 [`MAX_OUT`] 바이트만 담는다(넘치는 출력은 계속 비워 주되 버린다).
//! - 시간이 지나거나 취소되면 자식과 그 아래 프로세스(윈도: `taskkill /T`, 그 밖: 프로세스 그룹)를 모두 끝낸다.
//! - 앱 자신이 관리자(root)로 실행 중이면 실행하지 않는다([`self_is_elevated`]; 읽지 못하면 관리자로 본다).
use std::io::Read;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// 담아 두는 출력의 상한(바이트).
pub const MAX_OUT: usize = 8 * 1024;

/// 실행할 프로그램 하나.
#[derive(Clone, Debug)]
pub struct RunSpec {
    pub program: String,
    pub args: Vec<String>,
    /// 윈도 `cmd /c`처럼 인자를 이미 완성된 한 줄로 넘겨야 하는 경우(Rust의 따옴표 처리를 거치지 않는다). 윈도만 쓴다.
    pub raw_tail: Option<String>,
    pub timeout: Duration,
    pub max_out: usize,
    /// 작업 폴더(없으면 앱의 것).
    pub cwd: Option<std::path::PathBuf>,
    /// 이 시간이 지났는데 아직 돌고 있고 출력이 하나도 없으면 "창을 띄운 프로그램"으로 보고 끝내지 않은 채 넘어간다(시간 제한으로 죽이지 않는다).
    /// 메모장·계산기처럼 닫기 전에는 끝나지 않는 프로그램이 30초 뒤 강제로 닫히는 것을 막는다. 윈도만 켠다.
    pub launch_after: Option<Duration>,
}

/// 실행 결과.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RunOutcome {
    /// 종료 코드. 시간 초과·취소로 끝냈거나 신호로 죽었으면 `None`.
    pub exit: Option<i32>,
    /// 표준출력+표준오류의 앞부분(최대 `max_out` 바이트).
    pub out: Vec<u8>,
    /// 출력이 상한을 넘어 잘렸는가.
    pub truncated: bool,
    pub timed_out: bool,
    pub cancelled: bool,
    /// 프로그램을 시작하지 못한 이유(있으면 다른 필드는 비어 있다).
    pub spawn_error: Option<String>,
    /// [`RunSpec::launch_after`]로 "창을 띄웠다"고 보고 끝내지 않고 넘어갔는가(`exit`는 `None`).
    pub launched: bool,
    pub millis: u64,
}

/// 윈도에서 쓸 셸.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WinShell {
    Cmd,
    PowerShell,
}

/// 창 프로그램을 띄웠다고 보는 시간(윈도).
const LAUNCH_AFTER: Duration = Duration::from_secs(2);

/// `cmd /d /s /c` 뒤에 붙일 한 줄: 맨 앞에 코드 페이지를 UTF-8로 바꾸고(출력은 숨김) 사용자의 명령을 이어 붙이고, 전체를 따옴표로 감싼다
/// (`/s`가 첫·끝 따옴표 한 쌍만 벗기므로 명령 안의 따옴표·`&`·`|`·`>`는 그대로 살아난다).
pub fn cmd_tail(text: &str) -> String {
    format!("\"chcp 65001 >nul 2>&1 & {text}\"")
}

/// PowerShell `-Command`에 넘길 글: 출력을 UTF-8로 맞춘 뒤 사용자의 명령.
pub fn ps_command(text: &str) -> String {
    format!("[Console]::OutputEncoding=[Text.Encoding]::UTF8; $OutputEncoding=[Text.Encoding]::UTF8; {text}")
}

/// 셸로 한 줄을 돌리는 명세. 윈도는 `cmd /d /s /c` 또는 `powershell -NoProfile -NonInteractive`, 그 밖은 `/bin/sh -c`.
pub fn shell_spec(text: &str, win: WinShell, timeout: Duration) -> RunSpec {
    let mut s = RunSpec {
        program: String::new(),
        args: Vec::new(),
        raw_tail: None,
        timeout,
        max_out: MAX_OUT,
        cwd: home_dir(),
        launch_after: cfg!(windows).then_some(LAUNCH_AFTER),
    };
    if cfg!(windows) {
        match win {
            WinShell::Cmd => {
                s.program = "cmd".into();
                s.args = vec!["/d".into(), "/s".into(), "/c".into()];
                // 출력이 한글 코드 페이지로 깨지지 않게 UTF-8로 바꾼 뒤 실행한다.
                s.raw_tail = Some(cmd_tail(text));
            }
            WinShell::PowerShell => {
                s.program = "powershell".into();
                s.args = vec![
                    "-NoLogo".into(),
                    "-NoProfile".into(),
                    "-NonInteractive".into(),
                    "-Command".into(),
                    ps_command(text),
                ];
            }
        }
    } else {
        s.program = "/bin/sh".into();
        s.args = vec!["-c".into(), text.to_string()];
    }
    s
}

/// 셸 없이 프로그램과 인자를 그대로 넘기는 명세(안전형).
pub fn program_spec(program: &str, args: &[String], timeout: Duration) -> RunSpec {
    RunSpec {
        program: program.to_string(),
        args: args.to_vec(),
        raw_tail: None,
        timeout,
        max_out: MAX_OUT,
        cwd: home_dir(),
        launch_after: cfg!(windows).then_some(LAUNCH_AFTER),
    }
}

fn home_dir() -> Option<std::path::PathBuf> {
    let v = if cfg!(windows) {
        std::env::var_os("USERPROFILE")
    } else {
        std::env::var_os("HOME")
    }?;
    let p = std::path::PathBuf::from(v);
    p.is_dir().then_some(p)
}

struct Capture {
    buf: Vec<u8>,
    truncated: bool,
}

fn drain<R: Read + Send + 'static>(
    mut r: R,
    cap: Arc<Mutex<Capture>>,
    max: usize,
    done: Arc<AtomicUsize>,
) {
    let _ = std::thread::Builder::new()
        .name("lb-cmd-read".into())
        .spawn(move || {
            let mut chunk = [0u8; 2048];
            loop {
                match r.read(&mut chunk) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        let mut c = cap.lock().unwrap_or_else(|e| e.into_inner());
                        let room = max.saturating_sub(c.buf.len());
                        if n > room {
                            c.truncated = true;
                        }
                        let take = n.min(room);
                        c.buf.extend_from_slice(&chunk[..take]);
                    }
                }
            }
            done.fetch_add(1, Ordering::SeqCst);
        });
}

/// 자식과 그 아래 프로세스를 모두 끝낸다(최선).
fn kill_tree(child: &mut Child) {
    let pid = child.id();
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        let _ = Command::new("taskkill")
            .args(["/PID", &pid.to_string(), "/T", "/F"])
            .creation_flags(0x0800_0000)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
    #[cfg(not(windows))]
    {
        let _ = Command::new("kill")
            .args(["-KILL", "--", &format!("-{pid}")])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();
    }
    let _ = child.kill();
}

/// 명세대로 실행해 끝날 때까지 기다린다. `cancel`이 참이 되면 바로 끝낸다. `started`는 프로세스가 만들어진 직후 한 번 불린다.
pub fn run_capture(spec: &RunSpec, cancel: &AtomicBool, started: impl FnOnce()) -> RunOutcome {
    run_inner(spec, cancel, started, false)
}

fn run_inner(
    spec: &RunSpec,
    cancel: &AtomicBool,
    started: impl FnOnce(),
    allow_elevated: bool,
) -> RunOutcome {
    let t0 = Instant::now();
    let fail = |e: String| RunOutcome {
        spawn_error: Some(e),
        ..RunOutcome::default()
    };
    if !allow_elevated && self_is_elevated() {
        return fail("elevated".into());
    }
    let mut cmd = Command::new(&spec.program);
    cmd.args(&spec.args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    if let Some(d) = &spec.cwd {
        cmd.current_dir(d);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        if let Some(t) = &spec.raw_tail {
            cmd.raw_arg(t);
        }
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt;
        cmd.process_group(0);
    }
    let mut child = match cmd.spawn() {
        Ok(c) => c,
        Err(e) => return fail(format!("spawn: {}", e.kind())),
    };
    started();
    let cap = Arc::new(Mutex::new(Capture {
        buf: Vec::new(),
        truncated: false,
    }));
    let done = Arc::new(AtomicUsize::new(0));
    let mut readers = 0;
    if let Some(o) = child.stdout.take() {
        drain(o, cap.clone(), spec.max_out, done.clone());
        readers += 1;
    }
    if let Some(e) = child.stderr.take() {
        drain(e, cap.clone(), spec.max_out, done.clone());
        readers += 1;
    }
    let deadline = t0 + spec.timeout;
    let (mut timed_out, mut cancelled, mut launched) = (false, false, false);
    let launch_at = spec.launch_after.map(|d| t0 + d);
    let status = loop {
        match child.try_wait() {
            Ok(Some(s)) => break Some(s),
            Ok(None) => {}
            Err(_) => break None,
        }
        if cancel.load(Ordering::SeqCst) {
            cancelled = true;
            kill_tree(&mut child);
            break child.wait().ok();
        }
        if let Some(at) = launch_at {
            let silent = cap.lock().unwrap_or_else(|e| e.into_inner()).buf.is_empty();
            if Instant::now() >= at && silent {
                // 창을 띄우고 계속 도는 프로그램: 끝내지도 기다리지도 않고 넘어간다(자식은 그대로 둔다).
                launched = true;
                break None;
            }
        }
        if Instant::now() >= deadline {
            timed_out = true;
            kill_tree(&mut child);
            break child.wait().ok();
        }
        std::thread::sleep(Duration::from_millis(10));
    };
    // 끝난 뒤에도 손자 프로세스가 파이프를 쥐고 있으면 오래 기다리지 않는다.
    let grace = Instant::now() + Duration::from_millis(if launched { 0 } else { 1000 });
    while done.load(Ordering::SeqCst) < readers && Instant::now() < grace {
        std::thread::sleep(Duration::from_millis(5));
    }
    let (out, truncated) = {
        let c = cap.lock().unwrap_or_else(|e| e.into_inner());
        (c.buf.clone(), c.truncated)
    };
    RunOutcome {
        exit: if timed_out || cancelled || launched {
            None
        } else {
            status.and_then(|s| s.code())
        },
        out: normalize_output(out),
        launched,
        truncated,
        timed_out,
        cancelled,
        spawn_error: None,
        millis: t0.elapsed().as_millis() as u64,
    }
}

/// UTF-16 LE BOM(`FF FE`)이면 UTF-8로 바꾼다. 아니면 `None`.
fn utf16le_to_utf8(b: &[u8]) -> Option<Vec<u8>> {
    let body = b.strip_prefix(&[0xFF, 0xFE])?;
    let units: Vec<u16> = body
        .chunks(2)
        .filter(|c| c.len() == 2)
        .map(|c| u16::from_le_bytes([c[0], c[1]]))
        .collect();
    Some(String::from_utf16_lossy(&units).into_bytes())
}

/// 출력이 UTF-8이 아니면(한글 코드 페이지 CP949 프로그램·UTF-16) UTF-8로 바꾼다. 8 KiB에서 잘려 끝 글자가 반쪽인 UTF-8은 그대로 둔다.
fn normalize_output(raw: Vec<u8>) -> Vec<u8> {
    if let Some(u) = utf16le_to_utf8(&raw) {
        return u;
    }
    match std::str::from_utf8(&raw) {
        Ok(_) => raw,
        // 끝이 잘렸을 뿐(`error_len`이 없음): 올바른 UTF-8이다.
        Err(e) if e.error_len().is_none() => raw,
        Err(_) => imp::legacy_to_utf8(&raw).unwrap_or(raw),
    }
}

/// 소리 조절 키.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Vol {
    Up,
    Down,
    Mute,
}

/// 소리를 한 단계 조절한다. 윈도는 미디어 키를 누르고, 맥은 고정된 osascript 문장을 쓴다(셸 없음). 리눅스는 지원하지 않는다(`false`).
pub fn volume(v: Vol) -> bool {
    #[cfg(windows)]
    {
        let vk: u16 = match v {
            Vol::Mute => 0xAD,
            Vol::Down => 0xAE,
            Vol::Up => 0xAF,
        };
        crate::key_vk(vk, true) & crate::key_vk(vk, false)
    }
    #[cfg(target_os = "macos")]
    {
        let script = match v {
            Vol::Up => "set volume output volume ((output volume of (get volume settings)) + 6)",
            Vol::Down => "set volume output volume ((output volume of (get volume settings)) - 6)",
            Vol::Mute => "set volume output muted not (output muted of (get volume settings))",
        };
        spawn_detached("osascript", &["-e", script])
    }
    #[cfg(not(any(windows, target_os = "macos")))]
    {
        let _ = v;
        false
    }
}

/// 기본 브라우저로 주소를 연다. **셸을 거치지 않고** 주소를 인자 하나로만 넘긴다. 호출한 쪽이 `http(s)` 주소인지 먼저 검사해야 한다.
pub fn open_url(url: &str) -> bool {
    use crate::userproc::spawn_detached;
    // 앱이 관리자 권한이어도 브라우저는 보통 권한으로 연다.
    #[cfg(windows)]
    {
        spawn_detached("rundll32", &["url.dll,FileProtocolHandler", url])
    }
    #[cfg(target_os = "macos")]
    {
        spawn_detached("open", &[url])
    }
    #[cfg(not(any(windows, target_os = "macos")))]
    {
        spawn_detached("xdg-open", &[url])
    }
}

/// 끝을 기다리지 않는 실행(끝난 자식은 따로 거둔다). 시작했으면 `true`.
#[cfg(target_os = "macos")]
fn spawn_detached(program: &str, args: &[&str]) -> bool {
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    match cmd.spawn() {
        Ok(mut c) => {
            let _ = std::thread::Builder::new()
                .name("lb-cmd-reap".into())
                .spawn(move || {
                    let _ = c.wait();
                });
            true
        }
        Err(_) => false,
    }
}

/// 이 앱이 관리자(Windows) 또는 root(그 밖)로 돌고 있는가. **읽지 못하면 참**(안전한 쪽: 실행하지 않는다).
pub fn self_is_elevated() -> bool {
    imp::self_is_elevated()
}

#[cfg(windows)]
mod imp {
    use std::ffi::c_void;
    type Handle = *mut c_void;
    #[repr(C)]
    struct TokenElevation {
        elevated: u32,
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetCurrentProcess() -> Handle;
        fn CloseHandle(h: Handle) -> i32;
    }
    #[link(name = "advapi32")]
    extern "system" {
        fn OpenProcessToken(process: Handle, access: u32, token: *mut Handle) -> i32;
        fn GetTokenInformation(
            token: Handle,
            class: u32,
            info: *mut c_void,
            len: u32,
            ret: *mut u32,
        ) -> i32;
    }
    const TOKEN_QUERY: u32 = 0x0008;
    const TOKEN_ELEVATION_CLASS: u32 = 20;

    #[link(name = "kernel32")]
    extern "system" {
        fn MultiByteToWideChar(
            cp: u32,
            flags: u32,
            src: *const u8,
            n: i32,
            dst: *mut u16,
            m: i32,
        ) -> i32;
    }
    const CP_ACP: u32 = 0;
    const CP_OEMCP: u32 = 1;

    /// 한글 윈도의 콘솔(OEM)·ANSI 코드 페이지(CP949) 바이트를 UTF-8로. 어느 쪽도 못 바꾸면 `None`.
    pub fn legacy_to_utf8(b: &[u8]) -> Option<Vec<u8>> {
        for cp in [CP_OEMCP, CP_ACP] {
            // SAFETY: 입력 슬라이스와 크기를 그대로 넘기고, 먼저 필요한 길이를 묻고(dst=null) 그만큼의 버퍼를 만들어 다시 부른다.
            unsafe {
                let n =
                    MultiByteToWideChar(cp, 0, b.as_ptr(), b.len() as i32, std::ptr::null_mut(), 0);
                if n <= 0 {
                    continue;
                }
                let mut w = vec![0u16; n as usize];
                let m = MultiByteToWideChar(cp, 0, b.as_ptr(), b.len() as i32, w.as_mut_ptr(), n);
                if m > 0 {
                    return Some(String::from_utf16_lossy(&w[..m as usize]).into_bytes());
                }
            }
        }
        None
    }

    pub fn self_is_elevated() -> bool {
        let mut tok: Handle = std::ptr::null_mut();
        // SAFETY: 가짜 핸들(GetCurrentProcess)로 자기 토큰을 읽고, 지역 변수 포인터만 넘기며, 연 토큰은 닫는다.
        unsafe {
            if OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut tok) == 0 {
                return true;
            }
            let mut e = TokenElevation { elevated: 0 };
            let mut ret = 0u32;
            let ok = GetTokenInformation(
                tok,
                TOKEN_ELEVATION_CLASS,
                &mut e as *mut TokenElevation as *mut c_void,
                std::mem::size_of::<TokenElevation>() as u32,
                &mut ret,
            );
            CloseHandle(tok);
            ok == 0 || e.elevated != 0
        }
    }
}

#[cfg(not(windows))]
mod imp {
    /// 윈도가 아니면 옛 코드 페이지 변환은 하지 않는다(대체 문자로 보인다).
    pub fn legacy_to_utf8(_b: &[u8]) -> Option<Vec<u8>> {
        None
    }

    pub fn self_is_elevated() -> bool {
        static CACHE: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
        *CACHE.get_or_init(
            || match std::process::Command::new("id").arg("-u").output() {
                Ok(o) => String::from_utf8_lossy(&o.stdout).trim() == "0",
                Err(_) => true,
            },
        )
    }
}

#[cfg(all(test, unix))]
mod tests {
    use super::*;

    fn sh(text: &str, secs: u64) -> RunSpec {
        shell_spec(text, WinShell::Cmd, Duration::from_secs(secs))
    }
    fn run(text: &str, secs: u64) -> RunOutcome {
        run_inner(&sh(text, secs), &AtomicBool::new(false), || {}, true)
    }

    // 시험은 root로 돌 수 있다(컨테이너). 관리자 거절은 따로 시험하므로 여기서는 우회해 실제 실행을 시험한다.
    fn skip() -> bool {
        false
    }

    #[test]
    fn captures_output_and_exit_code() {
        if skip() {
            return;
        }
        let r = run("echo hi; echo err 1>&2; exit 3", 5);
        assert_eq!(r.exit, Some(3));
        let t = String::from_utf8_lossy(&r.out).to_string();
        assert!(t.contains("hi") && t.contains("err"), "{t}");
        assert!(!r.truncated && !r.timed_out);
    }

    #[test]
    fn output_is_truncated_to_cap() {
        if skip() {
            return;
        }
        let r = run("yes abcdefghij | head -c 100000", 10);
        assert_eq!(r.out.len(), MAX_OUT);
        assert!(r.truncated);
        assert_eq!(r.exit, Some(0));
    }

    #[test]
    fn timeout_kills_the_whole_tree() {
        if skip() {
            return;
        }
        let t0 = Instant::now();
        let r = run("sleep 30 & sleep 30; echo never", 1);
        assert!(r.timed_out);
        assert_eq!(r.exit, None);
        assert!(t0.elapsed() < Duration::from_secs(8), "{:?}", t0.elapsed());
    }

    #[test]
    fn cancel_stops_the_command() {
        if skip() {
            return;
        }
        let cancel = Arc::new(AtomicBool::new(false));
        let c2 = cancel.clone();
        std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(200));
            c2.store(true, Ordering::SeqCst);
        });
        let r = run_inner(&sh("sleep 30", 60), &cancel, || {}, true);
        assert!(r.cancelled && !r.timed_out);
        assert!(r.millis < 8000);
    }

    #[test]
    fn program_runs_without_shell_metachars_expanding() {
        if skip() {
            return;
        }
        let spec = program_spec(
            "echo",
            &["a;b".into(), "$HOME".into()],
            Duration::from_secs(5),
        );
        let r = run_inner(&spec, &AtomicBool::new(false), || {}, true);
        assert_eq!(String::from_utf8_lossy(&r.out).trim(), "a;b $HOME");
    }

    #[test]
    fn elevated_app_refuses_to_run() {
        // root(컨테이너)에서는 거절돼야 하고, 일반 사용자에서는 실행된다. 어느 쪽이든 일관돼야 한다.
        let r = run_capture(&sh("echo x", 5), &AtomicBool::new(false), || {});
        assert_eq!(r.spawn_error.is_some(), self_is_elevated());
    }

    #[test]
    fn quiet_long_runner_is_treated_as_launched_and_not_killed() {
        // 메모장처럼 닫기 전에는 끝나지 않고 출력도 없는 프로그램: 시간 제한(1초)보다 먼저 "띄웠다"로 넘어가고 죽이지 않는다.
        let mut spec = program_spec("sleep", &["3".into()], Duration::from_secs(1));
        spec.launch_after = Some(Duration::from_millis(200));
        let t0 = Instant::now();
        let r = run_inner(&spec, &AtomicBool::new(false), || {}, true);
        assert!(r.launched && !r.timed_out && r.exit.is_none(), "{r:?}");
        assert!(t0.elapsed() < Duration::from_millis(900));
    }

    #[test]
    fn chatty_long_runner_is_still_killed_by_the_time_limit() {
        let mut spec = sh("echo hi; sleep 30", 1);
        spec.launch_after = Some(Duration::from_millis(200));
        let r = run_inner(&spec, &AtomicBool::new(false), || {}, true);
        assert!(r.timed_out && !r.launched, "{r:?}");
    }

    #[test]
    fn missing_program_reports_spawn_error() {
        if skip() {
            return;
        }
        let spec = program_spec("/no/such/prog", &[], Duration::from_secs(5));
        let r = run_inner(&spec, &AtomicBool::new(false), || {}, true);
        assert!(r.spawn_error.is_some());
    }
}

#[cfg(test)]
mod pure_tests {
    use super::*;

    #[test]
    fn cmd_tail_wraps_the_whole_line_in_one_quote_pair_after_a_quiet_chcp() {
        let t = cmd_tail("echo hi > a.txt & dir \"C:\\Program Files\"");
        // /s는 첫·끝 따옴표 한 쌍만 벗긴다: 앞 `"chcp ...` 와 끝 `..."`.
        assert!(t.starts_with("\"chcp 65001 >nul 2>&1 & "));
        assert!(t.ends_with("\"C:\\Program Files\"\""));
        assert_eq!(t.matches('"').count(), 4);
        // 사용자의 `&`·`>`는 그대로, chcp의 출력만 숨긴다(`65001>nul`처럼 숫자에 붙은 `>`를 쓰지 않는다).
        assert!(t.contains("echo hi > a.txt & dir"));
        assert!(!t.contains("65001>"));
    }

    #[test]
    fn powershell_command_sets_utf8_before_the_user_text() {
        let c = ps_command("Get-Date");
        assert!(c.starts_with("[Console]::OutputEncoding=[Text.Encoding]::UTF8;"));
        assert!(c.ends_with("; Get-Date"));
    }

    #[test]
    fn shell_spec_keeps_the_text_untouched_on_unix() {
        if cfg!(windows) {
            return;
        }
        let s = shell_spec("echo 'a b' | cat", WinShell::Cmd, Duration::from_secs(3));
        assert_eq!(s.program, "/bin/sh");
        assert_eq!(
            s.args,
            vec!["-c".to_string(), "echo 'a b' | cat".to_string()]
        );
        assert!(s.launch_after.is_none());
    }

    #[test]
    fn output_decoding_keeps_utf8_even_when_cut_mid_character() {
        let s = "안녕하세요".as_bytes().to_vec();
        assert_eq!(normalize_output(s.clone()), s);
        let cut = s[..s.len() - 1].to_vec(); // 마지막 글자의 반쪽
        assert_eq!(normalize_output(cut.clone()), cut);
    }

    #[test]
    fn output_decoding_converts_utf16_with_bom() {
        let mut b = vec![0xFF, 0xFE];
        for u in "안녕 ok".encode_utf16() {
            b.extend_from_slice(&u.to_le_bytes());
        }
        assert_eq!(String::from_utf8(normalize_output(b)).unwrap(), "안녕 ok");
    }

    #[test]
    fn invalid_utf8_is_left_for_lossy_display_off_windows() {
        if cfg!(windows) {
            return;
        }
        let b = vec![b'a', 0xB0, 0xA1, b'b']; // CP949 '가'
        assert_eq!(normalize_output(b.clone()), b);
    }
}
