//! 말로 조작: 화면의 눈에 보이는 글자(윈도우 글자 인식)로 누르고 읽는다.
//! UI Automation 이름으로 못 찾은 것을 여기서 찾는다. 읽은 글은 답에 한 번 싣고 버린다(저장·기록하지 않는다).
use super::*;

/// 말한 자리("화면 왼쪽에" → 왼쪽).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Spot {
    /// -1 왼쪽, 1 오른쪽, 0 상관없음.
    h: i8,
    /// -1 위, 1 아래, 0 상관없음.
    v: i8,
    center: bool,
}

impl Spot {
    pub(super) fn named(s: &str) -> Option<Spot> {
        let at = |h, v| Spot {
            h,
            v,
            center: false,
        };
        Some(match s {
            "left" => at(-1, 0),
            "right" => at(1, 0),
            "top" => at(0, -1),
            "bottom" => at(0, 1),
            "top-left" => at(-1, -1),
            "top-right" => at(1, -1),
            "bottom-left" => at(-1, 1),
            "bottom-right" => at(1, 1),
            "center" => Spot {
                h: 0,
                v: 0,
                center: true,
            },
            _ => return None,
        })
    }

    /// 창(`area`)에서 그쪽에 있나(반으로 나눠 본다. 가운데는 한가운데 절반).
    pub(super) fn holds(self, r: R, area: R) -> bool {
        let (x, y) = ((r.0 + r.2) / 2, (r.1 + r.3) / 2);
        let side = |want: i8, v: i32, lo: i32, hi: i32| match want {
            -1 => v < (lo + hi) / 2,
            1 => v >= (lo + hi) / 2,
            _ => true,
        };
        let mid = |v: i32, lo: i32, hi: i32| (v - (lo + hi) / 2).abs() <= (hi - lo) / 4;
        if self.center {
            return mid(x, area.0, area.2) && mid(y, area.1, area.3);
        }
        side(self.h, x, area.0, area.2) && side(self.v, y, area.1, area.3)
    }
}

/// 한 덩어리 글(넓게 띄어진 곳에서 나눈 것).
type Phrase = Vec<(String, R)>;

fn hangul(c: Option<char>) -> bool {
    c.is_some_and(|c| ('가'..='힣').contains(&c))
}

/// 두 낱말 사이가 띄어 쓴 자리인가. 윈도우의 한국어 인식은 한 글자씩 따로 주므로 좁으면 붙인다.
fn spaced(a: &(String, R), b: &(String, R)) -> bool {
    let h = (a.1 .3 - a.1 .1).max(b.1 .3 - b.1 .1).max(1);
    !(hangul(a.0.chars().last()) && hangul(b.0.chars().next())) || (b.1 .0 - a.1 .2) * 100 >= h * 25
}

/// 줄을 넓게 띄어진 곳(도구 모음의 칸 사이 등)에서 나눈다.
fn phrases(lines: Vec<Vec<(String, R)>>) -> Vec<Phrase> {
    let mut out: Vec<Phrase> = Vec::new();
    for line in lines {
        let mut now: Phrase = Vec::new();
        for w in line {
            if let Some(p) = now.last() {
                let h = (p.1 .3 - p.1 .1).max(w.1 .3 - w.1 .1).max(1);
                if w.1 .0 - p.1 .2 > h * 6 / 5 || w.1 .0 < p.1 .0 {
                    out.push(std::mem::take(&mut now));
                }
            }
            now.push(w);
        }
        if !now.is_empty() {
            out.push(now);
        }
    }
    out
}

fn joined(p: &[(String, R)]) -> String {
    let mut s = String::new();
    for (i, w) in p.iter().enumerate() {
        if i > 0 && spaced(&p[i - 1], w) {
            s.push(' ');
        }
        s.push_str(&w.0);
    }
    s
}

/// 견줄 때의 모양: 글자와 숫자만, 소문자.
fn key(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect()
}

fn around(a: R, b: R) -> R {
    (a.0.min(b.0), a.1.min(b.1), a.2.max(b.2), a.3.max(b.3))
}

/// 찾은 자리 하나.
#[derive(Debug, Clone, PartialEq, Eq)]
struct Hit {
    /// 그 덩어리 글(사람에게 보일 것).
    name: String,
    /// 맞은 부분의 견줄 모양(다시 찾을 때).
    key: String,
    rect: R,
    /// 3 덩어리 전체, 2 낱말로 떨어져 들어 있음, 1 글 속에 들어 있음, 0 비슷함. 2 이상만 묻지 않고 누른다.
    sure: u8,
}

