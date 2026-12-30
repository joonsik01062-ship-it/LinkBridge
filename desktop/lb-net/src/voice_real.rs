//! 말로 조작의 진짜 노트북([`VoiceOs`]): `lb-os`의 함수를 이어 줄 뿐이다. Windows가 아니면 `supported()`가 거짓이다.
use crate::snap::encode_png;
use crate::tab_bridge::TabBridge;
use crate::voice::{
    Acted, App, Arrange, Focus, Gate, Item, Media, Mouse, OcrFail, PageTree, Place, Pointer,
    ScreenLines, VoiceOs, Win,
};
use lb_os::voice_os as os;
use lb_os::Rect;
use serde_json::{json, Value};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub struct RealOs {
    /// 브라우저 확장(있으면 탭 이름 찾기에 덧붙인다).
    bridge: Option<TabBridge>,
    begin: Instant,
}

impl RealOs {
    pub fn new(bridge: Option<TabBridge>) -> RealOs {
        RealOs {
            bridge,
            begin: Instant::now(),
        }
    }
}

fn win(w: lb_os::WinInfo) -> Win {
    Win {
        id: w.id,
        title: w.title,
        exe: w.exe,
        minimized: w.minimized,
    }
}

fn items(v: Vec<os::UiItem>) -> Vec<Item> {
    v.into_iter()
        .map(|i| Item {
            key: i.key,
            name: i.name,
            role: i.role,
            rect: (i.rect.left, i.rect.top, i.rect.right, i.rect.bottom),
            visible: i.visible,
            enabled: i.enabled,
        })
        .collect()
}

fn area(r: (i32, i32, i32, i32)) -> Rect {
    Rect {
        left: r.0,
        top: r.1,
        right: r.2,
        bottom: r.3,
    }
}

/// 사진에서 그 네모 안을 고르게 짚은 점들(가로세로 40개까지, 색 차례는 빨강·초록·파랑).
fn dots(r: (i32, i32, i32, i32), (w, h): (usize, usize), px: &[u8]) -> Vec<[u8; 3]> {
    let cut = |v: i32, max: usize| usize::try_from(v).unwrap_or(0).min(max);
    let (l, t, rr, b) = (cut(r.0, w), cut(r.1, h), cut(r.2, w), cut(r.3, h));
    let step = |a: usize, z: usize| (z.saturating_sub(a) / 40).max(1);
    let mut out = Vec::new();
    for y in (t..b).step_by(step(t, b)) {
        for x in (l..rr).step_by(step(l, rr)) {
            if let Some(p) = px.get((y * w + x) * 4..(y * w + x) * 4 + 3) {
                out.push([p[2], p[1], p[0]]);
            }
        }
    }
    out
}

/// 네모를 가운데 둔 정사각형을 `size`×`size` RGB 로(`px`=BGRA 화면). 화면 밖은 흰색.
pub(super) fn square(
    r: (i32, i32, i32, i32),
    (w, h): (usize, usize),
    px: &[u8],
    size: usize,
) -> Vec<u8> {
    let side = (r.2 - r.0).max(r.3 - r.1).max(1) as i64;
    let left = i64::from(r.0 + r.2) / 2 - side / 2;
    let top = i64::from(r.1 + r.3) / 2 - side / 2;
    let n = size as i64;
    let mut out = vec![255u8; size * size * 3];
    for y in 0..n {
        for x in 0..n {
            // 이 점이 덮는 화면 점들의 평균(키울 때는 점 하나).
            let (x0, y0) = (left + x * side / n, top + y * side / n);
            let x1 = (left + (x + 1) * side / n).max(x0 + 1);
            let y1 = (top + (y + 1) * side / n).max(y0 + 1);
            let (mut sum, mut count) = ([0u32; 3], 0u32);
            for sy in y0.max(0)..y1.min(h as i64) {
                for sx in x0.max(0)..x1.min(w as i64) {
                    let at = (sy as usize * w + sx as usize) * 4;
                    if let Some(p) = px.get(at..at + 3) {
                        for (s, c) in sum.iter_mut().zip([p[2], p[1], p[0]]) {
                            *s += u32::from(c);
                        }
                        count += 1;
                    }
                }
            }
            // 화면 밖만 덮은 점은 흰색으로 남는다.
            let at = (y * n + x) as usize * 3;
            for (o, s) in out[at..at + 3].iter_mut().zip(sum) {
                if let Some(v) = s.checked_div(count) {
                    *o = v as u8;
                }
            }
        }
    }
    out
}

