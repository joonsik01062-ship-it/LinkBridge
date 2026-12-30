//! 말로 조작: 화면의 탭·단추·링크를 UI Automation으로 읽고 누른다(Windows).
//! 한 번 묻는 시간에 한도를 두고(연결 1초, 답 1.5초), 필요한 속성만 한꺼번에 받아 온다. 읽은 글은 기록하지 않는다.
use crate::voice_os::{
    browser_own, place_of, Acted, PageNode, PageTree, UiFocus, UiItem, UiPlace, UiRole,
};
use crate::Rect;
use std::cell::RefCell;
use windows::core::{w, Interface, PCWSTR, VARIANT};
use windows::Win32::Foundation::{HWND, POINT, RECT};
use windows::Win32::Graphics::Gdi::{
    GetMonitorInfoW, MonitorFromWindow, MONITORINFO, MONITOR_DEFAULTTONEAREST,
};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED,
};
use windows::Win32::UI::Accessibility::*;
use windows::Win32::UI::WindowsAndMessaging::{
    FindWindowW, GetAncestor, GetForegroundWindow, GetWindow, GetWindowThreadProcessId,
    IsWindowVisible, SetCursorPos, WindowFromPoint, GA_ROOT, GW_HWNDFIRST, GW_HWNDNEXT, GW_OWNER,
};

// 긴 웹 화면은 3000개를 넘긴다. 넘는 것은 화면에 보여도 못 누른다.
const MAX_ITEMS: i32 = 8_000;

/// 한 요소에서 창까지 거슬러 올라가며 모은 것.
#[derive(Default)]
struct Chain {
    /// (종류 이름+번호, 문서면 제목).
    tags: Vec<(String, Option<String>)>,
    /// 창·문서·탭이 아닌 것들의 이름.
    names: Vec<String>,
    /// 가장 바깥 문서의 (주소, 제목).
    page: (String, String),
    /// 목록의 항목.
    item: Option<IUIAutomationElement>,
}

/// [`ui_at`]의 답.
pub(crate) struct At {
    pub place: UiPlace,
    pub names: Vec<String>,
    pub file: bool,
    pub kind: String,
}

/// 어떤 자리인가. 받은 파일 알림처럼 브라우저가 스스로 띄운 문서는 웹 페이지로 치지 않는다.
fn place(name: &str, c: &Chain) -> UiPlace {
    match place_of(name, &c.tags) {
        UiPlace::Page if browser_own(&c.page.0, &c.page.1) => UiPlace::Bar,
        p => p,
    }
}

struct Uia {
    auto: IUIAutomation,
    /// 마지막 목록(번호 = 세대 << 32 | 차례)과 그 창.
    last: Vec<IUIAutomationElement>,
    win: u64,
    gen: u64,
    /// 번호표를 붙인 것들(붙일 때의 번호, 요소).
    kept: Vec<(u64, IUIAutomationElement)>,
}

thread_local! {
    static UIA: RefCell<Option<Uia>> = const { RefCell::new(None) };
}

fn with<T>(f: impl FnOnce(&mut Uia) -> Option<T>) -> Option<T> {
    UIA.with(|c| {
        let mut c = c.borrow_mut();
        if c.is_none() {
            *c = Uia::new();
        }
        f(c.as_mut()?)
    })
}

fn hwnd(id: u64) -> HWND {
    HWND(id as usize as *mut core::ffi::c_void)
}

fn rect(r: RECT) -> Rect {
    Rect {
        left: r.left,
        top: r.top,
        right: r.right,
        bottom: r.bottom,
    }
}

/// 답이 없는 프로그램 앞에서 오래 멈추지 않는 UI Automation(연결 1초, 답 1.5초).
///
/// # Safety
/// 이 스레드의 COM이 열려 있어야 한다.
pub(crate) unsafe fn automation() -> Option<IUIAutomation> {
    let auto: IUIAutomation = CoCreateInstance(&CUIAutomation8, None, CLSCTX_INPROC_SERVER)
        .or_else(|_| CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER))
        .ok()?;
    if let Ok(a) = auto.cast::<IUIAutomation2>() {
        let _ = a.SetConnectionTimeout(1_000);
        let _ = a.SetTransactionTimeout(1_500);
        let _ = a.SetAutoSetFocus(false);
    }
    Some(auto)
}

