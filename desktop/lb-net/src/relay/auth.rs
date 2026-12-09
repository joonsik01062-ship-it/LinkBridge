//! Identity Toolkit 로그인과 토큰 갱신(규격 6.9.2). 오류는 분류 이름만 돌려주고 원문·URL은 버린다.

use super::http::{Http, NetError};
use super::{Endpoints, Secret};
use serde_json::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AuthError {
    /// 비밀번호 틀림(옛 이름).
    WrongPassword,
    /// 이메일 또는 비밀번호 틀림(최근 Firebase는 이 값으로 통합).
    WrongCredentials,
    NoAccount,
    Disabled,
    TooMany,
    PasswordLoginOff,
    SignupBlocked,
    BadApiKey,
    /// 갱신 토큰이 더는 쓸 수 없다(만료·계정 변경): 저장된 비밀번호로 다시 로그인해 본다.
    RefreshInvalid,
    Network(NetError),
    Unknown,
}

impl AuthError {
    /// 사용자 화면 문구(쉬운 말, 코드 이름은 쓰지 않는다).
    pub fn text(self) -> &'static str {
        match self {
            AuthError::WrongPassword => "비밀번호가 맞지 않아요",
            AuthError::WrongCredentials => {
                "이메일이나 비밀번호가 맞지 않아요. 이메일이 콘솔 Authentication > 사용자에 있는 것과 같은지도 확인해 주세요(이메일 열거 보호가 켜져 있으면 계정이 없어도 이 말만 나와요)"
            }
            AuthError::NoAccount => {
                "이 이메일의 계정이 없어요. 콘솔 Authentication > 사용자에 있는 이메일과 같은지 확인해 주세요"
            }
            AuthError::Disabled => "이 계정이 사용 중지돼 있어요",
            AuthError::TooMany => "시도가 너무 많아요. 몇 분 쉬었다가 다시 해 주세요",
            AuthError::PasswordLoginOff => {
                "콘솔 Authentication > 로그인 방법에서 이메일/비밀번호를 켜 주세요"
            }
            AuthError::SignupBlocked => {
                "가입이 막혀 있어요. 만들어 둔 계정으로만 로그인할 수 있어요"
            }
            AuthError::BadApiKey => {
                "웹 API 키가 맞지 않아요. 콘솔 프로젝트 설정 > 일반의 웹 API 키를 다시 복사해 주세요"
            }
            AuthError::RefreshInvalid => "로그인이 만료됐어요",
            AuthError::Network(e) => e.hint(),
            AuthError::Unknown => "로그인하지 못했어요",
        }
    }

    /// 사용자가 값을 고쳐야 하는 오류(자동 재시도 금지: 계정 잠김 방지).
    pub fn needs_user(self) -> bool {
        matches!(
            self,
            AuthError::WrongPassword
                | AuthError::WrongCredentials
                | AuthError::NoAccount
                | AuthError::Disabled
                | AuthError::PasswordLoginOff
                | AuthError::SignupBlocked
                | AuthError::BadApiKey
        )
    }
}

/// 오류 응답 본문 -> 분류. `message`는 첫 단어(`:`·공백 앞)로 판정한다.
pub fn classify_error_body(status: u16, body: &str) -> AuthError {
    let v: Value = serde_json::from_str(body).unwrap_or(Value::Null);
    let msg = v
        .pointer("/error/message")
        .and_then(|m| m.as_str())
        .unwrap_or("");
    if msg.contains("API key") || msg.starts_with("INVALID_API_KEY") || msg.starts_with("API_KEY") {
        return AuthError::BadApiKey;
    }
    if status == 429 {
        return AuthError::TooMany;
    }
    let head = msg.split([':', ' ']).next().unwrap_or("");
    match head {
        "INVALID_PASSWORD" => AuthError::WrongPassword,
        "INVALID_LOGIN_CREDENTIALS" | "MISSING_PASSWORD" => AuthError::WrongCredentials,
        "EMAIL_NOT_FOUND" | "USER_NOT_FOUND" => AuthError::NoAccount,
        "USER_DISABLED" => AuthError::Disabled,
        "TOO_MANY_ATTEMPTS_TRY_LATER" => AuthError::TooMany,
        "OPERATION_NOT_ALLOWED" | "PASSWORD_LOGIN_DISABLED" => AuthError::PasswordLoginOff,
        "ADMIN_ONLY_OPERATION" | "SIGNUP_NOT_ALLOWED" => AuthError::SignupBlocked,
        "TOKEN_EXPIRED"
        | "INVALID_REFRESH_TOKEN"
        | "CREDENTIAL_TOO_OLD_LOGIN_AGAIN"
        | "INVALID_GRANT_TYPE" => AuthError::RefreshInvalid,
        _ if status >= 500 => AuthError::Network(NetError::Protocol),
        _ => AuthError::Unknown,
    }
}

