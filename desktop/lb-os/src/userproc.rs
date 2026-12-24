//! 폰 요청으로 띄우는 프로그램(주소 열기·파일 열기·등록 프로그램·전용 브라우저 창)은 **보통 사용자 권한**으로 띄운다.
//! LinkBridge 가 관리자 권한으로 다시 시작된 상태에서 그대로 `spawn` 하면 자식도 관리자 권한을 물려받는다.
//! 윈도에서 앱이 관리자일 때는 바탕화면(explorer) 토큰으로 띄우고, 그것이 안 되면 **띄우지 않는다**(관리자로 대신 띄우지 않음).
use std::ffi::OsStr;
use std::io;
use std::process::{Child, Command, Stdio};

/// 띄운 자식.
pub enum UserChild {
    Std(Child),
    #[cfg(windows)]
    Shell(imp::Process),
}

impl From<Child> for UserChild {
    fn from(c: Child) -> Self {
        UserChild::Std(c)
    }
}

impl UserChild {
    /// 끝났으면 `Some(종료 코드)`(코드를 모르면 안쪽이 `None`), 아직 돌면 `None`.
    pub fn try_wait(&mut self) -> io::Result<Option<Option<i32>>> {
        match self {
            UserChild::Std(c) => Ok(c.try_wait()?.map(|s| s.code())),
            #[cfg(windows)]
            UserChild::Shell(p) => p.wait_ms(0),
        }
    }
    pub fn wait(&mut self) -> io::Result<Option<i32>> {
        match self {
            UserChild::Std(c) => Ok(c.wait()?.code()),
            #[cfg(windows)]
            UserChild::Shell(p) => Ok(p.wait_ms(u32::MAX)?.flatten()),
        }
    }
    pub fn kill(&mut self) -> io::Result<()> {
        match self {
            UserChild::Std(c) => c.kill(),
            #[cfg(windows)]
            UserChild::Shell(p) => p.kill(),
        }
    }
}

/// 표준 입출력을 막고 띄운다. 앱이 관리자 권한(윈도)이면 보통 권한으로 낮춰 띄운다.
pub fn spawn<P: AsRef<OsStr>, A: AsRef<OsStr>>(program: P, args: &[A]) -> io::Result<UserChild> {
    #[cfg(windows)]
    if crate::cmdrun::self_is_elevated() {
        return imp::spawn_as_shell(program.as_ref(), args).map(UserChild::Shell);
    }
    Command::new(program)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .map(UserChild::Std)
}

/// [`spawn`] 뒤 끝을 기다리지 않는다(끝난 자식은 따로 거둔다). 시작했으면 `true`.
pub fn spawn_detached<P: AsRef<OsStr>, A: AsRef<OsStr>>(program: P, args: &[A]) -> bool {
    match spawn(program, args) {
        Ok(mut c) => {
            let _ = std::thread::Builder::new()
                .name("lb-open-wait".into())
                .spawn(move || {
                    let _ = c.wait();
                });
            true
        }
        Err(_) => false,
    }
}

/// `CommandLineToArgvW` 규칙에 맞춰 인자 하나(UTF-16)를 명령줄에 덧붙인다.
#[cfg_attr(not(windows), allow(dead_code))]
fn push_quoted(line: &mut Vec<u16>, arg: &[u16]) {
    const Q: u16 = b'"' as u16;
    const BS: u16 = b'\\' as u16;
    if !line.is_empty() {
        line.push(u16::from(b' '));
    }
    let plain = !arg.is_empty() && !arg.iter().any(|&c| c == 32 || c == 9 || c == Q);
    if plain {
        line.extend_from_slice(arg);
        return;
    }
    line.push(Q);
    let mut slashes = 0;
    for &c in arg {
        if c == BS {
            slashes += 1;
        } else {
            if c == Q {
                // 따옴표 앞의 역슬래시는 두 배로, 따옴표 자체도 역슬래시로 막는다.
                line.extend(std::iter::repeat_n(BS, slashes + 1));
            }
            slashes = 0;
        }
        line.push(c);
    }
    line.extend(std::iter::repeat_n(BS, slashes));
    line.push(Q);
}

