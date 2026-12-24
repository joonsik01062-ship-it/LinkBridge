//! 입력 주입을 **전용 스레드**에서 한다. 전에는 폰 연결 스레드에서 바로 주입해, 주입·앞 창 전환(AttachThreadInput 등)이
//! 응답 없는 창에 걸리면 입력뿐 아니라 화면·커서·핑까지 전부 멈췄다. 순서는 그대로(한 줄), 놓기(`release_all`)도 같은 줄에 선다.
use crate::screen_perf::CursorSample;
use crate::screen_source::{Backend, Grabber, VideoEncoder};
use serde_json::Value;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::{channel, Sender, SyncSender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// 밀린 일이 이만큼 넘으면 버려도 되는 이동·스크롤은 버린다(멈췄다 풀릴 때 몰아서 튀지 않게).
const MAX_PENDING_MOVES: usize = 128;
/// `release_all` 이 끝나기를 기다리는 한도(앱 종료 직전에도 놓기가 나가게; 주입이 멈춰 있으면 포기).
const RELEASE_WAIT: Duration = Duration::from_millis(300);

enum Job {
    Inject(Value),
    Begin,
    Release(Option<SyncSender<()>>),
    Retry,
}

/// [`Backend`] 를 감싸 `inject`·`begin_input`·`release_all` 을 전용 스레드로 보낸다. 나머지는 그대로 넘긴다.
pub struct QueuedBackend {
    inner: Arc<dyn Backend>,
    tx: Mutex<Sender<Job>>,
    pending: Arc<AtomicUsize>,
}

impl QueuedBackend {
    pub fn new(inner: Arc<dyn Backend>) -> Self {
        let (tx, rx) = channel::<Job>();
        let pending = Arc::new(AtomicUsize::new(0));
        let (worker, left) = (inner.clone(), pending.clone());
        // 스레드를 못 만들면 `rx` 가 버려져 보내기가 실패하고, 그때는 부른 스레드에서 바로 처리한다.
        let _ = std::thread::Builder::new()
            .name("lb-input".into())
            .spawn(move || {
                while let Ok(job) = rx.recv() {
                    match job {
                        Job::Inject(ev) => worker.inject(&ev),
                        Job::Begin => worker.begin_input(),
                        Job::Release(done) => {
                            worker.release_all();
                            if let Some(done) = done {
                                let _ = done.send(());
                            }
                        }
                        Job::Retry => worker.retry_release(),
                    }
                    left.fetch_sub(1, Ordering::SeqCst);
                }
            });
        QueuedBackend {
            inner,
            tx: Mutex::new(tx),
            pending,
        }
    }

    /// 아직 끝나지 않은 일의 수(진단: 계속 남아 있으면 주입이 멈춘 것).
    pub fn pending(&self) -> usize {
        self.pending.load(Ordering::SeqCst)
    }

    fn push(&self, job: Job) -> Result<(), Job> {
        self.pending.fetch_add(1, Ordering::SeqCst);
        let tx = self.tx.lock().unwrap_or_else(|e| e.into_inner());
        tx.send(job).map_err(|e| {
            self.pending.fetch_sub(1, Ordering::SeqCst);
            e.0
        })
    }
}

impl Backend for QueuedBackend {
    fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
        self.inner.open()
    }
    fn inject(&self, ev: &Value) {
        if self.pending() >= MAX_PENDING_MOVES && crate::input_gate::droppable(ev) {
            return;
        }
        if let Err(Job::Inject(ev)) = self.push(Job::Inject(ev.clone())) {
            self.inner.inject(&ev);
        }
    }
    fn can_inject(&self) -> bool {
        self.inner.can_inject()
    }
    fn release_all(&self) {
        let (done, wait) = std::sync::mpsc::sync_channel(1);
        if self.push(Job::Release(Some(done))).is_err() {
            self.inner.release_all();
        } else {
            let _ = wait.recv_timeout(RELEASE_WAIT);
        }
    }
    fn retry_release(&self) {
        if self.pending() == 0 && self.push(Job::Retry).is_err() {
            self.inner.retry_release();
        }
    }
    fn begin_input(&self) {
        if self.push(Job::Begin).is_err() {
            self.inner.begin_input();
        }
    }
    fn input_blocked(&self) -> Option<&'static str> {
        self.inner.input_blocked()
    }
    // 줄을 세우지 않는다: 주입 스레드가 멈춰 있어도 '도착했다'는 기록은 남아야 한다.
    fn note_batch(&self, rel: u64, abs: u64, passed: u64) {
        self.inner.note_batch(rel, abs, passed);
    }
    fn cursor(&self) -> Option<CursorSample> {
        self.inner.cursor()
    }
    fn video_encoder(
        &self,
        w: u32,
        h: u32,
        fps: u32,
        bitrate: u32,
    ) -> Result<Box<dyn VideoEncoder>, String> {
        self.inner.video_encoder(w, h, fps, bitrate)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::time::Instant;

    /// 감싸는 층이 영상 인코더를 넘기지 않으면 H.264 가 조용히 꺼진다(실제로 있었던 병합 오류).
    #[test]
    fn video_encoder_is_forwarded_to_the_real_backend() {
        struct Enc;
        impl Backend for Enc {
            fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
                Err("x".into())
            }
            fn inject(&self, _ev: &Value) {}
            fn can_inject(&self) -> bool {
                false
            }
            fn note_batch(&self, rel: u64, _abs: u64, _passed: u64) {
                assert_eq!(rel, 7, "forwarded");
                panic!("note_batch");
            }
            fn video_encoder(
                &self,
                _w: u32,
                _h: u32,
                _fps: u32,
                _bitrate: u32,
            ) -> Result<Box<dyn VideoEncoder>, String> {
                Err("forwarded".into())
            }
        }
        let q = QueuedBackend::new(Arc::new(Enc));
        let told = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| q.note_batch(7, 0, 0)));
        assert!(told.is_err(), "note_batch 도 넘겨야 한다");
        assert_eq!(
            q.video_encoder(64, 36, 30, 1).err().as_deref(),
            Some("forwarded")
        );
    }

    /// 첫 주입이 문(`gate`)이 열릴 때까지 멈추는 가짜(응답 없는 창에 걸린 상황).
    struct Stuck {
        gate: Mutex<std::sync::mpsc::Receiver<()>>,
        log: Mutex<Vec<String>>,
    }
    impl Backend for Stuck {
        fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
            Err("no".into())
        }
        fn can_inject(&self) -> bool {
            true
        }
        fn inject(&self, ev: &Value) {
            if ev["k"] == "hang" {
                let _ = self.gate.lock().unwrap().recv();
            }
            self.log
                .lock()
                .unwrap()
                .push(ev["k"].as_str().unwrap_or("").to_string());
        }
        fn release_all(&self) {
            self.log.lock().unwrap().push("release".into());
        }
    }

    #[test]
    fn a_hung_injection_does_not_block_the_caller_and_order_is_kept() {
        let (open, gate) = channel();
        let inner = Arc::new(Stuck {
            gate: Mutex::new(gate),
            log: Mutex::new(vec![]),
        });
        let q = QueuedBackend::new(inner.clone());
        let t = Instant::now();
        q.inject(&json!({"k": "hang"}));
        for _ in 0..500 {
            q.inject(&json!({"k": "rel"}));
        }
        q.inject(&json!({"k": "btn"}));
        assert!(t.elapsed() < Duration::from_secs(1), "부른 쪽은 안 멈춘다");
        assert!(q.pending() > 0);
        q.release_all(); // 멈춰 있어도 한도만 기다리고 돌아온다
        assert!(t.elapsed() < Duration::from_secs(3));
        open.send(()).unwrap();
        let end = Instant::now() + Duration::from_secs(10);
        while q.pending() > 0 && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(5));
        }
        let log = inner.log.lock().unwrap();
        assert_eq!(log.first().map(String::as_str), Some("hang"));
        assert_eq!(&log[log.len() - 2..], ["btn", "release"], "순서 유지");
        assert!(log.len() < 200, "밀린 이동은 버린다: {}", log.len());
    }
}
