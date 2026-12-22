//! 글과 명령 실행(규격 2.21, 메시지 0x0D01 CMD_REQ·0x0D02 CMD_STATE): 폰이 친 명령을 노트북이 대신 실행한다.
//!
//! **가장 위험한 기능**이라 겹겹이 막는다. 전부 같은 Wi-Fi 직접 연결로만 오가고(중계 금지, 직접 연결 처리기에만 연결),
//! 허용 스위치는 기본 꺼짐이며 켤 때 위험을 설명하는 확인 창을 거친다.
//!
//! - **자유 명령 + 승인(기본)**: 폰이 보낸 한 줄을 노트북 셸로 실행하되, 매번 노트북 확인 창(명령 전체가 보임) 또는 폰 지문 열쇠 승인을 받아야 한다.
//!   위험해 보이는 패턴(포맷·`rm -r`·`shutdown`·`reg delete` 등)은 승인 창에서 한 번 더 명시적으로 확인해야 한다. **이 목록은 과속방지턱일 뿐 샌드박스가 아니다.**
//! - **안전형**: 셸을 쓰지 않는다. 내장 동작(주소 열기·잠금·소리)과 사용자가 노트북에서 미리 등록한 프로그램만 실행한다. 승인은 묻지 않는다(등록 자체가 승인).
//! - 공통: 요청마다 유일한 번호(중복은 거절), 분당 한도, 한 줄 2000자, 제어문자·방향 조작 문자 거절, 한 번에 하나, 시간 제한(기본 30초, 끝나면 하위 프로세스까지 종료),
//!   출력은 앞 8 KiB만, 관리자 권한으로는 실행하지 않음, 노트북 화면에 실행 중 표시와 감사 기록(시각·기기·명령 해시+앞 80자·결과).
//!
//! OS 일은 [`CmdOs`](실제 구현은 `src-tauri`가 `lb-os`로 만든다), 폰 승인은 [`PhoneApprover`]로 분리해 시험한다.
use crate::link::FrameHandler;
use crate::screen_source::Sink;
use crate::tools_b::{ApprovalAction, Outcome, ToolsService};
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant};

/// 명령 한 줄의 최대 글자 수.
pub const MAX_CMD_CHARS: usize = 2000;
/// 폰에 돌려주는(그리고 화면에 담는) 출력의 상한(바이트).
pub const MAX_OUT_BYTES: usize = 8 * 1024;
pub const DEFAULT_TIMEOUT_SECS: u64 = 30;
pub const MIN_TIMEOUT_SECS: u64 = 3;
pub const MAX_TIMEOUT_SECS: u64 = 120;
/// 실행을 시작하는 요청(자유 명령·안전 동작·등록 명령)의 분당 한도(기기마다).
pub const MAX_RUN_PER_MIN: usize = 6;
/// 목록·취소를 포함한 모든 요청의 분당 한도(기기마다).
pub const MAX_ANY_PER_MIN: usize = 30;
/// 노트북 확인 창을 기다리는 시간. 지나면 거절로 본다.
pub const LAPTOP_APPROVAL_SECS: u64 = 60;
/// 폰 승인 창에 보일 수 있는 명령 길이(폰 승인 상세는 200자까지라, 이보다 긴 명령은 폰 승인으로는 받지 않는다).
pub const PHONE_DETAIL_CHARS: usize = 150;
pub const MAX_REGISTERED: usize = 20;
pub const AUDIT_MAX: usize = 200;
const SEEN_MAX: usize = 2048;
const SEEN_TTL: Duration = Duration::from_secs(3600);
const HEAD_CHARS: usize = 80;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// ───────────────────────── 설정 ─────────────────────────

/// 동작 방식.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Mode {
    /// 자유 명령 + 매번 승인(기본).
    #[default]
    Free,
    /// 안전형: 내장 동작과 등록한 명령만. 셸 없음.
    Safe,
}

/// 자유 명령을 누가 승인하는가.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Via {
    /// 노트북 확인 창에서만.
    Laptop,
    /// 폰 지문 열쇠로만(노트북 앱에서 지문 열쇠 허용이 켜져 있어야 한다).
    Phone,
    /// 둘 중 먼저(기본). 폰 승인을 쓸 수 없으면 노트북 확인 창만.
    #[default]
    Either,
}

/// 윈도에서 쓸 셸.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ShellKind {
    #[default]
    Cmd,
    Powershell,
}

/// 안전형에서 쓰는, 사용자가 노트북에서 미리 등록한 프로그램(셸 없이 프로그램과 인자를 그대로 넘긴다).
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct Registered {
    /// 영문 소문자·숫자·`_-` 1~32자. 폰은 이 번호로만 요청한다.
    pub id: String,
    /// 폰에 보이는 이름(1~40자).
    pub name: String,
    /// 실행 파일 경로 또는 이름(1~260자).
    pub program: String,
    /// 인자(최대 16개, 각 500자까지).
    pub args: Vec<String>,
}

/// 저장되는 설정. **모두 기본 꺼짐/가장 보수적.**
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct CmdConfig {
    pub enabled: bool,
    pub mode: Mode,
    pub via: Via,
    pub shell: ShellKind,
    pub timeout_secs: u64,
    pub registered: Vec<Registered>,
}

impl Default for CmdConfig {
    fn default() -> Self {
        CmdConfig {
            enabled: false,
            mode: Mode::Free,
            via: Via::Either,
            shell: ShellKind::Cmd,
            timeout_secs: DEFAULT_TIMEOUT_SECS,
            registered: Vec::new(),
        }
    }
}

fn bad_char(c: char) -> bool {
    c.is_control()
        || matches!(c, '\u{200B}'..='\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{FEFF}' | '\u{2028}' | '\u{2029}')
}

/// 등록 명령 목록 검사. 올바르면 `Ok`.
pub fn validate_registered(list: &[Registered]) -> Result<(), String> {
    if list.len() > MAX_REGISTERED {
        return Err(format!("등록 명령은 {MAX_REGISTERED}개까지예요."));
    }
    let mut ids = std::collections::HashSet::new();
    for r in list {
        let id_ok = !r.id.is_empty()
            && r.id.len() <= 32
            && r.id
                .bytes()
                .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-');
        if !id_ok {
            return Err("번호는 영문 소문자·숫자·_- 1~32자로 해 주세요.".into());
        }
        if !ids.insert(r.id.clone()) {
            return Err(format!("번호 '{}'가 두 번 나와요.", r.id));
        }
        let n = r.name.chars().count();
        if n == 0 || n > 40 || r.name.chars().any(bad_char) {
            return Err("이름은 1~40자, 보이지 않는 글자 없이 적어 주세요.".into());
        }
        let p = r.program.chars().count();
        if p == 0 || p > 260 || r.program.chars().any(bad_char) || r.program.trim() != r.program {
            return Err("프로그램 경로는 1~260자로 적어 주세요.".into());
        }
        if r.args.len() > 16
            || r.args
                .iter()
                .any(|a| a.chars().count() > 500 || a.chars().any(bad_char))
        {
            return Err("인자는 16개까지, 각각 500자 이하의 보통 글자만 쓸 수 있어요.".into());
        }
    }
    Ok(())
}

// ───────────────────────── 검사 ─────────────────────────

/// 요청 번호: 8~64자의 영문·숫자·`_-`.
pub fn valid_req(s: &str) -> bool {
    (8..=64).contains(&s.len())
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// 자유 명령 글 검사. 이유 코드를 돌려준다(`Ok`면 앞뒤 공백을 뗀 글).
pub fn validate_text(t: &str) -> Result<&str, &'static str> {
    let t = t.trim();
    if t.is_empty() {
        return Err("empty");
    }
    if t.chars().count() > MAX_CMD_CHARS {
        return Err("too_long");
    }
    // 한 줄만: 줄바꿈 뒤에 숨은 둘째 명령이 승인 창에 가려지는 일을 막는다. 탭은 허용.
    if t.chars().any(|c| c == '\n' || c == '\r') {
        return Err("multi_line");
    }
    if t.chars().any(|c| c != '\t' && bad_char(c)) {
        return Err("bad_chars");
    }
    Ok(t)
}

/// 안전형의 "주소 열기"가 받는 주소: http/https만, 2000자까지, 공백·따옴표·제어문자·사용자정보(`user@`) 없음.
pub fn valid_url(u: &str) -> bool {
    let low = u.to_ascii_lowercase();
    let rest = if let Some(r) = low.strip_prefix("https://") {
        r
    } else if let Some(r) = low.strip_prefix("http://") {
        r
    } else {
        return false;
    };
    if u.len() > MAX_CMD_CHARS || rest.is_empty() {
        return false;
    }
    if u.chars()
        .any(|c| c.is_whitespace() || bad_char(c) || "\"'<>`\\^{}|".contains(c))
    {
        return false;
    }
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    !authority.is_empty() && !authority.contains('@') && !authority.starts_with('.')
}

/// 폰 승인 창 끝에 항상 붙이는 안내(위험 표시는 참고용이라는 것).
pub const PHONE_NOTICE: &str = " ※ 위험 표시는 참고용 과속방지턱이에요. 표시가 없어도 안전하다는 뜻이 아니니 전체 명령을 읽고 승인하세요.";

