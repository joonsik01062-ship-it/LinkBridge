//! 브라우저 확장 ↔ 앱 로컬 통신(127.0.0.1 전용). 확장이 "지금 앞 탭의 주소"를 `POST /tab`으로 알려 주면 앱이 가장 최근 값을 들고 있다가,
//! 가장자리 밀기가 일어났을 때 [`TabBridge::current`]로 읽어 폰으로 보낸다. 방문 기록은 모으지 않는다(마지막 한 개만, 메모리에만).
//!
//! 보안(웹 페이지가 이 포트로 거짓 주소를 밀어 넣거나 값을 읽는 것을 막는다):
//! * 127.0.0.1에만 묶는다.
//! * `Origin`이 `chrome-extension://`·`moz-extension://`로 시작해야 한다(웹 페이지는 이 출처를 만들 수 없다). `Host`는 `127.0.0.1:<포트>`여야 한다(DNS 재바인딩 방지).
//! * 본문 ≤ 8 KiB, 연결당 한 요청, 읽기 시간 제한 2초. 주소는 `lb_core::page_handoff::validate_url`을 통과해야 저장한다.
//! * 값은 읽기 API가 없다(`GET`은 404): 앱 안에서만 [`TabBridge::current`]로 읽는다.
//!
//! 한계: 같은 PC의 다른 프로그램은 `Origin` 헤더를 흉내 낼 수 있다(로컬 신뢰 경계는 같은 사용자 계정까지).
use lb_core::page_handoff::validate_url;
use serde_json::Value;
use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// 확장이 시도하는 포트(앞에서부터 쓸 수 있는 첫 포트).
pub const PORTS: [u16; 3] = [47615, 47616, 47617];
const BODY_MAX: usize = 8 * 1024;
/// 알려 준 뒤 이 시간이 지나면 낡은 값으로 본다(확장이 30초마다·탭이 바뀔 때마다 다시 알린다).
pub const FRESH: Duration = Duration::from_secs(90);

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct TabInfo {
    pub url: String,
    pub title: Option<String>,
}

#[derive(Default)]
struct Inner {
    last: Option<(Instant, TabInfo)>,
}

#[derive(Clone)]
pub struct TabBridge {
    inner: Arc<Mutex<Inner>>,
    pub port: u16,
}

impl TabBridge {
    /// 쓸 수 있는 첫 포트에 묶고 받는 스레드를 시작한다. 모두 못 열면 `None`.
    pub fn start() -> Option<TabBridge> {
        for p in PORTS {
            if let Ok(l) = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, p)) {
                return Some(Self::serve(l));
            }
        }
        None
    }

    /// 시험용: 임의 포트.
    pub fn start_ephemeral() -> std::io::Result<TabBridge> {
        Ok(Self::serve(TcpListener::bind(SocketAddrV4::new(
            Ipv4Addr::LOCALHOST,
            0,
        ))?))
    }

    fn serve(l: TcpListener) -> TabBridge {
        let port = l.local_addr().map(|a| a.port()).unwrap_or(0);
        let me = TabBridge {
            inner: Arc::new(Mutex::new(Inner::default())),
            port,
        };
        let worker = me.clone();
        std::thread::spawn(move || {
            for s in l.incoming().flatten() {
                let w = worker.clone();
                std::thread::spawn(move || w.handle(s));
            }
        });
        me
    }

    /// 가장 최근에 확장이 알려 준 앞 탭(90초 안). 없거나 낡았으면 `None`.
    pub fn current(&self) -> Option<TabInfo> {
        let g = self.inner.lock().ok()?;
        g.last
            .as_ref()
            .filter(|(t, _)| t.elapsed() <= FRESH)
            .map(|(_, i)| i.clone())
    }

    fn handle(&self, mut s: TcpStream) {
        let _ = s.set_read_timeout(Some(Duration::from_secs(2)));
        let (status, body) = match read_request(&mut s) {
            Some(req) => self.route(&req, s.local_addr().ok()),
            None => (400, ""),
        };
        let cors = if status == 204 || status == 200 {
            "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: content-type\r\nAccess-Control-Allow-Methods: POST, OPTIONS\r\n"
        } else {
            ""
        };
        let _ = write!(
            s,
            "HTTP/1.1 {status} X\r\n{cors}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
            body.len()
        );
    }

    fn route(&self, r: &Request, local: Option<SocketAddr>) -> (u16, &'static str) {
        let port = local.map(|a| a.port()).unwrap_or(self.port);
        if r.host != format!("127.0.0.1:{port}") {
            return (403, "");
        }
        let ext =
            r.origin.starts_with("chrome-extension://") || r.origin.starts_with("moz-extension://");
        if !ext {
            return (403, "");
        }
        match (r.method.as_str(), r.path.as_str()) {
            ("OPTIONS", "/tab") => (204, ""),
            ("POST", "/tab") => match parse_tab(&r.body) {
                Some(info) => {
                    if let Ok(mut g) = self.inner.lock() {
                        g.last = Some((Instant::now(), info));
                    }
                    (204, "")
                }
                None => (400, ""),
            },
            _ => (404, ""),
        }
    }
}

fn parse_tab(body: &[u8]) -> Option<TabInfo> {
    let v: Value = serde_json::from_slice(body).ok()?;
    let url = v.get("url")?.as_str()?.to_string();
    validate_url(&url).ok()?;
    let title = v
        .get("title")
        .and_then(Value::as_str)
        .map(|t| {
            t.chars()
                .filter(|c| !c.is_control())
                .take(300)
                .collect::<String>()
        })
        .filter(|t| !t.is_empty());
    Some(TabInfo { url, title })
}

