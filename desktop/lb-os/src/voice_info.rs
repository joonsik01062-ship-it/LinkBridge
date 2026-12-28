//! 말로 묻는 컴퓨터 사정: 메모리·저장 공간·켜져 있던 시간·윈도 이름(Windows). 읽기만 한다.
use windows::core::{w, HSTRING, PCWSTR};
use windows::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
use windows::Win32::System::Registry::{RegGetValueW, HKEY_LOCAL_MACHINE, RRF_RT_REG_SZ};
use windows::Win32::System::SystemInformation::{
    GetTickCount64, GlobalMemoryStatusEx, MEMORYSTATUSEX,
};

/// (쓰는 바이트, 전체 바이트).
pub fn memory() -> Option<(u64, u64)> {
    let mut m = MEMORYSTATUSEX {
        dwLength: std::mem::size_of::<MEMORYSTATUSEX>() as u32,
        ..Default::default()
    };
    // SAFETY: 크기를 적은 지역 구조체에 값을 받는다.
    unsafe { GlobalMemoryStatusEx(&mut m) }.ok()?;
    Some((
        m.ullTotalPhys.saturating_sub(m.ullAvailPhys),
        m.ullTotalPhys,
    ))
}

/// 윈도가 깔린 디스크: (이름, 남은 바이트, 전체 바이트).
pub fn system_disk() -> Option<(String, u64, u64)> {
    let name = std::env::var("SystemDrive").unwrap_or_else(|_| "C:".into());
    let root = HSTRING::from(format!("{name}\\"));
    let (mut left, mut all) = (0u64, 0u64);
    // SAFETY: 호출 동안 살아 있는 글과 지역 변수 주소만 넘긴다.
    unsafe { GetDiskFreeSpaceExW(&root, Some(&mut left), Some(&mut all), None) }.ok()?;
    Some((name, left, all))
}

/// 마지막으로 완전히 다시 시작한 뒤 지난 초.
pub fn uptime_s() -> Option<u64> {
    // SAFETY: 값 하나를 읽는다.
    Some(unsafe { GetTickCount64() } / 1_000)
}

/// 윈도 정보에 적힌 글 하나.
fn version_text(name: PCWSTR) -> Option<String> {
    let mut b = [0u16; 64];
    let mut n = std::mem::size_of_val(&b) as u32;
    // SAFETY: 버퍼와 그 바이트 크기를 함께 넘긴다. 글(REG_SZ)만 받고, 받은 글은 0으로 끝난다.
    let r = unsafe {
        RegGetValueW(
            HKEY_LOCAL_MACHINE,
            w!("SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion"),
            name,
            RRF_RT_REG_SZ,
            None,
            Some(b.as_mut_ptr().cast()),
            Some(&mut n),
        )
    };
    let len = b.iter().position(|c| *c == 0)?;
    (r.is_ok() && len > 0).then(|| String::from_utf16_lossy(&b[..len]))
}

/// "윈도우 11 (24H2, 빌드 26100)".
pub fn os_name() -> Option<String> {
    let build = version_text(w!("CurrentBuildNumber"))?;
    let n: u32 = build.parse().ok()?;
    let which = if n >= 22_000 { 11 } else { 10 };
    Some(match version_text(w!("DisplayVersion")) {
        Some(v) => format!("윈도우 {which} ({v}, 빌드 {n})"),
        None => format!("윈도우 {which} (빌드 {n})"),
    })
}