/// 위험 검사 전에 흔한 가리기를 걷어 낸다: 소문자, 따옴표·캐럿(^)·백틱 제거(`"del" /s`, `d^el`, `Rem`ove-Item`), 공백 뭉치기.
pub fn normalize_cmd(text: &str) -> String {
    let stripped: String = text
        .chars()
        .filter(|c| !matches!(c, '"' | '\'' | '^' | '`'))
        .collect();
    stripped
        .to_lowercase()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

/// [`normalize_cmd`]와 같되 백틱을 지우지 않고 구분자(`;`)로 바꾼다: 셸의 명령 치환(`` echo `rm -rf ~` ``)을 별도 명령으로 검사하기 위해서다.
/// (파워셸의 `Rem`ove-Item`처럼 낱말 사이의 백틱은 [`normalize_cmd`] 쪽 검사가 잡는다. 두 형태를 모두 본다.)
fn normalize_cmd_ticks_split(text: &str) -> String {
    let t: String = text
        .chars()
        .filter(|c| !matches!(c, '"' | '\'' | '^'))
        .map(|c| if c == '`' { ';' } else { c })
        .collect();
    t.to_lowercase()
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
}

/// 파이프(`|`, `||` 제외) 뒤에 셸·명령 해석기가 바로 오는가(`... | sh`, `... | powershell`): 받은 글을 그대로 실행하는 모양.
fn pipes_into_interpreter(low: &str) -> bool {
    let b: Vec<char> = low.chars().collect();
    let mut i = 0;
    while i < b.len() {
        if b[i] == '|' {
            if b.get(i + 1) == Some(&'|') {
                i += 2;
                continue;
            }
            let rest: String = b[i + 1..].iter().collect();
            let first = rest
                .trim_start_matches(|c: char| c.is_whitespace() || c == '&' || c == '(')
                .split(|c: char| c.is_whitespace() || ";&|()<>".contains(c))
                .next()
                .unwrap_or("");
            let name = first.rsplit(['/', '\\']).next().unwrap_or(first);
            let name = name.strip_suffix(".exe").unwrap_or(name);
            if matches!(
                name,
                "sh" | "bash" | "zsh" | "dash" | "ksh" | "cmd" | "pwsh" | "powershell"
            ) {
                return true;
            }
        }
        i += 1;
    }
    false
}

/// `>` 뒤 대상이 "지금 폴더의 평범한 파일 이름"인가(`echo hi > memo.txt`). 경로(`\\`·`/`·`~`·`..`)·환경 변수·점으로 시작하는 설정 파일·
/// 실행·설정 확장자(.bat .ps1 .sh .exe .ini .reg …)는 평범하지 않다.
fn plain_local_name(t: &str) -> bool {
    if t.is_empty()
        || t.starts_with('.')
        || t.chars()
            .any(|c| matches!(c, '/' | '\\' | '~' | '$' | '%' | ':' | '*' | '?' | '@'))
    {
        return false;
    }
    const RISKY_EXT: &[&str] = &[
        "bat", "cmd", "ps1", "psm1", "sh", "bash", "exe", "com", "dll", "sys", "scr", "msi", "lnk",
        "vbs", "vbe", "js", "jse", "wsf", "hta", "jar", "reg", "ini", "cfg", "conf", "inf", "py",
        "pl", "rb", "php", "profile", "rc", "dat", "db", "key", "pem", "pfx", "p12", "kdbx", "ppk",
        "sqlite",
    ];
    match t.rsplit_once('.') {
        Some((_, ext)) => !RISKY_EXT.contains(&ext),
        None => true,
    }
}

/// `>`로 파일을 덮어쓰는 모양인가(`>>`·`2>&1`·`>nul`·`>/dev/null`은 제외). 지금 폴더의 평범한 파일 이름(`> memo.txt`)은 위험으로 보지 않는다
/// (폴더는 사용자 홈이고, 이것까지 막으면 `echo hi > file` 같은 흔한 명령이 매번 위험 표시가 된다). 다른 경로·설정·실행 파일로의 덮어쓰기는 잡는다.
fn overwrites_file(low: &str) -> bool {
    let b: Vec<char> = low.chars().collect();
    for (i, &c) in b.iter().enumerate() {
        if c != '>' {
            continue;
        }
        if i > 0 && b[i - 1] == '>' {
            continue;
        }
        if b.get(i + 1).is_some_and(|n| *n == '>' || *n == '&') {
            continue;
        }
        let target: String = b[i + 1..]
            .iter()
            .skip_while(|c| c.is_whitespace())
            .take_while(|c| !c.is_whitespace() && !";&|".contains(**c))
            .collect();
        if target.is_empty()
            || matches!(
                target.as_str(),
                "nul" | "$null" | "/dev/null" | "/dev/stderr" | "/dev/stdout"
            )
            || plain_local_name(&target)
        {
            continue;
        }
        return true;
    }
    false
}

/// 인자를 "글자"로만 다루는 명령: 이 명령 뒤의 같은 줄 조각(`echo format c:`, `git commit -m "fix format"`, `man shutdown`)은 위험 단어를 검사하지 않는다.
/// (`git`은 자기 규칙을 먼저 본다.) 파이프·`&&`·`;` 뒤는 새 명령이라 다시 검사한다.
const DATA_ARG_CMDS: &[&str] = &[
    "echo",
    "type",
    "cat",
    "more",
    "less",
    "head",
    "tail",
    "ls",
    "dir",
    "man",
    "help",
    "where",
    "which",
    "whereis",
    "grep",
    "egrep",
    "fgrep",
    "rg",
    "findstr",
    "write-output",
    "write-host",
    "rem",
    "git",
    "title",
    "printf",
    "ping",
    "tracert",
    "nslookup",
    "get-help",
    "get-command",
];

/// 명령 하나(`t`는 경로·확장자를 뗀 소문자 이름)와 같은 줄의 뒤 조각(`rest`)이 위험한가.
fn danger_token(t: &str, rest: &[&str]) -> Option<&'static str> {
    let flags = |f: &dyn Fn(&str) -> bool| rest.iter().take(8).any(|a| f(a));
    match t {
        "format" | "format-volume" | "diskpart" | "clear-disk" | "cipher" | "bcdedit" | "vssadmin"
        | "fdisk" | "parted" | "wipefs" | "shred" => {
            if t == "cipher" && !flags(&|a| a.starts_with("/w")) {
                return None;
            }
            if t == "vssadmin" && !rest.contains(&"delete") {
                return None;
            }
            Some("디스크·복구 지점을 지우거나 포맷할 수 있어요")
        }
        t2 if t2.starts_with("mkfs") => Some("디스크를 포맷할 수 있어요"),
        "del" | "erase" | "rm" | "remove-item" | "ri" | "unlink" | "rmdir" | "rd"
            if flags(&|a| a.contains('*') || a == "." || a == "/" || a == "~") =>
        {
            Some("여러 파일을 한꺼번에 지울 수 있어요(와일드카드)")
        }
        "del" | "erase" if flags(&|a| matches!(a, "/s" | "/q" | "/f" | "/a")) => {
            Some("파일을 통째로 지울 수 있어요(del /s 등)")
        }
        "find"
            if flags(&|a| a == "-delete" || a == "-exec" || a == "-execdir" || a == "-ok") =>
        {
            Some("찾은 파일을 지우거나 실행할 수 있어요(find -delete/-exec)")
        }
        "git"
            if (rest.first() == Some(&"clean"))
                || (rest.first() == Some(&"reset") && rest.contains(&"--hard"))
                || (rest.first() == Some(&"push")
                    && flags(&|a| a == "--force" || a == "-f" || a.starts_with("--force-"))) =>
        {
            Some("작업 내용을 지우거나 되돌릴 수 없게 바꿀 수 있어요(git clean/reset --hard/push -f)")
        }
        // 이름만 바꾸거나 옮기는 것은 윈도에서 이미 있는 파일을 덮어쓰지 않는다(move는 묻고, ren·Move-Item은 실패). 덮어쓰기를 강제하거나 와일드카드일 때만.
        "mv" | "move" | "move-item" | "mi" | "robocopy"
            if flags(&|a| {
                matches!(
                    a,
                    "/y" | "-f" | "--force" | "-force" | "/mir" | "/purge" | "/move" | "/mov"
                ) || a.contains('*')
            }) =>
        {
            Some("파일을 강제로 덮어쓰며 옮길 수 있어요(mv -f·move /y·robocopy /mir)")
        }
        "schtasks" | "crontab"
            if flags(&|a| {
                matches!(
                    a,
                    "/create" | "/delete" | "/change" | "/run" | "-r" | "-" | "-e"
                )
            }) =>
        {
            Some("예약 작업을 만들거나 지울 수 있어요(schtasks/crontab)")
        }
        // 파일 내용을 통째로 바꾸는 cmdlet. (New-Item·Add-Content는 새로 만들거나 덧붙이기라 위험으로 보지 않는다.)
        "set-content" | "out-file" | "clear-content" | "tee"
            if t != "tee" || !flags(&|a| a == "-a" || a == "--append") =>
        {
            Some("파일을 덮어쓰거나 비울 수 있어요")
        }
        "rd" | "rmdir" if flags(&|a| a == "/s" || a.starts_with("/s")) => {
            Some("폴더를 통째로 지울 수 있어요(rd /s)")
        }
        "rm" if flags(&|a| {
            a == "--recursive"
                || a == "--force"
                || (a.starts_with('-') && !a.starts_with("--") && (a.contains('r') || a.contains('f')))
        }) =>
        {
            Some("파일·폴더를 강제로/통째로 지울 수 있어요(rm -r/-f)")
        }
        "remove-item" | "ri" if flags(&|a| a.starts_with("-r")) => {
            Some("폴더를 통째로 지울 수 있어요(Remove-Item -Recurse)")
        }
        "shutdown" | "reboot" | "halt" | "poweroff" | "stop-computer" | "restart-computer" => {
            Some("컴퓨터를 끄거나 다시 시작할 수 있어요")
        }
        "init" if rest.first().is_some_and(|a| matches!(*a, "0" | "6")) => {
            Some("컴퓨터를 끄거나 다시 시작할 수 있어요")
        }
        "reg"
            if rest
                .first()
                .is_some_and(|a| matches!(*a, "delete" | "import" | "load")) =>
        {
            Some("레지스트리를 지우거나 바꿀 수 있어요")
        }
        "remove-itemproperty" | "remove-item-property" => Some("레지스트리를 지울 수 있어요"),
        "dd" if flags(&|a| a.starts_with("of=")) => Some("디스크에 직접 쓸 수 있어요(dd)"),
        "sudo" | "su" | "doas" | "runas" | "pkexec" => Some("관리자 권한을 얻으려는 시도예요"),
        "takeown" | "icacls" | "chmod" | "chown" | "attrib"
            if flags(&|a| matches!(a, "/r" | "-r" | "/t" | "-recurse" | "/grant" | "777")) =>
        {
            Some("파일 권한·소유자를 대량으로 바꿀 수 있어요")
        }
        // `net user`·`net localgroup`만 쓰면 목록 보기다. 이름·옵션이 붙으면 계정을 바꾼다. `net stop`은 서비스를 멈춘다.
        "net"
            if (rest.first() == Some(&"stop"))
                || (rest
                    .first()
                    .is_some_and(|a| matches!(*a, "user" | "localgroup"))
                    && rest.len() >= 2) =>
        {
            Some("계정을 바꾸거나 서비스를 멈출 수 있어요")
        }
        "sc" if rest
            .first()
            .is_some_and(|a| matches!(*a, "delete" | "stop" | "config")) =>
        {
            Some("서비스를 지우거나 멈출 수 있어요")
        }
        "taskkill" | "pkill" | "killall"
            if flags(&|a| matches!(a, "/f" | "-9" | "-kill" | "-f")) =>
        {
            Some("프로그램을 강제로 끝낼 수 있어요")
        }
        "wmic" if rest.iter().any(|a| matches!(*a, "delete" | "call")) => {
            Some("시스템 개체를 지우거나 호출할 수 있어요")
        }
        "invoke-expression" | "iex" => Some("글을 그대로 실행해요(Invoke-Expression)"),
        "powershell" | "pwsh" if flags(&|a| matches!(a, "-enc" | "-encodedcommand" | "-e")) => {
            Some("인코딩된 명령은 내용을 알 수 없어요")
        }
        _ => None,
    }
}

