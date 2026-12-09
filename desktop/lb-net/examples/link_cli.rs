//! (feature open-pin-test 필요: `cargo build -p lb-net --example link_cli --features open-pin-test`)
//!
//! 상시 연결(ALPN `lb/1`) 교차 시험용 명령줄. 안드로이드 <-> 이 서버 상호운용 시험에 쓴다.
//!
//! ```text
//! link_cli serve --store-dir DIR [--host IP] [--port N] [--mdns] [--timeout-secs N]
//!                [--handoff-trust 호스트]... [--handoff-decide open_once|open_always|dismiss]
//! ```
//! `--store-dir`는 `pair_cli`와 같은 형식이다(`pair_cli`로 먼저 등록한 같은 폴더를 쓴다).
//! stdout에 한 줄씩 출력한다.
//! ```text
//! LISTEN <ip:포트>          접속을 받는 주소(--host가 없으면 127.0.0.1)
//! FP <hex 64자>              이 서버(노트북)의 인증서 지문
//! ID <device_id>             이 서버(노트북)의 기기 번호
//! CONNECTED <device_id>      DEVICE_INFO 교환까지 끝나 연결이 성립했다
//! INFO <상대 DEVICE_INFO 요약>
//! PONG_OK                    우리가 보낸 PING에 PONG이 왔다
//! UNPAIRED <device_id>       상대가 해제해서 기기를 지웠다
//! UNPAIR_ACKED <device_id>   내 UNPAIR를 상대가 확인했다
//! HANDOFF_OPEN <url>         (페이지 넘기기) 브라우저를 여는 대신 이 줄을 찍는다(실제로는 열지 않는다)
//! HANDOFF_PENDING <id> <url> 처음 보는 사이트라 확인 대기(`--handoff-decide`가 있으면 곧 그 결정을 한다)
//! HANDOFF_ACK <handoff_id> <true|false> <state>  폰에 PAGE_HANDOFF_ACK를 보냈다(state: opened|asked|dismissed|rejected|duplicate|disabled)
//! CLOSED <사유>              연결이 끝났다. 상대가 BYE로 끝냈으면 종료 코드 0, 그 밖의 끝남은 1
//! FAILED <사유>              시작 실패(1) 또는 시간 초과(2)
//! ```
//! **`--host`의 의미**: 서버는 항상 모든 인터페이스(`0.0.0.0`)에서 접속을 받는다. `--host`는 "접속을 받는 주소"를
//! 바꾸지 않고, 시험 도구가 읽을 `LISTEN` 줄에 **찍을 주소**(폰이 접속할 이 컴퓨터의 IP)만 정한다.
//! 에뮬레이터는 `10.0.2.2`로 이 컴퓨터의 루프백에 닿으므로 보통 `--host`를 주지 않고(127.0.0.1 출력) 쓴다.
//! 시험이므로 루프백 접속을 허용하고(open-pin-test), mDNS 광고·탐색은 `--mdns`를 줄 때만 켠다.
//! 비밀도 `--store-dir/secrets` 파일에 둔다(OS 보안 저장소 아님).
use lb_net::appstore::{AppStore, DirSecrets};
use lb_net::link::{LinkEngine, LinkEvent, LinkOptions};
use lb_net::page_handoff::{ack_message, AckSink, Decision, Opener, PageHandoffService, SystemNow};
use std::io::Write;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

fn say(line: String) {
    let mut o = std::io::stdout();
    let _ = writeln!(o, "{line}");
    let _ = o.flush();
}

static ENGINE: OnceLock<Arc<LinkEngine>> = OnceLock::new();

/// 실제 브라우저 대신 줄을 찍는다(상호운용 시험용).
struct PrintOpener;

impl Opener for PrintOpener {
    fn open(&self, url: &str) -> Result<(), String> {
        say(format!("HANDOFF_OPEN {url}"));
        Ok(())
    }
}

struct EngineAck;

impl AckSink for EngineAck {
    fn send_ack(&self, device_id: &str, handoff_id: &str, shown: bool, state: &str) {
        say(format!("HANDOFF_ACK {handoff_id} {shown} {state}"));
        if let Some(e) = ENGINE.get() {
            let _ = e.send(
                device_id,
                lb_core::frame::MsgType::PageHandoffAck,
                ack_message(handoff_id, shown, state),
            );
        }
    }
}

