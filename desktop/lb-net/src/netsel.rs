//! 네트워크 인터페이스·주소 고르기: 가상 인터페이스(VPN·도커·가상머신)를 피하고 Wi-Fi/이더넷 주소를 먼저 쓴다.
//!
//! * mDNS 데몬은 IPv6를 쓰지 않는다(아직 IPv6로 접속을 받지 않는다. 규격 3장).
//! * 맥에서는 `awdl`(AirDrop)·`llw`(저지연 Wi-Fi)·`utun`(VPN 터널) 같은 가상 인터페이스에서 광고·탐색하지 않는다:
//!   여기에 광고하면 폰이 닿지 못하는 주소가 섞이고 mDNS 패킷이 쓸데없이 나간다.
//! * 어떤 주소가 "진짜 LAN"인지 판단하는 값은 보안 수단이 아니다(보안은 TLS 지문 고정이 한다).
use crate::pair::is_private_addr;
use mdns_sd::{IfKind, ServiceDaemon};
use std::net::IpAddr;

/// 이름이 이 접두어 중 하나로 시작하는지(대소문자 무시).
pub fn has_prefix(name: &str, prefixes: &[&str]) -> bool {
    let n = name.to_ascii_lowercase();
    prefixes.iter().any(|p| n.starts_with(p))
}

/// 어느 OS에서나 가상으로 보는 인터페이스 이름 접두어(도커·가상머신·VPN·브리지 등).
const GENERIC_VIRTUAL: &[&str] = &[
    "docker",
    "veth",
    "br-",
    "virbr",
    "vmnet",
    "vboxnet",
    "vethernet",
    "tailscale",
    "zt",
    "wg",
    "tun",
    "tap",
    "hyper-v",
    "vmware",
    "virtualbox",
    "wsl",
];

/// 맥 전용 가상 인터페이스 이름(근거): `awdl`=AirDrop/Handoff용 Wi-Fi 직접 연결, `llw`=저지연 Wi-Fi,
/// `utun`=VPN·iCloud 비공개 릴레이 터널, `anpi`=Apple 내부, `ap`=내부 액세스 포인트, `bridge`=Thunderbolt/
/// 인터넷 공유 브리지, `gif`/`stf`=터널, `pktap`=패킷 캡처. 실기기(맥)에서만 확인 가능하다.
#[cfg(target_os = "macos")]
const MAC_VIRTUAL: &[&str] = &[
    "awdl", "llw", "utun", "anpi", "ap", "bridge", "gif", "stf", "pktap",
];
#[cfg(not(target_os = "macos"))]
const MAC_VIRTUAL: &[&str] = &[];

/// 가상(광고·접속에 쓰지 않을) 인터페이스인지.
pub fn is_virtual_iface(name: &str) -> bool {
    has_prefix(name, GENERIC_VIRTUAL) || has_prefix(name, MAC_VIRTUAL)
}

/// 우선순위가 높을수록 앞(작은 값). 이름이 Wi-Fi/이더넷답고(en*, wlan*, wl*, eth*, Wi-Fi, Ethernet) 가상이 아닐 때 우선.
fn iface_rank(name: &str) -> u8 {
    if is_virtual_iface(name) {
        return 9;
    }
    if has_prefix(
        name,
        &[
            "en",
            "wlan",
            "wl",
            "eth",
            "wi-fi",
            "wifi",
            "ethernet",
            "이더넷",
        ],
    ) {
        0
    } else {
        5
    }
}

/// (인터페이스 이름, IPv4 주소) 목록과 OS가 경로로 고른 출발 주소로 이 노트북의 LAN 주소를 고른다.
/// 경로 주소가 가상 인터페이스에 있으면 버리고 가장 알맞은 실제 인터페이스의 사설 IPv4를 쓴다.
pub fn pick_lan_ip(ifaces: &[(String, IpAddr)], route_ip: Option<IpAddr>) -> Option<IpAddr> {
    let cand: Vec<&(String, IpAddr)> = ifaces
        .iter()
        .filter(|(_, ip)| ip.is_ipv4() && is_private_addr(*ip) && !ip.is_loopback())
        .filter(|(_, ip)| !matches!(ip, IpAddr::V4(a) if a.is_link_local()))
        .collect();
    if let Some(r) = route_ip {
        if let Some((n, _)) = cand.iter().find(|(_, ip)| *ip == r) {
            if !is_virtual_iface(n) {
                return Some(r);
            }
        } else if cand.is_empty() && is_private_addr(r) {
            // 인터페이스 목록을 못 읽었다: 경로 주소를 그대로 쓴다.
            return Some(r);
        }
    }
    let mut v: Vec<&&(String, IpAddr)> =
        cand.iter().filter(|(n, _)| !is_virtual_iface(n)).collect();
    v.sort_by_key(|(n, ip)| (iface_rank(n), *ip));
    v.first().map(|(_, ip)| *ip)
}