/// 위험해 보이는 명령인가. **과속방지턱일 뿐 샌드박스가 아니다**: 변형·간접 실행(스크립트 파일, 환경 변수, 인코딩된 명령)은 못 막는다.
/// 걸리면 이유를 돌려주고, 승인 창에서 한 번 더 명시적으로 확인해야 한다.
///
/// 줄을 `; & | ( ) { }`로 조각(명령)으로 나눠 조각마다 앞에서부터 본다. `echo`·`git`·`man` 같은 "글자만 다루는" 명령([`DATA_ARG_CMDS`])을 만나면
/// 그 조각의 나머지는 검사하지 않는다(`echo format`, `git commit -m "fix format"` 같은 오탐 방지).
pub fn danger_reason(text: &str) -> Option<&'static str> {
    let low = normalize_cmd(text);
    let base = |t: &str| -> String {
        let name = t.rsplit(['/', '\\']).next().unwrap_or(t);
        name.strip_suffix(".exe")
            .or(name.strip_suffix(".com"))
            .or(name.strip_suffix(".cmd"))
            .unwrap_or(name)
            .to_string()
    };
    let ticks = normalize_cmd_ticks_split(text);
    for form in [low.as_str(), ticks.as_str()] {
        for seg in form.split(|c: char| ";&|(){}".contains(c)) {
            let toks: Vec<&str> = seg
                .split(|c: char| c.is_whitespace() || "<>`\"'".contains(c))
                .filter(|t| !t.is_empty())
                .collect();
            for (i, raw) in toks.iter().enumerate() {
                let t = base(raw);
                if let Some(r) = danger_token(&t, &toks[i + 1..]) {
                    return Some(r);
                }
                if DATA_ARG_CMDS.contains(&t.as_str()) {
                    break;
                }
            }
        }
    }
    if pipes_into_interpreter(&low) {
        return Some("받은 글을 셸·명령 창에 그대로 흘려 넣어 실행해요");
    }
    // 내려받아 바로 실행하는 모양: `curl ... | sh`, `iwr ... | iex`
    let compact: String = low.split_whitespace().collect::<Vec<_>>().join(" ");
    if (compact.contains("curl")
        || compact.contains("wget")
        || compact.contains("iwr")
        || compact.contains("invoke-webrequest")
        || compact.contains("downloadstring"))
        && (compact.contains("| sh")
            || compact.contains("| bash")
            || compact.contains("|sh")
            || compact.contains("|bash")
            || compact.contains("| iex")
            || compact.contains("|iex")
            || compact.contains("downloadstring"))
    {
        return Some("내려받은 것을 바로 실행해요");
    }
    if overwrites_file(&low) {
        return Some("파일을 덮어쓸 수 있어요(> 리디렉션)");
    }
    if compact.contains(":(){") {
        return Some("프로세스를 무한히 만드는 모양이에요");
    }
    if compact.contains("> /dev/sd")
        || compact.contains(">/dev/sd")
        || compact.contains("> /dev/nvme")
    {
        return Some("디스크에 직접 쓸 수 있어요");
    }
    None
}

/// 출력 바이트를 화면·폰에 낼 글로 바꾼다: UTF-8(깨진 곳은 대체 문자), 잘린 끝의 반쪽 글자 제거, 제어문자·방향 조작 문자는 공백(줄바꿈·탭은 유지).
pub fn clean_output(b: &[u8], truncated: bool) -> String {
    let mut s = String::from_utf8_lossy(b).into_owned();
    if truncated {
        while s.ends_with('\u{FFFD}') {
            s.pop();
        }
    }
    s.chars()
        .map(|c| {
            if c == '\n' || c == '\t' {
                c
            } else if c == '\r' {
                '\u{0}'
            } else if bad_char(c) {
                ' '
            } else {
                c
            }
        })
        .filter(|&c| c != '\u{0}')
        .collect()
}

fn hash16(text: &str) -> String {
    let d = Sha256::digest(text.as_bytes());
    d[..8].iter().map(|b| format!("{b:02x}")).collect()
}

fn head80(text: &str) -> String {
    text.chars()
        .take(HEAD_CHARS)
        .map(|c| if bad_char(c) { ' ' } else { c })
        .collect()
}

// ───────────────────────── 바깥 세계 ─────────────────────────

/// 한 번의 실행 계획.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RunPlan {
    /// 플랫폼 셸로 한 줄(자유 명령).
    Shell {
        text: String,
        shell: ShellKind,
        timeout: Duration,
    },
    /// 셸 없이 프로그램과 인자(안전형 등록 명령).
    Program {
        program: String,
        args: Vec<String>,
        timeout: Duration,
    },
}

/// 실행 결과(출력은 이미 상한으로 잘려 있다).
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct RunOut {
    pub exit: Option<i32>,
    pub out: Vec<u8>,
    pub truncated: bool,
    pub timed_out: bool,
    pub cancelled: bool,
    /// 창을 띄우고 계속 도는 프로그램이라 끝을 기다리지 않고 넘어갔다(종료 코드 없음).
    pub launched: bool,
    /// 시작하지 못한 이유 코드(`elevated`·`spawn…`).
    pub error: Option<String>,
}

/// 안전형 소리 동작.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Volume {
    Up,
    Down,
    Mute,
}

