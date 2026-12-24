//! 앞(가장 최근) 브라우저 창의 주소창 글을 **UI Automation** 으로 읽는다(Windows만). 키를 누르지 않고 클립보드도 건드리지 않는다.
//! 주소창은 창 안에서 처음 나오는 입력칸(Edit)이다(크롬·엣지·웨일·파이어폭스 모두 도구 모음이 본문보다 앞).
//! 검사(http/https만 등)는 부르는 쪽(`lb-net::page_pull`)이 한다. 읽은 글은 로그에 남기지 않는다.

/// 앞 창이 브라우저면 그것, 아니면 창 순서(위 → 아래)에서 처음 만나는 브라우저 창. 내려가지 않은 창을 먼저 고른다.
pub fn front_browser() -> Option<crate::WinInfo> {
    let all: Vec<_> = crate::list_windows()
        .into_iter()
        .filter(|w| crate::is_browser_exe(&w.exe))
        .collect();
    let i = all.iter().position(|w| !w.minimized).unwrap_or(0);
    all.into_iter().nth(i)
}

#[cfg(not(windows))]
pub fn read_address_bar(_id: u64) -> Option<String> {
    None
}

#[cfg(windows)]
pub fn read_address_bar(id: u64) -> Option<String> {
    use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, COINIT_MULTITHREADED};
    // SAFETY: 이 스레드의 COM을 열고, 성공했을 때만 같은 스레드에서 닫는다. 객체는 닫기 전에 모두 사라진다.
    unsafe {
        let com = CoInitializeEx(None, COINIT_MULTITHREADED).is_ok();
        // 크롬은 접근성 나무를 처음 물을 때 만들기 시작한다: 비었으면 한 번 더 묻는다.
        let mut out = read_once(id);
        if out.is_none() {
            std::thread::sleep(std::time::Duration::from_millis(400));
            out = read_once(id);
        }
        if com {
            CoUninitialize();
        }
        out
    }
}

#[cfg(windows)]
unsafe fn read_once(id: u64) -> Option<String> {
    use windows::core::{BSTR, VARIANT};
    use windows::Win32::Foundation::HWND;
    use windows::Win32::System::Com::{CoCreateInstance, CLSCTX_INPROC_SERVER};
    use windows::Win32::UI::Accessibility::{
        CUIAutomation, IUIAutomation, TreeScope_Descendants, UIA_ControlTypePropertyId,
        UIA_EditControlTypeId, UIA_ToolBarControlTypeId, UIA_ValueValuePropertyId,
    };
    // SAFETY: (호출한 쪽이 COM을 연 상태) 형이 있는 COM 호출뿐이다. 창 번호가 이미 닫혔으면 호출이 오류를 돌려준다.
    unsafe {
        let uia: IUIAutomation =
            CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER).ok()?;
        let win = uia
            .ElementFromHandle(HWND(id as usize as *mut core::ffi::c_void))
            .ok()?;
        let edit = uia
            .CreatePropertyCondition(
                UIA_ControlTypePropertyId,
                &VARIANT::from(UIA_EditControlTypeId.0),
            )
            .ok()?;
        // 도구 모음(주소창이 있는 곳) 안의 입력칸만 본다: 전체화면·앱 창에서 본문 입력칸을 주소로 읽지 않게.
        let tool = uia
            .CreatePropertyCondition(
                UIA_ControlTypePropertyId,
                &VARIANT::from(UIA_ToolBarControlTypeId.0),
            )
            .ok()?;
        let bars = win.FindAll(TreeScope_Descendants, &tool).ok()?;
        let bar = (0..bars.Length().ok()?.min(8)).find_map(|i| {
            bars.GetElement(i)
                .ok()?
                .FindFirst(TreeScope_Descendants, &edit)
                .ok()
        })?;
        let v = bar.GetCurrentPropertyValue(UIA_ValueValuePropertyId).ok()?;
        let s = BSTR::try_from(&v).ok()?.to_string();
        (!s.trim().is_empty() && s.len() <= 4096).then_some(s)
    }
}
