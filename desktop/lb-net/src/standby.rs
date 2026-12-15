//! 필요할 때만 켜기(제작팀 N): 노트북 "대기 모드(배터리 아끼기)"와 폰이 깨울 때 쓰는 Wake-on-LAN 마법 패킷.
//!
//! 대기 모드의 뜻(엔진 쪽 동작은 `link.rs`의 `set_standby`):
//! - 노트북이 먼저 폰을 찾지 않는다: mDNS 탐색(browse)·먼저 걸기·재시도(백오프) 반복을 모두 멈춘다.
//! - 받는 쪽은 그대로다: 포트를 열어 두고 mDNS로 "여기 있다"고 알리기만 하므로(수동 응답) 폰이 걸어 오면 바로 연결된다.
//! - 반복 깨어남을 줄인다: 걸기 루프 1초(평소 0.2초), 탐색 루프 1초(평소 0.1초), 네트워크 주소 확인 15초(평소 5초).
//! - 연결 중에는 평소 하트비트(PING 15초)를 그대로 쓴다. 폰과의 연결이 끊겨도 다시 찾으러 나가지 않는다.
//!
//! 인터넷 중계(Firebase)는 별도 기능이라 이 모드로 바뀌지 않는다(기본 꺼짐; 켠 경우 그쪽 주기는 그대로).
//!
//! WOL(Wake-on-LAN)은 **폰이** 보낸다(자는 노트북은 아무것도 못 하므로). 노트북은 연결됐을 때 자기 MAC 주소를 폰에 알려 준다
//! (STANDBY_STATE 0x0E01 `wol_mac`). 같은 Wi-Fi 사설망 안에서 등록된 폰에게만 가며 중계로는 가지 않는다.
//! WOL이 실제로 깨우는지는 노트북 하드웨어·BIOS·Windows 설정·유선/무선에 달려 있고 **보장되지 않는다**(이 환경에서는 실기기 검증 불가).
use crate::link::FrameHandler;
use lb_core::frame::{Flags, MsgType};
use lb_core::message::Message;
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::net::IpAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const FEATURE: &str = "standby";
/// 1분에 받아 주는 상태 문의 수.
pub const MAX_QUERIES_PER_MIN: usize = 20;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// 엔진 루프의 잠자기 간격(ms): (걸기 루프, 탐색 루프). 대기 모드면 느리게.
pub fn loop_sleep_ms(standby: bool) -> (u64, u64) {
    if standby {
        (1_000, 1_000)
    } else {
        (200, 100)
    }
}

/// 네트워크 주소 확인 주기. 대기 모드면 평소 주기와 15초 중 큰 쪽.
pub fn net_check_every(standby: bool, base: Duration) -> Duration {
    if standby {
        base.max(Duration::from_secs(15))
    } else {
        base
    }
}

/// 화면에 보일 노트북 상태.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    /// 대기 모드 꺼짐(평소처럼 계속 찾고 연결).
    Off,
    /// 대기 모드 켜짐, 폰 연결 없음(쉬는 중).
    Standby,
    /// 대기 모드 켜짐, 폰이 연결돼 일하는 중.
    Awake,
}

impl Mode {
    pub fn of(enabled: bool, phone_connected: bool) -> Mode {
        match (enabled, phone_connected) {
            (false, _) => Mode::Off,
            (true, false) => Mode::Standby,
            (true, true) => Mode::Awake,
        }
    }
    pub fn as_str(self) -> &'static str {
        match self {
            Mode::Off => "off",
            Mode::Standby => "standby",
            Mode::Awake => "awake",
        }
    }
    pub fn label(self) -> &'static str {
        match self {
            Mode::Off => "꺼짐 (평소처럼 계속 찾아요)",
            Mode::Standby => "대기 중 (폰이 부르면 연결해요)",
            Mode::Awake => "연결됨 (폰이 깨웠어요)",
        }
    }
}

// ───────────────────────── MAC · 마법 패킷 ─────────────────────────

/// `AA:BB:CC:DD:EE:FF` 또는 `AA-BB-...`(Windows) 또는 구분자 없는 12자리를 읽는다. 모두 0·모두 F(브로드캐스트)는 거절한다.
pub fn parse_mac(s: &str) -> Option<[u8; 6]> {
    let s = s.trim();
    let hex: String = if s.len() == 17 && (s.as_bytes()[2] == b':' || s.as_bytes()[2] == b'-') {
        let sep = s.as_bytes()[2];
        if s.bytes()
            .enumerate()
            .any(|(i, b)| (i % 3 == 2) != (b == sep))
        {
            return None;
        }
        s.chars().filter(|c| *c != ':' && *c != '-').collect()
    } else if s.len() == 12 {
        s.to_string()
    } else {
        return None;
    };
    if hex.len() != 12 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    let mut m = [0u8; 6];
    for (i, b) in m.iter_mut().enumerate() {
        *b = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).ok()?;
    }
    if m == [0; 6] || m == [0xff; 6] {
        return None;
    }
    Some(m)
}

