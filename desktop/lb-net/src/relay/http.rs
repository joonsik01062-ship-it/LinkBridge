//! 얇은 HTTP 계층(ureq). **오류에 URL·토큰·키를 싣지 않는다**(규격 6.9.2): ureq 오류 문자열은 URL을 담을 수
//! 있으므로 모두 [`NetError`] 분류 이름으로만 바꾼다.

use super::consts;
use std::io::Read;
use std::sync::Arc;
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum NetError {
    /// 연결하지 못했다(이름 풀이·TCP 실패, 인터넷 없음).
    Offline,
    Timeout,
    /// TLS(인증서 등) 문제.
    Tls,
    /// 응답이 규격과 다르다.
    Protocol,
    /// 허용되지 않는 주소(제품 빌드의 평문 http 등).
    BadUrl,
    /// 프록시 주소(환경 변수)가 올바르지 않다.
    BadProxy,
    /// 서버가 5xx·429만 돌려준다(응답하지 않음).
    Server,
}

impl NetError {
    /// 한 줄 짧은 문구(기기 카드).
    pub fn text(self) -> &'static str {
        match self {
            NetError::Offline => "인터넷에 연결되지 않았어요",
            NetError::Timeout => "인터넷 응답이 너무 느려요",
            NetError::Tls => "안전한 연결을 만들지 못했어요",
            NetError::Protocol => "서버 응답을 이해하지 못했어요",
            NetError::BadUrl => "서버 주소가 올바르지 않아요",
            NetError::BadProxy => "프록시 주소가 올바르지 않아요",
            NetError::Server => "서버가 응답하지 않아요",
        }
    }

    /// 다음 행동을 담은 설명 문구(설정 카드·로그인 실패, 규격 6.9.2).
    pub fn hint(self) -> &'static str {
        match self {
            NetError::Offline => "인터넷에 닿지 않아요. 다른 사이트가 열린다면 이 Wi-Fi(학교·회사)가 Firebase를 막았을 수 있어요. 휴대폰 핫스팟으로 시도해 보세요. 같은 Wi-Fi 직접 연결에는 영향이 없어요",
            NetError::Tls => "안전한 연결을 만들지 못했어요. 학교·회사 Wi-Fi가 연결을 가로채거나 컴퓨터 시계가 틀리면 생겨요. 집이나 핫스팟에서 해 보세요",
            NetError::BadProxy => "프록시 주소가 올바르지 않아요(환경 변수 HTTPS_PROXY 등을 확인해 주세요)",
            NetError::Server => "서버가 응답하지 않아요. 잠시 뒤에 다시 시도해요",
            other => other.text(),
        }
    }
}

/// 응답 본문 상한(ureq 기본 10MB보다 넉넉히).
const BODY_MAX: u64 = 64 * 1024 * 1024;

fn classify(e: ureq::Error) -> NetError {
    use ureq::Error as E;
    match e {
        E::Timeout(_) => NetError::Timeout,
        E::HostNotFound | E::ConnectionFailed | E::Io(_) => NetError::Offline,
        E::InvalidProxyUrl => NetError::BadProxy,
        E::BadUri(_) | E::Http(_) => NetError::BadUrl,
        E::Tls(_) | E::Rustls(_) => NetError::Tls,
        _ => NetError::Protocol,
    }
}

#[derive(Debug, Clone, Default)]
pub struct HttpResp {
    pub status: u16,
    pub body: String,
    pub etag: Option<String>,
    /// 응답 `Date` 헤더(에포크 ms, 초 단위 정밀도).
    pub date_ms: Option<u64>,
}

pub struct Http {
    agent: ureq::Agent,
    stream_agent: ureq::Agent,
}

fn tls() -> ureq::tls::TlsConfig {
    ureq::tls::TlsConfig::builder()
        .provider(ureq::tls::TlsProvider::Rustls)
        .root_certs(ureq::tls::RootCerts::WebPki)
        .unversioned_rustls_crypto_provider(Arc::new(crate::tls::ring_provider()))
        .build()
}

impl Default for Http {
    fn default() -> Self {
        Self::new()
    }
}

impl Http {
    pub fn new() -> Self {
        let base = |read: Option<Duration>, global: Option<Duration>| {
            ureq::Agent::new_with_config(
                ureq::Agent::config_builder()
                    .http_status_as_error(false)
                    .timeout_connect(Some(consts::HTTP_CONNECT))
                    .timeout_global(global)
                    .timeout_per_read(read)
                    .max_redirects(3)
                    .tls_config(tls())
                    .user_agent("LinkBridge-Desktop")
                    .build(),
            )
        };
        Http {
            agent: base(None, Some(consts::HTTP_TOTAL)),
            stream_agent: base(Some(consts::SSE_IDLE_MAX), None),
        }
    }