/// 운영체제 쪽 일. 실제 구현은 `src-tauri`(`lb-os`).
pub trait CmdOs: Send + Sync {
    /// 이 노트북이 플랫폼 셸 실행을 지원하는가(자유 명령 광고 여부).
    fn shell_supported(&self) -> bool {
        true
    }
    /// 계획을 실행하고 끝날 때까지 기다린다. `cancel`이 참이 되면 끝낸다.
    fn run(&self, plan: &RunPlan, cancel: &AtomicBool) -> RunOut;
    /// [`QUICK`] 목록을 쓸 수 있는 노트북인가(윈도). 시험용 가짜는 기본 참.
    fn quick_supported(&self) -> bool {
        true
    }
    fn open_url(&self, url: &str) -> bool;
    fn lock_screen(&self) -> bool;
    fn volume(&self, v: Volume) -> bool;
    fn wall_ms(&self) -> u64;
    /// 기기 번호 → 화면에 보일 이름.
    fn device_name(&self, id: &str) -> String;
    /// 저장된 감사 기록 줄(오래된 것 먼저).
    fn audit_load(&self) -> Vec<String> {
        Vec::new()
    }
    fn audit_append(&self, _line: &str) {}
    fn audit_clear(&self) {}
}

/// 폰의 [빠른 실행]에 보이는, 노트북에 미리 정해 둔 동작(폰은 번호만 보내고 프로그램·인자를 바꿀 수 없다).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum QuickAct {
    /// 프로그램과 고정 인자(셸 없음).
    Program(&'static str, &'static [&'static str]),
    /// 기본 브라우저로 열 고정 주소.
    Url(&'static str),
}

/// 빠른 실행 목록(번호, 폰에 보일 이름, 동작). **윈도 노트북용**이다. 고정된 안전한 동작(프로그램 열기·사이트 열기·내 IP 보기)만 있고 승인 없이 실행된다.
pub const QUICK: &[(&str, &str, QuickAct)] = &[
    ("notepad", "메모장", QuickAct::Program("notepad", &[])),
    ("calc", "계산기", QuickAct::Program("calc", &[])),
    ("explorer", "탐색기", QuickAct::Program("explorer", &[])),
    (
        "downloads",
        "다운로드 폴더",
        QuickAct::Program("explorer", &["shell:Downloads"]),
    ),
    ("paint", "그림판", QuickAct::Program("mspaint", &[])),
    (
        "snip",
        "화면 캡처(캡처 도구)",
        QuickAct::Program("explorer", &["ms-screenclip:"]),
    ),
    (
        "desktop",
        "바탕화면 보기",
        QuickAct::Program(
            "explorer",
            &["shell:::{3080F90D-D7AD-11D9-BD98-0000595050DC}"],
        ),
    ),
    ("taskmgr", "작업 관리자", QuickAct::Program("taskmgr", &[])),
    (
        "settings",
        "Windows 설정",
        QuickAct::Program("explorer", &["ms-settings:"]),
    ),
    ("ip", "내 IP 보기", QuickAct::Program("ipconfig", &[])),
    (
        "naver",
        "네이버 열기",
        QuickAct::Url("https://www.naver.com"),
    ),
    (
        "google",
        "구글 열기",
        QuickAct::Url("https://www.google.com"),
    ),
    (
        "youtube",
        "유튜브 열기",
        QuickAct::Url("https://www.youtube.com"),
    ),
];

/// 빠른 실행 번호로 동작을 찾는다.
pub fn quick_find(id: &str) -> Option<&'static (&'static str, &'static str, QuickAct)> {
    QUICK.iter().find(|q| q.0 == id)
}

/// 끝난 명령의 결과를 쉬운 말로 풀어 준다(종료 코드·출력 유무·시간 초과 이유). 성공(종료 코드 0)이면 `None`.
pub fn explain_result(
    exit: Option<i32>,
    timed_out: bool,
    cancelled: bool,
    launched: bool,
    out_empty: bool,
    timeout_secs: u64,
) -> Option<String> {
    if launched {
        return Some("프로그램을 띄웠어요. 2초 넘게 아무 출력 없이 도는 프로그램은 창을 연 것으로 보고 기다리지 않아요(끝났는지는 알 수 없어요).".into());
    }
    if timed_out {
        return Some(format!(
            "{timeout_secs}초 안에 끝나지 않아 멈췄어요. 계속 도는 명령이면 시간 제한을 늘리거나, 창이 뜨는 프로그램이면 앞에 'start ' 를 붙여 보세요."
        ));
    }
    if cancelled {
        return Some("멈춰서 끝냈어요.".into());
    }
    match exit {
        Some(0) => None,
        // cmd: 명령을 찾지 못함(9009), sh: 127, 실행 권한 없음 126
        Some(9009) | Some(127) => Some(format!(
            "명령이나 프로그램을 찾지 못했어요(종료 코드 {}). 이름의 철자와 PATH를 확인하세요. 내장 명령은 cmd(기본)에서, PowerShell 전용 명령은 노트북 설정을 PowerShell로 바꿔야 해요.",
            exit.unwrap_or(0)
        )),
        Some(126) | Some(5) => Some(format!(
            "실행 권한이 없어요(종료 코드 {}). 관리자 권한이 필요한 명령은 실행할 수 없어요.",
            exit.unwrap_or(0)
        )),
        Some(c) => Some(if out_empty {
            format!("오류로 끝났어요(종료 코드 {c}). 출력이 없어 이유를 알 수 없어요. 명령의 철자와 인자를 확인하세요.")
        } else {
            format!("오류로 끝났어요(종료 코드 {c}). 아래 출력에 이유가 있을 수 있어요.")
        }),
        None => Some("종료 코드를 알 수 없이 끝났어요(프로그램이 강제로 닫혔을 수 있어요).".into()),
    }
}

/// 폰에 보이는 "승인 기다리는 중" 안내(어디서 무엇을 눌러야 하는지, 창이 숨어 있을 때 어떻게 하는지).
pub fn approval_message(via: Via, danger: bool) -> String {
    let who = match via {
        Via::Laptop => "노트북 화면의 확인 창에서 [실행]을 눌러 주세요",
        Via::Phone => "이 폰의 지문 승인 창에서 승인해 주세요",
        Via::Either => {
            "노트북 화면의 확인 창에서 [실행]을 누르거나 이 폰의 지문 승인 창에서 승인해 주세요"
        }
    };
    let extra = if danger {
        " 위험해 보이는 명령이라 노트북 확인 창에서 위험 확인 칸도 체크해야 해요."
    } else {
        ""
    };
    format!(
        "{who}({LAPTOP_APPROVAL_SECS}초 안에).{extra} 노트북 앱 창이 숨어 있거나 최소화돼 있으면 자동으로 앞으로 나와요. 안 보이면 작업표시줄·트레이의 LinkBridge를 눌러 주세요."
    )
}

/// 시작하지 못한 이유(`spawn: NotFound` 같은 코드)를 쉬운 말로.
pub fn explain_spawn(code: &str) -> String {
    let kind = code.strip_prefix("spawn: ").unwrap_or(code);
    let why = match kind {
        "NotFound" => "프로그램을 찾을 수 없어요(이름 철자·PATH 확인)",
        "PermissionDenied" => "실행 권한이 없어요",
        "InvalidInput" | "InvalidData" => "프로그램 이름이나 인자가 올바르지 않아요",
        _ => "프로그램을 시작하지 못했어요",
    };
    format!("{why} [{kind}]")
}

/// 노트북 화면 쪽 일.
pub trait CmdUi: Send + Sync {
    /// 확인 창을 보여 주려고 앱 창을 앞으로 가져온다.
    fn attention(&self);
}

/// 폰 지문 승인 요청 창구([`ToolsService`]가 구현).
pub trait PhoneApprover: Send + Sync {
    /// 폰에 승인 요청을 보낸다. `done`은 정확히 한 번 불린다. 요청을 보내지 못하면 `Err((이유, done))`.
    #[allow(clippy::type_complexity)]
    fn request(
        &self,
        device: &str,
        detail: &str,
        done: Box<dyn FnOnce(Outcome) + Send>,
    ) -> Result<String, (Outcome, Box<dyn FnOnce(Outcome) + Send>)>;
    fn cancel(&self, id: &str);
}

impl PhoneApprover for ToolsService {
    #[allow(clippy::type_complexity)]
    fn request(
        &self,
        device: &str,
        detail: &str,
        done: Box<dyn FnOnce(Outcome) + Send>,
    ) -> Result<String, (Outcome, Box<dyn FnOnce(Outcome) + Send>)> {
        self.request_phone(device, ApprovalAction::Cmd, detail, done)
    }
    fn cancel(&self, id: &str) {
        self.cancel_approval(id);
    }
}

// ───────────────────────── 서비스 ─────────────────────────

/// 감사 기록 한 줄.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct AuditEntry {
    pub at_ms: u64,
    pub device: String,
    /// `free`·`safe:<동작>`·`reg:<번호>`.
    pub kind: String,
    /// 명령 전체의 SHA-256 앞 8바이트(16자리 16진수).
    pub hash: String,
    /// 명령 앞 80자(제어문자는 공백).
    pub head: String,
    /// 결과 한 줄(`exit 0`·`시간 초과`·`거절: …`).
    pub result: String,
}

struct Job {
    req: String,
    device: String,
    kind: String,
    text: String,
    plan: Option<RunPlan>,
    /// 안전형 내장 동작(셸 없음).
    safe: Option<SafeAct>,
}

#[derive(Clone, Debug)]
enum SafeAct {
    OpenUrl(String),
    Lock,
    Volume(Volume),
}