impl Uia {
    fn new() -> Option<Uia> {
        // SAFETY: 이 스레드의 COM을 열어 둔 채로 둔다(이 객체가 스레드와 함께 살아서 먼저 닫지 않는다). 나머지는 형이 있는 COM 호출이다.
        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
            let auto = automation()?;
            Some(Uia {
                auto,
                last: Vec::new(),
                win: 0,
                gen: 0,
                kept: Vec::new(),
            })
        }
    }

    fn is(&self, t: UIA_CONTROLTYPE_ID) -> Option<IUIAutomationCondition> {
        // SAFETY: 형이 있는 COM 호출.
        unsafe {
            self.auto
                .CreatePropertyCondition(UIA_ControlTypePropertyId, &VARIANT::from(t.0))
                .ok()
        }
    }

    fn any_of(&self, types: &[UIA_CONTROLTYPE_ID]) -> Option<IUIAutomationCondition> {
        let c: Vec<_> = types.iter().map(|t| self.is(*t)).collect();
        // SAFETY: 살아 있는 조건들의 목록을 넘긴다.
        unsafe { self.auto.CreateOrConditionFromNativeArray(&c).ok() }
    }

    fn root(&self, win: u64) -> Option<IUIAutomationElement> {
        // SAFETY: 창 번호 값만 넘긴다. 닫힌 창이면 오류를 돌려준다.
        unsafe { self.auto.ElementFromHandle(hwnd(win)).ok() }
    }

    /// 창 안의 웹 페이지 본문.
    fn document(&self, win: u64) -> Option<IUIAutomationElement> {
        let c = self.is(UIA_DocumentControlTypeId)?;
        // SAFETY: 형이 있는 COM 호출.
        unsafe { self.root(win)?.FindFirst(TreeScope_Descendants, &c).ok() }
    }

    /// `from` 아래에서 조건에 맞는 것들을 필요한 속성과 함께 한 번에 받는다.
    fn scan(
        &mut self,
        win: u64,
        from: &[&IUIAutomationElement],
        cond: &IUIAutomationCondition,
        nameless: bool,
        keep: impl Fn(Rect) -> bool,
    ) -> Option<Vec<UiItem>> {
        self.gen += 1;
        self.last.clear();
        self.win = win;
        let mut out = Vec::new();
        // SAFETY: 형이 있는 COM 호출뿐이고, 받아 온(cached) 속성만 읽는다.
        unsafe {
            let req = self.auto.CreateCacheRequest().ok()?;
            for p in [
                UIA_NamePropertyId,
                UIA_ControlTypePropertyId,
                UIA_BoundingRectanglePropertyId,
                UIA_IsOffscreenPropertyId,
                UIA_IsEnabledPropertyId,
            ] {
                req.AddProperty(p).ok()?;
            }
            let mut found = Vec::new();
            for (no, root) in from.iter().enumerate() {
                match root.FindAllBuildCache(TreeScope_Descendants, cond, &req) {
                    Ok(all) => found.push(all),
                    // 첫째(말한 창)를 못 읽으면 실패, 덤(따로 뜬 창)은 건너뛴다.
                    Err(_) if no == 0 => return None,
                    Err(_) => {}
                }
            }
            for (all, i) in found
                .iter()
                .flat_map(|a| (0..a.Length().unwrap_or(0).min(MAX_ITEMS)).map(move |i| (a, i)))
            {
                let Ok(e) = all.GetElement(i) else { continue };
                let name = e.CachedName().map(|b| b.to_string()).unwrap_or_default();
                let r = e.CachedBoundingRectangle().map(rect).unwrap_or(Rect {
                    left: 0,
                    top: 0,
                    right: 0,
                    bottom: 0,
                });
                let kind = e.CachedControlType().unwrap_or_default();
                // 이름 없는 목록 칸은 누르는 것이 아니라 묶음일 때가 많다.
                let group = [UIA_ListItemControlTypeId, UIA_TreeItemControlTypeId];
                if (name.trim().is_empty() && (!nameless || group.contains(&kind))) || !keep(r) {
                    continue;
                }
                let link = kind == UIA_HyperlinkControlTypeId;
                let role = if link { UiRole::Link } else { UiRole::Other };
                out.push(UiItem {
                    key: self.gen << 32 | self.last.len() as u64,
                    name: name.chars().take(200).collect(),
                    role,
                    rect: r,
                    enabled: e.CachedIsEnabled().is_ok_and(|b| b.as_bool()),
                    visible: r.right > r.left
                        && r.bottom > r.top
                        && !e.CachedIsOffscreen().is_ok_and(|b| b.as_bool()),
                });
                self.last.push(e);
            }
        }
        Some(out)
    }

    fn press(&mut self, key: u64) -> Option<Acted> {
        if key >> 32 != self.gen {
            return None;
        }
        let e = self.last.get(key as u32 as usize)?.clone();
        /// 부른 결과: 시간이 넘은 것은 대화 상자를 띄우느라 답이 늦은 것일 수 있다.
        fn done(r: windows::core::Result<()>) -> Option<Acted> {
            match r {
                Ok(()) => Some(Acted::Done),
                Err(x) if x.code().0 as u32 == UIA_E_TIMEOUT => Some(Acted::Sent),
                Err(_) => None,
            }
        }
        // SAFETY: 살아 있는 요소에 대한 형이 있는 COM 호출뿐이다.
        unsafe {
            let kind = e.CachedControlType().unwrap_or_default();
            let choose = [
                UIA_TabItemControlTypeId,
                UIA_ListItemControlTypeId,
                UIA_RadioButtonControlTypeId,
                UIA_TreeItemControlTypeId,
            ]
            .contains(&kind);
            let select = || {
                let p: IUIAutomationSelectionItemPattern =
                    e.GetCurrentPatternAs(UIA_SelectionItemPatternId).ok()?;
                match done(p.Select())? {
                    Acted::Done if !p.CurrentIsSelected().is_ok_and(|b| b.as_bool()) => {
                        Some(Acted::Sent)
                    }
                    a => Some(a),
                }
            };
            let invoke = || {
                let p: IUIAutomationInvokePattern =
                    e.GetCurrentPatternAs(UIA_InvokePatternId).ok()?;
                done(p.Invoke())
            };
            let toggle = || {
                let p: IUIAutomationTogglePattern =
                    e.GetCurrentPatternAs(UIA_TogglePatternId).ok()?;
                done(p.Toggle())
            };
            let expand = || {
                let p: IUIAutomationExpandCollapsePattern =
                    e.GetCurrentPatternAs(UIA_ExpandCollapsePatternId).ok()?;
                done(p.Expand())
            };
            // 글자 칸은 눌러서 커서를 놓는다.
            if kind == UIA_EditControlTypeId {
                return self.click_center(&e);
            }
            let first = if choose {
                select().or_else(invoke)
            } else {
                invoke().or_else(toggle).or_else(select)
            };
            first.or_else(expand).or_else(|| self.click_center(&e))
        }
    }

    /// 자신부터 창까지 거슬러 올라가며 (종류 이름+번호, 문서면 제목)을 모은다. 끝까지 못 가면 `None`.
    fn up(&self, e: &IUIAutomationElement) -> Option<Chain> {
        // SAFETY: 살아 있는 요소에 대한 형이 있는 COM 호출뿐이고, 받아 온(cached) 속성만 읽는다.
        unsafe {
            let req = self.auto.CreateCacheRequest().ok()?;
            for p in [
                UIA_NamePropertyId,
                UIA_ControlTypePropertyId,
                UIA_ClassNamePropertyId,
                UIA_AutomationIdPropertyId,
            ] {
                req.AddProperty(p).ok()?;
            }
            let root = self.auto.GetRootElement().ok()?;
            let walk = self.auto.RawViewWalker().ok()?;
            let mut now = e.BuildUpdatedCache(&req).ok()?;
            let mut out = Chain::default();
            for _ in 0..200 {
                if self.auto.CompareElements(&now, &root).ok()?.as_bool() {
                    return Some(out);
                }
                let text = |b: windows::core::Result<windows::core::BSTR>| {
                    b.map(|b| b.to_string()).unwrap_or_default()
                };
                let tag = format!(
                    "{} {}",
                    text(now.CachedClassName()),
                    text(now.CachedAutomationId())
                );
                let kind = now.CachedControlType().ok()?;
                let name = text(now.CachedName());
                if [UIA_ListItemControlTypeId, UIA_DataItemControlTypeId].contains(&kind)
                    && out.item.is_none()
                {
                    out.item = Some(now.clone());
                }
                let title = [
                    UIA_DocumentControlTypeId,
                    UIA_WindowControlTypeId,
                    UIA_TabItemControlTypeId,
                ];
                if !title.contains(&kind) && !name.trim().is_empty() {
                    out.names.push(name.clone());
                }
                let doc = kind == UIA_DocumentControlTypeId;
                if doc {
                    // 브라우저는 문서의 값으로 주소를 준다.
                    let url = now
                        .GetCurrentPropertyValue(UIA_ValueValuePropertyId)
                        .and_then(|v| windows::core::BSTR::try_from(&v))
                        .map(|b| b.to_string());
                    out.page = (url.unwrap_or_default(), name.clone());
                }
                out.tags.push((tag, doc.then_some(name)));
                now = walk.GetParentElementBuildCache(&now, &req).ok()?;
            }
            None
        }
    }

    /// 가운데를 마우스로 누른다. 그 자리에 다른 창이 덮고 있으면 누르지 않는다.
    unsafe fn click_center(&self, e: &IUIAutomationElement) -> Option<Acted> {
        let mut p = POINT::default();
        if !e.GetClickablePoint(&mut p).is_ok_and(|b| b.as_bool()) {
            let r = e.CurrentBoundingRectangle().ok()?;
            if r.right <= r.left || r.bottom <= r.top {
                return None;
            }
            p = POINT {
                x: (r.left + r.right) / 2,
                y: (r.top + r.bottom) / 2,
            };
        }
        if GetAncestor(WindowFromPoint(p), GA_ROOT) != hwnd(self.win) {
            return None;
        }
        SetCursorPos(p.x, p.y).ok()?;
        (crate::mouse_button('l', true) & crate::mouse_button('l', false)).then_some(Acted::Sent)
    }
}