#[cfg(windows)]
pub mod imp {
    use std::ffi::{c_void, OsStr};
    use std::io;
    use std::os::windows::ffi::OsStrExt;

    type Handle = *mut c_void;

    #[repr(C)]
    struct StartupInfo {
        cb: u32,
        reserved: *mut u16,
        desktop: *mut u16,
        title: *mut u16,
        x: u32,
        y: u32,
        x_size: u32,
        y_size: u32,
        x_chars: u32,
        y_chars: u32,
        fill: u32,
        flags: u32,
        show: u16,
        cb_reserved2: u16,
        reserved2: *mut u8,
        stdin: Handle,
        stdout: Handle,
        stderr: Handle,
    }
    #[repr(C)]
    struct ProcessInfo {
        process: Handle,
        thread: Handle,
        pid: u32,
        tid: u32,
    }

    #[link(name = "user32")]
    extern "system" {
        fn GetShellWindow() -> Handle;
        fn GetWindowThreadProcessId(h: Handle, pid: *mut u32) -> u32;
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn OpenProcess(access: u32, inherit: i32, pid: u32) -> Handle;
        fn CloseHandle(h: Handle) -> i32;
        fn WaitForSingleObject(h: Handle, ms: u32) -> u32;
        fn GetExitCodeProcess(h: Handle, code: *mut u32) -> i32;
        fn TerminateProcess(h: Handle, code: u32) -> i32;
    }
    #[link(name = "advapi32")]
    extern "system" {
        fn OpenProcessToken(p: Handle, access: u32, token: *mut Handle) -> i32;
        fn DuplicateTokenEx(
            token: Handle,
            access: u32,
            attrs: *const c_void,
            level: i32,
            kind: i32,
            out: *mut Handle,
        ) -> i32;
        fn CreateProcessWithTokenW(
            token: Handle,
            logon_flags: u32,
            app: *const u16,
            cmdline: *mut u16,
            creation: u32,
            env: *const c_void,
            dir: *const u16,
            si: *const StartupInfo,
            pi: *mut ProcessInfo,
        ) -> i32;
    }

    /// 띄운 프로세스 핸들.
    pub struct Process(Handle);
    // SAFETY: 프로세스 핸들은 어느 스레드에서 써도 되고 `Drop`에서 한 번만 닫는다.
    unsafe impl Send for Process {}

    impl Process {
        pub(super) fn wait_ms(&mut self, ms: u32) -> io::Result<Option<Option<i32>>> {
            // SAFETY: 살아 있는 핸들과 지역 변수만 넘긴다.
            unsafe {
                match WaitForSingleObject(self.0, ms) {
                    0 => {
                        let mut code = 0u32;
                        let ok = GetExitCodeProcess(self.0, &mut code) != 0;
                        Ok(Some(ok.then_some(code as i32)))
                    }
                    0x102 => Ok(None),
                    _ => Err(io::Error::last_os_error()),
                }
            }
        }
        pub(super) fn kill(&mut self) -> io::Result<()> {
            // SAFETY: 살아 있는 핸들.
            if unsafe { TerminateProcess(self.0, 1) } != 0 {
                Ok(())
            } else {
                Err(io::Error::last_os_error())
            }
        }
    }
    impl Drop for Process {
        fn drop(&mut self) {
            // SAFETY: 우리가 연 핸들.
            unsafe {
                CloseHandle(self.0);
            }
        }
    }

