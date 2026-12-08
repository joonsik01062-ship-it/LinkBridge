//! (feature open-pin-test 필요: `cargo build --example peer_cli --features open-pin-test`)
//! 교차 시험용 명령줄: `peer_cli serve` 는 접속을 받아 로그를 출력, `peer_cli connect <host> <port>` 는 접속해 결과를 출력.
//! 안드로이드 lbcore의 JVM 상호운용 시험(PeerInteropTest)이 이 프로그램을 실행한다. 개인키는 출력하지 않는다.
use lb_net::{cert::Identity, peer};

fn main() {
    let a: Vec<String> = std::env::args().collect();
    let id = Identity::generate("peer-cli").expect("신원 생성");
    match a.get(1).map(String::as_str) {
        Some("serve") => {
            let srv = peer::PeerServer::start_opt(id, None, 0).expect("서버 시작");
            println!("PORT {}", srv.port);
            let mut seen = 0;
            loop {
                let l = srv.log();
                for line in &l[seen..] {
                    println!("LOG {line}");
                }
                seen = l.len();
                std::thread::sleep(std::time::Duration::from_millis(100));
            }
        }
        Some("connect") => {
            let addr = format!("{}:{}", a[2], a[3]).parse().expect("주소");
            match peer::connect_opt(&id, addr, None) {
                Ok(x) => println!("RESULT {x}"),
                Err(e) => println!("ERROR {e}"),
            }
        }
        _ => eprintln!("사용법: peer_cli serve | connect <host> <port>"),
    }
}