/// `want`(견줄 모양)가 있는 자리들. 가장 잘 맞는 것만 남긴다.
fn find(all: &[Phrase], want: &str) -> Vec<Hit> {
    let t: Vec<char> = want.chars().collect();
    let mut out: Vec<Hit> = Vec::new();
    if t.is_empty() {
        return out;
    }
    let near = words::jamo(want);
    // 두 글자 이름("설정" ↔ "실정")은 비슷한 것으로 치지 않는다.
    let slack = match near.len() {
        _ if t.len() < 3 => 0,
        0..=4 => 0,
        5..=10 => 1,
        _ => 2,
    };
    for p in all {
        // (글자, 몇 번째 낱말).
        let mut chars: Vec<(char, usize)> = Vec::new();
        for (i, w) in p.iter().enumerate() {
            chars.extend(key(&w.0).chars().map(|c| (c, i)));
        }
        let n = chars.len();
        // 낱말 덩이(띄어 쓴 것)의 첫 글자·끝 글자인가.
        let starts = |i: usize| {
            i == 0 || (chars[i - 1].1 != chars[i].1 && spaced(&p[chars[i].1 - 1], &p[chars[i].1]))
        };
        let ends = |i: usize| i + 1 == n || starts(i + 1);
        let hit = |from: usize, to: usize, sure: u8| {
            let words = &p[chars[from].1..=chars[to].1];
            Hit {
                name: joined(p),
                key: chars[from..=to].iter().map(|c| c.0).collect(),
                rect: words.iter().skip(1).fold(words[0].1, |a, w| around(a, w.1)),
                sure,
            }
        };
        let mut found = false;
        for i in 0..(n + 1).saturating_sub(t.len()) {
            if !chars[i..i + t.len()]
                .iter()
                .map(|c| c.0)
                .eq(t.iter().copied())
            {
                continue;
            }
            let j = i + t.len() - 1;
            let sure = if i == 0 && j + 1 == n {
                3
            } else if starts(i) && ends(j) && n <= t.len() + 6 {
                2
            } else {
                1
            };
            out.push(hit(i, j, sure));
            found = true;
        }
        if found || slack == 0 {
            continue;
        }
        // 한두 글자를 잘못 읽었을 때: 낱말 덩이에 맞춰 비슷한 것.
        let best = (0..n)
            .filter(|i| starts(*i))
            .flat_map(|i| (i..n).filter(|j| ends(*j)).map(move |j| (i, j)))
            .filter(|(i, j)| (j - i + 1).abs_diff(t.len()) <= 1)
            .map(|(i, j)| {
                let s: String = chars[i..=j].iter().map(|c| c.0).collect();
                (words::distance(&words::jamo(&s), &near), i, j)
            })
            .min();
        if let Some((_, i, j)) = best.filter(|b| b.0 <= slack) {
            out.push(hit(i, j, 0));
        }
    }
    let top = out.iter().map(|h| h.sure).max().unwrap_or(0);
    out.retain(|h| h.sure == top);
    out
}

/// 말한 글로 찾는다: 그대로, 없으면 끝의 "버튼" 같은 말을 떼거나 같은 뜻의 이름으로.
fn look_for(all: &[Phrase], say: &str) -> Vec<Hit> {
    let full = key(say);
    let mut hit = find(all, &full);
    if hit.is_empty() {
        for tail in ["버튼", "단추", "메뉴", "링크", "탭", "글자", "글씨"] {
            if let Some(cut) = full.strip_suffix(tail).filter(|c| !c.is_empty()) {
                hit = find(all, cut);
                break;
            }
        }
    }
    if hit.is_empty() {
        for other in words::also_known(say) {
            let other = key(&other);
            if other != full {
                hit = find(all, &other);
                if !hit.is_empty() {
                    break;
                }
            }
        }
    }
    // 뜻이 거꾸로인 것("저장" ↔ "저장 안 함")은 묻지 않고 누르지 않는다.
    for h in &mut hit {
        if words::turned_name(say, &h.name) {
            h.sure = h.sure.min(1);
        }
    }
    hit
}

/// 읽는 방법의 수(`lb_os`의 글자 인식). 앞의 것부터 해 본다.
const PASSES: u8 = 4;

/// 누르기 전에 꼭 묻는 이름인가: 지우기·보내기·결제·끄기 뜻.
pub(super) fn risky(name: &str) -> bool {
    const OFF: [&str; 14] = [
        "끄기",
        "종료",
        "로그아웃",
        "재부팅",
        "다시시작",
        "shutdown",
        "shut down",
        "power off",
        "turn off",
        "sign out",
        "log out",
        "logout",
        "restart",
        "quit",
    ];
    // "삭제된 항목"·"삭제한 메일"은 지우는 단추가 아니라 모아 둔 곳이다.
    let name = name.replace("삭제된", "").replace("삭제한", "");
    let low = name.to_lowercase();
    let tight = words::norm(&name);
    words::weighty(&name)
        || OFF
            .iter()
            .any(|x| low.contains(x) || (!x.is_ascii() && tight.contains(x)))
}

