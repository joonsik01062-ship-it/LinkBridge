use crate::SERVICE_TYPE;
use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use std::collections::BTreeMap;
use std::time::{Duration, Instant};

/// TXT 사양(프로토콜 3.2): v, id, fp(앞 16자), n(32바이트 이내), p, m
pub fn build_txt(fp_hex: &str, name: &str, platform: &str) -> BTreeMap<String, String> {
    let n = lb_core::pairing::truncate_txt_name(name).to_string();
    let mut m = BTreeMap::new();
    m.insert("v".into(), "1".into());
    m.insert("id".into(), fp_hex.chars().take(8).collect());
    m.insert("fp".into(), fp_hex.chars().take(16).collect());
    m.insert("n".into(), n);
    m.insert("p".into(), platform.into());
    m.insert("m".into(), "ready".into());
    m
}

pub struct Advertiser {
    daemon: ServiceDaemon,
    fullname: String,
}

impl Advertiser {
    pub fn start(fp_hex: &str, name: &str, platform: &str, port: u16) -> Result<Self, String> {
        let daemon = ServiceDaemon::new().map_err(|e| e.to_string())?;
        let inst = format!("LB-{}", fp_hex.chars().take(8).collect::<String>());
        let host = format!("{inst}.local.");
        let info = ServiceInfo::new(
            SERVICE_TYPE,
            &inst,
            &host,
            "",
            port,
            build_txt(fp_hex, name, platform)
                .into_iter()
                .collect::<std::collections::HashMap<_, _>>(),
        )
        .map_err(|e| e.to_string())?
        .enable_addr_auto();
        let fullname = info.get_fullname().to_string();
        daemon.register(info).map_err(|e| e.to_string())?;
        Ok(Self { daemon, fullname })
    }
    pub fn stop(self) {
        let _ = self.daemon.unregister(&self.fullname);
        let _ = self.daemon.shutdown();
    }
}

/// 지정 시간 동안 탐색해 "이름 주소:포트 TXT" 줄 목록을 반환.
pub fn browse(secs: u64) -> Result<Vec<String>, String> {
    let daemon = ServiceDaemon::new().map_err(|e| e.to_string())?;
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