    /// 바탕화면(explorer)의 토큰을 복제한다. 바탕화면이 없으면 실패한다.
    fn shell_token() -> io::Result<Handle> {
        // SAFETY: 연 핸들은 모두 닫고, 포인터는 지역 변수만 넘긴다.
        unsafe {
            let w = GetShellWindow();
            if w.is_null() {
                return Err(io::Error::new(io::ErrorKind::NotFound, "no shell"));
            }
            let mut pid = 0u32;
            GetWindowThreadProcessId(w, &mut pid);
            let p = OpenProcess(0x1000, 0, pid); // QUERY_LIMITED_INFORMATION
            if p.is_null() {
                return Err(io::Error::last_os_error());
            }
            let mut t: Handle = std::ptr::null_mut();
            let ok = OpenProcessToken(p, 0x0002, &mut t) != 0; // TOKEN_DUPLICATE
            CloseHandle(p);
            if !ok {
                return Err(io::Error::last_os_error());
            }
            let mut dup: Handle = std::ptr::null_mut();
            // ASSIGN_PRIMARY|DUPLICATE|QUERY|ADJUST_DEFAULT|ADJUST_SESSIONID, SecurityImpersonation, TokenPrimary
            let ok = DuplicateTokenEx(t, 0x018B, std::ptr::null(), 2, 1, &mut dup) != 0;
            let err = io::Error::last_os_error();
            CloseHandle(t);
            if ok {
                Ok(dup)
            } else {
                Err(err)
            }
        }
    }

    pub(super) fn spawn_as_shell<A: AsRef<OsStr>>(
        program: &OsStr,
        args: &[A],
    ) -> io::Result<Process> {
        let wide = |s: &OsStr| s.encode_wide().collect::<Vec<u16>>();
        let mut line = Vec::new();
        super::push_quoted(&mut line, &wide(program));
        for a in args {
            super::push_quoted(&mut line, &wide(a.as_ref()));
        }
        if line.contains(&0) {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        line.push(0);
        let token = shell_token()?;
        // SAFETY: 0 으로 채운 구조체에 크기를 넣고, 명령줄은 NUL 로 끝나는 쓰기 가능한 버퍼다. 핸들은 닫는다.
        unsafe {
            let mut si: StartupInfo = std::mem::zeroed();
            si.cb = std::mem::size_of::<StartupInfo>() as u32;
            let mut pi: ProcessInfo = std::mem::zeroed();
            let ok = CreateProcessWithTokenW(
                token,
                0,
                std::ptr::null(),
                line.as_mut_ptr(),
                0x0000_0400, // CREATE_UNICODE_ENVIRONMENT
                std::ptr::null(),
                std::ptr::null(),
                &si,
                &mut pi,
            ) != 0;
            let err = io::Error::last_os_error();
            CloseHandle(token);
            if !ok {
                return Err(err);
            }
            CloseHandle(pi.thread);
            Ok(Process(pi.process))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn line(args: &[&str]) -> String {
        let mut l = Vec::new();
        for a in args {
            push_quoted(&mut l, &a.encode_utf16().collect::<Vec<_>>());
        }
        String::from_utf16(&l).unwrap()
    }

    #[test]
    fn command_line_quoting_follows_the_windows_rules() {
        assert_eq!(
            line(&["a.exe", "https://x/?a=1&b=2"]),
            "a.exe https://x/?a=1&b=2"
        );
        assert_eq!(
            line(&["C:\\Program Files\\a.exe"]),
            "\"C:\\Program Files\\a.exe\""
        );
        assert_eq!(line(&["x", ""]), "x \"\"");
        assert_eq!(line(&["a\"b"]), "\"a\\\"b\"");
        assert_eq!(line(&["dir with\\"]), "\"dir with\\\\\"");
    }

    #[cfg(unix)]
    #[test]
    fn spawn_reports_exit_code_and_missing_programs() {
        let mut c = spawn("/bin/sh", &["-c", "exit 4"]).unwrap();
        assert_eq!(c.wait().unwrap(), Some(4));
        assert!(!spawn_detached("/no/such/prog", &[] as &[&str]));
    }
}