/// `win`의 앱이 따로 띄운 창(우클릭 메뉴·펼침 목록). 창 순서에서 `win`보다 위에 있는 것만.
fn popups(win: u64) -> Vec<u64> {
    let me = hwnd(win);
    let mut out = Vec::new();
    // SAFETY: 창 번호 값만 넘긴다. 없는 창이면 오류를 돌려준다.
    unsafe {
        let mut pid = 0u32;
        GetWindowThreadProcessId(me, Some(&mut pid));
        let mut h = GetWindow(me, GW_HWNDFIRST).ok();
        for _ in 0..300 {
            let Some(x) = h.filter(|x| !x.is_invalid() && *x != me) else {
                break;
            };
            let mut p = 0u32;
            GetWindowThreadProcessId(x, Some(&mut p));
            if p == pid && IsWindowVisible(x).as_bool() {
                let id = x.0 as usize as u64;
                let class = crate::voice_sys::window_class(id);
                let owned = GetWindow(x, GW_OWNER).is_ok_and(|o| o == me);
                if owned || class == "#32768" || class.contains("Popup") {
                    out.push(id);
                }
            }
            if out.len() >= 6 {
                break;
            }
            h = GetWindow(x, GW_HWNDNEXT).ok();
        }
    }
    out
}

fn is_desktop(class: &str) -> bool {
    matches!(class, "Progman" | "WorkerW")
}

/// 바탕화면·작업 표시줄이 앞일 때 그 둘의 창 번호(앞 창이 먼저). 아니면 비어 있다.
pub fn shell_windows() -> Vec<u64> {
    // SAFETY: 값 읽기와 고정 문자열로 창 찾기뿐이다.
    unsafe {
        let front = GetForegroundWindow().0 as usize as u64;
        let class = crate::voice_sys::window_class(front);
        if !is_desktop(&class) && !class.ends_with("TrayWnd") {
            return Vec::new();
        }
        let mut v = vec![front];
        for name in [w!("Shell_TrayWnd"), w!("Progman")] {
            if let Ok(h) = FindWindowW(name, PCWSTR::null()) {
                let id = h.0 as usize as u64;
                if !v.contains(&id) {
                    v.push(id);
                }
            }
        }
        v
    }
}