struct Pending {
    job: Job,
    created: Instant,
    danger: Option<&'static str>,
    via: Via,
    laptop_ok: bool,
    phone_ok: bool,
    /// 폰 승인을 더 기다릴 수 없다(보내지 못함·만료·취소).
    phone_dead: bool,
    phone_id: Option<String>,
    wants_phone: bool,
}

impl Pending {
    fn satisfied(&self) -> bool {
        if self.danger.is_some() {
            // 위험 패턴: 노트북 확인 창(위험 확인 체크 포함)은 언제나 필요하다. 폰 전용 모드면 폰 승인도 함께.
            self.laptop_ok && (self.via != Via::Phone || self.phone_ok)
        } else {
            match self.via {
                Via::Laptop => self.laptop_ok,
                Via::Phone => self.phone_ok,
                Via::Either => self.laptop_ok || self.phone_ok,
            }
        }
    }

    /// 이 요청이 폰 승인 없이는 절대 끝날 수 없는데 폰 승인이 죽었는가.
    fn phone_required_but_dead(&self) -> bool {
        self.phone_dead && self.via == Via::Phone
    }
}

struct Running {
    req: String,
    device: String,
    head: String,
    hash: String,
    since: Instant,
    cancel: Arc<AtomicBool>,
}

struct Inner {
    cfg: CmdConfig,
    seen: VecDeque<(String, Instant)>,
    any_rate: HashMap<String, VecDeque<Instant>>,
    run_rate: HashMap<String, VecDeque<Instant>>,
    pending: Option<Pending>,
    running: Option<Running>,
    audit: VecDeque<AuditEntry>,
    /// 마지막 실행 결과 요약(화면 표시용, 명령 내용 없음).
    last: Option<String>,
}

pub struct CmdService {
    os: Arc<dyn CmdOs>,
    sink: Arc<dyn Sink>,
    ui: Arc<dyn CmdUi>,
    phone: Arc<dyn PhoneApprover>,
    inner: Mutex<Inner>,
    weak: Weak<CmdService>,
    /// 시험용: 실행을 별도 스레드가 아니라 호출한 스레드에서 한다.
    inline: bool,
}

/// 화면용 보기.
#[derive(Clone, Debug, Serialize)]
pub struct PendingView {
    pub req: String,
    pub device: String,
    pub text: String,
    pub danger: Option<String>,
    /// "free" | "safe:open_url" | "safe:lock" … (확인 창 제목용).
    pub kind: String,
    pub secs_left: u64,
    pub via: Via,
    pub phone_waiting: bool,
}

#[derive(Clone, Debug, Serialize)]
pub struct RunningView {
    pub device: String,
    pub head: String,
    pub hash: String,
    pub secs: u64,
}

#[derive(Clone, Debug, Serialize)]
pub struct CmdView {
    pub enabled: bool,
    pub mode: Mode,
    pub via: Via,
    pub shell: ShellKind,
    pub timeout_secs: u64,
    pub registered: Vec<Registered>,
    pub shell_supported: bool,
    pub pending: Option<PendingView>,
    pub running: Option<RunningView>,
    pub last: Option<String>,
    /// 새것 먼저.
    pub audit: Vec<AuditEntry>,
    pub max_chars: usize,
}

impl CmdService {
    pub fn new(
        os: Arc<dyn CmdOs>,
        sink: Arc<dyn Sink>,
        ui: Arc<dyn CmdUi>,
        phone: Arc<dyn PhoneApprover>,
        cfg: CmdConfig,
    ) -> Arc<CmdService> {
        Self::build(os, sink, ui, phone, cfg, false)
    }

    fn build(
        os: Arc<dyn CmdOs>,
        sink: Arc<dyn Sink>,
        ui: Arc<dyn CmdUi>,
        phone: Arc<dyn PhoneApprover>,
        mut cfg: CmdConfig,
        inline: bool,
    ) -> Arc<CmdService> {
        cfg.timeout_secs = cfg.timeout_secs.clamp(MIN_TIMEOUT_SECS, MAX_TIMEOUT_SECS);
        if validate_registered(&cfg.registered).is_err() {
            cfg.registered.clear(); // 망가진 설정 파일은 안전한 쪽(등록 없음)으로
        }
        let audit: VecDeque<AuditEntry> = os
            .audit_load()
            .iter()
            .filter_map(|l| serde_json::from_str::<AuditEntry>(l).ok())
            .collect();
        let mut audit = audit;
        while audit.len() > AUDIT_MAX {
            audit.pop_front();
        }
        Arc::new_cyclic(|w| CmdService {
            os,
            sink,
            ui,
            phone,
            inner: Mutex::new(Inner {
                cfg,
                seen: VecDeque::new(),
                any_rate: HashMap::new(),
                run_rate: HashMap::new(),
                pending: None,
                running: None,
                audit,
                last: None,
            }),
            weak: w.clone(),
            inline,
        })
    }

    #[cfg(test)]
    pub(crate) fn new_inline(
        os: Arc<dyn CmdOs>,
        sink: Arc<dyn Sink>,
        ui: Arc<dyn CmdUi>,
        phone: Arc<dyn PhoneApprover>,
        cfg: CmdConfig,
    ) -> Arc<CmdService> {
        Self::build(os, sink, ui, phone, cfg, true)
    }

    pub fn config(&self) -> CmdConfig {
        lock(&self.inner).cfg.clone()
    }

    pub fn enabled(&self) -> bool {
        lock(&self.inner).cfg.enabled
    }

    fn send(&self, device: &str, body: Value) {
        self.sink.send_ctl(
            device,
            MsgType::CmdState,
            Message::Other(MsgType::CmdState, body),
        );
    }

    fn reply_err(&self, device: &str, req: Value, code: &str, msg: &str) {
        self.send(
            device,
            json!({"req": req, "status": "error", "error": code, "message": msg}),
        );
    }

    // ───── 설정 바꾸기 ─────

    /// 켜고 끈다. 끄면 대기 중인 승인은 거절하고 실행 중인 명령은 멈춘다.
    pub fn set_enabled(&self, on: bool) {
        lock(&self.inner).cfg.enabled = on;
        if !on {
            self.abort_all("허용을 꺼서");
        }
    }

    /// 방식을 바꾼다. 바꾸면 기다리던 승인은 거절한다(실행 중인 것은 그대로 끝까지).
    pub fn set_mode(&self, m: Mode) {
        let changed = {
            let mut g = lock(&self.inner);
            let c = g.cfg.mode != m;
            g.cfg.mode = m;
            c
        };
        if changed {
            self.deny_pending("방식이 바뀌어서", "mode_changed");
        }
    }

    pub fn set_via(&self, v: Via) {
        lock(&self.inner).cfg.via = v;
    }

    pub fn set_shell(&self, s: ShellKind) {
        lock(&self.inner).cfg.shell = s;
    }

    pub fn set_timeout(&self, secs: u64) {
        lock(&self.inner).cfg.timeout_secs = secs.clamp(MIN_TIMEOUT_SECS, MAX_TIMEOUT_SECS);
    }

    /// 등록 명령 목록을 통째로 바꾼다. 올바르지 않으면 바꾸지 않는다.
    pub fn set_registered(&self, list: Vec<Registered>) -> Result<(), String> {
        validate_registered(&list)?;
        lock(&self.inner).cfg.registered = list;
        Ok(())
    }

    /// 실행 중인 명령을 멈추고 대기 중인 승인을 거절한다(노트북 화면의 [멈추기]).
    pub fn stop_all(&self) {
        self.abort_all("노트북에서 멈춰서");
    }

    fn abort_all(&self, why: &str) {
        self.deny_pending(why, "cancelled");
        if let Some(r) = lock(&self.inner).running.as_ref() {
            r.cancel.store(true, Ordering::SeqCst);
        }
    }

    pub fn clear_audit(&self) {
        lock(&self.inner).audit.clear();
        self.os.audit_clear();
    }

    // ───── 화면 ─────

    pub fn view(&self) -> CmdView {
        let g = lock(&self.inner);
        let now = Instant::now();
        CmdView {
            enabled: g.cfg.enabled,
            mode: g.cfg.mode,
            via: g.cfg.via,
            shell: g.cfg.shell,
            timeout_secs: g.cfg.timeout_secs,
            registered: g.cfg.registered.clone(),
            shell_supported: self.os.shell_supported(),
            pending: g.pending.as_ref().map(|p| PendingView {
                req: p.job.req.clone(),
                device: self.os.device_name(&p.job.device),
                text: p.job.text.clone(),
                danger: p.danger.map(str::to_string),
                kind: p.job.kind.clone(),
                secs_left: LAPTOP_APPROVAL_SECS
                    .saturating_sub(now.saturating_duration_since(p.created).as_secs()),
                via: p.via,
                phone_waiting: p.phone_id.is_some() && !p.phone_dead && !p.phone_ok,
            }),
            running: g.running.as_ref().map(|r| RunningView {
                device: self.os.device_name(&r.device),
                head: r.head.clone(),
                hash: r.hash.clone(),
                secs: now.saturating_duration_since(r.since).as_secs(),
            }),
            last: g.last.clone(),
            audit: g.audit.iter().rev().take(100).cloned().collect(),
            max_chars: MAX_CMD_CHARS,
        }
    }

    // ───── 요청 받기 ─────

