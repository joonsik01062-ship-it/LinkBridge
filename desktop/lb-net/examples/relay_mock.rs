//! 중계 모의 서버(Identity Toolkit + Realtime Database REST + SSE). 규격 6.9.13이 계약이다.
//!
//! 사용: `cargo run --manifest-path desktop/Cargo.toml -p lb-net --features relay-mock --example relay_mock -- \
//!   --email EMAIL --password PASSWORD --api-key KEY --uid UID [--port 0] [--keepalive-ms 30000] [--token-ttl-secs 3600] [--legacy-errors]`
//!
//! 출력 계약: stdout 첫 줄이 `LISTEN <포트>`이고 곧바로 flush한다. 그 뒤 stdout에는 아무것도 쓰지 않는다.
//! 끝내려면 stdin을 닫거나 `POST /__mock/quit`. 진단은 stderr(비밀 값 없음).
use lb_net::relay::mock::{MockConfig, MockServer};
use std::io::{Read, Write};

fn arg(args: &[String], name: &str) -> Option<String> {
    args.iter()
        .position(|a| a == name)
        .and_then(|i| args.get(i + 1))
        .cloned()
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let need = |n: &str| {
        arg(&args, n).unwrap_or_else(|| {
            eprintln!("missing {n}");
            std::process::exit(2)
        })
    };
    let mut cfg = MockConfig::new(
        &need("--email"),
        &need("--password"),
        &need("--api-key"),
        &need("--uid"),
    );
    if let Some(v) = arg(&args, "--keepalive-ms").and_then(|v| v.parse().ok()) {
        cfg.keepalive_ms = v;
    }
    if let Some(v) = arg(&args, "--token-ttl-secs").and_then(|v| v.parse().ok()) {
        cfg.token_ttl_secs = v;
    }
    cfg.legacy_errors = args.iter().any(|a| a == "--legacy-errors");
    let port: u16 = arg(&args, "--port")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let srv = match MockServer::start(cfg, port) {
        Ok(s) => s,
        Err(e) => {
            eprintln!("cannot listen: {e}");
            std::process::exit(1)
        }
    };
    println!("LISTEN {}", srv.port());
    let _ = std::io::stdout().flush();
    // stdin이 닫히면 끝낸다(부모 프로세스가 사라졌을 때 남지 않게).
    std::thread::spawn(|| {
        let mut b = [0u8; 256];
        let mut i = std::io::stdin();
        while matches!(i.read(&mut b), Ok(n) if n > 0) {}
        std::process::exit(0);
    });
    while !srv.stopped() {
        std::thread::sleep(std::time::Duration::from_millis(100));
    }
}
