//! Realtime Database REST 호출(규격 6.9.3~6.9.4). 토큰은 [`TokenStore`]가 쥐고, 오류는 분류 이름만 돌려준다.

use super::auth::pct_encode;
use super::http::{Http, HttpResp, NetError};
use super::Secret;
use serde_json::Value;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

/// 현재 idToken. SSE 스레드와 요청 스레드가 함께 읽는다.
#[derive(Default)]
pub struct TokenStore {
    id: Mutex<Option<Secret>>,
    /// DB가 인증 오류를 돌려줬거나 `auth_revoked`가 왔다: 갱신이 필요하다.
    stale: AtomicBool,
}

impl TokenStore {
    pub fn set(&self, t: Option<Secret>) {
        *self.id.lock().unwrap_or_else(|e| e.into_inner()) = t;
        self.stale.store(false, Ordering::SeqCst);
    }
    pub fn get(&self) -> Option<Secret> {
        self.id.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }
    pub fn mark_stale(&self) {
        self.stale.store(true, Ordering::SeqCst);
    }
    pub fn is_stale(&self) -> bool {
        self.stale.load(Ordering::SeqCst)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DbError {
    /// 보안 규칙 거부(`Permission denied`).
    Denied,
    /// 인증 오류(토큰 만료·형식): 갱신 후 한 번 다시.
    AuthExpired,
    /// ETag 불일치(412).
    Conflict,
    Net(NetError),
    /// 5xx.
    Server,
    /// 429(요청이 너무 많음): 더 길게 쉰다.
    TooMany,
    /// 그 밖의 4xx(요청 형식 등): 구현 버그 가능성.
    Bad,
}

impl DbError {
    pub fn is_transient(self) -> bool {
        matches!(self, DbError::Net(_) | DbError::Server | DbError::TooMany)
    }
}

/// 401 본문이 보안 규칙 거부(`Permission denied`)인지(규격 6.9.4). 아니면 토큰 문제다.
pub fn is_permission_denied(body: &str) -> bool {
    serde_json::from_str::<Value>(body)
        .ok()
        .and_then(|v| {
            v.get("error")
                .and_then(|e| e.as_str().map(|s| s.to_string()))
        })
        .unwrap_or_default()
        .contains("Permission denied")
}

#[derive(Clone)]
pub struct Db {
    http: Arc<Http>,
    base: String,
    pub tokens: Arc<TokenStore>,
    /// 종료 때처럼 요청을 짧게 끊어야 할 때.
    timeout: Option<std::time::Duration>,
}

impl Db {
    pub fn new(http: Arc<Http>, base: &str, tokens: Arc<TokenStore>) -> Self {
        Db {
            http,
            base: base.trim_end_matches('/').to_string(),
            tokens,
            timeout: None,
        }
    }

    pub fn with_timeout(mut self, t: Option<std::time::Duration>) -> Self {
        self.timeout = t;
        self
    }

    pub fn url(&self, path: &str, token: &Secret) -> String {
        format!(
            "{}/{}.json?auth={}",
            self.base,
            path.trim_matches('/'),
            pct_encode(token.expose())
        )
    }

    pub fn http(&self) -> &Arc<Http> {
        &self.http
    }

    pub fn stream_url(&self, path: &str) -> Option<String> {
        self.tokens.get().map(|t| self.url(path, &t))
    }

    fn call(
        &self,
        method: &str,
        path: &str,
        headers: &[(&str, &str)],
        body: Option<&Value>,
    ) -> Result<HttpResp, DbError> {
        let Some(tok) = self.tokens.get() else {
            return Err(DbError::AuthExpired);
        };
        let url = self.url(path, &tok);
        let bytes = body.map(|b| b.to_string());
        let mut h: Vec<(&str, &str)> = headers.to_vec();
        if bytes.is_some() {
            h.push(("Content-Type", "application/json"));
        }
        let r = self
            .http
            .send_timeout(
                method,
                &url,
                &h,
                bytes.as_deref().map(|s| s.as_bytes()),
                self.timeout,
            )
            .map_err(DbError::Net)?;
        match r.status {
            200..=299 => Ok(r),
            401 => {
                if is_permission_denied(&r.body) {
                    Err(DbError::Denied)
                } else {
                    self.tokens.mark_stale();
                    Err(DbError::AuthExpired)
                }
            }
            403 => Err(DbError::Denied),
            412 => Err(DbError::Conflict),
            429 => Err(DbError::TooMany),
            500..=599 => Err(DbError::Server),
            _ => Err(DbError::Bad),
        }
    }

    fn json(r: &HttpResp) -> Result<Value, DbError> {
        serde_json::from_str(&r.body).map_err(|_| DbError::Net(NetError::Protocol))
    }

    pub fn get(&self, path: &str) -> Result<Value, DbError> {
        Self::json(&self.call("GET", path, &[], None)?)
    }

    /// 값과 ETag.
    pub fn get_etag(&self, path: &str) -> Result<(Value, String), DbError> {
        let r = self.call("GET", path, &[("X-Firebase-ETag", "true")], None)?;
        let etag = r.etag.clone().ok_or(DbError::Net(NetError::Protocol))?;
        Ok((Self::json(&r)?, etag))
    }

    /// 쓴 뒤 돌려받은 값과 응답 `Date`(ms).
    pub fn put(&self, path: &str, v: &Value) -> Result<(Value, Option<u64>), DbError> {
        let r = self.call("PUT", path, &[], Some(v))?;
        Ok((Self::json(&r).unwrap_or(Value::Null), r.date_ms))
    }

    pub fn put_if_match(&self, path: &str, v: &Value, etag: &str) -> Result<(), DbError> {
        self.call("PUT", path, &[("if-match", etag)], Some(v))
            .map(|_| ())
    }

    /// 새 푸시 키를 돌려준다.
    pub fn post(&self, path: &str, v: &Value) -> Result<String, DbError> {
        let r = self.call("POST", path, &[], Some(v))?;
        Self::json(&r)?
            .get("name")
            .and_then(|n| n.as_str())
            .map(|s| s.to_string())
            .ok_or(DbError::Net(NetError::Protocol))
    }

    /// 하위 키 목록만(`?shallow=true`): `{키: true}` 또는 `null`. 큰 inbox를 비울 때 쓴다(규격 6.9.5).
    pub fn get_shallow(&self, path: &str) -> Result<Vec<String>, DbError> {
        let tok = self.tokens.get().ok_or(DbError::AuthExpired)?;
        let url = format!("{}&shallow=true", self.url(path, &tok));
        let r = self
            .http
            .send_timeout("GET", &url, &[], None, self.timeout)
            .map_err(DbError::Net)?;
        match r.status {
            200..=299 => {
                let v = Self::json(&r)?;
                let mut keys: Vec<String> = v
                    .as_object()
                    .map(|m| m.keys().cloned().collect())
                    .unwrap_or_default();
                keys.sort();
                Ok(keys)
            }
            401 if !is_permission_denied(&r.body) => {
                self.tokens.mark_stale();
                Err(DbError::AuthExpired)
            }
            401 | 403 => Err(DbError::Denied),
            429 => Err(DbError::TooMany),
            500..=599 => Err(DbError::Server),
            _ => Err(DbError::Bad),
        }
    }

    pub fn delete(&self, path: &str) -> Result<(), DbError> {
        self.call("DELETE", path, &[], None).map(|_| ())
    }
}