    /// 폰의 CMD_REQ 하나를 처리한다. 오래 걸리는 일(승인 기다림·실행)은 이 함수를 막지 않는다.
    pub fn handle(self: &Arc<Self>, device: &str, v: &Value) {
        let req_s = v.get("req").and_then(Value::as_str).unwrap_or("");
        if !valid_req(req_s) {
            self.reply_err(
                device,
                Value::Null,
                "bad_request",
                "요청 번호가 올바르지 않아요.",
            );
            return;
        }
        let req = req_s.to_string();
        let rq = json!(req);
        let kind = v.get("kind").and_then(Value::as_str).unwrap_or("");
        let now = Instant::now();
        // 허용 확인 → 한도 → 중복 순. 꺼져 있으면 아무 내용도 알려 주지 않는다(꺼짐만).
        {
            let mut g = lock(&self.inner);
            if !g.cfg.enabled {
                drop(g);
                self.reply_err(
                    device,
                    rq,
                    "disabled",
                    "노트북에서 '글과 명령 실행'을 켜지 않았어요.",
                );
                return;
            }
            let runs = matches!(kind, "run" | "safe");
            let dev = device.to_string();
            if !Self::take_slot(
                g.any_rate.entry(dev.clone()).or_default(),
                now,
                MAX_ANY_PER_MIN,
            ) || (runs
                && !Self::take_slot(g.run_rate.entry(dev).or_default(), now, MAX_RUN_PER_MIN))
            {
                drop(g);
                self.reply_err(
                    device,
                    rq,
                    "rate_limited",
                    "요청이 너무 잦아요. 잠시 뒤에 다시 해 주세요.",
                );
                return;
            }
            g.seen
                .retain(|(_, t)| now.saturating_duration_since(*t) < SEEN_TTL);
            let key = format!("{device}/{req}");
            if g.seen.iter().any(|(k, _)| *k == key) {
                drop(g);
                self.reply_err(
                    device,
                    rq,
                    "replay",
                    "이미 받은 요청 번호예요. 다시 보내지 않았어요.",
                );
                return;
            }
            if g.seen.len() >= SEEN_MAX {
                g.seen.pop_front();
            }
            g.seen.push_back((key, now));
        }
        match kind {
            "list" | "status" => self.reply_list(device, &rq),
            "cancel" => self.handle_cancel(device, &rq, v),
            "run" => self.handle_run(device, req, v),
            "safe" => self.handle_safe(device, req, v),
            _ => self.reply_err(device, rq, "bad_request", "알 수 없는 요청이에요."),
        }
    }

    /// 1분 안의 횟수가 한도 안이면 이번 것을 기록하고 `true`.
    fn take_slot(q: &mut VecDeque<Instant>, now: Instant, max: usize) -> bool {
        while q
            .front()
            .is_some_and(|t| now.saturating_duration_since(*t) >= Duration::from_secs(60))
        {
            q.pop_front();
        }
        if q.len() >= max {
            return false;
        }
        q.push_back(now);
        true
    }

    fn reply_list(&self, device: &str, rq: &Value) {
        let g = lock(&self.inner);
        let body = json!({
            "req": rq, "status": "list",
            "mode": match g.cfg.mode { Mode::Free => "free", Mode::Safe => "safe" },
            "via": match g.cfg.via { Via::Laptop => "laptop", Via::Phone => "phone", Via::Either => "either" },
            "max_chars": MAX_CMD_CHARS, "timeout_s": g.cfg.timeout_secs,
            "shell": self.os.shell_supported(),
            "busy": g.pending.is_some() || g.running.is_some(),
            "registered": g.cfg.registered.iter().map(|r| json!({"id": r.id, "name": r.name})).collect::<Vec<_>>(),
            "quick": if self.os.quick_supported() {
                QUICK.iter().map(|q| json!({"id": q.0, "name": q.1})).collect::<Vec<_>>()
            } else {
                Vec::new()
            },
        });
        drop(g);
        self.send(device, body);
    }

    fn handle_cancel(&self, device: &str, rq: &Value, v: &Value) {
        let target = v.get("target").and_then(Value::as_str).unwrap_or("");
        let found = {
            let g = lock(&self.inner);
            if let Some(r) = g
                .running
                .as_ref()
                .filter(|r| r.device == device && r.req == target)
            {
                r.cancel.store(true, Ordering::SeqCst);
                true
            } else {
                false
            }
        };
        let pend = lock(&self.inner)
            .pending
            .as_ref()
            .is_some_and(|p| p.job.device == device && p.job.req == target);
        if pend {
            self.deny_pending("폰에서 취소해서", "cancelled");
        }
        if found || pend {
            self.send(
                device,
                json!({"req": rq, "status": "cancel_ok", "target": target}),
            );
        } else {
            self.reply_err(device, rq.clone(), "not_found", "멈출 명령이 없어요.");
        }
    }

    fn handle_run(self: &Arc<Self>, device: &str, req: String, v: &Value) {
        let rq = json!(req);
        let (mode, via, shell, timeout) = {
            let g = lock(&self.inner);
            (
                g.cfg.mode,
                g.cfg.via,
                g.cfg.shell,
                Duration::from_secs(g.cfg.timeout_secs),
            )
        };
        if mode != Mode::Free {
            self.audit_denied(
                device,
                "free",
                v.get("text").and_then(Value::as_str).unwrap_or(""),
                "안전형이라 자유 명령은 거절",
            );
            self.reply_err(
                device,
                rq,
                "mode_denied",
                "노트북이 '안전형'이라 자유 명령은 받지 않아요. 등록된 동작만 쓸 수 있어요.",
            );
            return;
        }
        if !self.os.shell_supported() {
            self.reply_err(
                device,
                rq,
                "unsupported",
                "이 노트북에서는 자유 명령을 실행할 수 없어요.",
            );
            return;
        }
        let raw = v.get("text").and_then(Value::as_str).unwrap_or("");
        let text = match validate_text(raw) {
            Ok(t) => t.to_string(),
            Err(code) => {
                let msg = match code {
                    "empty" => "명령이 비었어요.",
                    "too_long" => "명령이 너무 길어요(2000자까지).",
                    "multi_line" => "명령은 한 줄만 보낼 수 있어요.",
                    _ => "보이지 않는 제어 글자가 들어 있어 거절했어요.",
                };
                self.audit_denied(device, "free", raw, &format!("검사 실패: {code}"));
                self.reply_err(device, rq, code, msg);
                return;
            }
        };
        let danger = danger_reason(&text);
        let wants_phone = via != Via::Laptop && !(danger.is_some() && via == Via::Either);
        let too_long_for_phone = text.chars().count() > PHONE_DETAIL_CHARS;
        if via == Via::Phone && too_long_for_phone {
            self.audit_denied(device, "free", &text, "폰 승인 전용인데 명령이 길어 거절");
            self.reply_err(
                device,
                rq,
                "phone_too_long",
                "폰 승인 전용이라 긴 명령(150자 초과)은 받지 않아요. 노트북 승인 방식으로 바꾸거나 짧게 보내세요.",
            );
            return;
        }
        let job = Job {
            req: req.clone(),
            device: device.to_string(),
            kind: "free".into(),
            plan: Some(RunPlan::Shell {
                text: text.clone(),
                shell,
                timeout,
            }),
            text: text.clone(),
            safe: None,
        };
        {
            let mut g = lock(&self.inner);
            if g.pending.is_some() || g.running.is_some() {
                drop(g);
                self.reply_err(
                    device,
                    rq,
                    "busy",
                    "다른 명령을 처리하는 중이에요. 끝난 뒤에 다시 보내 주세요.",
                );
                return;
            }
            g.pending = Some(Pending {
                job,
                created: Instant::now(),
                danger,
                via,
                laptop_ok: false,
                phone_ok: false,
                phone_dead: false,
                phone_id: None,
                wants_phone: wants_phone && !too_long_for_phone,
            });
        }
        self.send(
            device,
            json!({"req": rq, "status": "approval_wait", "secs": LAPTOP_APPROVAL_SECS,
                   "message": approval_message(via, danger.is_some()), "danger": danger.is_some()}),
        );
        self.ui.attention();
        // 폰 승인: 노트북 확인 창과 동시에 요청한다(먼저 오는 쪽).
        let wants = lock(&self.inner)
            .pending
            .as_ref()
            .is_some_and(|p| p.wants_phone);
        if wants {
            let weak = self.weak.clone();
            let rq2 = req.clone();
            let detail = {
                let n = text.chars().count();
                let head: String = text.chars().take(PHONE_DETAIL_CHARS).collect();
                format!("노트북에서 실행할 명령(총 {n}자): {head}{PHONE_NOTICE}")
            };
            let done: Box<dyn FnOnce(Outcome) + Send> = Box::new(move |o| {
                if let Some(s) = weak.upgrade() {
                    s.on_phone(&rq2, o);
                }
            });
            match self.phone.request(device, &detail, done) {
                Ok(id) => {
                    let mut stale = false;
                    {
                        let mut g = lock(&self.inner);
                        match g.pending.as_mut().filter(|p| p.job.req == req) {
                            Some(p) => p.phone_id = Some(id.clone()),
                            None => stale = true,
                        }
                    }
                    if stale {
                        self.phone.cancel(&id);
                    }
                }
                Err((o, _done)) => self.on_phone_failed(&req, o),
            }
        }
    }

