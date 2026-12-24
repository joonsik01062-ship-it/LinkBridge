//! '마우스 자가 진단' 결과를 누구나 읽을 수 있는 글로 만든다(순수 로직).

pub const AHNLAB: &str = "AhnLab Safe Transaction";

/// 실행 파일 이름이 원격 입력을 막을 수 있는 금융 보안 프로그램이면 그 제품 이름.
pub fn security_product(exe: &str) -> Option<&'static str> {
    let e = exe.to_ascii_lowercase();
    if ["asdsvc", "astx", "safetx", "stsess"]
        .iter()
        .any(|k| e.starts_with(k))
    {
        Some(AHNLAB)
    } else if e.starts_with("touchennx") {
        Some("TouchEn nxKey")
    } else if e.starts_with("nprotect") || e.starts_with("npkcmsvc") {
        Some("nProtect")
    } else {
        None
    }
}

/// 보안 프로그램이 막을 때의 안내(노트북). 보호를 우회하지 않고 사용자가 끄도록 알린다.
pub fn security_advice(product: &str) -> String {
    format!("{product} 이(가) 원격 입력을 막고 있어요. 쓰지 않을 때는 그 프로그램을 종료/삭제하세요(은행 사이트에서 다시 설치돼요).")
}

/// 창 한 번의 관측.
#[derive(Debug, Clone, Default)]
pub struct Front {
    pub exe: Option<String>,
    pub class: Option<String>,
    /// 창 제목 앞 20자.
    pub title: String,
    pub pid: u32,
    /// 무결성 수준 RID(0x2000 보통, 0x3000 관리자, 0x4000 시스템). `None` = 못 읽음.
    pub integrity: Option<u32>,
    /// 프로세스·토큰을 여는 것이 거부됐는가(시스템·보호 프로세스로 보임).
    pub denied: bool,
    pub minimized: bool,
    pub visible: bool,
    /// LinkBridge 자신의 창인가.
    pub ours: bool,
}

/// 무결성 수준을 쉬운 말로.
pub fn level_name(rid: Option<u32>) -> &'static str {
    match rid {
        Some(r) if r >= 0x4000 => "시스템",
        Some(r) if r >= 0x3000 => "관리자",
        Some(r) if r >= 0x2000 => "보통",
        Some(_) => "낮음",
        None => "접근 거부(시스템·보호 프로세스로 보임)",
    }
}

impl Front {
    /// 우리(`own` 수준)가 보낸 입력을 윈도가 버리는 창인가.
    pub fn blocks(&self, own: Option<u32>) -> bool {
        !self.ours
            && (self.denied
                || self
                    .integrity
                    .is_some_and(|r| r > own.unwrap_or(0x2000).max(0x1000)))
    }

    /// 시스템·보호 프로세스라 관리자 권한으로도 안 풀릴 수 있는가.
    pub fn system_like(&self) -> bool {
        self.denied || self.integrity.is_some_and(|r| r >= 0x4000)
    }

    pub fn security(&self) -> Option<&'static str> {
        self.exe.as_deref().and_then(security_product)
    }

    pub fn name(&self) -> String {
        self.exe
            .clone()
            .unwrap_or_else(|| format!("PID {}", self.pid))
    }

    pub fn describe(&self) -> String {
        format!(
            "{}{} (PID {}) · 종류 {} · 제목 \"{}\" · {}{} · 권한 {}",
            self.name(),
            if self.ours { "(LinkBridge)" } else { "" },
            self.pid,
            self.class.as_deref().unwrap_or("?"),
            self.title,
            if self.minimized {
                "내려감"
            } else {
                "안 내려감"
            },
            if self.visible { "" } else { "·숨김" },
            level_name(self.integrity),
        )
    }
}

/// 막힘에서 벗어나려 한 시도들.
#[derive(Debug, Clone, Default)]
pub struct Escape {
    /// (방법, 그 뒤 커서가 갔는가).
    pub tries: Vec<(&'static str, bool)>,
    pub worked: Option<&'static str>,
}

impl Escape {
    pub fn line(&self) -> String {
        match self.worked {
            Some(w) => format!("풀림: '{w}' ({}번째 시도)", self.tries.len()),
            None => format!(
                "안 풀림(시도: {})",
                self.tries
                    .iter()
                    .map(|t| t.0)
                    .collect::<Vec<_>>()
                    .join(", ")
            ),
        }
    }
}

#[derive(Debug, Clone)]
pub struct Step {
    pub name: &'static str,
    pub ok: bool,
    pub detail: String,
}

#[derive(Debug, Default)]
pub struct Report {
    /// 3초 뒤(모두 내리기 전), 모두 내린 직후, 시험을 마친 뒤의 앞 창.
    pub before: Option<Front>,
    pub minimized: Option<Front>,
    pub after: Option<Front>,
    /// 모두 내린 직후 커서 밑에 있던 창.
    pub under: Option<Front>,
    /// LinkBridge 의 무결성 수준.
    pub own_integrity: Option<u32>,
    /// 실행 중인 금융 보안 프로그램.
    pub security_running: Option<&'static str>,
    /// 시험 중 막혀서 풀어 본 결과.
    pub escape: Option<String>,
    pub desktop: Option<String>,
    pub clip: Option<(i32, i32, i32, i32)>,
    pub screen: (i32, i32, i32, i32),
    pub self_elevated: bool,
    pub steps: Vec<Step>,
    /// 폰 입력이 실패하던 때의 최근 기록(오래된 것부터).
    pub history: Vec<String>,
    /// 그 기록에 관리자 권한 앞 창이 있었는가.
    pub history_elevated: bool,
}

fn front_line(f: &Option<Front>) -> String {
    f.as_ref().map_or("없음".into(), Front::describe)
}

impl Report {
    pub fn all_ok(&self) -> bool {
        !self.steps.is_empty() && self.steps.iter().all(|s| s.ok)
    }

