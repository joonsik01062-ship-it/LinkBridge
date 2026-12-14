//! 통합 입력 U1 수동 시험용(Windows). 가로채기를 N초(기본 10초) 걸고 **개수만** 센다(키·글자 내용은 읽지도 남기지도 않는다).
//! 사용: `cargo run -p lb-os --example grab_probe -- 10`
//! 확인할 것: (1) 걸려 있는 동안 노트북 마우스·키보드가 멈춘다 (2) Ctrl+Alt+Shift+F12 로 즉시 복귀 (3) 프로그램을 강제 종료해도 즉시 복귀
//! (4) 끝나면 마우스·키보드 정상. 이 예제는 일부러 임대를 갱신하지 않는 모드(`stall`)도 있다: `-- 10 stall` 이면 2초 뒤 저절로 복귀해야 한다.
use lb_os::grab::{grab_start, GrabConfig, GrabEvent, RENEW_EVERY_MS};
use std::sync::mpsc::sync_channel;
use std::time::{Duration, Instant};

fn main() {
    let mut args = std::env::args().skip(1);
    let secs: u64 = args.next().and_then(|s| s.parse().ok()).unwrap_or(10);
    let stall = args.next().as_deref() == Some("stall");
    let (tx, rx) = sync_channel(256);
    let (cx, cy) = lb_os::grab::cursor_pos().unwrap_or((200, 200));
    let h = match grab_start(GrabConfig::default(), (cx, cy), tx) {
        Ok(h) => h,
        Err(e) => {
            println!("시작 못 함: {}", e.message());
            return;
        }
    };
    println!("가로채는 중 {secs}초. 긴급 복귀: Ctrl+Alt+Shift+F12");
    let t0 = Instant::now();
    let (mut moves, mut keys, mut buttons, mut wheels) = (0u64, 0u64, 0u64, 0u64);
    let mut last_renew = Instant::now();
    while t0.elapsed() < Duration::from_secs(secs) {
        match rx.recv_timeout(Duration::from_millis(50)) {
            Ok(GrabEvent::MouseRel { .. }) => moves += 1,
            Ok(GrabEvent::Key { .. }) => keys += 1,
            Ok(GrabEvent::Button { .. }) => buttons += 1,
            Ok(GrabEvent::Wheel { .. }) => wheels += 1,
            Ok(GrabEvent::EmergencyHotkey) => println!("긴급 단축키"),
            Ok(GrabEvent::Ended { reason, .. }) => {
                println!("끝남: {:?}", reason);
                break;
            }
            Err(_) => {}
        }
        if !stall && last_renew.elapsed() >= Duration::from_millis(RENEW_EVERY_MS) {
            last_renew = Instant::now();
            h.renew_lease();
        }
    }
    println!("이동 {moves} 키 {keys} 버튼 {buttons} 휠 {wheels} (개수만 센다)");
}