/// [`shell_windows`] 창들에 있는 것들을 한 목록으로.
pub fn ui_shell_items(wins: &[u64]) -> Vec<UiItem> {
    with(|u| {
        let c = u.any_of(&PRESSABLE)?;
        let roots: Vec<_> = wins.iter().filter_map(|w| u.root(*w)).collect();
        let roots: Vec<&IUIAutomationElement> = roots.iter().collect();
        if roots.is_empty() {
            return None;
        }
        u.scan(*wins.first()?, &roots, &c, false, |_| true)
    })
    .unwrap_or_default()
}

/// [`ui_shell_items`]의 하나를 누른다. 바탕화면 아이콘은 두 번 눌러 연다.
pub fn ui_shell_press(key: u64) -> Acted {
    with(|u| {
        if key >> 32 != u.gen {
            return None;
        }
        let e = u.last.get(key as u32 as usize)?.clone();
        // SAFETY: 살아 있는 요소에 대한 형이 있는 COM 호출과 값 읽기뿐이다.
        unsafe {
            if e.CachedControlType().unwrap_or_default() == UIA_ListItemControlTypeId {
                let r = e.CurrentBoundingRectangle().ok()?;
                let p = POINT {
                    x: (r.left + r.right) / 2,
                    y: (r.top + r.bottom) / 2,
                };
                let under = GetAncestor(WindowFromPoint(p), GA_ROOT).0 as usize as u64;
                // 다른 창이 가리고 있으면 누르지 않는다.
                if !is_desktop(&crate::voice_sys::window_class(under)) {
                    return None;
                }
                SetCursorPos(p.x, p.y).ok()?;
                let mut ok = true;
                for down in [true, false, true, false] {
                    ok &= crate::mouse_button('l', down);
                }
                return ok.then_some(Acted::Sent);
            }
        }
        u.press(key)
    })
    .unwrap_or(Acted::Failed)
}

/// 브라우저의 탭들(왼쪽부터). 웹 페이지 안의 탭 모양 단추는 뺀다.
pub fn ui_tabs(win: u64) -> Vec<UiItem> {
    with(|u| {
        // SAFETY: 살아 있는 요소의 자리를 읽는다.
        let page = u
            .document(win)
            .and_then(|d| unsafe { d.CurrentBoundingRectangle().ok() })
            .map(rect);
        let c = u.is(UIA_TabItemControlTypeId)?;
        let root = u.root(win)?;
        u.scan(win, &[&root], &c, false, |r| {
            let (x, y) = ((r.left + r.right) / 2, (r.top + r.bottom) / 2);
            !page.is_some_and(|p| p.left <= x && x < p.right && p.top <= y && y < p.bottom)
        })
    })
    .unwrap_or_default()
}

/// 누르는 것들의 종류.
const PRESSABLE: [UIA_CONTROLTYPE_ID; 11] = [
    UIA_ButtonControlTypeId,
    UIA_HyperlinkControlTypeId,
    UIA_MenuItemControlTypeId,
    UIA_TabItemControlTypeId,
    UIA_ListItemControlTypeId,
    UIA_TreeItemControlTypeId,
    UIA_CheckBoxControlTypeId,
    UIA_RadioButtonControlTypeId,
    UIA_ComboBoxControlTypeId,
    UIA_SplitButtonControlTypeId,
    UIA_EditControlTypeId,
];

/// 창 안에서 누를 수 있는 것들.
pub fn ui_items(win: u64) -> Vec<UiItem> {
    with(|u| {
        let c = u.any_of(&PRESSABLE)?;
        let root = u.root(win)?;
        // 우클릭 메뉴·펼침 목록처럼 따로 뜬 창의 것도 함께.
        let extra: Vec<_> = popups(win).into_iter().filter_map(|w| u.root(w)).collect();
        let roots: Vec<&IUIAutomationElement> = std::iter::once(&root).chain(&extra).collect();
        u.scan(win, &roots, &c, false, |_| true)
    })
    .unwrap_or_default()
}

/// 번호표를 붙일 것들: 이름 없는 것까지. 다른 창이 덮은 것은 안 보이는 것으로 친다.
/// 둘째 값은 웹 페이지가 안의 것을 알려 주기 시작했나(문서가 없으면 `None`).
pub fn ui_marks(win: u64) -> (Vec<UiItem>, Option<bool>) {
    let area = crate::window_rect(win);
    let shown = |r: Rect| {
        let Some(a) = area else {
            return false;
        };
        let (l, t) = (r.left.max(a.left), r.top.max(a.top));
        let (rr, b) = (r.right.min(a.right), r.bottom.min(a.bottom));
        let p = POINT {
            x: (l + rr) / 2,
            y: (t + b) / 2,
        };
        // SAFETY: 자리 값만 넘기고 창 번호를 견준다.
        rr > l && b > t && unsafe { GetAncestor(WindowFromPoint(p), GA_ROOT) } == hwnd(win)
    };
    with(|u| {
        let ready = u.document(win).map(|d| {
            // SAFETY: 형이 있는 COM 호출.
            unsafe {
                let all = u.auto.CreateTrueCondition();
                all.and_then(|c| d.FindFirst(TreeScope_Children, &c))
                    .is_ok()
            }
        });
        let c = u.any_of(&PRESSABLE)?;
        let root = u.root(win)?;
        let mut v = u.scan(win, &[&root], &c, true, |_| true)?;
        for i in v.iter_mut().filter(|i| i.visible) {
            i.visible = shown(i.rect);
        }
        Some((v, ready))
    })
    .unwrap_or_default()
}

