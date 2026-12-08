//! Tauri 명령. 실제 로직은 lb-net(실험)과 lb-core에 있다. 개인키는 UI로 보내지 않는다.
use lb_net::{
    cert::Identity,
    mdns::{build_txt, Advertiser, TxtParams},
    store, tls,
};
use serde::Serialize;
use std::sync::Mutex;

struct Exp {
    identity: Mutex<Option<Identity>>,
    adv: Mutex<Option<Advertiser>>,
    /// 실험용 device_id: 앱 실행 시 한 번 만든 무작위 UUID v4. 메모리에만 두며 키와 무관하다.
    device_id: String,
}

impl Default for Exp {
    fn default() -> Self {
        Self {
            identity: Mutex::new(None),
            adv: Mutex::new(None),
            device_id: random_device_id(),
        }
    }
}

fn random_device_id() -> String {
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).expect("OS 난수 사용 불가");
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    lb_core::util::uuid_to_string(&b)
}

#[derive(Serialize)]
struct CertReport {
    fingerprint: String,
    keystore: String,
}

fn device_name() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "LinkBridge-PC".into())
}

#[tauri::command]
fn exp_generate_cert(st: tauri::State<Exp>) -> Result<CertReport, String> {
    let id = Identity::generate(&device_name())?;
    // 저장만 성공으로 보지 않고 다시 읽어 같은 키(지문)인지 확인한다.
    let keystore = match store::try_store(&id) {
        Ok(()) => match store::try_load(&device_name()) {
            Ok(back) if back.fingerprint_hex() == id.fingerprint_hex() => {
                "OS 보안 저장소에 저장하고 다시 읽어 지문 일치 확인 (맥 키체인/Windows 자격 증명 관리자, 실기기 첫 확인)".to_string()
            }
            Ok(_) => "보안 저장소에서 읽은 키의 지문이 다릅니다. 저장소를 믿을 수 없음".to_string(),
            Err(e) => format!("저장은 됐다고 하나 다시 읽기 실패: {e} (재시작하면 키가 사라질 수 있음)"),
        },
        Err(e) => format!("보안 저장소 저장 실패: {e} (키는 메모리에만 있고 앱을 닫으면 사라집니다)"),
    };
    let rep = CertReport {
        fingerprint: id.fingerprint_hex(),
        keystore,
    };
    *st.identity.lock().map_err(|e| e.to_string())? = Some(id);
    Ok(rep)
}

#[tauri::command]
fn exp_mtls_demo() -> Vec<String> {
    tls::local_demo()
}

#[tauri::command]
fn exp_mdns_start(st: tauri::State<Exp>) -> Result<String, String> {
    let g = st.identity.lock().map_err(|e| e.to_string())?;
    let id = g.as_ref().ok_or("먼저 인증서를 생성하세요")?;
    let platform = if cfg!(target_os = "macos") {
        "macos"
    } else {
        "windows"
    };
    // 아직 구현되지 않은 기능 비트는 켜지 않는다(features 비움, relay 꺼짐). 실험 앱은 페어링 전이라 m=pairing.
    let params = TxtParams {
        device_id: &st.device_id,
        fp_hex: &id.fingerprint_hex(),
        name: &device_name(),
        platform,
        pairing: true,
        features: &[],
        relay_enabled: false,
    };
    let txt = build_txt(&params)?;
    let adv = Advertiser::start_with(&params, 47810)?;
    if let Some(old) = st.adv.lock().map_err(|e| e.to_string())?.replace(adv) {
        old.stop();
    }
    let t = |k: &str| txt.get(k).map(String::as_str).unwrap_or("-");
    Ok(format!(
        "광고 시작 (_linkbridge._tcp, 포트 47810 표시용: 이 실험은 해당 포트에서 접속을 받지 않습니다). 실기기 미검증\nTXT id(device_id 앞 8자)={} m={} f={} p={}",
        t("id"),
        t("m"),
        t("f"),
        t("p")
    ))
}

#[tauri::command]
fn exp_mdns_stop(st: tauri::State<Exp>) -> Result<String, String> {
    if let Some(a) = st.adv.lock().map_err(|e| e.to_string())?.take() {
        a.stop();
    }
    Ok("광고 중지".into())
}

#[tauri::command]
async fn exp_mdns_browse() -> Result<Vec<String>, String> {
    tauri::async_runtime::spawn_blocking(|| lb_net::mdns::browse(4))
        .await
        .map_err(|e| e.to_string())?
}

pub fn run() {
    tauri::Builder::default()
        .manage(Exp::default())
        .invoke_handler(tauri::generate_handler![
            exp_generate_cert,
            exp_mtls_demo,
            exp_mdns_start,
            exp_mdns_stop,
            exp_mdns_browse
        ])
        .run(tauri::generate_context!())
        .expect("앱 실행 오류");
}
