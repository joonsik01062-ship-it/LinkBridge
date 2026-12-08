use crate::SERVICE_TYPE;
use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use std::collections::BTreeMap;
use std::time::{Duration, Instant};

/// TXT 레코드를 만들 입력(프로토콜 3.1~3.2).
pub struct TxtParams<'a> {
    /// 기기 ID(UUID 문자열). `id`와 인스턴스 이름은 **이 값의 앞 8자**다(지문 앞 8자가 아니다).
    pub device_id: &'a str,
    /// 인증서 지문(SPKI DER SHA-256) hex. `fp`는 앞 16자(표시·후보 찾기용, 보안 수단 아님).
    pub fp_hex: &'a str,
    pub name: &'a str,
    /// `android` / `macos` / `windows`
    pub platform: &'a str,
    /// 페어링 대기 중이면 `m=pairing`, 아니면 `m=ready`.
    pub pairing: bool,
    /// `DEVICE_INFO.features`. `f` 비트(3.2, 비트 9~11 포함)로 바뀐다.
    pub features: &'a [String],
    /// `DEVICE_INFO.relay_enabled`(`f` 비트 8).
    pub relay_enabled: bool,
}

/// TXT 사양(프로토콜 3.2): v, id(device_id 앞 8자), fp(앞 16자), n(32바이트 이내), p, m, f(선택).
/// `device_id`가 UUID 형식이 아니면 오류. `f`는 기능 비트가 하나도 없으면 생략한다.
pub fn build_txt(p: &TxtParams) -> Result<BTreeMap<String, String>, String> {
    let id = lb_core::txt::id_prefix(p.device_id).ok_or("device_id가 UUID 형식이 아닙니다")?;
    let n = lb_core::pairing::truncate_txt_name(p.name).to_string();
    let mut m = BTreeMap::new();
    m.insert("v".into(), "1".into());
    m.insert("id".into(), id);
    m.insert("fp".into(), p.fp_hex.chars().take(16).collect());
    m.insert("n".into(), n);
    m.insert("p".into(), p.platform.into());
    m.insert("m".into(), lb_core::txt::mode_value(p.pairing).into());
    let bits = lb_core::txt::feature_bits(p.features, p.relay_enabled);
    if bits != 0 {
        m.insert("f".into(), lb_core::txt::format_f(bits));
    }
    Ok(m)
}

/// 아직 `device_id`가 없는 실험 앱용 임시 ID: 지문에서 파생한 UUID 모양 문자열(지문 앞 8자와
/// 겹치지 않도록 도메인 문자열을 섞어 해시한다). 실제 앱은 영속 `device_id`를 `TxtParams`에 넣는다.
pub fn experimental_device_id(fp_hex: &str) -> String {
    use sha2::{Digest, Sha256};
    let h = Sha256::digest([b"LB-EXPERIMENT-DEVICE-ID".as_slice(), fp_hex.as_bytes()].concat());
    let mut b = [0u8; 16];
    b.copy_from_slice(&h[..16]);
    b[6] = (b[6] & 0x0f) | 0x40; // UUID v4 모양
    b[8] = (b[8] & 0x3f) | 0x80;
    lb_core::util::uuid_to_string(&b)
}

/// 이 프로세스에서 지금 광고 중인 인스턴스 이름. 같은 이름으로 광고를 둘 열면(등록 모드와 상시 연결이 따로
/// 광고를 켜는 경우) mDNS 이름 충돌로 서로 이름이 바뀌어 폰이 못 찾을 수 있어 두 번째는 거절한다.
fn active_names() -> &'static std::sync::Mutex<std::collections::HashSet<String>> {
    static N: std::sync::OnceLock<std::sync::Mutex<std::collections::HashSet<String>>> =
        std::sync::OnceLock::new();
    N.get_or_init(Default::default)
}

pub struct Advertiser {
    daemon: ServiceDaemon,
    fullname: String,
    inst: String,
}