fn arg(a: &[String], name: &str) -> Option<String> {
    a.iter()
        .position(|x| x == name)
        .and_then(|i| a.get(i + 1))
        .cloned()
}

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let usage =
        "사용법: link_cli serve --store-dir DIR [--host IP] [--port N] [--mdns] [--timeout-secs N]";
    if a.get(1).map(String::as_str) != Some("serve") {
        eprintln!("{usage}");
        std::process::exit(64);
    }
    let Some(dir) = arg(&a, "--store-dir").map(std::path::PathBuf::from) else {
        eprintln!("{usage}");
        std::process::exit(64);
    };
    let host = arg(&a, "--host").unwrap_or_else(|| "127.0.0.1".into());
    if host.parse::<std::net::IpAddr>().is_err() {
        eprintln!("--host는 IP 주소여야 해요.");
        std::process::exit(64);
    }
    let mdns = a.iter().any(|x| x == "--mdns");
    let timeout = Duration::from_secs(
        arg(&a, "--timeout-secs")
            .map(|t| t.parse().expect("--timeout-secs"))
            .unwrap_or(300),
    );
    let secrets = DirSecrets::new(dir.join("secrets")).expect("비밀 폴더");
    let store = Arc::new(AppStore::open(&dir, Arc::new(secrets)).expect("저장소"));
    let opts = LinkOptions {
        port: arg(&a, "--port")
            .map(|p| p.parse().expect("--port"))
            .unwrap_or(0),
        advertise_mdns: mdns,
        browse_mdns: mdns,
        allow_loopback: true,
        ..LinkOptions::default()
    };
    let engine = match LinkEngine::start(store, opts) {
        Ok(e) => e,
        Err(e) => {
            say(format!("FAILED {e}"));
            std::process::exit(1);
        }
    };
    let engine = Arc::new(engine);
    let _ = ENGINE.set(engine.clone());
    let handoff = Arc::new(PageHandoffService::new(
        None,
        Arc::new(PrintOpener),
        Arc::new(EngineAck),
        Arc::new(SystemNow),
    ));
    for (i, x) in a.iter().enumerate() {
        if x == "--handoff-trust" {
            if let Some(h) = a.get(i + 1) {
                handoff.trust(h);
            }
        }
    }
    let decide = arg(&a, "--handoff-decide").map(|d| match d.as_str() {
        "open_once" => Decision::OpenOnce,
        "open_always" => Decision::OpenAlways,
        "dismiss" => Decision::Dismiss,
        _ => {
            eprintln!("--handoff-decide는 open_once, open_always, dismiss 중 하나예요.");
            std::process::exit(64);
        }
    });
    engine.set_handler(Some(handoff.clone()));
    let mut announced: std::collections::HashSet<u64> = Default::default();
    say(format!("LISTEN {host}:{}", engine.port()));
    say(format!("FP {}", engine.fingerprint_hex()));
    say(format!("ID {}", engine.device_id()));
    let end = Instant::now() + timeout;
    let mut seq = engine.events_since(u64::MAX).1;
    loop {
        let (events, next) = engine.events_since(seq);
        seq = next;
        for e in events {
            match e {
                LinkEvent::Connected { device_id, summary } => {
                    say(format!("CONNECTED {device_id}"));
                    say(format!("INFO {summary}"));
                }
                LinkEvent::PongOk { .. } => say("PONG_OK".into()),
                LinkEvent::PeerUnpaired { device_id } => say(format!("UNPAIRED {device_id}")),
                LinkEvent::UnpairAcked { device_id } => say(format!("UNPAIR_ACKED {device_id}")),
                LinkEvent::Closed {
                    reason,
                    by_peer_bye,
                    ..
                } => {
                    say(format!("CLOSED {reason}"));
                    engine.shutdown("shutdown");
                    std::process::exit(if by_peer_bye { 0 } else { 1 });
                }
            }
        }
        for p in handoff.state().pending {
            if announced.insert(p.id) {
                say(format!("HANDOFF_PENDING {} {}", p.id, p.url));
                if let Some(d) = decide {
                    let _ = handoff.decide(p.id, d);
                }
            }
        }
        if Instant::now() > end {
            say("FAILED 시간 초과".into());
            engine.shutdown("shutdown");
            std::process::exit(2);
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}