/// 창이 놓인 화면의 자리.
fn monitor_of(r: Rect, all: &[lb_os::MonitorArea]) -> Option<usize> {
    let area = |m: Rect| {
        let w = i64::from(r.right.min(m.right)) - i64::from(r.left.max(m.left));
        let h = i64::from(r.bottom.min(m.bottom)) - i64::from(r.top.max(m.top));
        w.max(0) * h.max(0)
    };
    (0..all.len()).max_by_key(|i| area(all[*i].work))
}

/// 다른 화면의 같은 자리로 옮긴 네모(작은 화면이면 줄인다).
fn moved(r: Rect, from: Rect, to: Rect) -> Rect {
    let w = (r.right - r.left).min(to.right - to.left);
    let h = (r.bottom - r.top).min(to.bottom - to.top);
    let left = (to.left + r.left - from.left).clamp(to.left, to.right - w);
    let top = (to.top + r.top - from.top).clamp(to.top, to.bottom - h);
    Rect {
        left,
        top,
        right: left + w,
        bottom: top + h,
    }
}

/// `WINDOWPLACEMENT`의 보이기 방식: 최대화.
const SHOW_MAXIMIZED: u32 = 3;

fn maximize(id: u64) -> bool {
    let Some(mut p) = lb_os::get_placement(id) else {
        return false;
    };
    p.show_cmd = SHOW_MAXIMIZED;
    lb_os::set_placement(id, &p)
        && lb_os::get_placement(id).is_some_and(|p| p.show_cmd == SHOW_MAXIMIZED)
}

fn tap(vk: u16) -> Acted {
    if os::chord(&[vk]) {
        Acted::Sent
    } else {
        Acted::Failed
    }
}

impl VoiceOs for RealOs {
    fn supported(&self) -> bool {
        cfg!(windows)
    }
    fn now_ms(&self) -> u64 {
        u64::try_from(self.begin.elapsed().as_millis()).unwrap_or(u64::MAX)
    }
    fn sleep(&self, ms: u64) {
        std::thread::sleep(Duration::from_millis(ms));
    }
    fn gate(&self) -> Gate {
        os::front_gate()
    }
    fn front(&self) -> Option<Win> {
        os::front_window().map(win)
    }
    fn windows(&self) -> Vec<Win> {
        lb_os::list_windows().into_iter().map(win).collect()
    }
    fn is_browser(&self, exe: &str) -> bool {
        lb_os::is_browser_exe(exe)
    }
    fn address(&self, id: u64) -> Option<String> {
        lb_os::browser_url::read_address_bar(id)
    }

    fn open_url(&self, url: &str) -> bool {
        lb_os::cmdrun::open_url(url)
    }
    fn apps(&self) -> Vec<App> {
        os::apps()
    }
    fn launch(&self, app: &App) -> bool {
        os::launch_app(&app.id)
    }
    fn open_place(&self, target: &'static str) -> bool {
        os::open_fixed(target)
    }

    fn focus_window(&self, id: u64) -> bool {
        lb_os::focus_window(id)
    }
    fn close_window(&self, id: u64) -> bool {
        lb_os::close_window(id)
    }
    fn admin_window(&self, id: u64) -> bool {
        lb_os::admin_window(id)
    }
    fn small_windows(&self) -> Vec<(u64, bool)> {
        lb_os::small_windows()
    }
    fn arrange(&self, id: u64, how: Arrange) -> Acted {
        let ok = |b| if b { Acted::Done } else { Acted::Failed };
        match how {
            Arrange::Min => return ok(lb_os::minimize_window(id)),
            Arrange::Max => return ok(maximize(id)),
            _ => {}
        }
        let mons = lb_os::monitors();
        let (Some(p), Some(r)) = (lb_os::get_placement(id), lb_os::window_rect(id)) else {
            return Acted::Failed;
        };
        let Some(i) = monitor_of(r, &mons) else {
            return Acted::Failed;
        };
        let m = mons[i].work;
        // 화면 번호는 왼쪽부터(같으면 위부터) 센다.
        let mut order: Vec<usize> = (0..mons.len()).collect();
        order.sort_by_key(|k| (mons[*k].work.left, mons[*k].work.top));
        let next = match how {
            Arrange::Monitor(n) => {
                let Some(k) = usize::from(n).checked_sub(1).and_then(|k| order.get(k)) else {
                    return Acted::Failed;
                };
                if *k == i {
                    return Acted::Done;
                }
                *k
            }
            _ => (i + 1) % mons.len(),
        };
        let mid = (m.left + m.right) / 2;
        match how {
            Arrange::Left => ok(lb_os::place_window(id, Rect { right: mid, ..m })),
            Arrange::Right => ok(lb_os::place_window(id, Rect { left: mid, ..m })),
            _ => {
                let to = mons[next].work;
                let big = p.show_cmd == SHOW_MAXIMIZED;
                let from = if big { p.normal } else { r };
                ok(lb_os::place_window(id, moved(from, m, to)) && (!big || maximize(id)))
            }
        }
    }
    fn monitor_count(&self) -> usize {
        os::monitor_count()
    }
    fn show_desktop(&self) -> bool {
        #[cfg(windows)]
        {
            lb_os::shell_minimize_all(false)
        }
        #[cfg(not(windows))]
        {
            false
        }
    }