    fn on_phone_failed(&self, req: &str, o: Outcome) {
        let deny = {
            let mut g = lock(&self.inner);
            match g.pending.as_mut().filter(|p| p.job.req == req) {
                Some(p) => {
                    p.phone_dead = true;
                    p.phone_required_but_dead()
                }
                None => false,
            }
        };
        if deny {
            self.finish_denied(req, o.code(), o.text());
        }
    }

    /// 폰 승인 결과(어느 스레드에서든 불린다).
    fn on_phone(self: &Arc<Self>, req: &str, o: Outcome) {
        match o {
            Outcome::Approved => {
                let go = {
                    let mut g = lock(&self.inner);
                    match g.pending.as_mut().filter(|p| p.job.req == req) {
                        Some(p) => {
                            p.phone_ok = true;
                            p.phone_id = None;
                            p.satisfied()
                        }
                        None => false,
                    }
                };
                if go {
                    self.start_pending(req);
                }
            }
            Outcome::Denied => {
                self.finish_denied(req, o.code(), o.text());
            }
            other => self.on_phone_failed(req, other),
        }
    }

    /// 노트북 확인 창의 답. `ack_danger`는 위험 패턴 확인 체크.
    pub fn laptop_decide(
        self: &Arc<Self>,
        req: &str,
        approve: bool,
        ack_danger: bool,
    ) -> Result<(), String> {
        if !approve {
            return if self.finish_denied(req, "denied", "노트북에서 거절했어요.") {
                Ok(())
            } else {
                Err("이미 끝났거나 없는 요청이에요.".into())
            };
        }
        let go = {
            let mut g = lock(&self.inner);
            let Some(p) = g.pending.as_mut().filter(|p| p.job.req == req) else {
                return Err("이미 끝났거나 없는 요청이에요.".into());
            };
            if p.danger.is_some() && !ack_danger {
                return Err(
                    "위험해 보이는 명령이에요. '위험을 알고 실행' 칸을 체크해야 해요.".into(),
                );
            }
            p.laptop_ok = true;
            p.satisfied()
        };
        if go {
            self.start_pending(req);
        }
        Ok(())
    }

    /// 대기 중인 승인을 거절로 끝낸다(`why`는 감사 기록용).
    fn deny_pending(&self, why: &str, code: &str) {
        let req = lock(&self.inner)
            .pending
            .as_ref()
            .map(|p| p.job.req.clone());
        if let Some(r) = req {
            self.finish_denied(&r, code, &format!("실행하지 않았어요({why})."));
        }
    }

    /// 대기 중인 요청 하나를 거절로 끝내고 폰에 알린다. 끝낼 것이 있었으면 `true`.
    fn finish_denied(&self, req: &str, code: &str, msg: &str) -> bool {
        let p = {
            let mut g = lock(&self.inner);
            if g.pending.as_ref().is_some_and(|p| p.job.req == req) {
                g.pending.take()
            } else {
                None
            }
        };
        let Some(p) = p else { return false };
        if let Some(id) = &p.phone_id {
            self.phone.cancel(id);
        }
        self.add_audit(&p.job, &format!("거절: {code}"));
        self.reply_err(&p.job.device, json!(p.job.req), code, msg);
        true
    }

    /// 만료 확인. 0.25초마다 불러 준다.
    pub fn tick(&self, now: Instant) {
        let expired = lock(&self.inner)
            .pending
            .as_ref()
            .filter(|p| {
                now.saturating_duration_since(p.created)
                    >= Duration::from_secs(LAPTOP_APPROVAL_SECS)
            })
            .map(|p| p.job.req.clone());
        if let Some(r) = expired {
            self.finish_denied(
                &r,
                "approval_expired",
                "시간 안에 승인이 오지 않아 실행하지 않았어요.",
            );
        }
    }

    // ───── 안전형 ─────

    fn handle_safe(self: &Arc<Self>, device: &str, req: String, v: &Value) {
        let rq = json!(req);
        let action = v.get("action").and_then(Value::as_str).unwrap_or("");
        let arg = v.get("arg").and_then(Value::as_str).unwrap_or("");
        let (timeout, registered, mode, via) = {
            let g = lock(&self.inner);
            (
                Duration::from_secs(g.cfg.timeout_secs),
                g.cfg.registered.clone(),
                g.cfg.mode,
                g.cfg.via,
            )
        };
        let (kind, text, plan, safe): (String, String, Option<RunPlan>, Option<SafeAct>) =
            match action {
                "open_url" => {
                    if !valid_url(arg) {
                        self.audit_denied(device, "safe:open_url", arg, "주소 검사 실패");
                        self.reply_err(
                            device,
                            rq,
                            "bad_url",
                            "열 수 있는 주소가 아니에요(http·https만, 공백·사용자정보 없이).",
                        );
                        return;
                    }
                    (
                        "safe:open_url".into(),
                        arg.to_string(),
                        None,
                        Some(SafeAct::OpenUrl(arg.to_string())),
                    )
                }
                "lock" => ("safe:lock".into(), "lock".into(), None, Some(SafeAct::Lock)),
                "volume_up" => (
                    "safe:volume".into(),
                    "volume_up".into(),
                    None,
                    Some(SafeAct::Volume(Volume::Up)),
                ),
                "volume_down" => (
                    "safe:volume".into(),
                    "volume_down".into(),
                    None,
                    Some(SafeAct::Volume(Volume::Down)),
                ),
                "volume_mute" => (
                    "safe:volume".into(),
                    "volume_mute".into(),
                    None,
                    Some(SafeAct::Volume(Volume::Mute)),
                ),
                "quick" => {
                    let Some((id, name, act)) =
                        quick_find(arg).filter(|_| self.os.quick_supported())
                    else {
                        self.audit_denied(device, "quick", arg, "없는 빠른 실행 번호");
                        self.reply_err(
                            device,
                            rq,
                            "not_found",
                            "이 노트북에 없는 빠른 실행이에요.",
                        );
                        return;
                    };
                    match *act {
                        QuickAct::Program(prog, args) => (
                            format!("quick:{id}"),
                            (*name).to_string(),
                            Some(RunPlan::Program {
                                program: prog.to_string(),
                                args: args.iter().map(|a| a.to_string()).collect(),
                                timeout,
                            }),
                            None,
                        ),
                        QuickAct::Url(u) => (
                            format!("quick:{id}"),
                            (*name).to_string(),
                            None,
                            Some(SafeAct::OpenUrl(u.to_string())),
                        ),
                    }
                }
                "registered" => {
                    let Some(r) = registered.iter().find(|r| r.id == arg) else {
                        self.audit_denied(device, "reg", arg, "등록되지 않은 번호");
                        self.reply_err(
                            device,
                            rq,
                            "not_found",
                            "노트북에 등록되지 않은 동작이에요.",
                        );
                        return;
                    };
                    (
                        format!("reg:{}", r.id),
                        format!("{} {}", r.program, r.args.join(" ")),
                        Some(RunPlan::Program {
                            program: r.program.clone(),
                            args: r.args.clone(),
                            timeout,
                        }),
                        None,
                    )
                }
                _ => {
                    self.reply_err(device, rq, "unknown_action", "알 수 없는 동작이에요.");
                    return;
                }
            };
        let job = Job {
            req: req.clone(),
            device: device.to_string(),
            kind,
            text,
            plan,
            safe,
        };
        // 승인 길: 주소 열기는 늘, 자유형이면 자유 명령·등록 명령도 승인을 거친다.
        // 화면 잠금(`safe:lock`)과 음량·음소거(`safe:volume`)는 인자가 없는 고정 동작이라, 실행 허용 스위치가 켜져 있으면 어느 방식에서도 바로 실행한다
        // (사용자 요청). 속도 제한·기록은 그대로 거친다.
        // 빠른 실행(`quick:`)은 노트북이 정해 둔 고정 동작(프로그램 열기·사이트·IP 보기)이라 어느 방식에서도 승인을 묻지 않는다.
        // 단, '폰 지문만'을 고른 경우에는 잠금·음량도 지문 승인을 그대로 거친다(사용자가 고른 더 엄격한 방식은 낮추지 않는다).
        let direct = job.kind.starts_with("quick:")
            || (via != Via::Phone && (job.kind == "safe:lock" || job.kind == "safe:volume"));
        let needs_approval = (mode == Mode::Free && !direct) || job.kind == "safe:open_url";
        if needs_approval {
            let too_long = job.text.chars().count() > PHONE_DETAIL_CHARS;
            if via == Via::Phone && too_long {
                self.audit_denied(
                    device,
                    &job.kind,
                    &job.text,
                    "폰 승인 전용인데 주소가 길어 거절",
                );
                self.reply_err(
                    device,
                    rq,
                    "phone_too_long",
                    "폰 승인 전용이라 긴 항목(150자 초과)은 받지 않아요. 노트북 승인 방식으로 바꾸거나 짧게 보내세요.",
                );
                return;
            }
            let detail = if job.kind == "safe:open_url" {
                format!("노트북에서 열 주소: {}", job.text)
            } else {
                format!("노트북에서 할 동작: {}", job.text)
            };
            {
                let mut g = lock(&self.inner);
                if g.pending.is_some() || g.running.is_some() {
                    drop(g);
                    self.reply_err(
                        device,
                        rq,
                        "busy",
                        "다른 명령을 처리하는 중이에요. 끝난 뒤에 다시 보내 주세요.",
                    );
                    return;
                }
                g.pending = Some(Pending {
                    job,
                    created: Instant::now(),
                    danger: None,
                    via,
                    laptop_ok: false,
                    phone_ok: false,
                    phone_dead: false,
                    phone_id: None,
                    wants_phone: via != Via::Laptop && !too_long,
                });
            }
            self.send(
                device,
                json!({"req": rq, "status": "approval_wait", "secs": LAPTOP_APPROVAL_SECS,
                       "message": approval_message(via, false), "danger": false}),
            );
            self.ui.attention();
            if via != Via::Laptop && !too_long {
                let weak = self.weak.clone();
                let rq2 = req.clone();
                let done: Box<dyn FnOnce(Outcome) + Send> = Box::new(move |o| {
                    if let Some(s) = weak.upgrade() {
                        s.on_phone(&rq2, o);
                    }
                });
                match self.phone.request(device, &detail, done) {
                    Ok(id) => {
                        let mut stale = false;
                        {
                            let mut g = lock(&self.inner);
                            match g.pending.as_mut().filter(|p| p.job.req == req) {
                                Some(p) => p.phone_id = Some(id.clone()),
                                None => stale = true,
                            }
                        }
                        if stale {
                            self.phone.cancel(&id);
                        }
                    }
                    Err((o, _done)) => self.on_phone_failed(&req, o),
                }
            }
            return;
        }
        {
            let mut g = lock(&self.inner);
            if g.pending.is_some() || g.running.is_some() {
                drop(g);
                self.reply_err(
                    device,
                    rq,
                    "busy",
                    "다른 명령을 처리하는 중이에요. 끝난 뒤에 다시 보내 주세요.",
                );
                return;
            }
            g.running = Some(Running {
                req: req.clone(),
                device: device.to_string(),
                head: head80(&job.text),
                hash: hash16(&job.text),
                since: Instant::now(),
                cancel: Arc::new(AtomicBool::new(false)),
            });
        }
        self.spawn_run(job);
    }

