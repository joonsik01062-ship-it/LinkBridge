//! 프로세스 이름·권한(무결성 수준) 조회(Windows). 열 수 없는 프로세스도 이름은 목록(toolhelp)에서 읽는다.
use std::ffi::c_void;
use std::sync::Mutex;
use std::time::Instant;

type Handle = *mut c_void;

#[repr(C)]
struct ProcessEntry {
    size: u32,
    usage: u32,
    pid: u32,
    heap: usize,
    module: u32,
    threads: u32,
    parent: u32,
    priority: i32,
    flags: u32,
    exe: [u16; 260],
}

#[repr(C)]
struct SidAndAttributes {
    sid: *mut c_void,
    attributes: u32,
}

#[link(name = "kernel32")]
extern "system" {
    fn CreateToolhelp32Snapshot(flags: u32, pid: u32) -> Handle;
    fn Process32FirstW(snap: Handle, e: *mut ProcessEntry) -> i32;
    fn Process32NextW(snap: Handle, e: *mut ProcessEntry) -> i32;
    fn OpenProcess(access: u32, inherit: i32, pid: u32) -> Handle;
    fn CloseHandle(h: Handle) -> i32;
}
#[link(name = "advapi32")]
extern "system" {
    fn OpenProcessToken(p: Handle, access: u32, token: *mut Handle) -> i32;
    fn GetTokenInformation(
        t: Handle,
        class: u32,
        info: *mut c_void,
        len: u32,
        ret: *mut u32,
    ) -> i32;
    fn GetSidSubAuthorityCount(sid: *mut c_void) -> *mut u8;
    fn GetSidSubAuthority(sid: *mut c_void, n: u32) -> *mut u32;
}

/// PID 의 실행 파일 이름(소문자). 권한이 없어도 읽힌다. 입력마다 불릴 수 있어 마지막 답을 2초 기억한다.
pub fn process_name(pid: u32) -> Option<String> {
    static LAST: Mutex<Option<(u32, Instant, Option<String>)>> = Mutex::new(None);
    let mut last = LAST.lock().unwrap_or_else(|e| e.into_inner());
    if let Some((p, at, name)) = last.as_ref() {
        if *p == pid && at.elapsed().as_secs() < 2 {
            return name.clone();
        }
    }
    let name = find_process(pid);
    *last = Some((pid, Instant::now(), name.clone()));
    name
}

fn find_process(pid: u32) -> Option<String> {
    each_process(|p, name| (p == pid).then_some(name))
}

/// 실행 중인 금융 보안 프로그램(있으면 첫 번째의 제품 이름). 이름만 읽는다.
pub fn running_security() -> Option<&'static str> {
    each_process(|_, name| crate::selfdiag::security_product(&name))
}

/// 프로세스 목록을 돌며 `f` 가 처음으로 값을 돌려주면 그 값.
fn each_process<T>(mut f: impl FnMut(u32, String) -> Option<T>) -> Option<T> {
    // SAFETY: 크기를 채운 지역 구조체를 넘기고, 연 스냅숏은 닫는다.
    unsafe {
        let snap = CreateToolhelp32Snapshot(2, 0);
        if snap.is_null() || snap as isize == -1 {
            return None;
        }
        let mut e: ProcessEntry = std::mem::zeroed();
        e.size = std::mem::size_of::<ProcessEntry>() as u32;
        let mut ok = Process32FirstW(snap, &mut e) != 0;
        let mut found = None;
        while ok {
            let n = e.exe.iter().position(|c| *c == 0).unwrap_or(e.exe.len());
            found = f(
                e.pid,
                String::from_utf16_lossy(&e.exe[..n]).to_ascii_lowercase(),
            );
            if found.is_some() {
                break;
            }
            ok = Process32NextW(snap, &mut e) != 0;
        }
        CloseHandle(snap);
        found
    }
}

/// (무결성 수준 RID, 접근이 거부됐는가). 0x2000=보통, 0x3000=관리자, 0x4000=시스템.
pub fn integrity_of(pid: u32) -> (Option<u32>, bool) {
    // SAFETY: 연 핸들은 닫고, 토큰 정보는 크기를 함께 넘긴 정렬된 버퍼에 받는다. SID 는 그 버퍼 안을 가리킨다.
    unsafe {
        let p = OpenProcess(0x1000, 0, pid);
        if p.is_null() {
            return (None, true);
        }
        let mut token: Handle = std::ptr::null_mut();
        let opened = OpenProcessToken(p, 0x0008, &mut token) != 0;
        CloseHandle(p);
        if !opened {
            return (None, true);
        }
        let mut buf = [0u64; 16];
        let mut ret = 0u32;
        let ok = GetTokenInformation(
            token,
            25, // TokenIntegrityLevel
            buf.as_mut_ptr().cast(),
            std::mem::size_of_val(&buf) as u32,
            &mut ret,
        ) != 0;
        CloseHandle(token);
        if !ok {
            return (None, true);
        }
        let label = &*(buf.as_ptr() as *const SidAndAttributes);
        let count = *GetSidSubAuthorityCount(label.sid);
        if count == 0 {
            return (None, false);
        }
        (
            Some(*GetSidSubAuthority(label.sid, u32::from(count) - 1)),
            false,
        )
    }
}

/// 이 프로세스의 무결성 수준.
pub fn own_integrity() -> Option<u32> {
    integrity_of(std::process::id()).0
}

/// 앱이 관리자 권한일 때, 대상이 보통 권한보다 높거나 읽을 수 없는가. 폰의 '닫기·강제 종료'가 관리자 실행 때문에
/// 더 넓어지지 않게 하는 데 쓴다(앱이 보통 권한이면 윈도가 스스로 막으므로 항상 `false`).
pub fn beyond_user(pid: u32) -> bool {
    crate::cmdrun::self_is_elevated() && integrity_of(pid).0.is_none_or(|r| r >= 0x3000)
}