    fn tabs(&self, id: u64) -> Vec<Item> {
        items(os::ui_tabs(id))
    }
    fn items(&self, id: u64) -> Vec<Item> {
        items(os::ui_items(id))
    }
    fn page_links(&self, id: u64) -> Vec<Item> {
        items(os::ui_page_links(id))
    }
    fn page_tree(&self, id: u64) -> Option<PageTree> {
        os::ui_page_tree(id)
    }
    fn price_record(&self, text: &str) -> Option<String> {
        let dir = os::documents_dir()?;
        std::fs::write(dir.join("최저가 찾기 기록.txt"), text).ok()?;
        Some("문서 > 최저가 찾기 기록.txt".into())
    }
    fn mark_items(&self, id: u64) -> (Vec<Item>, Option<bool>) {
        let (v, page) = os::ui_marks(id);
        (items(v), page)
    }
    fn keep_marks(&self, keys: &[u64]) {
        os::ui_keep(keys);
    }
    fn same_mark(&self, old: u64, new: u64) -> bool {
        os::ui_same(old, new)
    }
    fn show_marks(&self, id: u64, rects: &[(i32, i32, i32, i32)]) -> bool {
        let one = |(n, r): (u32, &(i32, i32, i32, i32))| os::Mark { n, rect: area(*r) };
        os::marks_show(id, &(1..).zip(rects).map(one).collect::<Vec<_>>())
    }
    fn hide_marks(&self) -> bool {
        os::marks_hide()
    }
    fn sample(&self, rects: &[(i32, i32, i32, i32)]) -> Option<Vec<Vec<[u8; 3]>>> {
        // 방금 지운 번호표가 화면에서 정말 사라질 틈.
        self.sleep(80);
        let o = lb_os::desktop_bounds()?;
        let (w, h, px) = os::grab_desktop()?;
        let shot = |r: &(i32, i32, i32, i32)| {
            let r = (r.0 - o.left, r.1 - o.top, r.2 - o.left, r.3 - o.top);
            dots(r, (w as usize, h as usize), &px)
        };
        Some(rects.iter().map(shot).collect())
    }
    fn crops(&self, rects: &[(i32, i32, i32, i32)], size: usize) -> Option<Vec<Vec<u8>>> {
        self.sleep(80); // 방금 지운 번호표가 화면에서 사라질 틈
        let o = lb_os::desktop_bounds()?;
        let (w, h, px) = os::grab_desktop()?;
        let one = |r: &(i32, i32, i32, i32)| {
            let r = (r.0 - o.left, r.1 - o.top, r.2 - o.left, r.3 - o.top);
            square(r, (w as usize, h as usize), &px, size)
        };
        Some(rects.iter().map(one).collect())
    }
    fn press(&self, key: u64) -> Acted {
        os::ui_press(key)
    }
    fn screen_text(&self, id: u64, page: bool, pass: u8) -> Result<ScreenLines, OcrFail> {
        // 방금 지운 번호표가 화면에서 사라질 틈.
        self.sleep(80);
        let one = |w: os::OcrWord| {
            let r = (w.rect.left, w.rect.top, w.rect.right, w.rect.bottom);
            (w.text, r)
        };
        Ok(os::screen_text(id, page, pass)?
            .into_iter()
            .map(|line| line.into_iter().map(one).collect())
            .collect())
    }
    fn window_rect(&self, id: u64) -> Option<(i32, i32, i32, i32)> {
        lb_os::window_rect(id).map(|r| (r.left, r.top, r.right, r.bottom))
    }
    fn shell_windows(&self) -> Vec<u64> {
        os::shell_windows()
    }
    fn shell_items(&self, ids: &[u64]) -> Vec<Item> {
        items(os::ui_shell_items(ids))
    }
    fn shell_press(&self, key: u64) -> Acted {
        os::ui_shell_press(key)
    }
    fn sound_playing(&self) -> bool {
        os::sound_playing()
    }
    fn click_point(&self, id: u64, x: i32, y: i32) -> bool {
        os::click_point(id, x, y)
    }
    fn spot(&self, key: u64) -> Option<(i32, i32)> {
        os::ui_spot(key)
    }
    fn link_info(&self, key: u64) -> Option<(String, String)> {
        os::ui_link_info(key)
    }
    fn fills_screen(&self, id: u64) -> Option<bool> {
        os::ui_fills_screen(id)
    }
    fn ext_tabs(&self) -> Vec<(i64, String)> {
        let ask = json!({"cmd": "tabs", "args": {}});
        let Some(Ok(r)) = self
            .bridge
            .as_ref()
            .map(|b| b.request(ask, Duration::from_millis(1_500)))
        else {
            return Vec::new();
        };
        let tabs = crate::web_control::sanitize_tabs(&r["data"]);
        let one = |t: &Value| Some((t["id"].as_i64()?, t["title"].as_str()?.to_string()));
        tabs.as_array()
            .map(|a| a.iter().filter_map(one).collect())
            .unwrap_or_default()
    }
    fn ext_select(&self, id: i64) -> bool {
        let ask = json!({"cmd": "activate_tab", "tab_id": id, "args": {"restore": true}});
        self.bridge
            .as_ref()
            .and_then(|b| b.request(ask, Duration::from_millis(1_500)).ok())
            .is_some_and(|r| r["status"] == "ok")
    }