pub(super) const ASK_RISKY: &str =
    "되돌리기 어려운 버튼일 수 있어서 누르지 않았어요. 맞으면 1번이라고 말해 주세요.";
const ASK_ONE: &str = "글자가 꼭 같지는 않아서 누르지 않았어요. 맞으면 1번이라고 말해 주세요.";
const ASK_MANY: &str = "비슷한 것이 여럿이에요. 몇 번째인지 말해 주세요.";
const NOT_FOUND: &str = "그 글자의 버튼이나 링크를 찾지 못했어요.";
const NO_KOREAN: &str = "노트북 윈도우에 한국어 글자 인식 기능이 없어서 화면 글자를 못 읽어요. 설정 > 시간 및 언어 > 언어 및 지역에서 한국어를 추가하고 '광학 문자 인식'을 설치해 주세요.";
const NO_PICTURE: &str = "화면 글자를 읽지 못했어요. 노트북 화면이 켜져 있는지 봐 주세요.";
/// 읽어 줄 글의 길이.
const READ_MAX: usize = 200;

impl Ctx<'_> {
    fn words_on(&self, w: &Win, page: bool, pass: u8) -> Result<Vec<Phrase>, OcrFail> {
        self.os.screen_text(w.id, page, pass).map(phrases)
    }

    /// 말한 글을 화면에서 찾는다. 첫 방법으로 딱 맞는 것(`good`)이 없으면 다른 방법으로 다시 읽는다
    /// (작은 낱말은 한 번에 빠지거나 틀리게 읽힌다). 누르는 기준은 방법마다 같다.
    fn seek(&self, w: &Win, say: &str, good: impl Fn(&Hit) -> bool) -> Result<Vec<Hit>, OcrFail> {
        // 브라우저는 페이지 본문만 읽는다(도구 모음의 것은 이름으로 눌린다. 좁게 읽어야 더 잘 읽힌다).
        let page = self.os.is_browser(&w.exe);
        let mut unsure = Vec::new();
        for pass in 0..PASSES {
            if self.cancelled() {
                break;
            }
            let all = match self.words_on(w, page, pass) {
                Ok(all) => all,
                Err(e) if pass == 0 => return Err(e),
                Err(_) => continue,
            };
            let hit = look_for(&all, say);
            if hit.iter().any(&good) {
                return Ok(hit);
            }
            if unsure.is_empty() {
                unsure = hit;
            }
        }
        Ok(unsure)
    }

    /// 고르게 할 때 그 자리들에 번호표를 띄운다(안 떠도 이름으로 고를 수 있다).
    pub(super) fn number(&self, w: &Win, rects: &[R]) {
        self.os.show_marks(w.id, rects);
    }

    /// 화면 글자에서 찾아 누른다. 못 찾았으면 `Ok(None)`(부른 쪽이 다른 길을 본다).
    /// `other`: 부른 쪽에 다른 길(이름으로 찾은 것)이 있다.
    pub(super) fn click_seen(
        &mut self,
        w: &Win,
        say: &str,
        at: Option<Spot>,
        other: bool,
    ) -> Result<Option<String>, Stop> {
        // 번호표가 글자를 가리지 않게.
        self.os.hide_marks();
        let side = at.and_then(|at| Some((at, self.os.window_rect(w.id)?)));
        let good = |h: &Hit| h.sure >= 2 && side.is_none_or(|(at, area)| at.holds(h.rect, area));
        let mut hit = match self.seek(w, say, good) {
            Ok(hit) => hit,
            Err(OcrFail::Korean) if !other => return fail(&format!("{NOT_FOUND} {NO_KOREAN}")),
            Err(_) => return Ok(None),
        };
        self.on(w)?;
        let mut there = true;
        if let Some((at, area)) = side {
            let side: Vec<Hit> = hit
                .iter()
                .filter(|h| at.holds(h.rect, area))
                .cloned()
                .collect();
            there = !side.is_empty();
            if there {
                hit = side;
            }
        }
        let heavy = risky(say) || hit.iter().any(|h| risky(&h.key));
        match &hit[..] {
            [] => Ok(None),
            [one] if one.sure >= 2 && there && !heavy => {
                self.press_spot(w, &one.name, one.rect).map(Some)
            }
            _ => {
                // 어차피 못 누르는 것은 묻지 않고 까닭을 말한다.
                if let [one] = &hit[..] {
                    self.may_see(w, &one.name)?;
                }
                let msg = match (hit.len(), heavy) {
                    (1, true) => ASK_RISKY,
                    (1, false) => ASK_ONE,
                    _ => ASK_MANY,
                };
                hit.truncate(MAX_CHOICES);
                self.number(w, &hit.iter().map(|h| h.rect).collect::<Vec<_>>());
                let list = hit
                    .into_iter()
                    .map(|h| {
                        let t = Target::Seen(h.name.clone(), h.key, h.rect);
                        (h.name, t)
                    })
                    .collect();
                self.ask(Some(w.id), list, msg)
            }
        }
    }

    /// 번호로 고른 글자를 누른다: 다시 읽어 그 자리에 그대로 있을 때만.
    pub(super) fn press_seen(&mut self, w: &Win, name: &str, want: &str, rect: R) -> Done {
        self.os.hide_marks();
        let page = self.os.is_browser(&w.exe);
        let mut still = None;
        for pass in 0..PASSES {
            let all = match self.words_on(w, page, pass) {
                Ok(all) => all,
                Err(_) if pass == 0 => return fail(NO_PICTURE),
                Err(_) => continue,
            };
            still = find(&all, want)
                .into_iter()
                .find(|h| overlaps(h.rect, rect));
            if still.is_some() {
                break;
            }
        }
        match still {
            Some(h) => self.press_spot(w, name, h.rect),
            None => fail("화면이 바뀌어서 누르지 않았어요. 다시 말해 주세요."),
        }
    }

    /// 마우스를 보이게 옮겨 그 자리를 누른다.
    fn press_spot(&mut self, w: &Win, name: &str, r: R) -> Done {
        if self.hands()?.id != w.id {
            return fail("앞 창이 바뀌어서 누르지 않았어요. 다시 말해 주세요.");
        }
        self.may_see(w, name)?;
        self.on(w)?;
        let (x, y) = ((r.0 + r.2) / 2, (r.1 + r.3) / 2);
        self.glide_to((x, y))?;
        self.on(w)?;
        let before = self.before_press(None, name);
        if !self.os.click_point(w.id, x, y) {
            return fail("누르지 못했어요.");
        }
        self.video_next = false;
        self.moved = Moved::Click;
        if !self.last {
            if self.changed(w, 1_500)? {
                self.site = None;
                self.loading_until = self.os.now_ms() + OPEN_WAIT_MS;
            }
            self.check()?;
        }
        if self.unchanged(w, before)? {
            return ok(flow::NOT_PRESSED);
        }
        ok("눌러 달라고 보냈어요.")
    }

    /// 글자만 보고 누를 때도 실행·지우기 규칙은 같다.
    fn may_see(&self, w: &Win, name: &str) -> Result<(), Stop> {
        let dialog = self.os.class(w.id) == more::DIALOG;
        self.may_name(w.id, &w.exe, dialog, name)?;
        let runs = names_program(name) || opens_file(name);
        if runs && (w.exe == "explorer.exe" || dialog || self.os.is_browser(&w.exe)) {
            return fail(RUNS);
        }
        Ok(())
    }

    /// 맨 앞 창에 보이는 글을 짧게 읽어 준다.
    pub(super) fn read_screen(&mut self) -> Done {
        let w = self.hands()?;
        self.os.hide_marks();
        let all = match self.words_on(&w, self.os.is_browser(&w.exe), 0) {
            Ok(all) => all,
            Err(OcrFail::Korean) => return fail(NO_KOREAN),
            Err(OcrFail::Failed) => return fail(NO_PICTURE),
        };
        self.on(&w)?;
        Ok(brief(&all))
    }
}

/// 읽은 글의 앞부분. 더 있으면 그렇다고 말한다.
fn brief(all: &[Phrase]) -> String {
    let mut out = String::new();
    let mut more = false;
    for p in all {
        let line: String = joined(p)
            .chars()
            .filter(|c| !bad_char(*c))
            .collect::<String>()
            .trim()
            .to_string();
        // 그림을 글자로 잘못 읽은 한 글자짜리는 뺀다.
        if key(&line).chars().count() < 2 {
            continue;
        }
        let used = out.chars().count();
        if used + line.chars().count() > READ_MAX {
            if out.is_empty() {
                out = line.chars().take(READ_MAX).collect();
            }
            more = true;
            break;
        }
        if !out.is_empty() {
            out.push_str(", ");
        }
        out.push_str(&line);
    }
    match (out.is_empty(), more) {
        (true, _) => "읽을 글자를 찾지 못했어요.".into(),
        (false, false) => format!("화면 글: {out}"),
        (false, true) => format!("화면 글: {out} … 더 있어요."),
    }
}

#[cfg(test)]
#[path = "voice_see_tests.rs"]
mod tests;
