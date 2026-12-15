//! 글과 명령 실행(규격 2.21)의 노트북 쪽 연결부. 로직은 `lb-net::cmd`, 프로세스 실행은 `lb-os::cmdrun`(`unsafe` 없음, 관리자 권한 거절 포함).
//! 허용 스위치는 기본 꺼짐이고, 켤 때는 화면(`ui/app.js`)이 위험을 설명하는 확인 창을 먼저 띄운다.
use lb_net::cmd::{
    CmdConfig, CmdHandler, CmdOs, CmdService, CmdUi, CmdView, Mode, Registered, RunOut, RunPlan,
    ShellKind, Via, Volume,
};
use lb_net::link::FrameHandler;
use lb_net::screen_source::Sink;
use serde::Serialize;
use std::io::Write;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Manager};

use crate::screen::EngineSink;
use crate::PairApp;

const AUDIT_FILE: &str = "cmd_audit.jsonl";
const AUDIT_KEEP: usize = 200;

struct OsCmd {
    handle: AppHandle,
    dir: Option<PathBuf>,
}

impl OsCmd {
    fn audit_path(&self) -> Option<PathBuf> {
        self.dir.as_ref().map(|d| d.join(AUDIT_FILE))
    }
}

impl CmdOs for OsCmd {
    fn run(&self, plan: &RunPlan, cancel: &AtomicBool) -> RunOut {
        let spec = match plan {
            RunPlan::Shell {
                text,
                shell,
                timeout,
            } => lb_os::cmdrun::shell_spec(
                text,
                match shell {
                    ShellKind::Cmd => lb_os::cmdrun::WinShell::Cmd,
                    ShellKind::Powershell => lb_os::cmdrun::WinShell::PowerShell,
                },
                *timeout,
            ),
            RunPlan::Program {
                program,
                args,
                timeout,
            } => lb_os::cmdrun::program_spec(program, args, *timeout),
        };
        let o = lb_os::cmdrun::run_capture(&spec, cancel, || {});
        RunOut {
            exit: o.exit,
            out: o.out,
            truncated: o.truncated,
            timed_out: o.timed_out,
            cancelled: o.cancelled,
            error: o.spawn_error,
        }
    }

    fn open_url(&self, url: &str) -> bool {
        lb_os::cmdrun::open_url(url)
    }

    fn lock_screen(&self) -> bool {
        lb_os::lock_workstation()
    }

    fn volume(&self, v: Volume) -> bool {
        lb_os::cmdrun::volume(match v {
            Volume::Up => lb_os::cmdrun::Vol::Up,
            Volume::Down => lb_os::cmdrun::Vol::Down,
            Volume::Mute => lb_os::cmdrun::Vol::Mute,
        })
    }

    fn wall_ms(&self) -> u64 {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_millis() as u64)
    }

    fn device_name(&self, id: &str) -> String {
        self.handle
            .try_state::<PairApp>()
            .and_then(|p| p.link.engine())
            .and_then(|e| e.status().peers.into_iter().find(|p| p.device_id == id))
            .map_or_else(|| "알 수 없는 기기".to_string(), |p| p.name)
    }

    fn audit_load(&self) -> Vec<String> {
        let Some(p) = self.audit_path() else {
            return Vec::new();
        };
        let all: Vec<String> = std::fs::read_to_string(&p)
            .map(|t| t.lines().map(str::to_string).collect())
            .unwrap_or_default();
        if all.len() > AUDIT_KEEP * 2 {
            // 파일이 너무 커졌으면 최근 것만 남겨 다시 쓴다.
            let keep: Vec<String> = all[all.len() - AUDIT_KEEP..].to_vec();
            let tmp = p.with_extension("jsonl.tmp");
            if std::fs::write(&tmp, keep.join("\n") + "\n").is_ok() {
                let _ = std::fs::rename(&tmp, &p);
            }
            return keep;
        }
        all
    }

    fn audit_append(&self, line: &str) {
        let Some(p) = self.audit_path() else { return };
        if let Some(d) = p.parent() {
            let _ = std::fs::create_dir_all(d);
        }
        if let Ok(mut f) = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(p)
        {
            let _ = writeln!(f, "{line}");
        }
    }

    fn audit_clear(&self) {
        if let Some(p) = self.audit_path() {
            let _ = std::fs::remove_file(p);
        }
    }
}

struct AppUi(AppHandle);

impl CmdUi for AppUi {
    fn attention(&self) {
        crate::show_main(&self.0);
    }
}