    // ───── 실행 ─────

    /// 승인이 모두 끝난 요청을 실행으로 넘긴다.
    fn start_pending(self: &Arc<Self>, req: &str) {
        let job = {
            let mut g = lock(&self.inner);
            if !g.pending.as_ref().is_some_and(|p| p.job.req == req) {
                return;
            }
            let Some(p) = g.pending.take() else {
                return;
            };
            if !p.satisfied()
                || !g.cfg.enabled
                || (g.cfg.mode != Mode::Free && p.job.kind == "free")
            {
                // 승인 도중 설정이 바뀌었다: 실행하지 않는다.
                drop(g);
                self.add_audit(&p.job, "거절: 설정이 바뀜");
                self.reply_err(
                    &p.job.device,
                    json!(p.job.req),
                    "cancelled",
                    "설정이 바뀌어 실행하지 않았어요.",
                );
                return;
            }
            g.running = Some(Running {
                req: p.job.req.clone(),
                device: p.job.device.clone(),
                head: head80(&p.job.text),
                hash: hash16(&p.job.text),
                since: Instant::now(),
                cancel: Arc::new(AtomicBool::new(false)),
            });
            if let Some(id) = &p.phone_id {
                // 노트북에서 먼저 승인했으면 폰의 승인 창을 닫는다(잠금을 쥔 채 부르지 않도록 바깥에서).
                let id = id.clone();
                drop(g);
                self.phone.cancel(&id);
            }
            p.job
        };
        self.spawn_run(job);
    }

    fn spawn_run(self: &Arc<Self>, job: Job) {
        self.send(&job.device, json!({"req": job.req, "status": "running"}));
        if self.inline {
            self.run_job(job);
        } else {
            let me = self.clone();
            if std::thread::Builder::new()
                .name("lb-cmd-run".into())
                .spawn(move || me.run_job(job))
                .is_err()
            {
                // 스레드를 못 만들면 실행하지 않고 끝낸다.
                lock(&self.inner).running = None;
            }
        }
    }

    fn run_job(&self, job: Job) {
        let cancel = lock(&self.inner)
            .running
            .as_ref()
            .map_or_else(|| Arc::new(AtomicBool::new(false)), |r| r.cancel.clone());
        let t0 = Instant::now();
        let (body, result): (Value, String) = if let Some(act) = &job.safe {
            let ok = match act {
                SafeAct::OpenUrl(u) => self.os.open_url(u),
                SafeAct::Lock => self.os.lock_screen(),
                SafeAct::Volume(v) => self.os.volume(*v),
            };
            if ok {
                (
                    json!({"req": job.req, "status": "done", "exit": 0, "out": "", "truncated": false, "timed_out": false,
                           "cancelled": false, "ms": t0.elapsed().as_millis() as u64}),
                    "성공".into(),
                )
            } else {
                (
                    json!({"req": job.req, "status": "error", "error": "unsupported",
                           "message": "이 노트북에서는 이 동작을 할 수 없어요."}),
                    "실패: 지원 안 함".into(),
                )
            }
        } else if let Some(plan) = &job.plan {
            let o = self.os.run(plan, &cancel);
            match &o.error {
                Some(e) => {
                    let code = if e == "elevated" {
                        "elevated"
                    } else {
                        "spawn_failed"
                    };
                    let msg = if e == "elevated" {
                        "LinkBridge가 관리자 권한으로 실행 중이라 명령을 실행하지 않았어요. 일반 권한으로 다시 켜 주세요.".to_string()
                    } else {
                        explain_spawn(e)
                    };
                    (
                        json!({"req": job.req, "status": "error", "error": code, "message": msg}),
                        format!("실패: {code}"),
                    )
                }
                None => {
                    let out = clean_output(&o.out, o.truncated);
                    let timeout_secs = lock(&self.inner).cfg.timeout_secs;
                    let hint = explain_result(
                        o.exit,
                        o.timed_out,
                        o.cancelled,
                        o.launched,
                        out.trim().is_empty(),
                        timeout_secs,
                    );
                    let res = if o.launched {
                        "프로그램을 띄움".to_string()
                    } else if o.timed_out {
                        "시간 초과로 끝냄".to_string()
                    } else if o.cancelled {
                        "멈춤".to_string()
                    } else {
                        format!("exit {}", o.exit.map_or("?".to_string(), |c| c.to_string()))
                    };
                    (
                        json!({"req": job.req, "status": "done", "exit": o.exit, "out": out, "truncated": o.truncated,
                               "timed_out": o.timed_out, "cancelled": o.cancelled, "launched": o.launched, "hint": hint,
                               "ms": t0.elapsed().as_millis() as u64}),
                        res,
                    )
                }
            }
        } else {
            (
                json!({"req": job.req, "status": "error", "error": "bad_request", "message": "실행할 것이 없어요."}),
                "실패".into(),
            )
        };
        {
            let mut g = lock(&self.inner);
            g.running = None;
            g.last = Some(format!(
                "{}: {}",
                head80(&job.text).chars().take(30).collect::<String>(),
                result
            ));
        }
        self.add_audit(&job, &result);
        self.send(&job.device, body);
    }

    // ───── 기록 ─────

    fn audit_denied(&self, device: &str, kind: &str, text: &str, why: &str) {
        let job = Job {
            req: String::new(),
            device: device.to_string(),
            kind: kind.to_string(),
            text: text.to_string(),
            plan: None,
            safe: None,
        };
        self.add_audit(&job, &format!("거절: {why}"));
    }

    fn add_audit(&self, job: &Job, result: &str) {
        let e = AuditEntry {
            at_ms: self.os.wall_ms(),
            device: self.os.device_name(&job.device),
            kind: job.kind.clone(),
            hash: hash16(&job.text),
            head: head80(&job.text),
            result: result.chars().take(80).collect(),
        };
        if let Ok(line) = serde_json::to_string(&e) {
            self.os.audit_append(&line);
        }
        let mut g = lock(&self.inner);
        g.audit.push_back(e);
        while g.audit.len() > AUDIT_MAX {
            g.audit.pop_front();
        }
    }
}

/// 직접 연결 처리기(중계 처리기에는 연결하지 않는다).
pub struct CmdHandler(pub Arc<CmdService>);

impl FrameHandler for CmdHandler {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::CmdReq {
            return false;
        }
        if f.is_response() {
            return true;
        }
        if let Message::Other(_, v) = m {
            self.0.handle(device_id, v);
        }
        true
    }

    fn features(&self) -> Vec<String> {
        // 꺼져 있어도 광고한다(폰이 "노트북에서 켜 주세요"라고 안내할 수 있게). 켜졌는지는 요청의 답으로 안다.
        vec!["cmd".to_string()]
    }
}

#[cfg(test)]
#[path = "cmd_tests.rs"]
mod tests;