    fn clipped(&self) -> bool {
        self.clip
            .is_some_and(|c| c.2 < self.screen.2 - 4 || c.3 < self.screen.3 - 4)
    }

    /// 입력을 막는 창(있으면): 앞 창을 먼저 본다.
    pub fn blocker(&self) -> Option<&Front> {
        [&self.minimized, &self.after]
            .into_iter()
            .filter_map(|f| f.as_ref())
            .find(|f| f.blocks(self.own_integrity))
    }

    /// (쉬운 말 결론, [관리자 권한으로 다시 시작]을 안내해야 하는가).
    pub fn verdict(&self) -> (String, bool) {
        const ADMIN: &str = "아래 [관리자 권한으로 다시 시작] 버튼을 눌러 보세요.";
        if self.all_ok() {
            if let Some(e) = &self.escape {
                return (
                    format!("처음에는 막혔지만 LinkBridge 가 스스로 풀었어요({e}). 폰에서 다시 해 보세요."),
                    false,
                );
            }
            if self.history_elevated && !self.self_elevated {
                return (
                    format!("이번 시험은 정상이에요. 하지만 폰 입력이 실패한 기록에 '관리자 권한 창'이 있어요. 윈도가 그 창이 앞에 있는 동안 폰의 마우스를 막은 거예요. {ADMIN}"),
                    true,
                );
            }
            return (
                "이번 시험은 정상이에요: 창을 모두 내린 상태에서 마우스가 움직이고 눌렸어요. 폰에서 안 될 때는, 안 되는 바로 그때 이 버튼을 다시 누르고 [복사]해서 보내 주세요.".into(),
                false,
            );
        }
        if self.desktop.as_deref() != Some("Default") {
            return (
                "잠금 화면이나 '이 앱이 변경하도록 허용' 창이 떠 있어서 입력이 들어갈 수 없어요. 잠금을 풀고 다시 눌러 주세요.".into(),
                false,
            );
        }
        if let Some(f) = self.blocker() {
            if let Some(p) = f.security() {
                return (format!("원인: {}", security_advice(p)), false);
            }
            let name = f.name();
            if f.system_like() {
                let hint = self.security_running.map_or(String::new(), |p| {
                    format!(" 지금 실행 중인 {p} 때문일 수도 있어요. 쓰지 않을 때는 그 프로그램을 종료/삭제해 보세요.")
                });
                return (
                    format!("원인: '{name}' 프로그램(시스템·보호 권한 창)이 앞에 있어서 윈도가 폰의 마우스를 막아요. 관리자 권한으로 다시 시작해도 안 풀릴 수 있어요. 터치패드로 바탕화면 빈 곳을 한 번 누르면 풀려요. 계속 그러면 그 프로그램을 끄고, 이 글을 [복사]해서 보내 주세요.{hint}"),
                    !self.self_elevated,
                );
            }
            return (
                format!("원인: 관리자 권한 프로그램 '{name}'이(가) 앞에 남아 있어서 윈도가 폰의 마우스를 막아요. {ADMIN}"),
                !self.self_elevated,
            );
        }
        if self.clipped() {
            return (
                "어떤 프로그램이 마우스를 좁은 곳에 가둬 두었어요. 아래 '가두기 영역'과 앞 창 이름을 [복사]해서 보내 주세요.".into(),
                false,
            );
        }
        let hint = self.security_running.map_or(String::new(), |p| {
            format!(" 참고: {p} 이(가) 실행 중이에요. 원격 입력을 막을 수 있으니 쓰지 않을 때는 종료/삭제한 뒤 다시 해 보세요.")
        });
        (
            format!("원인을 정하지 못했어요. [복사]를 눌러 이 글 전체를 그대로 보내 주세요.{hint}"),
            false,
        )
    }

