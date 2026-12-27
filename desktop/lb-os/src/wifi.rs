//! 화면을 보내는 동안 노트북 와이파이를 '영상 전송 모드'로 둔다(Windows만 실제 동작).
//!
//! Windows 는 연결된 채로도 가끔 주변 공유기를 찾느라(백그라운드 검색) 수십~수백 ms 동안 아무것도 보내지 못한다: 폰에서는 영상이 툭 끊긴다.
//! 이 모드를 켜 두면 그 검색을 미룬다. 와이파이가 없거나 거절되면 조용히 넘어간다(없어도 화면 보내기는 된다).

/// 쥐고 있는 동안 켜 둔다. 켜고 끄는 일은 따로 도는 스레드가 해서 만들 때도 버릴 때도 기다리지 않는다
/// (와이파이 서비스가 늦게 답해도 화면 시작이 밀리지 않게).
#[derive(Debug)]
pub struct StreamingMode {
    /// 버려지면 스레드가 깨어나 되돌린다.
    #[cfg(windows)]
    _hold: std::sync::mpsc::Sender<()>,
}

impl StreamingMode {
    #[allow(clippy::new_without_default)]
    pub fn new() -> Self {
        #[cfg(windows)]
        {
            let (tx, rx) = std::sync::mpsc::channel::<()>();
            std::thread::Builder::new()
                .name("lb-wifi".into())
                .spawn(move || imp::hold(&rx))
                .ok();
            StreamingMode { _hold: tx }
        }
        #[cfg(not(windows))]
        StreamingMode {}
    }
}

#[cfg(windows)]
mod imp {
    use std::ffi::c_void;
    use std::mem::{offset_of, size_of, transmute};
    use std::sync::mpsc::Receiver;
    use std::sync::Mutex;
    use windows::core::{s, w, GUID};
    use windows::Win32::Foundation::{FreeLibrary, HMODULE};
    use windows::Win32::System::LibraryLoader::{
        GetProcAddress, LoadLibraryExW, LOAD_LIBRARY_SEARCH_SYSTEM32,
    };

    /// `WLAN_INTERFACE_INFO`(wlanapi.h).
    #[repr(C)]
    struct InterfaceInfo {
        guid: GUID,
        description: [u16; 256],
        state: i32,
    }
    /// `WLAN_INTERFACE_INFO_LIST`: 뒤에 `count`개가 이어진다.
    #[repr(C)]
    struct InterfaceList {
        count: u32,
        index: u32,
        first: [InterfaceInfo; 1],
    }
    // 배치가 헤더와 다르면 엉뚱한 메모리를 읽는다: 컴파일할 때 확인한다.
    const _: () = assert!(size_of::<InterfaceInfo>() == 16 + 512 + 4);
    const _: () = assert!(offset_of!(InterfaceInfo, state) == 528);
    const _: () = assert!(offset_of!(InterfaceList, first) == 8);

    const CLIENT_VERSION: u32 = 2;
    /// `wlan_interface_state_connected`.
    const CONNECTED: i32 = 1;
    /// `wlan_intf_opcode_media_streaming_mode`.
    const MEDIA_STREAMING_MODE: i32 = 3;

    type Handle = *mut c_void;
    type Open = unsafe extern "system" fn(u32, *const c_void, *mut u32, *mut Handle) -> u32;
    type Close = unsafe extern "system" fn(Handle, *const c_void) -> u32;
    type Enum = unsafe extern "system" fn(Handle, *const c_void, *mut *mut InterfaceList) -> u32;
    type Set = unsafe extern "system" fn(
        Handle,
        *const GUID,
        i32,
        u32,
        *const c_void,
        *const c_void,
    ) -> u32;
    type Free = unsafe extern "system" fn(*const c_void);

    struct Api {
        dll: HMODULE,
        open: Open,
        close: Close,
        list: Enum,
        set: Set,
        free: Free,
    }