/// 번호표를 붙인 것들을 기억한다(마지막 목록의 번호로).
pub fn ui_keep(keys: &[u64]) {
    let _ = with(|u| {
        let one = |k: &u64| {
            let e = u
                .last
                .get(*k as u32 as usize)
                .filter(|_| k >> 32 == u.gen)?;
            Some((*k, e.clone()))
        };
        u.kept = keys.iter().filter_map(one).collect();
        Some(())
    });
}

/// 기억해 둔 것(`old`)과 마지막 목록의 하나(`new`)가 정말 같은 것인가.
pub fn ui_same(old: u64, new: u64) -> bool {
    with(|u| {
        let a = &u.kept.iter().find(|k| k.0 == old)?.1;
        let b = u
            .last
            .get(new as u32 as usize)
            .filter(|_| new >> 32 == u.gen)?;
        // SAFETY: 살아 있는 요소 둘을 견주는 COM 호출.
        Some(unsafe { u.auto.CompareElements(a, b) }.ok()?.as_bool())
    })
    .unwrap_or(false)
}

/// 화면이 넘어가는지 보려고 고른 몇 개와 처음 자리.
pub(crate) struct Anchors(Vec<(IUIAutomationElement, RECT)>);

// SAFETY: 만든 스레드와 보는 스레드가 모두 다중 스레드 방식(MTA)으로 COM을 열어, 요소를 그대로 넘겨 써도 된다.
unsafe impl Send for Anchors {}

impl Anchors {
    /// 이 스레드에서 [`Anchors::moved`]를 부르기 전에 한 번.
    pub(crate) fn ready(&self) {
        // SAFETY: 이 스레드의 COM을 연다. 스레드가 끝날 때까지 열어 둔다.
        unsafe {
            let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
        }
    }

    /// 고른 것 가운데 둘 이상이 움직였거나 사라졌나(하나뿐이면 그 하나). 하나만 움직이는 것은 움직이는 그림일 수 있어 두고 본다.
    pub(crate) fn moved(&self) -> bool {
        let off = |(e, r): &&(IUIAutomationElement, RECT)| {
            // SAFETY: 형이 있는 COM 호출.
            match unsafe { e.CurrentBoundingRectangle() } {
                Ok(n) => n.left.abs_diff(r.left) > 3 || n.top.abs_diff(r.top) > 3,
                // 답이 늦은 것과 없어진 것을 가른다.
                Err(x) => x.code().0 as u32 != UIA_E_TIMEOUT,
            }
        };
        let n = self.0.iter().filter(off).count();
        n > 0 && (n >= 2 || self.0.len() == 1)
    }
}

/// 번호표를 붙인 것들에서 고르게 여섯 개까지.
pub(crate) fn anchors() -> Anchors {
    let all = with(|u| {
        let n = u.kept.len();
        let pick = (0..n.min(6)).map(|i| &u.kept[(i + 1) * n / n.min(6) - 1].1);
        // SAFETY: 받아 온(cached) 속성만 읽는다.
        let one = |e: &IUIAutomationElement| {
            Some((e.clone(), unsafe { e.CachedBoundingRectangle() }.ok()?))
        };
        Some(pick.filter_map(one).collect())
    });
    Anchors(all.unwrap_or_default())
}

/// 웹 페이지 본문의 링크와 제목(문서 차례).
pub fn ui_page_links(win: u64) -> Vec<UiItem> {
    with(|u| {
        let link = u.is(UIA_HyperlinkControlTypeId)?;
        // SAFETY: 형이 있는 COM 호출.
        let c = unsafe {
            let plain = u
                .auto
                .CreatePropertyCondition(
                    UIA_HeadingLevelPropertyId,
                    &VARIANT::from(HeadingLevel_None.0),
                )
                .ok()?;
            let head = u.auto.CreateNotCondition(&plain).ok()?;
            u.auto.CreateOrCondition(&link, &head).ok()?
        };
        let doc = u.document(win)?;
        let mut all = u.scan(win, &[&doc], &c, false, |_| true)?;
        // 링크가 아니면서 이 조건에 걸린 것은 모두 제목이다.
        for i in all.iter_mut().filter(|i| i.role != UiRole::Link) {
            i.role = UiRole::Heading;
        }
        Some(all)
    })
    .unwrap_or_default()
}

/// 읽는 페이지 마디의 한도.
const MAX_NODES: usize = 30_000;
const MAX_DEPTH: usize = 80;

/// 받아 온(cached) 나무를 옮겨 적는다.
///
/// # Safety
/// 이름·종류·자식을 받아 온 요소여야 한다.
unsafe fn copy_tree(
    e: &IUIAutomationElement,
    left: &mut usize,
    cut: &mut bool,
    depth: usize,
) -> PageNode {
    let kind = e.CachedControlType().unwrap_or_default();
    let mut n = PageNode {
        name: e
            .CachedName()
            .map(|b| b.to_string())
            .unwrap_or_default()
            .chars()
            .take(300)
            .collect(),
        link: kind == UIA_HyperlinkControlTypeId,
        kids: Vec::new(),
    };
    // 자식이 없으면 오류로 돌아온다.
    let Ok(all) = e.GetCachedChildren() else {
        return n;
    };
    for i in 0..all.Length().unwrap_or(0) {
        if *left == 0 || depth >= MAX_DEPTH {
            *cut = true;
            break;
        }
        if let Ok(k) = all.GetElement(i) {
            *left -= 1;
            n.kids.push(copy_tree(&k, left, cut, depth + 1));
        }
    }
    n
}