    pub fn render(&self) -> String {
        let mut s = format!(
            "[마우스 자가 진단]\n결론: {}\n\n시험 결과\n",
            self.verdict().0
        );
        for t in &self.steps {
            s.push_str(&format!(
                "  {} {} - {}\n",
                if t.ok { "됨  " } else { "안 됨" },
                t.name,
                t.detail
            ));
        }
        s.push_str(&format!(
            "\n자세한 정보\n  누른 뒤 3초 앞 창: {}\n  모두 내린 직후 앞 창: {}\n  그때 커서 밑 창: {}\n  시험 뒤 앞 창: {}\n  막힘 풀기: {}\n",
            front_line(&self.before),
            front_line(&self.minimized),
            front_line(&self.under),
            front_line(&self.after),
            self.escape.as_deref().unwrap_or("필요 없었음"),
        ));
        let clip = self.clip.map_or("읽을 수 없음".to_string(), |c| {
            format!("{},{} {}×{}", c.0, c.1, c.2, c.3)
        });
        s.push_str(&format!(
            "  화면(데스크톱) 이름: {}\n  가두기 영역: {clip} (전체 화면 {}×{})\n  LinkBridge 권한: {}\n",
            self.desktop.as_deref().unwrap_or("열 수 없음"),
            self.screen.2,
            self.screen.3,
            level_name(self.own_integrity),
        ));
        s.push_str(&format!(
            "  실행 중인 금융 보안 프로그램: {}\n",
            self.security_running.unwrap_or("찾지 못함")
        ));
        s.push_str("\n폰 입력이 안 됐던 최근 기록\n");
        if self.history.is_empty() {
            s.push_str("  없음\n");
        }
        for h in &self.history {
            s.push_str(&format!("  {h}\n"));
        }
        s
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn report(ok: bool, integrity: Option<u32>) -> Report {
        Report {
            minimized: Some(Front {
                exe: Some("lgutil.exe".into()),
                pid: 7,
                integrity,
                denied: integrity.is_none(),
                visible: true,
                ..Front::default()
            }),
            own_integrity: Some(0x2000),
            desktop: Some("Default".into()),
            clip: Some((0, 0, 1920, 1080)),
            screen: (0, 0, 1920, 1080),
            steps: vec![Step {
                name: "상대 이동",
                ok,
                detail: "x".into(),
            }],
            ..Report::default()
        }
    }

    #[test]
    fn higher_windows_are_named_and_system_is_not_oversold() {
        let (text, admin) = report(false, Some(0x3000)).verdict();
        assert!(
            admin && text.contains("관리자 권한 프로그램 'lgutil.exe'"),
            "{text}"
        );
        for level in [None, Some(0x4000)] {
            let (text, _) = report(false, level).verdict();
            assert!(
                text.contains("안 풀릴 수 있어요") && text.contains("lgutil.exe"),
                "{text}"
            );
        }
        assert!(report(false, None).render().contains("접근 거부"));
    }

    #[test]
    fn security_products_are_named_and_never_worked_around() {
        for exe in ["ASDSvc.exe", "astx.exe", "safetx.exe", "StSess64.exe"] {
            assert_eq!(security_product(exe), Some(AHNLAB), "{exe}");
        }
        assert_eq!(security_product("explorer.exe"), None);
        let mut r = report(false, None);
        r.minimized.as_mut().unwrap().exe = Some("asdsvc.exe".into());
        let (text, admin) = r.verdict();
        assert!(
            !admin && text.contains(AHNLAB) && text.contains("종료/삭제"),
            "{text}"
        );
        let mut r = report(false, Some(0x2000));
        r.security_running = Some(AHNLAB);
        assert!(r.verdict().0.contains(AHNLAB) && r.render().contains(AHNLAB));
    }

    #[test]
    fn same_or_lower_level_and_our_own_window_do_not_block() {
        let f = Front {
            integrity: Some(0x2000),
            ..Front::default()
        };
        assert!(!f.blocks(Some(0x2000)) && !f.blocks(Some(0x3000)));
        assert!(f.blocks(Some(0x1000)));
        let ours = Front {
            denied: true,
            ours: true,
            ..Front::default()
        };
        assert!(!ours.blocks(Some(0x2000)));
    }

    #[test]
    fn passing_run_still_reports_admin_history_and_escape() {
        let mut r = report(true, Some(0x2000));
        assert!(!r.verdict().1 && r.verdict().0.contains("정상"));
        r.history_elevated = true;
        assert!(r.verdict().1);
        r.escape = Some("풀림".into());
        assert!(r.verdict().0.contains("스스로 풀었어요"));
    }

    #[test]
    fn lock_screen_clip_and_unknown() {
        let mut r = report(false, Some(0x2000));
        r.desktop = None;
        assert!(r.verdict().0.contains("잠금"));
        let mut r = report(false, Some(0x2000));
        r.clip = Some((0, 0, 10, 10));
        assert!(r.verdict().0.contains("가둬"));
        assert!(report(false, Some(0x2000))
            .verdict()
            .0
            .contains("정하지 못했"));
        let e = Escape {
            tries: vec![("a", false), ("b", true)],
            worked: Some("b"),
        };
        assert!(e.line().contains("'b'") && Escape::default().line().contains("안 풀림"));
    }
}
