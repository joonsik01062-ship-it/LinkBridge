//! 말로 조작: 말한 사이트("유튜브")가 이미 열려 있으면 새로 열지 않고 그 탭으로 간다.
//! 뒤 탭의 주소는 윈도우가 알려 주지 않아 탭 제목으로 알아보고, 앞 탭은 주소로도 본다.
use super::*;

/// 탭 제목에 붙는 브라우저의 상태 말.
const STATUS: [&str; 8] = [
    "오디오",
    "audio",
    "음소거",
    "메모리사용량",
    "memoryusage",
    "절전",
    "sleeping",
    "고정",
];

/// 탭 제목이 그 사이트의 것인가. "… - YouTube"처럼 뒤에 붙은 이름이나 제목 전체로만 본다
/// ("유튜브 - 나무위키"는 유튜브가 아니다).
pub(super) fn titled(site: &Site, title: &str) -> bool {
    let mut parts: Vec<String> = title
        .replace([':', '|', '–', '—'], " - ")
        .split(" - ")
        .map(|p| {
            // 안 읽은 수 "(3) YouTube".
            let p = p.trim();
            let p = match p.strip_prefix('(').and_then(|x| x.split_once(") ")) {
                Some((n, rest)) if n.chars().all(|c| c.is_ascii_digit() || c == '+') => rest,
                _ => p,
            };
            words::norm(p)
        })
        .filter(|p| !p.is_empty())
        .collect();
    if let Some(i) = parts
        .iter()
        .skip(1)
        .position(|p| STATUS.iter().any(|s| p.starts_with(s)))
    {
        parts.truncate(i + 1);
    }
    let is = |p: &String| {
        site.names
            .iter()
            // "인터넷"·"브라우저"는 구글을 부르는 말일 뿐 탭 제목이 아니다.
            .filter(|n| !["인터넷", "브라우저"].contains(n))
            .any(|n| {
                let n = words::norm(n);
                *p == n
                    || (n.is_ascii() && (*p == format!("{n}검색") || *p == format!("{n}search")))
            })
    };
    match &parts[..] {
        [one] => is(one),
        [_, rest @ ..] => rest.iter().any(is),
        [] => false,
    }
}

impl Ctx<'_> {
    /// 열려 있는 그 사이트의 탭으로 간다. 없으면 `None`. 여럿이면 `ask`일 때만 번호로 묻고 아니면 첫 것.
    pub(super) fn open_tab_of(
        &mut self,
        site: &'static Site,
        ask: bool,
    ) -> Result<Option<String>, Stop> {
        let name = site.names[0];
        let mut wins = self.os.windows();
        wins.retain(|w| self.os.is_browser(&w.exe));
        wins.sort_by_key(|w| w.minimized);
        wins.truncate(4);
        let is = |me: &Self, win: u64| {
            me.os
                .address(win)
                .and_then(|a| omnibox_url(&a))
                .and_then(|u| words::site_of_url(&u))
                .is_some_and(|s| s.names[0] == name)
        };
        // 앞 창이 이미 그 사이트를 보고 있으면 그대로.
        let front = self.os.front().filter(|f| self.os.is_browser(&f.exe));
        if let Some(w) = front.filter(|f| is(self, f.id)) {
            self.site = Some(site);
            self.target = Some(w);
            return Ok(Some(format!("이미 {name} 화면이에요.")));
        }
        let mut found: Vec<(String, u64, usize, u64)> = Vec::new();
        for (n, w) in wins.iter().enumerate() {
            self.check()?;
            // 탭을 알려 주기 시작하기를 기다리는 것은 첫 창만. 탭 줄이 없는 창마다 0.8초씩 서 있지 않는다.
            let tabs = if n == 0 {
                self.tabs_ready(w.id)?
            } else {
                self.os.tabs(w.id)
            };
            for (i, t) in tabs.iter().enumerate() {
                if titled(site, &t.name) {
                    found.push((t.name.clone(), w.id, i, t.key));
                }
            }
            if !found.is_empty() {
                break; // 앞쪽 창에서 찾았으면 그것으로
            }
        }
        if found.len() > 1 && ask {
            let list = found
                .into_iter()
                .map(|(n, w, i, _)| (n, Target::Tab(w, i as u64)))
                .collect();
            return self.ask(
                None,
                list,
                "그 사이트 탭이 여럿이에요. 몇 번째인지 말해 주세요.",
            );
        }
        if let Some((_, win, _, key)) = found.first().cloned() {
            self.tab_press(win, key)?;
            self.site = Some(site);
            return Ok(Some(format!("열려 있던 {name} 탭으로 갔어요.")));
        }
        // 다른 창의 보이는 탭을 주소로.
        if let Some(w) = wins.iter().find(|w| is(self, w.id)) {
            let id = w.id;
            self.bring(id)?;
            self.lost = false;
            self.site = Some(site);
            return Ok(Some(format!("{name} 창을 앞으로 가져왔어요.")));
        }
        if let Some((id, _)) = self.os.ext_tabs().into_iter().find(|t| titled(site, &t.1)) {
            self.ext_go(id)?;
            self.site = Some(site);
            return Ok(Some(format!("열려 있던 {name} 탭으로 갔어요.")));
        }
        Ok(None)
    }
}