/// 서비스를 만들고 0.25초마다 승인 만료를 확인하는 스레드를 켠다. 폰 지문 승인은 도구(`tools_b`) 서비스를 쓴다.
pub fn start(
    handle: AppHandle,
    cfg: CmdConfig,
    tools: Arc<lb_net::tools_b::ToolsService>,
    data_dir: Option<PathBuf>,
) -> Arc<CmdService> {
    let svc = CmdService::new(
        Arc::new(OsCmd {
            handle: handle.clone(),
            dir: data_dir,
        }),
        Arc::new(EngineSink(handle.clone())) as Arc<dyn Sink>,
        Arc::new(AppUi(handle.clone())),
        tools,
        cfg,
    );
    let s = svc.clone();
    let _ = std::thread::Builder::new()
        .name("lb-cmd-tick".into())
        .spawn(move || loop {
            std::thread::sleep(Duration::from_millis(250));
            if let Some(p) = handle.try_state::<PairApp>() {
                if p.link.quitting.load(Ordering::SeqCst) {
                    s.stop_all();
                    return;
                }
            }
            s.tick(Instant::now());
        });
    svc
}

pub fn handler(s: &Arc<CmdService>) -> Arc<dyn FrameHandler> {
    Arc::new(CmdHandler(s.clone()))
}

#[derive(Serialize)]
pub struct CmdState {
    #[serde(flatten)]
    pub view: CmdView,
    /// 이 앱이 관리자(root) 권한으로 돌고 있는가(그러면 명령을 실행하지 않는다).
    pub elevated: bool,
    pub windows: bool,
}

fn save(app: &PairApp) {
    let c = app.cmd.config();
    app.link.update_settings(|s| s.cmd = c);
}

#[tauri::command]
pub fn cmd_state(app: tauri::State<PairApp>) -> CmdState {
    CmdState {
        view: app.cmd.view(),
        elevated: lb_os::cmdrun::self_is_elevated(),
        windows: cfg!(windows),
    }
}

#[tauri::command]
pub fn cmd_set_enabled(app: tauri::State<PairApp>, on: bool) {
    app.cmd.set_enabled(on);
    save(&app);
}

#[tauri::command]
pub fn cmd_set_mode(app: tauri::State<PairApp>, mode: String) -> Result<(), String> {
    app.cmd.set_mode(match mode.as_str() {
        "free" => Mode::Free,
        "safe" => Mode::Safe,
        _ => return Err("알 수 없는 방식이에요.".into()),
    });
    save(&app);
    Ok(())
}

#[tauri::command]
pub fn cmd_set_via(app: tauri::State<PairApp>, via: String) -> Result<(), String> {
    app.cmd.set_via(match via.as_str() {
        "laptop" => Via::Laptop,
        "phone" => Via::Phone,
        "either" => Via::Either,
        _ => return Err("알 수 없는 승인 방법이에요.".into()),
    });
    save(&app);
    Ok(())
}

#[tauri::command]
pub fn cmd_set_shell(app: tauri::State<PairApp>, shell: String) -> Result<(), String> {
    app.cmd.set_shell(match shell.as_str() {
        "cmd" => ShellKind::Cmd,
        "powershell" => ShellKind::Powershell,
        _ => return Err("알 수 없는 셸이에요.".into()),
    });
    save(&app);
    Ok(())
}

#[tauri::command]
pub fn cmd_set_timeout(app: tauri::State<PairApp>, secs: u64) {
    app.cmd.set_timeout(secs);
    save(&app);
}

#[tauri::command]
pub fn cmd_set_registered(app: tauri::State<PairApp>, list: Vec<Registered>) -> Result<(), String> {
    app.cmd.set_registered(list)?;
    save(&app);
    Ok(())
}

/// 노트북 확인 창의 답.
#[tauri::command]
pub fn cmd_decide(
    app: tauri::State<PairApp>,
    req: String,
    approve: bool,
    ack_danger: bool,
) -> Result<(), String> {
    app.cmd.laptop_decide(&req, approve, ack_danger)
}

/// 실행 중인 명령을 멈추고 대기 중인 승인을 거절한다.
#[tauri::command]
pub fn cmd_stop(app: tauri::State<PairApp>) {
    app.cmd.stop_all();
}

#[tauri::command]
pub fn cmd_clear_audit(app: tauri::State<PairApp>) {
    app.cmd.clear_audit();
}
