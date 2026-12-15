//! 집중 모드용 운영체제 알림 끄기(제작팀 Z): 사용자(HKCU)의 토스트 알림 설정 `ToastEnabled` 값을 읽고 쓴다(Windows만).
//! 경로는 `HKCU\Software\Microsoft\Windows\CurrentVersion\PushNotifications`(설정 앱의 "앱 및 다른 보낸 사람의 알림 가져오기" 스위치와 같은 값).
//! 사용자 범위(HKCU)만 건드리고 관리자 권한이 필요 없으며, 값을 지우면(`None`) 원래 없던 상태로 되돌릴 수 있다.
//! 바뀐 값이 즉시 반영되지 않을 수 있다(Windows가 다시 읽는 때에 따라 다르다). 맥은 미지원(항상 실패).

/// 이 OS에서 알림 설정을 바꿀 수 있는가.
pub const TOAST_SUPPORTED: bool = cfg!(windows);

/// 지금 값. `Some(None)`은 값이 없는 상태(기본값=켜짐), `None`은 읽지 못함.
#[cfg(windows)]
pub fn toast_read() -> Option<Option<u32>> {
    imp::read()
}
/// 값을 쓴다. `None`이면 값을 지운다(원래 없던 상태로 복원). 성공하면 `true`.
#[cfg(windows)]
pub fn toast_write(v: Option<u32>) -> bool {
    imp::write(v)
}
#[cfg(not(windows))]
pub fn toast_read() -> Option<Option<u32>> {
    None
}
#[cfg(not(windows))]
pub fn toast_write(_v: Option<u32>) -> bool {
    false
}

#[cfg(windows)]
mod imp {
    use std::ffi::c_void;

    type Hkey = *mut c_void;
    const HKEY_CURRENT_USER: Hkey = 0x8000_0001usize as Hkey;
    const KEY_QUERY_VALUE: u32 = 0x0001;
    const KEY_SET_VALUE: u32 = 0x0002;
    const REG_DWORD: u32 = 4;
    const ERROR_SUCCESS: i32 = 0;
    const ERROR_FILE_NOT_FOUND: i32 = 2;

    #[link(name = "advapi32")]
    extern "system" {
        fn RegCreateKeyExW(
            key: Hkey,
            sub: *const u16,
            reserved: u32,
            class: *const u16,
            options: u32,
            access: u32,
            security: *const c_void,
            out: *mut Hkey,
            disposition: *mut u32,
        ) -> i32;
        fn RegOpenKeyExW(
            key: Hkey,
            sub: *const u16,
            options: u32,
            access: u32,
            out: *mut Hkey,
        ) -> i32;
        fn RegQueryValueExW(
            key: Hkey,
            name: *const u16,
            reserved: *const u32,
            kind: *mut u32,
            data: *mut u8,
            len: *mut u32,
        ) -> i32;
        fn RegSetValueExW(
            key: Hkey,
            name: *const u16,
            reserved: u32,
            kind: u32,
            data: *const u8,
            len: u32,
        ) -> i32;
        fn RegDeleteValueW(key: Hkey, name: *const u16) -> i32;
        fn RegCloseKey(key: Hkey) -> i32;
    }

    fn w(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    const SUB: &str = "Software\\Microsoft\\Windows\\CurrentVersion\\PushNotifications";
    const NAME: &str = "ToastEnabled";

    pub fn read() -> Option<Option<u32>> {
        let (sub, name) = (w(SUB), w(NAME));
        let mut k: Hkey = std::ptr::null_mut();
        // SAFETY: 지역 변수 포인터만 넘기고, 연 키는 반드시 닫는다.
        unsafe {
            let r = RegOpenKeyExW(HKEY_CURRENT_USER, sub.as_ptr(), 0, KEY_QUERY_VALUE, &mut k);
            if r == ERROR_FILE_NOT_FOUND {
                return Some(None);
            }
            if r != ERROR_SUCCESS {
                return None;
            }
            let mut kind = 0u32;
            let mut data = [0u8; 4];
            let mut len = 4u32;
            let q = RegQueryValueExW(
                k,
                name.as_ptr(),
                std::ptr::null(),
                &mut kind,
                data.as_mut_ptr(),
                &mut len,
            );
            RegCloseKey(k);
            if q == ERROR_FILE_NOT_FOUND {
                return Some(None);
            }
            if q != ERROR_SUCCESS || kind != REG_DWORD || len != 4 {
                return None;
            }
            Some(Some(u32::from_le_bytes(data)))
        }
    }

    pub fn write(v: Option<u32>) -> bool {
        let (sub, name) = (w(SUB), w(NAME));
        let mut k: Hkey = std::ptr::null_mut();
        // SAFETY: 지역 변수 포인터만 넘기고, 연 키는 반드시 닫는다.
        unsafe {
            let r = RegCreateKeyExW(
                HKEY_CURRENT_USER,
                sub.as_ptr(),
                0,
                std::ptr::null(),
                0,
                KEY_SET_VALUE | KEY_QUERY_VALUE,
                std::ptr::null(),
                &mut k,
                std::ptr::null_mut(),
            );
            if r != ERROR_SUCCESS {
                return false;
            }
            let ok = match v {
                Some(x) => {
                    let b = x.to_le_bytes();
                    RegSetValueExW(k, name.as_ptr(), 0, REG_DWORD, b.as_ptr(), 4) == ERROR_SUCCESS
                }
                None => {
                    let d = RegDeleteValueW(k, name.as_ptr());
                    d == ERROR_SUCCESS || d == ERROR_FILE_NOT_FOUND
                }
            };
            RegCloseKey(k);
            ok
        }
    }
}
