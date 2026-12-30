//! 말로 조작의 손이 덜 가는 일(features `voice_flow`): 확대·천천히 넘기기·문제 화면 저장·파일을 폰으로.
//! 그리고 "됐다"고 말하기 전에 화면을 한 번 더 보는 것(안 눌림·저장 창).
use super::*;
use std::path::PathBuf;

/// 파일을 폰에 보내자고 제안한다. 보낼 수 없는 것이면 까닭을 바로 돌려준다.
pub type SendFile = Box<dyn Fn(&str, &std::path::Path) -> Result<(), String> + Send + Sync>;

const WIN: u16 = 0x5B;
const PLUS: u16 = 0xBB;
/// 계속 넘기기: 한 칸 사이의 쉼, 저절로 멈추는 때.
const STEP_MS: u64 = 600;
pub(super) const SCROLL_MS: u64 = 30_000;
/// 누른 뒤 화면이 바뀌기를 기다리는 시간.
const SEEN_MS: u64 = 1_500;
const SEEN_EVERY_MS: u64 = 250;
/// 저장 뒤 이름을 정하는 창을 기다리는 시간.
const SAVE_MS: u64 = 900;

pub(super) const NOT_PRESSED: &str = "눌렀는데 화면이 그대로예요. 안 눌린 것 같아요.";
pub(super) const NOT_SAVED: &str =
    "아직 저장 안 됐어요. 이름 정하는 창이 떴어요. 노트북에서 이름을 정하고 저장을 눌러 주세요.";

/// 눌러도 화면이 그대로인 것이 보통인 이름.
fn quiet(name: &str) -> bool {
    let n = words::norm(name);
    [
        "복사",
        "copy",
        "저장",
        "save",
        "다운",
        "download",
        "내려받",
        "재생",
        "play",
        "인쇄",
        "print",
    ]
    .iter()
    .any(|w| n.contains(w))
}

impl Ctx<'_> {
    /// 윈도우 '돋보기'. 마우스가 있는 쪽이 커진다. 끄기는 Win+Esc.
    pub(super) fn magnify(&mut self, on: bool) -> Done {
        let key = if on { PLUS } else { ESC };
        if !self.os.chord(&[WIN, key]) {
            return fail("확대하지 못했어요.");
        }
        ok(if on {
            "마우스가 있는 곳을 크게 해 달라고 보냈어요. 끄려면 ‘원래대로’."
        } else {
            "확대를 꺼 달라고 보냈어요."
        })
    }

    /// 천천히 계속 넘긴다. "그만"(취소)·30초·앞 창이 바뀜에 멈춘다.
    pub(super) fn scroll_auto(&mut self, up: bool) -> Done {
        let w = self.hands()?;
        let end = self.os.now_ms() + SCROLL_MS;
        while self.os.now_ms() < end {
            self.on(&w)?;
            self.check()?;
            if !self.os.wheel(Some(w.id), if up { 1 } else { -1 }) {
                return fail("화면을 넘기지 못했어요.");
            }
            self.pause(STEP_MS)?;
        }
        ok("30초가 지나서 넘기기를 멈췄어요.")
    }

    pub(super) fn study_shot(&mut self) -> Done {
        match self.os.study_shot() {
            Some(dir) => Ok(format!("화면을 찍어서 {dir} 폴더에 저장했어요.")),
            None => fail("화면을 찍지 못했어요."),
        }
    }

    /// 탐색기에서 고른 파일을 폰으로. 바로 보내지 않고 이름을 보이고 번호로 확인받는다.
    pub(super) fn send_file(&mut self) -> Done {
        const PICK: &str = "파일 탐색기에서 파일을 한 번 눌러 고른 뒤 다시 말해 주세요.";
        let Some(w) = self.os.front().filter(|w| w.exe == "explorer.exe") else {
            return fail(PICK);
        };
        let files: Vec<PathBuf> = self.os.selected_files(w.id).unwrap_or_default();
        if files.is_empty() {
            return fail(PICK);
        }
        if files.len() > MAX_CHOICES {
            return fail("파일을 너무 많이 골랐어요. 보낼 것 하나만 눌러 주세요.");
        }
        let name = |p: &PathBuf| {
            short(
                &p.file_name()
                    .map_or_else(String::new, |n| n.to_string_lossy().into_owned()),
            )
        };
        let one = files.len() == 1;
        let msg = if one {
            format!(
                "‘{}’을 폰으로 보낼까요? ‘1번’이라고 하면 보내요.",
                name(&files[0])
            )
        } else {
            "고른 파일이 여럿이에요. 보낼 것의 번호를 말해 주세요.".to_string()
        };
        let mut list: Vec<(String, Target)> = files
            .into_iter()
            .map(|p| (format!("보내기: {}", name(&p)), Target::Send(p)))
            .collect();
        if one {
            list.push(("보내지 않기".to_string(), Target::Never));
        }
        self.ask(Some(w.id), list, &msg)
    }

    pub(super) fn send_now(&mut self, path: &std::path::Path) -> Done {
        let Some(send) = self.sender.get() else {
            return fail("이 노트북 앱에서는 파일을 보낼 수 없어요.");
        };
        match send(self.device, path) {
            Ok(()) => ok("폰에 물어보고 있어요. 폰 [도구]의 '받은 파일'에서 [받기]를 눌러야 가요."),
            Err(e) => Err(Stop::Fail(e, Vec::new())),
        }
    }

    /// 누르기 바로 앞의 화면. 눌러도 그대로인 것이 보통인 것·소리가 나는 중이면 보지 않는다.
    pub(super) fn before_press(&self, key: Option<u64>, name: &str) -> Option<u64> {
        if !self.last || quiet(name) || self.os.sound_playing() {
            return None;
        }
        if key.is_some_and(|k| self.os.toggled(k).is_some()) {
            return None;
        }
        self.os.screen_mark()
    }

    /// 화면이 끝까지 점 하나 안 바뀌었고 앞 창도 그대로면 참(확실할 때만).
    pub(super) fn unchanged(&self, w: &Win, before: Option<u64>) -> Result<bool, Stop> {
        let Some(before) = before else {
            return Ok(false);
        };
        let end = self.os.now_ms() + SEEN_MS;
        while self.os.now_ms() < end {
            self.pause(SEEN_EVERY_MS)?;
            if self.os.screen_mark() != Some(before) {
                return Ok(false);
            }
        }
        Ok(self
            .os
            .front()
            .is_some_and(|f| f.id == w.id && f.title == w.title)
            && !self.os.sound_playing())
    }

    /// Ctrl+S 뒤에 이름을 정하는 창이 떴나.
    pub(super) fn asks_name(&self) -> Result<bool, Stop> {
        let os = self.os;
        Ok(self
            .until(SAVE_MS, || {
                let f = os.front()?;
                let dialog = os.class(f.id) == more::DIALOG
                    && (f.title.contains("저장") || f.title.contains("Save"));
                (dialog || f.title.contains("다른 이름으로 저장") || f.title == "이 파일 저장")
                    .then_some(())
            })?
            .is_some())
    }
}
