//! LinkBridge 플랫폼 무관 코어(LB Protocol v1). 네트워크·TLS·UI 의존 없음.
#![forbid(unsafe_code)]

pub mod bitmap;
pub mod clock;
pub mod error;
pub mod filename;
pub mod folder;
pub mod frame;
pub mod json;
pub mod message;
pub mod offer;
pub mod page_handoff;
pub mod pair_state;
pub mod pairing;
pub mod relay;
pub mod settings;
pub mod txt;
pub mod unpair;
pub mod usage;
pub mod util;
pub mod version;

pub use error::ErrorCode;