/// 대문자 콜론 표기.
pub fn format_mac(m: &[u8; 6]) -> String {
    m.iter()
        .map(|b| format!("{b:02X}"))
        .collect::<Vec<_>>()
        .join(":")
}

/// Wake-on-LAN 마법 패킷: 0xFF 6개 + MAC 16번 = 102바이트.
pub fn magic_packet(mac: &[u8; 6]) -> [u8; 102] {
    let mut p = [0xffu8; 102];
    for i in 0..16 {
        p[6 + i * 6..12 + i * 6].copy_from_slice(mac);
    }
    p
}

/// ipconfig /all 글에서 `local_ip`를 가진 어댑터의 MAC을 찾는다(언어와 무관: 어댑터는 빈 줄·들여쓰기 없는 제목으로 나뉘고,
/// MAC은 `xx-xx-xx-xx-xx-xx` 모양, IPv4는 점 표기). `local_ip`가 없으면 IPv4가 있는 첫 어댑터.
pub fn parse_ipconfig_mac(text: &str, local_ip: Option<&str>) -> Option<[u8; 6]> {
    let mut cur_mac: Option<[u8; 6]> = None;
    let mut cur_ips: Vec<String> = Vec::new();
    let mut found: Option<[u8; 6]> = None;
    let flush = |mac: &mut Option<[u8; 6]>, ips: &mut Vec<String>, out: &mut Option<[u8; 6]>| {
        if out.is_none() {
            if let Some(m) = *mac {
                let ok = match local_ip {
                    Some(ip) => ips.iter().any(|x| x == ip),
                    None => !ips.is_empty(),
                };
                if ok {
                    *out = Some(m);
                }
            }
        }
        *mac = None;
        ips.clear();
    };
    for line in text.lines() {
        if !line.starts_with(' ') && !line.starts_with('\t') && !line.trim().is_empty() {
            flush(&mut cur_mac, &mut cur_ips, &mut found); // 새 어댑터 제목
            continue;
        }
        for tok in line.split_whitespace() {
            let tok = tok.split('(').next().unwrap_or(tok); // "192.168.0.7(Preferred)"
            let t = tok.trim_matches(|c: char| !(c.is_ascii_hexdigit() || c == '-' || c == '.'));
            if t.len() == 17 && t.as_bytes()[2] == b'-' {
                if let Some(m) = parse_mac(t) {
                    cur_mac = Some(m);
                }
            } else if is_ipv4(t) {
                cur_ips.push(t.to_string());
            }
        }
    }
    flush(&mut cur_mac, &mut cur_ips, &mut found);
    found
}

fn is_ipv4(t: &str) -> bool {
    let p: Vec<&str> = t.split('.').collect();
    p.len() == 4
        && p.iter()
            .all(|x| !x.is_empty() && x.len() <= 3 && x.parse::<u8>().is_ok())
}

/// 이 노트북이 쓰는 어댑터의 MAC(실패하면 None). Windows는 `ipconfig /all`, 리눅스는 /sys/class/net을 읽는다. 시험 불가 부분(실행)만 여기 있다.
pub fn local_mac(local_ip: Option<IpAddr>) -> Option<[u8; 6]> {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        let out = std::process::Command::new("ipconfig")
            .arg("/all")
            .creation_flags(0x0800_0000) // CREATE_NO_WINDOW
            .output()
            .ok()?;
        let text = String::from_utf8_lossy(&out.stdout).into_owned();
        parse_ipconfig_mac(&text, local_ip.map(|i| i.to_string()).as_deref())
    }
    #[cfg(not(windows))]
    {
        let _ = local_ip;
        let mut best: Option<[u8; 6]> = None;
        for e in std::fs::read_dir("/sys/class/net").ok()?.flatten() {
            let n = e.file_name().to_string_lossy().into_owned();
            if n == "lo" || n.starts_with("docker") || n.starts_with("veth") || n.starts_with("br-")
            {
                continue;
            }
            let up = std::fs::read_to_string(e.path().join("operstate"))
                .map(|s| s.trim() == "up")
                .unwrap_or(false);
            if !up {
                continue;
            }
            if let Some(m) = std::fs::read_to_string(e.path().join("address"))
                .ok()
                .and_then(|s| parse_mac(&s))
            {
                best = Some(m);
                break;
            }
        }
        best
    }
}

