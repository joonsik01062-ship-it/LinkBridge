//! 폰 [지금 가져오기]: **확장·전용 창 없이** 노트북의 앞(가장 최근) 브라우저 주소를 읽어 폰에 준다. 브라우저 창이 없으면 클립보드의 글.
//! 읽는 일(Windows)은 [`PageReader`] 구현(`src-tauri`가 `lb-os`로)이 하고, 여기는 검사와 답 모양만 정한다.
//! 허용 스위치·속도 제한은 `web_control`이 먼저 본다. 주소는 http/https만, 길이 제한. 비밀번호 관리자가 '감시하지 말라'고 표시한 클립보드는 주지 않는다.
use crate::page_handoff::validate_url;
use serde_json::{json, Value};

/// 노트북 클립보드에서 가져올 수 있는 글의 상한(폰이 노트북으로 보낼 때와 같다).
pub const MAX_PULL_TEXT: usize = 4000;
const MAX_TITLE: usize = 80;
/// 폰이 받아 주는 주소 길이 상한.
const MAX_URL: usize = 2048;

/// 한 번 읽은 결과.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Pulled {
    /// 브라우저 주소창에서 읽은 글(검사 전)과 창 제목.
    Address { address: String, title: String },
    /// 브라우저 창이 없어 클립보드의 글.
    Clipboard(String),
    /// 보호 표시가 있는 클립보드.
    Protected,
    /// 브라우저 창은 있는데 주소를 못 읽었다.
    Unreadable,
    /// 브라우저 창도, 클립보드 글도 없다.
    Nothing,
}

pub trait PageReader: Send + Sync {
    fn pull(&self) -> Pulled;
}

/// 주소창 글 → 주소. 브라우저는 `https://`를 숨겨 보여 주므로 붙인다. 검색어·`chrome://` 같은 것은 `None`.
pub fn omnibox_url(raw: &str) -> Option<String> {
    let t = raw.trim();
    if t.is_empty() || t.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return None;
    }
    let url = if t.contains("://") {
        t.to_string()
    } else {
        let host = t.split(['/', '?', '#']).next().unwrap_or("");
        let name = host.split(':').next().unwrap_or("");
        // `about:blank`처럼 `:` 뒤가 포트 번호가 아니면 주소가 아니다. 점 없는 한 단어는 검색어다.
        let port_ok = host
            .split_once(':')
            .is_none_or(|(_, p)| !p.is_empty() && p.chars().all(|c| c.is_ascii_digit()));
        if !port_ok || !(name.contains('.') || name == "localhost") {
            return None;
        }
        format!("https://{t}")
    };
    if url.chars().count() > MAX_URL {
        return None;
    }
    validate_url(&url).ok().map(|_| url)
}

/// 폰에 돌려줄 (상태, 한 줄 안내, data).
pub fn reply(p: Pulled) -> (&'static str, &'static str, Value) {
    const UNREADABLE: &str = "노트북에서 브라우저 창을 한 번 누른 뒤 다시 눌러 주세요.";
    match p {
        Pulled::Address { address, title } => match omnibox_url(&address) {
            Some(url) => {
                let title: String = title
                    .chars()
                    .map(|c| if c.is_control() { ' ' } else { c })
                    .take(MAX_TITLE)
                    .collect();
                ("ok", "", json!({"url": url, "title": title}))
            }
            None => (
                "error",
                "노트북에서 웹 페이지를 띄운 뒤 다시 눌러 주세요.",
                Value::Null,
            ),
        },
        Pulled::Clipboard(t) => {
            let ok = !t.trim().is_empty()
                && t.chars().count() <= MAX_PULL_TEXT
                && !t
                    .chars()
                    .any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t'));
            if ok {
                ("ok", "", json!({"text": t.replace("\r\n", "\n")}))
            } else {
                (
                    "error",
                    "노트북에서 가져올 글을 복사한 뒤 다시 눌러 주세요.",
                    Value::Null,
                )
            }
        }
        Pulled::Protected => (
            "blocked",
            "비밀번호 관리자가 복사한 내용이라 가져오지 않았어요.",
            Value::Null,
        ),
        Pulled::Unreadable => ("error", UNREADABLE, Value::Null),
        Pulled::Nothing => (
            "error",
            "노트북에서 브라우저를 열거나 글을 복사한 뒤 다시 눌러 주세요.",
            Value::Null,
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn omnibox_text_becomes_an_http_url_or_nothing() {
        for (raw, want) in [
            ("example.com/a?b=1", "https://example.com/a?b=1"),
            (" https://a.co/x ", "https://a.co/x"),
            ("http://localhost:3000/", "http://localhost:3000/"),
            ("localhost:8080", "https://localhost:8080"),
        ] {
            assert_eq!(omnibox_url(raw).as_deref(), Some(want), "{raw}");
        }
        for raw in [
            "",
            "날씨 어때",
            "hello",
            "about:blank",
            "chrome://settings",
            "edge://newtab",
            "file:///c:/x",
            "javascript:alert(1)",
        ] {
            assert_eq!(omnibox_url(raw), None, "{raw}");
        }
        assert_eq!(omnibox_url(&format!("a.com/{}", "x".repeat(3000))), None);
    }

    #[test]
    fn replies_check_length_and_protection() {
        let (s, _, d) = reply(Pulled::Address {
            address: "a.com".into(),
            title: "제목\n".into(),
        });
        assert_eq!((s, d["url"].as_str()), ("ok", Some("https://a.com")));
        assert_eq!(
            reply(Pulled::Clipboard("줄1\r\n줄2".into())).2["text"],
            "줄1\n줄2"
        );
        assert_eq!(reply(Pulled::Clipboard("x".repeat(4001))).0, "error");
        assert_eq!(reply(Pulled::Clipboard("a\u{0}".into())).0, "error");
        assert_eq!(reply(Pulled::Protected).0, "blocked");
        for p in [Pulled::Unreadable, Pulled::Nothing, Pulled::Protected] {
            let (_, m, d) = reply(p);
            assert!(!m.is_empty() && !m.contains('\n') && d.is_null());
        }
    }
}