/// 웹 페이지 본문을 나무째 읽는다(글과 링크만 본다, 아무것도 누르지 않는다).
pub fn ui_page_tree(win: u64) -> Option<PageTree> {
    with(|u| {
        let (doc, _) = page(u, win)?;
        // SAFETY: 형이 있는 COM 호출뿐이고, 받아 온 속성만 읽는다.
        unsafe {
            // 큰 페이지는 한 번에 받는 데 오래 걸린다: 이 일만 답을 더 기다린다.
            let slow = u.auto.cast::<IUIAutomation2>().ok();
            if let Some(a) = &slow {
                let _ = a.SetTransactionTimeout(8_000);
            }
            let full = (|| {
                let req = u.auto.CreateCacheRequest().ok()?;
                req.AddProperty(UIA_NamePropertyId).ok()?;
                req.AddProperty(UIA_ControlTypePropertyId).ok()?;
                req.SetTreeScope(TreeScope_Subtree).ok()?;
                // 보통 보기는 글 조각("중고"·"해외" 같은 줄 이름)을 빼먹는다: 모두 받는다.
                req.SetTreeFilter(&u.auto.RawViewCondition().ok()?).ok()?;
                doc.BuildUpdatedCache(&req).ok()
            })();
            if let Some(a) = &slow {
                let _ = a.SetTransactionTimeout(1_500);
            }
            let mut left = MAX_NODES;
            let mut cut = false;
            let root = copy_tree(&full?, &mut left, &mut cut, 0);
            Some(PageTree { root, cut })
        }
    })
}

/// 마지막 목록의 하나를 누른다. 목록이 바뀐 뒤의 옛 번호는 거절한다.
pub fn ui_press(key: u64) -> Acted {
    with(|u| u.press(key)).unwrap_or(Acted::Failed)
}

/// 마지막 목록의 하나가 화면에서 있는 자리(한가운데). 화면 밖에 있으면 보이게 넘긴 뒤의 자리.
pub fn ui_spot(key: u64) -> Option<(i32, i32)> {
    with(|u| {
        if key >> 32 != u.gen {
            return None;
        }
        let e = u.last.get(key as u32 as usize)?;
        // SAFETY: 살아 있는 요소에 대한 형이 있는 COM 호출뿐이다.
        unsafe {
            let off = || e.CurrentIsOffscreen().is_ok_and(|b| b.as_bool());
            if off() {
                let scroll: windows::core::Result<IUIAutomationScrollItemPattern> =
                    e.GetCurrentPatternAs(UIA_ScrollItemPatternId);
                scroll.ok()?.ScrollIntoView().ok()?;
                std::thread::sleep(std::time::Duration::from_millis(300));
                if off() {
                    return None;
                }
            }
            let r = e.CurrentBoundingRectangle().ok()?;
            (r.right > r.left && r.bottom > r.top)
                .then_some(((r.left + r.right) / 2, (r.top + r.bottom) / 2))
        }
    })
}

/// 마지막 목록의 링크 하나: (가는 주소, 자신과 바깥 것들의 이름표).
pub fn ui_link_info(key: u64) -> Option<(String, String)> {
    with(|u| {
        if key >> 32 != u.gen {
            return None;
        }
        let e = u.last.get(key as u32 as usize)?.clone();
        // SAFETY: 살아 있는 요소의 값을 읽는다.
        let url = unsafe { e.GetCurrentPropertyValue(UIA_ValueValuePropertyId) }
            .and_then(|v| windows::core::BSTR::try_from(&v))
            .map(|b| b.to_string())
            .unwrap_or_default();
        let tags: Vec<String> = u.up(&e)?.tags.into_iter().map(|t| t.0).collect();
        Some((url, tags.join(" ")))
    })
}

/// 창의 웹 페이지가 그 창이 있는 화면 전체를 덮었나(영상 전체 화면·F11).
pub fn ui_fills_screen(win: u64) -> Option<bool> {
    let mut info = MONITORINFO {
        cbSize: std::mem::size_of::<MONITORINFO>() as u32,
        ..Default::default()
    };
    // SAFETY: 창 번호 값과, 크기를 적어 둔 지역 구조체의 주소만 넘긴다.
    let ok = unsafe {
        GetMonitorInfoW(
            MonitorFromWindow(hwnd(win), MONITOR_DEFAULTTONEAREST),
            &mut info,
        )
    };
    let page = ui_page_rect(win)?;
    let m = info.rcMonitor;
    ok.as_bool().then_some(
        page.left <= m.left
            && page.top <= m.top
            && page.right >= m.right
            && page.bottom >= m.bottom,
    )
}