    impl Api {
        /// 와이파이 기능이 없는 Windows(서버 등)에는 wlanapi.dll이 없다: 링크하지 않고 있을 때만 불러온다.
        fn load() -> Option<Api> {
            // SAFETY: 시스템 폴더의 DLL만 불러오고, 함수 모양은 wlanapi.h의 선언(WINAPI)과 같다. 하나라도 없으면 쓰지 않고 놓는다.
            unsafe {
                let dll =
                    LoadLibraryExW(w!("wlanapi.dll"), None, LOAD_LIBRARY_SEARCH_SYSTEM32).ok()?;
                let api = (|| {
                    Some(Api {
                        dll,
                        open: transmute::<unsafe extern "system" fn() -> isize, Open>(
                            GetProcAddress(dll, s!("WlanOpenHandle"))?,
                        ),
                        close: transmute::<unsafe extern "system" fn() -> isize, Close>(
                            GetProcAddress(dll, s!("WlanCloseHandle"))?,
                        ),
                        list: transmute::<unsafe extern "system" fn() -> isize, Enum>(
                            GetProcAddress(dll, s!("WlanEnumInterfaces"))?,
                        ),
                        set: transmute::<unsafe extern "system" fn() -> isize, Set>(
                            GetProcAddress(dll, s!("WlanSetInterface"))?,
                        ),
                        free: transmute::<unsafe extern "system" fn() -> isize, Free>(
                            GetProcAddress(dll, s!("WlanFreeMemory"))?,
                        ),
                    })
                })();
                if api.is_none() {
                    let _ = FreeLibrary(dll);
                }
                api
            }
        }

        fn set_mode(&self, h: Handle, guid: &GUID, on: bool) -> bool {
            let v = i32::from(on);
            // SAFETY: `h`는 열린 핸들이고, 값은 이 호출 동안 살아 있는 BOOL(4바이트) 하나다.
            unsafe {
                (self.set)(
                    h,
                    guid,
                    MEDIA_STREAMING_MODE,
                    size_of::<i32>() as u32,
                    std::ptr::addr_of!(v).cast(),
                    std::ptr::null(),
                ) == 0
            }
        }

        fn connected(&self, h: Handle) -> Vec<GUID> {
            let mut list: *mut InterfaceList = std::ptr::null_mut();
            // SAFETY: 성공했을 때만 읽고, `count`개까지만 읽은 뒤 짝이 되는 WlanFreeMemory로 한 번 놓는다.
            unsafe {
                if (self.list)(h, std::ptr::null(), &mut list) != 0 || list.is_null() {
                    return Vec::new();
                }
                let first = std::ptr::addr_of!((*list).first).cast::<InterfaceInfo>();
                let out = (0..(*list).count as usize)
                    .map(|i| first.add(i))
                    .filter(|p| (**p).state == CONNECTED)
                    .map(|p| (*p).guid)
                    .collect();
                (self.free)(list.cast());
                out
            }
        }
    }

    impl Drop for Api {
        fn drop(&mut self) {
            // SAFETY: 이 객체가 불러온 DLL을 한 번 놓는다(핸들은 이미 닫았다).
            unsafe {
                let _ = FreeLibrary(self.dll);
            }
        }
    }

    /// 한 번에 하나만: 세션을 곧바로 다시 열 때 앞 세션의 '끄기'가 새 세션의 '켜기'보다 늦게 가지 않게.
    static ONE: Mutex<()> = Mutex::new(());

    /// 켜고, 보내는 쪽이 버려질 때까지 쥐고 있다가 되돌린다. 설정은 핸들이 열려 있는 동안만 이어진다.
    pub fn hold(until: &Receiver<()>) {
        let _one = ONE.lock().unwrap_or_else(|e| e.into_inner());
        let Some(api) = Api::load() else { return };
        let (mut version, mut h) = (0u32, std::ptr::null_mut());
        // SAFETY: 결과를 받을 두 지역 변수의 주소만 넘긴다.
        if unsafe { (api.open)(CLIENT_VERSION, std::ptr::null(), &mut version, &mut h) } != 0 {
            return;
        }
        let mut on = api.connected(h);
        on.retain(|g| api.set_mode(h, g, true));
        let _ = until.recv(); // 보내는 것은 없다: 버려지면 깨어난다
        for g in &on {
            api.set_mode(h, g, false);
        }
        // SAFETY: 위에서 연 핸들을 한 번 닫는다.
        unsafe {
            (api.close)(h, std::ptr::null());
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 와이파이가 없거나 거절돼도 기다리거나 죽지 않는다.
    #[test]
    fn streaming_mode_never_blocks_the_caller() {
        let t = std::time::Instant::now();
        for _ in 0..3 {
            let _on = StreamingMode::new();
        }
        assert!(t.elapsed() < std::time::Duration::from_millis(500));
    }
}