struct Request {
    method: String,
    path: String,
    host: String,
    origin: String,
    body: Vec<u8>,
}

fn read_request(s: &mut TcpStream) -> Option<Request> {
    let mut buf = Vec::new();
    let mut tmp = [0u8; 2048];
    let head_end = loop {
        if let Some(p) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break p;
        }
        if buf.len() > 16 * 1024 {
            return None;
        }
        let n = s.read(&mut tmp).ok()?;
        if n == 0 {
            return None;
        }
        buf.extend_from_slice(&tmp[..n]);
    };
    let head = std::str::from_utf8(&buf[..head_end]).ok()?.to_string();
    let mut lines = head.split("\r\n");
    let mut first = lines.next()?.split(' ');
    let method = first.next()?.to_string();
    let path = first.next()?.to_string();
    let (mut host, mut origin, mut len) = (String::new(), String::new(), 0usize);
    for l in lines {
        let (k, v) = l.split_once(':')?;
        let v = v.trim();
        match k.to_ascii_lowercase().as_str() {
            "host" => host = v.to_string(),
            "origin" => origin = v.to_string(),
            "content-length" => len = v.parse().ok()?,
            _ => {}
        }
    }
    if len > BODY_MAX {
        return None;
    }
    let mut body = buf[head_end + 4..].to_vec();
    while body.len() < len {
        let n = s.read(&mut tmp).ok()?;
        if n == 0 {
            return None;
        }
        body.extend_from_slice(&tmp[..n]);
        if body.len() > BODY_MAX {
            return None;
        }
    }
    body.truncate(len);
    Some(Request {
        method,
        path,
        host,
        origin,
        body,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn req(
        b: &TabBridge,
        method: &str,
        path: &str,
        host: Option<&str>,
        origin: Option<&str>,
        body: &str,
    ) -> String {
        let mut s = TcpStream::connect(("127.0.0.1", b.port)).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        let host = host
            .map(String::from)
            .unwrap_or_else(|| format!("127.0.0.1:{}", b.port));
        let o = origin
            .map(|o| format!("Origin: {o}\r\n"))
            .unwrap_or_default();
        write!(
            s,
            "{method} {path} HTTP/1.1\r\nHost: {host}\r\n{o}Content-Length: {}\r\n\r\n{body}",
            body.len()
        )
        .unwrap();
        let mut out = String::new();
        let _ = s.read_to_string(&mut out);
        out.lines().next().unwrap_or("").to_string()
    }
    const EXT: Option<&str> = Some("chrome-extension://abcdef");

    #[test]
    fn extension_post_is_stored_and_read_back() {
        let b = TabBridge::start_ephemeral().unwrap();
        assert!(b.current().is_none());
        assert!(req(
            &b,
            "POST",
            "/tab",
            None,
            EXT,
            r#"{"url":"https://example.com/a?b=1","title":"제목"}"#
        )
        .contains("204"));
        assert_eq!(
            b.current(),
            Some(TabInfo {
                url: "https://example.com/a?b=1".into(),
                title: Some("제목".into())
            })
        );
        req(
            &b,
            "POST",
            "/tab",
            None,
            EXT,
            r#"{"url":"https://example.org/"}"#,
        );
        assert_eq!(b.current().unwrap().url, "https://example.org/");
    }
    #[test]
    fn web_pages_and_wrong_hosts_are_rejected() {
        let b = TabBridge::start_ephemeral().unwrap();
        let body = r#"{"url":"https://evil.example/"}"#;
        assert!(req(&b, "POST", "/tab", None, Some("https://evil.example"), body).contains("403"));
        assert!(req(&b, "POST", "/tab", None, None, body).contains("403"));
        assert!(req(&b, "POST", "/tab", Some("evil.example:80"), EXT, body).contains("403"));
        assert!(b.current().is_none());
    }
    #[test]
    fn bad_urls_methods_and_paths_are_refused() {
        let b = TabBridge::start_ephemeral().unwrap();
        for u in [
            r#"{"url":"javascript:alert(1)"}"#,
            r#"{"url":"file:///etc/passwd"}"#,
            r#"{"url":42}"#,
            "not json",
            r#"{"url":"https://a.com/ b"}"#,
        ] {
            assert!(req(&b, "POST", "/tab", None, EXT, u).contains("400"), "{u}");
        }
        assert!(
            req(&b, "GET", "/tab", None, EXT, "").contains("404"),
            "읽기 API 없음"
        );
        assert!(req(&b, "POST", "/x", None, EXT, "{}").contains("404"));
        assert!(req(&b, "OPTIONS", "/tab", None, EXT, "").contains("204"));
        assert!(b.current().is_none());
    }
    #[test]
    fn oversized_body_is_refused() {
        let b = TabBridge::start_ephemeral().unwrap();
        let big = format!(r#"{{"url":"https://example.com/{}"}}"#, "a".repeat(9000));
        // 서버가 본문을 다 읽기 전에 닫으면 일부 OS에서는 응답 대신 연결 재설정(RST)이 와 빈 응답이 된다. 어느 쪽이든 저장되면 안 된다.
        let r = req(&b, "POST", "/tab", None, EXT, &big);
        // 응답이 잘려 "HTTP/1.1 "만 올 수도 있다. 성공(2xx)으로 답하지만 않으면 된다.
        assert!(!r.contains(" 200") && !r.contains(" 204"), "{r}");
        assert!(b.current().is_none());
    }
}