impl Advertiser {
    /// 실험 앱 호환 진입점: `device_id`가 없어 [`experimental_device_id`]를 쓰고 기능 비트는 비운다.
    pub fn start(fp_hex: &str, name: &str, platform: &str, port: u16) -> Result<Self, String> {
        let device_id = experimental_device_id(fp_hex);
        Self::start_with(
            &TxtParams {
                device_id: &device_id,
                fp_hex,
                name,
                platform,
                pairing: false,
                features: &[],
                relay_enabled: false,
            },
            port,
        )
    }

    pub fn start_with(p: &TxtParams, port: u16) -> Result<Self, String> {
        let inst =
            lb_core::txt::instance_name(p.device_id).ok_or("device_id가 UUID 형식이 아닙니다")?;
        let txt = build_txt(p)?;
        if !active_names()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(inst.clone())
        {
            return Err("같은 이름의 광고가 이미 켜져 있어요".into());
        }
        // 이후 실패하면 이름을 도로 놓는다.
        let release = |inst: &str| {
            active_names()
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .remove(inst);
        };
        let daemon = match crate::netsel::lan_daemon() {
            Ok(d) => d,
            Err(e) => {
                release(&inst);
                return Err(e);
            }
        };
        let host = format!("{inst}.local.");
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            &inst,
            &host,
            "",
            port,
            txt.into_iter().collect::<std::collections::HashMap<_, _>>(),
        )
        .map_err(|e| {
            release(&inst);
            e.to_string()
        })?
        .enable_addr_auto();
        let fullname = info.get_fullname().to_string();
        if let Err(e) = daemon.register(info) {
            let _ = daemon.shutdown();
            release(&inst);
            return Err(e.to_string());
        }
        Ok(Self {
            daemon,
            fullname,
            inst,
        })
    }
    /// 광고를 멈춘다(Drop과 같은 동작이라 호출을 잊어도 정리된다).
    pub fn stop(self) {
        drop(self);
    }
}

impl Drop for Advertiser {
    fn drop(&mut self) {
        let _ = self.daemon.unregister(&self.fullname);
        let _ = self.daemon.shutdown();
        active_names()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&self.inst);
    }
}

/// 지정 시간 동안 탐색해 "이름 주소:포트 TXT" 줄 목록을 반환.
pub fn browse(secs: u64) -> Result<Vec<String>, String> {
    let daemon = crate::netsel::lan_daemon()?;
    let rx = daemon.browse(SERVICE_TYPE).map_err(|e| e.to_string())?;
    let end = Instant::now() + Duration::from_secs(secs);
    let mut found = BTreeMap::new();
    while let Some(left) = end.checked_duration_since(Instant::now()) {
        match rx.recv_timeout(left) {
            Ok(ServiceEvent::ServiceResolved(i)) => {
                let addrs: Vec<String> = i.get_addresses().iter().map(|a| a.to_string()).collect();
                let n = i.get_property_val_str("n").unwrap_or("?").to_string();
                let p = i.get_property_val_str("p").unwrap_or("?").to_string();
                found.insert(
                    i.get_fullname().to_string(),
                    format!("{n} ({p}) {}:{}", addrs.join(","), i.get_port()),
                );
            }
            Ok(_) => {}
            Err(_) => break,
        }
    }
    let _ = daemon.shutdown();
    Ok(found.into_values().collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// stop을 부르지 않고 놓아도(Drop) 멈추지 않고 정리된다.
    #[test]
    fn advertiser_drop_without_stop_does_not_hang() {
        let id = experimental_device_id(&"ab".repeat(32));
        let p = TxtParams {
            device_id: &id,
            fp_hex: &"ab".repeat(32),
            name: "t",
            platform: "windows",
            pairing: false,
            features: &[],
            relay_enabled: false,
        };
        if let Ok(a) = Advertiser::start_with(&p, 47811) {
            // 같은 이름으로 두 번째 광고는 거절되고, 놓으면 다시 쓸 수 있다.
            assert!(Advertiser::start_with(&p, 47812).is_err());
            let t = Instant::now();
            drop(a);
            assert!(t.elapsed() < Duration::from_secs(3));
            if let Ok(b) = Advertiser::start_with(&p, 47811) {
                drop(b);
            }
        }
    }
}