    fn check(url: &str) -> Result<(), NetError> {
        if url.starts_with("https://") {
            return Ok(());
        }
        #[cfg(any(test, feature = "relay-mock"))]
        if url.starts_with("http://127.0.0.1") {
            return Ok(());
        }
        Err(NetError::BadUrl)
    }

    /// 요청 하나. 4xx·5xx도 `Ok`로 돌려준다(호출 측이 본문으로 판정한다).
    pub fn send(
        &self,
        method: &str,
        url: &str,
        headers: &[(&str, &str)],
        body: Option<&[u8]>,
    ) -> Result<HttpResp, NetError> {
        self.send_timeout(method, url, headers, body, None)
    }

    /// `total`이 있으면 이 요청만 전체 제한을 그 값으로 줄인다(종료 때 최선 노력 요청).
    pub fn send_timeout(
        &self,
        method: &str,
        url: &str,
        headers: &[(&str, &str)],
        body: Option<&[u8]>,
        total: Option<Duration>,
    ) -> Result<HttpResp, NetError> {
        Self::check(url)?;
        let mut b = ureq::http::Request::builder().method(method).uri(url);
        for (k, v) in headers {
            b = b.header(*k, *v);
        }
        let resp = match body {
            Some(x) => {
                let req = b.body(x.to_vec()).map_err(|_| NetError::BadUrl)?;
                match total {
                    Some(t) => self.agent.run(
                        self.agent
                            .configure_request(req)
                            .timeout_global(Some(t))
                            .build(),
                    ),
                    None => self.agent.run(req),
                }
            }
            None => {
                let req = b.body(()).map_err(|_| NetError::BadUrl)?;
                match total {
                    Some(t) => self.agent.run(
                        self.agent
                            .configure_request(req)
                            .timeout_global(Some(t))
                            .build(),
                    ),
                    None => self.agent.run(req),
                }
            }
        }
        .map_err(classify)?;
        let status = resp.status().as_u16();
        let etag = resp
            .headers()
            .get("etag")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.to_string());
        let date_ms = resp
            .headers()
            .get("date")
            .and_then(|v| v.to_str().ok())
            .and_then(parse_http_date);
        let (_, mut body) = resp.into_parts();
        let text = body
            .with_config()
            .limit(BODY_MAX)
            .read_to_string()
            .map_err(|_| NetError::Protocol)?;
        Ok(HttpResp {
            status,
            body: text,
            etag,
            date_ms,
        })
    }

    /// SSE 스트림 열기. 응답 본문을 읽는 `Read`를 돌려준다(읽기 제한 `SSE_IDLE_MAX`).
    pub fn open_stream(
        &self,
        url: &str,
        headers: &[(&str, &str)],
    ) -> Result<(u16, Box<dyn Read + Send>), NetError> {
        Self::check(url)?;
        let mut b = ureq::http::Request::builder().method("GET").uri(url);
        for (k, v) in headers {
            b = b.header(*k, *v);
        }
        let resp = self
            .stream_agent
            .run(b.body(()).map_err(|_| NetError::BadUrl)?)
            .map_err(classify)?;
        let status = resp.status().as_u16();
        let (_, body) = resp.into_parts();
        Ok((status, Box::new(body.into_reader())))
    }
}

/// `Sun, 06 Nov 1994 08:49:37 GMT` -> 에포크 ms.
pub fn parse_http_date(s: &str) -> Option<u64> {
    let p: Vec<&str> = s.split_whitespace().collect();
    if p.len() < 5 {
        return None;
    }
    let d: i64 = p[1].parse().ok()?;
    let m = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ]
    .iter()
    .position(|x| *x == p[2])? as i64
        + 1;
    let y: i64 = p[3].parse().ok()?;
    let t: Vec<i64> = p[4].split(':').filter_map(|x| x.parse().ok()).collect();
    if t.len() != 3 {
        return None;
    }
    // days_from_civil
    let y2 = if m <= 2 { y - 1 } else { y };
    let era = y2.div_euclid(400);
    let yoe = y2 - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    let secs = days * 86400 + t[0] * 3600 + t[1] * 60 + t[2];
    u64::try_from(secs * 1000).ok()
}