/// 이 컴퓨터의 (인터페이스 이름, 주소) 목록(루프백 제외).
pub fn list_ifaces() -> Vec<(String, IpAddr)> {
    if_addrs::get_if_addrs()
        .map(|v| {
            v.into_iter()
                .filter(|i| !i.is_loopback())
                .map(|i| (i.name.clone(), i.ip()))
                .collect()
        })
        .unwrap_or_default()
}

/// 상대 광고 주소의 우선순위: 우리와 같은 /24 > 같은 /16 > 나머지 사설 > 링크로컬, IPv4 먼저.
/// 도커(172.17.x)·VPN 대역처럼 우리 LAN과 떨어진 주소는 뒤로 간다.
pub fn rank_addr(ip: IpAddr, local: Option<IpAddr>) -> u8 {
    match (ip, local) {
        (IpAddr::V4(a), Some(IpAddr::V4(l))) => {
            let (a, l) = (a.octets(), l.octets());
            if a[..3] == l[..3] {
                0
            } else if a[..2] == l[..2] {
                1
            } else if a[0] == 169 && a[1] == 254 {
                4
            } else {
                2
            }
        }
        (IpAddr::V4(a), _) => {
            if a.is_link_local() {
                4
            } else {
                2
            }
        }
        (IpAddr::V6(_), _) => 6,
    }
}

/// 주소를 우선순위·값 순으로 정렬해 중복을 없앤다. 같은 집합이면 항상 같은 순서가 된다.
pub fn sort_addrs(mut v: Vec<IpAddr>, local: Option<IpAddr>) -> Vec<IpAddr> {
    v.sort_by_key(|ip| (rank_addr(*ip, local), *ip));
    v.dedup();
    v
}

/// IPv6를 끄고(맥은 가상 인터페이스도 끈) mDNS 데몬을 만든다.
pub fn lan_daemon() -> Result<ServiceDaemon, String> {
    let d = ServiceDaemon::new().map_err(|e| e.to_string())?;
    let _ = d.disable_interface(IfKind::IPv6);
    if cfg!(target_os = "macos") {
        for (name, _) in list_ifaces() {
            if is_virtual_iface(&name) {
                let _ = d.disable_interface(IfKind::Name(name));
            }
        }
    }
    Ok(d)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ip(s: &str) -> IpAddr {
        s.parse().unwrap()
    }

    #[test]
    fn virtual_names_are_skipped_and_wifi_wins() {
        assert!(is_virtual_iface("docker0") && is_virtual_iface("veth12ab"));
        assert!(is_virtual_iface("vEthernet (WSL)") && is_virtual_iface("tun0"));
        assert!(
            !is_virtual_iface("en0") && !is_virtual_iface("wlan0") && !is_virtual_iface("Wi-Fi")
        );
        let ifs = vec![
            ("docker0".to_string(), ip("172.17.0.1")),
            ("wlan0".to_string(), ip("192.168.0.5")),
            ("br0x".to_string(), ip("10.9.9.9")),
        ];
        // 경로 주소가 도커면 버리고 Wi-Fi를 쓴다.
        assert_eq!(
            pick_lan_ip(&ifs, Some(ip("172.17.0.1"))),
            Some(ip("192.168.0.5"))
        );
        // 경로 주소가 실제 인터페이스면 그대로.
        assert_eq!(
            pick_lan_ip(&ifs, Some(ip("10.9.9.9"))),
            Some(ip("10.9.9.9"))
        );
        // 목록을 못 읽었으면 경로 주소.
        assert_eq!(
            pick_lan_ip(&[], Some(ip("192.168.1.2"))),
            Some(ip("192.168.1.2"))
        );
        assert_eq!(pick_lan_ip(&[], Some(ip("8.8.8.8"))), None);
    }

    #[test]
    fn address_order_is_a_stable_set_not_arrival_order() {
        let local = Some(ip("192.168.0.5"));
        let a = sort_addrs(
            vec![ip("172.17.0.2"), ip("192.168.0.9"), ip("192.168.7.1")],
            local,
        );
        let b = sort_addrs(
            vec![ip("192.168.7.1"), ip("172.17.0.2"), ip("192.168.0.9")],
            local,
        );
        assert_eq!(a, b);
        assert_eq!(a[0], ip("192.168.0.9"));
        assert_eq!(a[1], ip("192.168.7.1"));
        assert_eq!(a[2], ip("172.17.0.2"));
        assert_eq!(
            sort_addrs(vec![ip("fe80::1"), ip("10.0.0.2")], None)[0],
            ip("10.0.0.2")
        );
    }
}