/// 지금 글자를 받는 곳.
pub fn ui_focus() -> UiFocus {
    let ask = || {
        with(|u| {
            // SAFETY: 형이 있는 COM 호출.
            unsafe {
                let e = u.auto.GetFocusedElement().ok()?;
                if e.CurrentIsPassword().ok()?.as_bool() {
                    return Some(UiFocus::Password);
                }
                let t = e.CurrentControlType().ok()?;
                let writable = || {
                    e.GetCurrentPatternAs::<IUIAutomationValuePattern>(UIA_ValuePatternId)
                        .and_then(|p| p.CurrentIsReadOnly())
                        .is_ok_and(|b| !b.as_bool())
                };
                // 여러 줄 글자 칸은 '문서'라고만 하고 쓸 수 있는지는 안 알려 주기도 한다: 윈도우의 글자 칸 이름으로 알아본다.
                let box_class = || {
                    e.CurrentClassName()
                        .is_ok_and(|c| c.to_string().to_ascii_lowercase().contains("edit"))
                };
                let edit = t == UIA_EditControlTypeId
                    || t == UIA_ComboBoxControlTypeId
                    || (t == UIA_DocumentControlTypeId && (writable() || box_class()));
                Some(if edit { UiFocus::Edit } else { UiFocus::Other })
            }
        })
        .unwrap_or(UiFocus::Unknown)
    };
    match ask() {
        // 브라우저는 처음 물을 때 안쪽(비밀번호 칸 등)을 아직 못 알려 줄 수 있다: 한 번 더 묻는다.
        UiFocus::Other => {
            std::thread::sleep(std::time::Duration::from_millis(250));
            ask()
        }
        x => x,
    }
}

/// 커서가 있는 곳이 어떤 곳인가.
pub fn ui_place() -> UiPlace {
    with(|u| {
        // SAFETY: 형이 있는 COM 호출.
        let (e, name) = unsafe {
            let e = u.auto.GetFocusedElement().ok()?;
            let name = e.CurrentName().map(|b| b.to_string()).unwrap_or_default();
            (e, name)
        };
        Some(place(&name, &u.up(&e)?))
    })
    .unwrap_or(UiPlace::Unknown)
}

/// 화면의 그 자리에 있는 것.
pub(crate) fn ui_at(x: i32, y: i32) -> Option<At> {
    with(|u| {
        // SAFETY: 형이 있는 COM 호출.
        unsafe {
            let e = u.auto.ElementFromPoint(POINT { x, y }).ok()?;
            let name = e.CurrentName().map(|b| b.to_string()).unwrap_or_default();
            let c = u.up(&e)?;
            let kind = c.item.as_ref().and_then(|i| {
                // 탐색기는 칸마다 속성 이름을 번호로 단다.
                let want = u
                    .auto
                    .CreatePropertyCondition(
                        UIA_AutomationIdPropertyId,
                        &VARIANT::from("System.ItemTypeText"),
                    )
                    .ok()?;
                let cell = i.FindFirst(TreeScope_Descendants, &want).ok()?;
                let v = cell
                    .GetCurrentPatternAs::<IUIAutomationValuePattern>(UIA_ValuePatternId)
                    .and_then(|p| p.CurrentValue())
                    .map(|b| b.to_string());
                v.ok().filter(|v| !v.is_empty())
            });
            Some(At {
                place: place(&name, &c),
                file: c.item.is_some(),
                names: c.names,
                kind: kind.unwrap_or_default(),
            })
        }
    })
}

/// 켜고 끄는 단추가 켜져 있나.
pub fn ui_toggled(key: u64) -> Option<bool> {
    with(|u| {
        if key >> 32 != u.gen {
            return None;
        }
        let e = u.last.get(key as u32 as usize)?;
        // SAFETY: 살아 있는 요소에 대한 형이 있는 COM 호출.
        let s = unsafe {
            e.GetCurrentPatternAs::<IUIAutomationTogglePattern>(UIA_TogglePatternId)
                .and_then(|p| p.CurrentToggleState())
                .ok()?
        };
        Some(s == ToggleState_On)
    })
}

/// 마지막 목록의 하나가 웹 페이지 본문 안에 있나.
pub fn ui_in_page(key: u64) -> bool {
    with(|u| {
        if key >> 32 != u.gen {
            return None;
        }
        let e = u.last.get(key as u32 as usize)?.clone();
        let c = u.up(&e)?;
        Some(c.tags.iter().any(|x| x.1.is_some()) && !browser_own(&c.page.0, &c.page.1))
    })
    .unwrap_or(false)
}

/// 창에서 가장 크게 보이는 문서(웹 페이지)와 그 자리.
fn page(u: &Uia, win: u64) -> Option<(IUIAutomationElement, Rect)> {
    let c = u.is(UIA_DocumentControlTypeId)?;
    // SAFETY: 형이 있는 COM 호출.
    let all = unsafe { u.root(win)?.FindAll(TreeScope_Descendants, &c) }.ok()?;
    // SAFETY: 위와 같다.
    let n = unsafe { all.Length() }.ok()?.min(20);
    (0..n)
        .filter_map(|i| {
            // SAFETY: 위와 같다.
            let e = unsafe { all.GetElement(i) }.ok()?;
            // SAFETY: 위와 같다.
            let r = rect(unsafe { e.CurrentBoundingRectangle() }.ok()?);
            (r.right > r.left && r.bottom > r.top).then_some((e, r))
        })
        .max_by_key(|(_, r)| i64::from(r.right - r.left) * i64::from(r.bottom - r.top))
}

pub(crate) fn ui_page_rect(win: u64) -> Option<Rect> {
    with(|u| Some(page(u, win)?.1))
}

/// 글쇠를 받는 자리를 웹 페이지 본문으로 옮긴다.
pub fn ui_focus_page(win: u64) -> bool {
    with(|u| {
        let (e, _) = page(u, win)?;
        // SAFETY: 형이 있는 COM 호출.
        unsafe { e.SetFocus() }.ok()
    })
    .is_some()
}

/// 글쇠를 어디로 옮겨 보나(시험용).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FocusTry {
    /// 옮기지 않고 보기만.
    Look,
    /// 가장 큰 문서.
    Page,
    /// 유튜브의 영상 자리(`movie_player`).
    Player,
}