    fn focus(&self) -> Focus {
        os::ui_focus()
    }
    fn in_page(&self, key: u64) -> bool {
        os::ui_in_page(key)
    }
    fn toggled(&self, key: u64) -> Option<bool> {
        os::ui_toggled(key)
    }
    fn pointer(&self) -> Option<Pointer> {
        os::pointer()
    }
    fn mouse(&self, button: Mouse, times: u8, at: &Pointer) -> bool {
        let b = match button {
            Mouse::Left => 'l',
            Mouse::Right => 'r',
            Mouse::Middle => 'm',
        };
        os::click_at(b, times, at)
    }
    fn place(&self) -> Place {
        os::ui_place()
    }
    fn class(&self, id: u64) -> String {
        os::window_class(id)
    }
    fn belongs(&self, id: u64, parent: u64) -> bool {
        os::owned_by(id, parent)
    }
    fn chord(&self, keys: &[u16]) -> bool {
        os::chord(keys)
    }
    fn type_text(&self, text: &str) -> bool {
        #[cfg(windows)]
        {
            lb_os::type_text(text)
        }
        #[cfg(not(windows))]
        {
            let _ = text;
            false
        }
    }
    fn wheel(&self, id: Option<u64>, notches: i32) -> bool {
        os::wheel_on(id, notches)
    }

    fn focus_page(&self, id: u64) -> bool {
        os::ui_focus_page(id)
    }
    fn wheel_lines(&self, id: u64, lines: i32) -> bool {
        os::wheel_lines(Some(id), lines)
    }
    fn cursor_at(&self) -> Option<(i32, i32)> {
        os::cursor_at()
    }
    fn cursor_to(&self, x: i32, y: i32) -> Option<(i32, i32)> {
        os::cursor_to(x, y)
    }
    fn main_screen(&self) -> Option<(i32, i32)> {
        os::main_screen()
    }