// ───────────────────────── 서비스 ─────────────────────────

/// 앱이 구현하는 바깥 세계.
pub trait StandbyHost: Send + Sync {
    fn send(&self, device_id: &str, t: MsgType, m: Message) -> bool;
    /// 지금 폰이 하나라도 연결돼 있는가.
    fn phone_connected(&self) -> bool;
    /// 이 노트북의 MAC(없으면 None).
    fn mac(&self) -> Option<[u8; 6]>;
}

pub struct StandbyService {
    enabled: AtomicBool,
    host: Arc<dyn StandbyHost>,
    recent: Mutex<VecDeque<Instant>>,
}

impl StandbyService {
    /// 스위치는 기본 꺼짐(`enabled=false`).
    pub fn new(enabled: bool, host: Arc<dyn StandbyHost>) -> Arc<Self> {
        Arc::new(StandbyService {
            enabled: AtomicBool::new(enabled),
            host,
            recent: Mutex::new(VecDeque::new()),
        })
    }
    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::Relaxed);
    }
    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::Relaxed)
    }
    pub fn mode(&self) -> Mode {
        Mode::of(self.enabled(), self.host.phone_connected())
    }

    /// STANDBY_STATE 본문. MAC은 폰이 WOL로 쓰도록 알려 준다(같은 Wi-Fi 직접 연결로만 간다).
    pub fn state_body(&self, mode: Mode, mac: Option<[u8; 6]>) -> Value {
        let mut v = json!({
            "standby": self.enabled(),
            "mode": mode.as_str(),
            "wol_note": "깨우기(WOL)는 노트북 하드웨어·BIOS·Windows 설정에 따라 안 될 수 있어요.",
        });
        if let Some(m) = mac {
            v["wol_mac"] = json!(format_mac(&m));
        }
        v
    }

    fn rate_ok(&self) -> bool {
        let mut r = lock(&self.recent);
        let t = Instant::now();
        while r
            .front()
            .is_some_and(|x| t.duration_since(*x) > Duration::from_secs(60))
        {
            r.pop_front();
        }
        if r.len() >= MAX_QUERIES_PER_MIN {
            return false;
        }
        r.push_back(t);
        true
    }
}

impl FrameHandler for StandbyService {
    fn on_frame(&self, device_id: &str, t: MsgType, f: Flags, _rid: u64, m: &Message) -> bool {
        if t != MsgType::StandbyCmd {
            return t == MsgType::StandbyState; // 폰이 보낸 상태는 쓰지 않는다(조용히 무시)
        }
        if f.is_response() {
            return true;
        }
        let Message::Other(_, v) = m else {
            return true;
        };
        // 허용된 명령은 "query"뿐이다. 모르는 명령은 무시.
        if v.get("cmd").and_then(Value::as_str) == Some("query") && self.rate_ok() {
            let body = self.state_body(self.mode(), self.host.mac());
            let _ = self.host.send(
                device_id,
                MsgType::StandbyState,
                Message::Other(MsgType::StandbyState, body),
            );
        }
        true
    }

