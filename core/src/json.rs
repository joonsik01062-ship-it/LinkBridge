//! JSON 규칙(규격 1.6): uint64는 십진 문자열, 중복 키 거부, 모르는 필드 무시.

use crate::error::ErrorCode;
use serde::de::{self, DeserializeOwned, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Deserializer};
use serde_json::{Map, Value};
use std::fmt;

/// 키 중복을 모든 깊이에서 거부하는 JSON 값.
struct Strict(Value);

impl<'de> Deserialize<'de> for Strict {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        struct V;
        impl<'de> Visitor<'de> for V {
            type Value = Strict;
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("any JSON value")
            }
            fn visit_bool<E>(self, v: bool) -> Result<Strict, E> {
                Ok(Strict(Value::Bool(v)))
            }
            fn visit_i64<E>(self, v: i64) -> Result<Strict, E> {
                Ok(Strict(Value::from(v)))
            }
            fn visit_u64<E>(self, v: u64) -> Result<Strict, E> {
                Ok(Strict(Value::from(v)))
            }
            fn visit_f64<E>(self, v: f64) -> Result<Strict, E> {
                Ok(Strict(Value::from(v)))
            }
            fn visit_str<E>(self, v: &str) -> Result<Strict, E> {
                Ok(Strict(Value::String(v.to_owned())))
            }
            fn visit_string<E>(self, v: String) -> Result<Strict, E> {
                Ok(Strict(Value::String(v)))
            }
            fn visit_unit<E>(self) -> Result<Strict, E> {
                Ok(Strict(Value::Null))
            }
            fn visit_none<E>(self) -> Result<Strict, E> {
                Ok(Strict(Value::Null))
            }
            fn visit_seq<A: SeqAccess<'de>>(self, mut a: A) -> Result<Strict, A::Error> {
                let mut v = Vec::new();
                while let Some(Strict(x)) = a.next_element()? {
                    v.push(x);
                }
                Ok(Strict(Value::Array(v)))
            }
            fn visit_map<A: MapAccess<'de>>(self, mut a: A) -> Result<Strict, A::Error> {
                let mut m = Map::new();
                while let Some(k) = a.next_key::<String>()? {
                    if m.contains_key(&k) {
                        return Err(de::Error::custom("duplicate key"));
                    }
                    let Strict(v) = a.next_value()?;
                    m.insert(k, v);
                }
                Ok(Strict(Value::Object(m)))
            }
        }
        d.deserialize_any(V)
    }
}

/// 제어 프레임 본문을 JSON 객체로 파싱한다. 잘못된 UTF-8·JSON·중복 키·객체가 아님 -> `Malformed`.
pub fn parse_object(payload: &[u8]) -> Result<Value, ErrorCode> {
    let Strict(v) = serde_json::from_slice(payload).map_err(|_| ErrorCode::Malformed)?;
    if v.is_object() {
        Ok(v)
    } else {
        Err(ErrorCode::Malformed)
    }
}

/// `Value` -> 구조체. 필수 필드 누락은 `MissingField`, 그 외(형식 오류, uint64를 숫자로
/// 보냄 등)는 `Malformed`.
pub fn from_value<T: DeserializeOwned>(v: Value) -> Result<T, ErrorCode> {
    serde_json::from_value(v).map_err(|e| {
        if e.to_string().starts_with("missing field") {
            ErrorCode::MissingField
        } else {
            ErrorCode::Malformed
        }
    })
}

/// 본문 바이트 -> 구조체(엄격 파싱 + 변환).
pub fn decode<T: DeserializeOwned>(payload: &[u8]) -> Result<T, ErrorCode> {
    from_value(parse_object(payload)?)
}

/// uint64 필드용 serde 모듈: 십진 문자열만 허용(`#[serde(with = "json::u64s")]`).
pub mod u64s {
    use super::*;

    pub fn parse(s: &str) -> Option<u64> {
        let b = s.as_bytes();
        if b.is_empty() || !b.iter().all(u8::is_ascii_digit) {
            return None;
        }
        // 정규형만: 선행 0 금지("0" 제외)
        if b.len() > 1 && b[0] == b'0' {
            return None;
        }
        s.parse().ok()
    }

    pub fn serialize<S: serde::Serializer>(v: &u64, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&v.to_string())
    }

    struct V;
    impl Visitor<'_> for V {
        type Value = u64;
        fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
            f.write_str("a decimal string holding a uint64")
        }
        fn visit_str<E: de::Error>(self, s: &str) -> Result<u64, E> {
            parse(s).ok_or_else(|| E::custom("invalid uint64 string"))
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<u64, D::Error> {
        d.deserialize_str(V)
    }
}

/// 선택적 uint64 문자열 필드(`#[serde(default, with = "json::opt_u64s")]`).
pub mod opt_u64s {
    use super::*;

    pub fn serialize<S: serde::Serializer>(v: &Option<u64>, s: S) -> Result<S::Ok, S::Error> {
        match v {
            Some(v) => s.serialize_str(&v.to_string()),
            None => s.serialize_none(),
        }
    }

    struct V;
    impl<'de> Visitor<'de> for V {
        type Value = Option<u64>;
        fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
            f.write_str("a decimal string holding a uint64, or null")
        }
        fn visit_none<E>(self) -> Result<Option<u64>, E> {
            Ok(None)
        }
        fn visit_unit<E>(self) -> Result<Option<u64>, E> {
            Ok(None)
        }
        fn visit_some<D: Deserializer<'de>>(self, d: D) -> Result<Option<u64>, D::Error> {
            super::u64s::deserialize(d).map(Some)
        }
    }

    pub fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<u64>, D::Error> {
        d.deserialize_option(V)
    }
}