pub fn pct_encode(s: &str) -> String {
    let mut o = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            o.push(b as char);
        } else {
            o.push_str(&format!("%{b:02X}"));
        }
    }
    o
}

#[derive(Clone)]
pub struct Session {
    pub id_token: Secret,
    pub refresh_token: Secret,
    /// 발급 시점부터 유효한 초.
    pub expires_in_s: u64,
}

impl std::fmt::Debug for Session {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Session")
            .field("expires_in_s", &self.expires_in_s)
            .finish_non_exhaustive()
    }
}

fn expires(v: &Value, key: &str) -> u64 {
    v.get(key)
        .and_then(|x| {
            x.as_str()
                .and_then(|s| s.parse().ok())
                .or_else(|| x.as_u64())
        })
        .unwrap_or(3600)
}

pub fn sign_in(
    http: &Http,
    ep: &Endpoints,
    api_key: &Secret,
    email: &str,
    password: &Secret,
) -> Result<Session, AuthError> {
    let url = format!(
        "{}/v1/accounts:signInWithPassword?key={}",
        ep.identity,
        pct_encode(api_key.expose())
    );
    let body = serde_json::json!({
        "email": email,
        "password": password.expose(),
        "returnSecureToken": true,
    })
    .to_string();
    let r = http
        .send(
            "POST",
            &url,
            &[("Content-Type", "application/json")],
            Some(body.as_bytes()),
        )
        .map_err(AuthError::Network)?;
    if r.status != 200 {
        return Err(classify_error_body(r.status, &r.body));
    }
    let v: Value = serde_json::from_str(&r.body).map_err(|_| AuthError::Unknown)?;
    let id = v.get("idToken").and_then(|x| x.as_str());
    let rt = v.get("refreshToken").and_then(|x| x.as_str());
    match (id, rt) {
        (Some(i), Some(r)) => Ok(Session {
            id_token: Secret::new(i),
            refresh_token: Secret::new(r),
            expires_in_s: expires(&v, "expiresIn"),
        }),
        _ => Err(AuthError::Unknown),
    }
}

pub fn refresh(
    http: &Http,
    ep: &Endpoints,
    api_key: &Secret,
    refresh_token: &Secret,
) -> Result<Session, AuthError> {
    let url = format!(
        "{}/v1/token?key={}",
        ep.securetoken,
        pct_encode(api_key.expose())
    );
    let body = format!(
        "grant_type=refresh_token&refresh_token={}",
        pct_encode(refresh_token.expose())
    );
    let r = http
        .send(
            "POST",
            &url,
            &[("Content-Type", "application/x-www-form-urlencoded")],
            Some(body.as_bytes()),
        )
        .map_err(AuthError::Network)?;
    if r.status != 200 {
        let e = classify_error_body(r.status, &r.body);
        // 갱신 중의 사용자 오류류(계정 사라짐·중지)는 "다시 로그인해 보라"로 모은다.
        return Err(match e {
            AuthError::NoAccount | AuthError::Disabled => AuthError::RefreshInvalid,
            o => o,
        });
    }
    let v: Value = serde_json::from_str(&r.body).map_err(|_| AuthError::Unknown)?;
    let id = v
        .get("id_token")
        .or_else(|| v.get("access_token"))
        .and_then(|x| x.as_str());
    let rt = v.get("refresh_token").and_then(|x| x.as_str());
    match (id, rt) {
        (Some(i), Some(r)) => Ok(Session {
            id_token: Secret::new(i),
            refresh_token: Secret::new(r),
            expires_in_s: expires(&v, "expires_in"),
        }),
        _ => Err(AuthError::Unknown),
    }
}
