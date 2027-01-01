//! LinkBridge 노트북 앱의 네트워크 실험 로직(Tauri 무관).
//! 인증서 생성, 지문 고정 mTLS(TLS 1.3, ALPN `lb/1`), mDNS 광고·탐색.
//! 로그·반환값에 개인키를 절대 넣지 않는다.

pub mod appstore;
pub mod audio_cast;
pub mod bigxfer;
pub mod blobs;
pub mod capsule;
pub mod cdp;
pub mod cert;
pub mod clip_push;
pub mod cmd;
pub mod docsearch;
pub mod edge_drag;
pub mod ext_files;
pub mod find;
pub mod handoff_move;
pub mod input_gate;
/// 입력 주입을 연결 스레드에서 떼어 내는 전용 줄.
pub mod input_queue;
pub mod layout;
pub mod link;
pub mod macro_safe;
pub mod mdns;
pub mod media_browse;
pub mod netsel;
pub mod notify_mirror;
pub mod page_handoff;
pub mod page_pull;
pub mod pair;
pub mod peer;
pub mod place;
pub mod quick;
pub mod relay;
pub mod schedule;
pub mod screen_ack;
pub mod screen_adapt;
pub mod screen_codec;
pub mod screen_perf;
pub mod screen_quality;
pub mod screen_source;
pub mod screen_viewer;
pub mod snap;
pub mod standby;
pub mod store;
pub mod summon;
pub mod tab_bridge;
pub mod tls;
pub mod tools_b;
pub mod uni;
pub mod vault;
pub mod vault_crypt;
pub mod vault_store;
pub mod voice;
pub mod voice_names;
pub mod voice_real;
pub mod voice_words;
pub mod web_control;
pub mod web_router;
pub mod webshare;
pub mod webshare_pages;
pub mod websrv;

pub const ALPN_LB: &[u8] = b"lb/1";
pub const ALPN_PAIR: &[u8] = b"lb-pair/1";
pub const SERVICE_TYPE: &str = "_linkbridge._tcp.local.";