    fn media_seek(&self, delta_s: i32) -> Acted {
        os::media_seek(delta_s)
    }
    fn media(&self, m: Media) -> Acted {
        match m {
            Media::Play => match os::media_playing(true) {
                Acted::Failed => tap(0xB3),
                a => a,
            },
            // 재생 중인 것이 없을 때 재생/멈춤 키를 보내면 거꾸로 재생될 수 있어 보내지 않는다.
            Media::Pause => os::media_playing(false),
            Media::Toggle => tap(0xB3),
            Media::Next => tap(0xB0),
            Media::Prev => tap(0xB1),
            Media::Stop => tap(0xB2),
        }
    }
    fn volume(&self) -> Option<(u8, bool)> {
        os::volume()
    }
    fn set_volume(&self, level: Option<u8>, mute: Option<bool>) -> bool {
        os::set_volume(level, mute)
    }
    fn brightness(&self) -> Option<u8> {
        os::brightness()
    }
    fn set_brightness(&self, level: u8) -> bool {
        os::set_brightness(level)
    }
    fn lock_screen(&self) -> bool {
        lb_os::lock_workstation()
    }
    fn sleep_now(&self) -> bool {
        os::sleep_now()
    }
    fn screen_off(&self) -> bool {
        os::screen_off()
    }
    /// 사진 폴더의 Screenshots에 png로 저장한다(윈도의 화면 캡처와 같은 곳).
    fn screenshot(&self) -> Option<String> {
        save_shot("Screenshots", "LinkBridge")?;
        Some("사진 > Screenshots".into())
    }
    fn study_shot(&self) -> Option<String> {
        save_shot("공부", "문제")?;
        Some("사진 > 공부".into())
    }
    fn selected_files(&self, id: u64) -> Option<Vec<std::path::PathBuf>> {
        os::selected_files(id)
    }
    fn screen_mark(&self) -> Option<u64> {
        use std::hash::{Hash, Hasher};
        let (w, h, px) = os::grab_desktop()?;
        let mut s = std::collections::hash_map::DefaultHasher::new();
        (w, h, px).hash(&mut s);
        Some(s.finish())
    }
    fn power_off(&self, restart: bool, delay_s: u32) -> bool {
        os::power_off(restart, delay_s)
    }
    fn power_abort(&self) -> bool {
        os::power_abort()
    }
    fn battery(&self) -> Option<(u8, bool)> {
        let p = lb_os::power_status()?;
        Some((p.percent?, p.ac == Some(true)))
    }
    fn clock(&self) -> Option<(u8, u8)> {
        lb_os::local_time().map(|t| (t.hour, t.minute))
    }
    fn network(&self) -> Option<(String, bool)> {
        os::network()
    }
    fn cpu(&self) -> Option<u8> {
        let a = lb_os::cpu_times()?;
        self.sleep(500);
        let b = lb_os::cpu_times()?;
        let all = b.total.checked_sub(a.total).filter(|t| *t > 0)?;
        let idle = b.idle.saturating_sub(a.idle).min(all);
        u8::try_from((all - idle) * 100 / all).ok()
    }
    fn memory(&self) -> Option<(u64, u64)> {
        os::memory()
    }
    fn disk(&self) -> Option<(String, u64, u64)> {
        os::system_disk()
    }
    fn uptime_s(&self) -> Option<u64> {
        os::uptime_s()
    }
    fn os_name(&self) -> Option<String> {
        os::os_name()
    }
    fn local_ip(&self) -> Option<String> {
        crate::pair::detect_local_ip().map(|ip| ip.to_string())
    }
}

/// 화면 한 장을 사진 폴더의 `folder`에 png로 저장한다.
fn save_shot(folder: &str, name: &str) -> Option<()> {
    let dir = os::pictures_dir()?.join(folder);
    let (w, h, px) = os::grab_desktop()?;
    let rgb: Vec<u8> = px
        .as_chunks::<4>()
        .0
        .iter()
        .take(w as usize * h as usize)
        .flat_map(|p| [p[2], p[1], p[0]])
        .collect();
    let png = encode_png(w, h, &rgb).ok()?;
    std::fs::create_dir_all(&dir).ok()?;
    let t = SystemTime::now().duration_since(UNIX_EPOCH).ok()?;
    std::fs::write(dir.join(format!("{name} {}.png", t.as_millis())), png).ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn moving_to_another_monitor_keeps_it_inside() {
        let r = |l, t, r, b| Rect {
            left: l,
            top: t,
            right: r,
            bottom: b,
        };
        let (a, b) = (r(0, 0, 1920, 1040), r(1920, 0, 3200, 700));
        assert_eq!(moved(r(100, 50, 900, 650), a, b), r(2020, 50, 2820, 650));
        // 더 작은 화면이면 줄여서 넣는다.
        assert_eq!(moved(r(500, 200, 2420, 1240), a, b), r(1920, 0, 3200, 700));
        let m = [
            lb_os::MonitorArea {
                work: a,
                primary: true,
            },
            lb_os::MonitorArea {
                work: b,
                primary: false,
            },
        ];
        assert_eq!(monitor_of(r(1800, 0, 3000, 500), &m), Some(1));
        assert_eq!(monitor_of(a, &m), Some(0));
    }
}
