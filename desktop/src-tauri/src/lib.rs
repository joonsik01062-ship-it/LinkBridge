//! Tauri 명령. 실제 로직은 lb-net(실험)과 lb-core에 있다. 개인키는 UI로 보내지 않는다.
use lb_net::{
    cert::Identity,
    mdns::{build_txt, Advertiser, TxtParams},
    peer::{self, PeerServer},
    store, tls,
};
use serde::Serialize;
use std::sync::Mutex;

struct Exp {
    identity: Mutex<Option<Identity>>,
    adv: Mutex<Option<Advertiser>>,
    peer: Mutex<Option<PeerServer>>,
    /// 실험용 device_id: 앱 실행 시 한 번 만든 무작위 UUID v4. 메모리에만 두며 키와 무관하다.
    device_id: String,
}

impl Default for Exp {
    fn default() -> Self {
        Self {
            identity: Mutex::new(None),
            adv: Mutex::new(None),
            peer: Mutex::new(None),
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

/// 같은 Wi-Fi에서 폰이 접속할 이 노트북의 주소(패킷은 보내지 않고 OS가 고르는 출발 주소만 본다).
fn local_ip() -> String {
    std::net::UdpSocket::bind("0.0.0.0:0")
        .and_then(|s| s.connect("192.0.2.1:9").map(|_| s))
        .and_then(|s| s.local_addr())
        .map(|a| a.ip().to_string())
        .unwrap_or_else(|_| "알 수 없음".into())
}

fn take_identity(st: &Exp) -> Result<Identity, String> {
    // (a)에서 만든 신원과 같은 키를 쓴다(지문이 mDNS 광고·서버·화면에서 모두 같게). 먼저 인증서를 만들어야 한다.
    let g = st.identity.lock().map_err(|e| e.to_string())?;
    g.as_ref()
        .ok_or("먼저 (a)에서 인증서를 생성하세요")?
        .duplicate(&device_name())
}

#[tauri::command]
fn exp_peer_serve_start(
    st: tauri::State<Exp>,
    port: String,
    allow_pin: String,
) -> Result<String, String> {
    let pin = peer::parse_pin(&allow_pin)?;
    let port: u16 = if port.trim().is_empty() {
        0
    } else {
        port.trim().parse().map_err(|_| "포트는 숫자여야 합니다")?
    };
    let id = take_identity(&st)?;
    let fp = id.fingerprint_hex();
    let srv = PeerServer::start(id, pin, port)?;
    let msg = format!(
        "접속 받기 시작: {}:{} (같은 Wi-Fi의 폰에서 접속). 이 서버 지문 앞 8자={}..., 허용 상대 지문={}",
        local_ip(),
        srv.port,
        &fp[..8],
        if pin.is_some() { "지정함" } else { "아무나(시험 전용)" }
    );
    if let Some(old) = st.peer.lock().map_err(|e| e.to_string())?.replace(srv) {
        old.stop();
    }
    Ok(msg)
}

#[tauri::command]
fn exp_peer_serve_stop(st: tauri::State<Exp>) -> Result<String, String> {
    if let Some(s) = st.peer.lock().map_err(|e| e.to_string())?.take() {
        s.stop();
    }
    Ok("접속 받기 중지".into())
}

#[tauri::command]
fn exp_peer_serve_log(st: tauri::State<Exp>) -> Result<Vec<String>, String> {
    Ok(st
        .peer
        .lock()
        .map_err(|e| e.to_string())?
        .as_ref()
        .map(|s| s.log())
        .unwrap_or_default())
}

#[tauri::command]
async fn exp_peer_connect(
    st: tauri::State<'_, Exp>,
    host: String,
    port: String,
    pin: String,
) -> Result<String, String> {
    let pin = peer::parse_pin(&pin)?;
    let port: u16 = port.trim().parse().map_err(|_| "포트는 숫자여야 합니다")?;
    let addr: std::net::SocketAddr = format!("{}:{}", host.trim(), port)
        .parse()
        .map_err(|_| "주소 형식이 올바르지 않습니다(예: 192.168.0.12)")?;
    let id = take_identity(&st)?;
    tauri::async_runtime::spawn_blocking(move || peer::connect(&id, addr, pin))
        .await
        .map_err(|e| e.to_string())?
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
            exp_peer_serve_start,
            exp_peer_serve_stop,
            exp_peer_serve_log,
            exp_peer_connect,
            exp_mdns_start,
            exp_mdns_stop,
            exp_mdns_browse
        ])
        .run(tauri::generate_context!())
        .expect("앱 실행 오류");
}
