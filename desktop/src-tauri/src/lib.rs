//! Tauri 명령. 실제 로직은 lb-net(실험)과 lb-core에 있다. 개인키는 UI로 보내지 않는다.
use lb_net::{cert::Identity, mdns::Advertiser, store, tls};
use serde::Serialize;
use std::sync::Mutex;

#[derive(Default)]
struct Exp {
    identity: Mutex<Option<Identity>>,
    adv: Mutex<Option<Advertiser>>,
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
    let keystore = match store::try_store(&id) {
        Ok(()) => "OS 보안 저장소에 저장 시도 성공 (실기기 미검증: 맥 키체인/Windows 자격 증명 관리자에서 확인 필요)".to_string(),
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
    let adv = Advertiser::start(&id.fingerprint_hex(), &device_name(), platform, 47810)?;
    if let Some(old) = st.adv.lock().map_err(|e| e.to_string())?.replace(adv) {
        old.stop();
    }
    Ok("광고 시작 (_linkbridge._tcp, 포트 47810 표시용: 이 실험은 해당 포트에서 접속을 받지 않습니다). 실기기 미검증".into())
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