/// 창 안의 문서와 커서 자리를 오류 번호·걸린 시간까지 적는다(시험용: 화면의 글이 들어 있어 제품에서는 부르지 않는다).
pub fn ui_report(win: u64, go: FocusTry) -> Vec<String> {
    let mut out = Vec::new();
    let code = |e: &windows::core::Error| format!("오류 {:#010x}", e.code().0);
    let _ = with(|u| {
        // SAFETY: 살아 있는 요소에 대한 형이 있는 COM 호출뿐이다.
        unsafe {
            let show = |e: &IUIAutomationElement| {
                let text = |b: windows::core::Result<windows::core::BSTR>| {
                    b.map_or_else(|x| code(&x), |b| b.to_string())
                        .chars()
                        .take(90)
                        .collect::<String>()
                };
                let yes = |b: windows::core::Result<windows::Win32::Foundation::BOOL>| {
                    b.map_or_else(|x| code(&x), |b| b.as_bool().to_string())
                };
                let value = e
                    .GetCurrentPropertyValue(UIA_ValueValuePropertyId)
                    .and_then(|v| windows::core::BSTR::try_from(&v));
                let r = e.CurrentBoundingRectangle().map(rect);
                format!(
                    "종류 {:?} 이름 {:?} 값 {:?} 클래스 {:?} 번호 {:?} 자리 {:?} 커서 받음 {} 커서 있음 {} 화면 밖 {}",
                    e.CurrentControlType().map(|t| t.0).ok(),
                    text(e.CurrentName()),
                    text(value),
                    text(e.CurrentClassName()),
                    text(e.CurrentAutomationId()),
                    r.ok().map(|r| (r.left, r.top, r.right, r.bottom)),
                    yes(e.CurrentIsKeyboardFocusable()),
                    yes(e.CurrentHasKeyboardFocus()),
                    yes(e.CurrentIsOffscreen()),
                )
            };
            let root = match u.auto.ElementFromHandle(hwnd(win)) {
                Ok(e) => e,
                Err(e) => {
                    out.push(format!("창: {}", code(&e)));
                    return None;
                }
            };
            let t = std::time::Instant::now();
            let c = u.is(UIA_DocumentControlTypeId)?;
            match root.FindAll(TreeScope_Descendants, &c) {
                Err(e) => out.push(format!("문서 모두 찾기: {} {:?}", code(&e), t.elapsed())),
                Ok(all) => {
                    let n = all.Length().unwrap_or(-1);
                    out.push(format!("문서 {n}개 {:?}", t.elapsed()));
                    for i in 0..n.min(8) {
                        if let Ok(e) = all.GetElement(i) {
                            out.push(format!("문서 {i}: {}", show(&e)));
                        }
                    }
                }
            }
            let t = std::time::Instant::now();
            let one = root.FindFirst(TreeScope_Descendants, &c);
            out.push(match &one {
                Ok(e) => format!("첫 문서 {:?}: {}", t.elapsed(), show(e)),
                Err(e) => format!("첫 문서: {} {:?}", code(e), t.elapsed()),
            });
            let to = match go {
                FocusTry::Look => None,
                FocusTry::Page => Some(page(u, win).map(|p| p.0)),
                FocusTry::Player => {
                    let t = std::time::Instant::now();
                    let id = u
                        .auto
                        .CreatePropertyCondition(
                            UIA_AutomationIdPropertyId,
                            &VARIANT::from("movie_player"),
                        )
                        .ok()?;
                    let e = root.FindFirst(TreeScope_Descendants, &id);
                    out.push(match &e {
                        Ok(e) => format!("영상 자리 {:?}: {}", t.elapsed(), show(e)),
                        Err(e) => format!("영상 자리: {} {:?}", code(e), t.elapsed()),
                    });
                    Some(e.ok())
                }
            };
            if let Some(to) = to {
                let t = std::time::Instant::now();
                out.push(match to.map(|e| e.SetFocus()) {
                    None => format!("{go:?}로 옮기기: 그런 것이 없다"),
                    Some(Ok(())) => format!("{go:?}로 옮기기: 받아들임 {:?}", t.elapsed()),
                    Some(Err(e)) => format!("{go:?}로 옮기기: {} {:?}", code(&e), t.elapsed()),
                });
                std::thread::sleep(std::time::Duration::from_millis(300));
            }
            match u.auto.GetFocusedElement() {
                Err(e) => out.push(format!("커서: {}", code(&e))),
                Ok(e) => {
                    out.push(format!("커서: {}", show(&e)));
                    match u.up(&e) {
                        Some(c) => out.push(format!("커서의 바깥: {:?}", c.tags)),
                        None => out.push("커서의 바깥: 못 읽음".into()),
                    }
                }
            }
            Some(())
        }
    });
    out
}

/// 창의 글 칸에 적힌 글(시험용).
pub fn ui_text(win: u64) -> Option<String> {
    with(|u| {
        let c = u.any_of(&[UIA_EditControlTypeId, UIA_DocumentControlTypeId])?;
        // SAFETY: 형이 있는 COM 호출.
        unsafe {
            let e = u.root(win)?.FindFirst(TreeScope_Descendants, &c).ok()?;
            let text = e
                .GetCurrentPatternAs::<IUIAutomationTextPattern>(UIA_TextPatternId)
                .and_then(|p| p.DocumentRange())
                .and_then(|r| r.GetText(4_000));
            let value = || {
                e.GetCurrentPatternAs::<IUIAutomationValuePattern>(UIA_ValuePatternId)
                    .and_then(|p| p.CurrentValue())
            };
            text.or_else(|_| value()).ok().map(|b| b.to_string())
        }
    })
}