    fn features(&self) -> Vec<String> {
        vec![FEATURE.to_string()]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Host {
        sent: Mutex<Vec<(MsgType, Value)>>,
        conn: AtomicBool,
    }
    impl StandbyHost for Host {
        fn send(&self, _d: &str, t: MsgType, m: Message) -> bool {
            if let Message::Other(_, v) = m {
                lock(&self.sent).push((t, v));
            }
            true
        }
        fn phone_connected(&self) -> bool {
            self.conn.load(Ordering::Relaxed)
        }
        fn mac(&self) -> Option<[u8; 6]> {
            Some([0x01, 0x23, 0x45, 0x67, 0x89, 0xab])
        }
    }

    #[test]
    fn magic_packet_bytes() {
        let m = [0x01, 0x23, 0x45, 0x67, 0x89, 0xab];
        let p = magic_packet(&m);
        assert_eq!(p.len(), 102);
        assert!(p[..6].iter().all(|b| *b == 0xff));
        for i in 0..16 {
            assert_eq!(&p[6 + i * 6..12 + i * 6], &m);
        }
    }

    #[test]
    fn mac_parse_and_format() {
        assert_eq!(
            parse_mac("01:23:45:67:89:AB"),
            Some([1, 0x23, 0x45, 0x67, 0x89, 0xab])
        );
        assert_eq!(
            parse_mac("01-23-45-67-89-ab"),
            Some([1, 0x23, 0x45, 0x67, 0x89, 0xab])
        );
        assert_eq!(
            parse_mac("0123456789ab"),
            Some([1, 0x23, 0x45, 0x67, 0x89, 0xab])
        );
        assert_eq!(format_mac(&[1, 2, 3, 4, 5, 0xff]), "01:02:03:04:05:FF");
        for bad in [
            "",
            "00:00:00:00:00:00",
            "ff:ff:ff:ff:ff:ff",
            "01:23:45:67:89",
            "01:23:45:67:89:ag",
            "01:23-45:67:89:ab",
            "0123456789a",
        ] {
            assert_eq!(parse_mac(bad), None, "{bad}");
        }
    }

    #[test]
    fn ipconfig_picks_adapter_with_local_ip() {
        let t = "\
Windows IP Configuration

Ethernet adapter 이더넷:

   Physical Address. . . . . . . . . : 00-11-22-33-44-55
   IPv4 Address. . . . . . . . . . . : 10.0.0.5(Preferred)

Wireless LAN adapter Wi-Fi:

   Description . . . . . . . . . . . : Intel(R) Wi-Fi
   Physical Address. . . . . . . . . : AA-BB-CC-DD-EE-01
   IPv4 Address. . . . . . . . . . . : 192.168.0.7(Preferred)
   Subnet Mask . . . . . . . . . . . : 255.255.255.0
";
        assert_eq!(
            parse_ipconfig_mac(t, Some("192.168.0.7")),
            Some([0xaa, 0xbb, 0xcc, 0xdd, 0xee, 1])
        );
        assert_eq!(
            parse_ipconfig_mac(t, Some("10.0.0.5")),
            Some([0, 0x11, 0x22, 0x33, 0x44, 0x55])
        );
        assert_eq!(parse_ipconfig_mac(t, Some("1.2.3.4")), None);
        assert!(parse_ipconfig_mac(t, None).is_some());
    }

    #[test]
    fn mode_and_intervals() {
        assert_eq!(Mode::of(false, true), Mode::Off);
        assert_eq!(Mode::of(true, false), Mode::Standby);
        assert_eq!(Mode::of(true, true), Mode::Awake);
        assert_eq!(loop_sleep_ms(false), (200, 100));
        assert_eq!(loop_sleep_ms(true), (1000, 1000));
        assert_eq!(
            net_check_every(true, Duration::from_secs(5)),
            Duration::from_secs(15)
        );
        assert_eq!(
            net_check_every(false, Duration::from_secs(5)),
            Duration::from_secs(5)
        );
    }

    fn query() -> Message {
        Message::Other(MsgType::StandbyCmd, json!({"cmd": "query"}))
    }

    #[test]
    fn query_replies_with_state_and_mac() {
        let h = Arc::new(Host::default());
        let s = StandbyService::new(true, h.clone());
        assert!(s.on_frame("d", MsgType::StandbyCmd, Flags::default(), 1, &query()));
        let sent = lock(&h.sent);
        assert_eq!(sent.len(), 1);
        assert_eq!(sent[0].0, MsgType::StandbyState);
        assert_eq!(sent[0].1["mode"], "standby");
        assert_eq!(sent[0].1["wol_mac"], "01:23:45:67:89:AB");
        assert_eq!(sent[0].1["standby"], true);
    }

    #[test]
    fn unknown_cmd_ignored_and_rate_limited() {
        let h = Arc::new(Host::default());
        let s = StandbyService::new(false, h.clone());
        let bad = Message::Other(MsgType::StandbyCmd, json!({"cmd": "sleep_now"}));
        assert!(s.on_frame("d", MsgType::StandbyCmd, Flags::default(), 1, &bad));
        assert!(lock(&h.sent).is_empty());
        for i in 0..40 {
            s.on_frame("d", MsgType::StandbyCmd, Flags::default(), i, &query());
        }
        assert_eq!(lock(&h.sent).len(), MAX_QUERIES_PER_MIN);
        assert_eq!(lock(&h.sent)[0].1["mode"], "off");
    }

    #[test]
    fn feature_always_advertised() {
        let s = StandbyService::new(false, Arc::new(Host::default()));
        assert_eq!(s.features(), vec!["standby".to_string()]);
    }
}
