//! (feature open-pin-test 필요: `cargo build -p lb-net --example pair_cli --features open-pin-test`)
//!
//! 교차 시험용 명령줄. 안드로이드(새 기기) <-> 이 서버(기존 기기) 상호운용 시험에 쓴다.
//!
//! ```text
//! pair_cli serve [--store-dir DIR] [--host IP] [--port N] [--mdns] [--timeout-secs N]
//! ```
//! `serve`는 페어링 모드를 켜고 stdout에 한 줄씩 출력한다.
//! ```text
//! CODE <16자 Crockford, 하이픈 없음>
//! ADDR <ip:포트>
//! FP <hex 64자>
//! SAS <6자리>            (코드 증거가 통과해 SAS가 나왔을 때)
//! PAIRED <device_id>     (성공: 새 기기의 device_id. 이어서 종료 코드 0)
//! FAILED <사유>          (실패·시간 초과. 종료 코드 1)
//! ```
//! SAS는 자동으로 '같아요' 처리한다(시험 전용). 저장소는 `--store-dir`(없으면 임시 폴더)이며
//! 비밀도 그 폴더 파일에 둔다(OS 보안 저장소 아님). 시험이므로 루프백 연결을 허용하고
//! 기본 주소는 127.0.0.1이다(`--host`로 바꿈). mDNS 광고는 `--mdns`를 줄 때만 켠다.
use lb_net::appstore::{AppStore, DirSecrets};
use lb_net::pair::{PairOptions, PairSession};
use std::io::Write;
use std::net::IpAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};

fn say(line: String) {
    println!("{line}");
    let _ = std::io::stdout().flush();
}

fn arg(a: &[String], name: &str) -> Option<String> {
    a.iter()
        .position(|x| x == name)
        .and_then(|i| a.get(i + 1))
        .cloned()
}

fn main() {
    let a: Vec<String> = std::env::args().collect();
    if a.get(1).map(String::as_str) != Some("serve") {
        eprintln!("사용법: pair_cli serve [--store-dir DIR] [--host IP] [--port N] [--mdns] [--timeout-secs N]");
        std::process::exit(64);
    }
    let dir = arg(&a, "--store-dir")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| {
            let mut b = [0u8; 8];
            getrandom::getrandom(&mut b).expect("난수");
            std::env::temp_dir().join(format!("pair-cli-{}", lb_core::util::hex_encode(&b)))
        });
    let secrets = DirSecrets::new(dir.join("secrets")).expect("비밀 폴더");
    let store = Arc::new(AppStore::open(&dir, Arc::new(secrets)).expect("저장소"));
    let host: IpAddr = arg(&a, "--host")
        .map(|h| h.parse().expect("--host는 IP 주소"))
        .unwrap_or_else(|| "127.0.0.1".parse().expect("ip"));
    let opts = PairOptions {
        port: arg(&a, "--port")
            .map(|p| p.parse().expect("--port"))
            .unwrap_or(0),
        advertise_mdns: a.iter().any(|x| x == "--mdns"),
        host: Some(host),
        allow_loopback: true,
        ..PairOptions::default()
    };
    let timeout = Duration::from_secs(
        arg(&a, "--timeout-secs")
            .map(|t| t.parse().expect("--timeout-secs"))
            .unwrap_or(300),
    );
    let (session, info) = match PairSession::start(store, opts) {
        Ok(x) => x,
        Err(e) => {
            say(format!("FAILED {e}"));
            std::process::exit(1);
        }
    };
    say(format!("CODE {}", info.code_display.replace('-', "")));
    say(format!("ADDR {}", info.addr));
    say(format!("FP {}", info.fp));
    let end = Instant::now() + timeout;
    let mut sas_done = false;
    loop {
        let st = session.status();
        if let Some(sas) = st.sas.as_ref().filter(|_| !sas_done) {
            say(format!("SAS {sas}"));
            if session.decide_sas(true).is_ok() {
                sas_done = true;
            }
        }
        match st.state {
            "done" => {
                let r = st.result.expect("결과");
                let id = r.device.map(|d| d.device_id).unwrap_or_default();
                say(format!("PAIRED {id}"));
                session.cancel();
                return;
            }
            "failed" => {
                let r = st.result.expect("결과");
                say(format!("FAILED {}", r.message));
                std::process::exit(1);
            }
            _ => {}
        }
        if Instant::now() > end {
            say("FAILED 시간 초과".into());
            std::process::exit(2);
        }
        std::thread::sleep(Duration::from_millis(50));
    }
}
