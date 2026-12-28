//! 입력 주입을 **전용 스레드**에서 한다. 전에는 폰 연결 스레드에서 바로 주입해, 주입·앞 창 전환(AttachThreadInput 등)이
//! 응답 없는 창에 걸리면 입력뿐 아니라 화면·커서·핑까지 전부 멈췄다. 순서는 그대로(한 줄), 놓기(`release_all`)도 같은 줄에 선다.
use crate::input_gate::{holds, plain_move};
use crate::screen_perf::CursorSample;
use crate::screen_source::{Backend, Grabber, VideoEncoder};
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::Duration;

/// 밀린 일이 이만큼 넘으면 버려도 되는 이동·스크롤은 버린다(멈췄다 풀릴 때 몰아서 튀지 않게).
const MAX_PENDING_MOVES: usize = 128;
/// `release_all` 이 끝나기를 기다리는 한도(앱 종료 직전에도 놓기가 나가게; 주입이 멈춰 있으면 포기).
const RELEASE_WAIT: Duration = Duration::from_millis(300);

/// 버튼을 누른 채의 이동은 이만큼까지 하나씩 남긴다(펜 획이 직선이 되지 않게). 더 밀리면 마지막 것에 합쳐 늦어지지 않게 한다.
const MAX_STROKE: usize = 16;

enum Job {
    Inject(Value),
    Begin,
    Release(Option<SyncSender<()>>),
    Retry,
}

#[derive(Default)]
struct Queue {
    jobs: VecDeque<Job>,
    closed: bool,
    /// 줄에 선 것까지 다 넣으면 버튼이 눌려 있는가.
    held: bool,
}

#[derive(Default)]
struct Shared {
    q: Mutex<Queue>,
    wake: Condvar,
    pending: AtomicUsize,
}

impl Shared {
    fn q(&self) -> MutexGuard<'_, Queue> {
        self.q.lock().unwrap_or_else(|e| e.into_inner())
    }
}

/// 아직 안 넣은 마지막 이동 `last` 에 새 이동 `ev` 를 합친다. 합칠 수 있으면 참.
/// 절대 좌표는 **최신 위치만** 남기고, 상대 이동은 더한다(주입이 느려도 옛 위치를 하나씩 따라가며 점점 늦어지지 않게).
fn merge(last: &mut Value, ev: &Value) -> bool {
    if plain_move(last) && plain_move(ev) {
        *last = ev.clone();
        return true;
    }
    if last["k"] == "rel" && ev["k"] == "rel" {
        let max = crate::input_gate::MAX_REL_BATCH;
        let sum = |k: &str| {
            (last[k].as_i64().unwrap_or(0) + ev[k].as_i64().unwrap_or(0)).clamp(-max, max)
        };
        *last = json!({"k": "rel", "dx": sum("dx"), "dy": sum("dy")});
        return true;
    }
    false
}

/// [`Backend`] 를 감싸 `inject`·`begin_input`·`release_all` 을 전용 스레드로 보낸다. 나머지는 그대로 넘긴다.
pub struct QueuedBackend {
    inner: Arc<dyn Backend>,
    shared: Arc<Shared>,
}

impl QueuedBackend {
    pub fn new(inner: Arc<dyn Backend>) -> Self {
        let shared = Arc::new(Shared::default());
        let (worker, s) = (inner.clone(), shared.clone());
        let spawned = std::thread::Builder::new()
            .name("lb-input".into())
            .spawn(move || loop {
                let job = {
                    let mut q = s.q();
                    loop {
                        if let Some(j) = q.jobs.pop_front() {
                            break j;
                        }
                        if q.closed {
                            return;
                        }
                        q = s.wake.wait(q).unwrap_or_else(|e| e.into_inner());
                    }
                };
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
                s.pending.fetch_sub(1, Ordering::SeqCst);
            });
        // 스레드를 못 만들면 닫힌 것으로 두고, 그때는 부른 스레드에서 바로 처리한다.
        if spawned.is_err() {
            shared.q().closed = true;
        }
        QueuedBackend { inner, shared }
    }

    /// 아직 끝나지 않은 일의 수(진단: 계속 남아 있으면 주입이 멈춘 것).
    pub fn pending(&self) -> usize {
        self.shared.pending.load(Ordering::SeqCst)
    }

    fn push(&self, job: Job) -> Result<(), Job> {
        let mut q = self.shared.q();
        if q.closed {
            return Err(job);
        }
        let merging = !q.held || q.jobs.len() >= MAX_STROKE;
        if let (true, Job::Inject(ev), Some(Job::Inject(last))) = (merging, &job, q.jobs.back_mut())
        {
            if merge(last, ev) {
                return Ok(());
            }
        }
        q.held = match &job {
            Job::Inject(ev) => holds(ev, q.held),
            Job::Release(_) => false,
            _ => q.held,
        };
        self.shared.pending.fetch_add(1, Ordering::SeqCst);
        q.jobs.push_back(job);
        self.shared.wake.notify_one();
        Ok(())
    }
}

impl Drop for QueuedBackend {
    fn drop(&mut self) {
        self.shared.q().closed = true;
        self.shared.wake.notify_all();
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
    fn has_cursor(&self) -> bool {
        self.inner.has_cursor()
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
    use std::sync::mpsc::channel;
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
            fn has_cursor(&self) -> bool {
                true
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
        assert!(q.has_cursor(), "커서 능력도 넘겨야 한다");
        assert_eq!(
            q.video_encoder(64, 36, 30, 1).err().as_deref(),
            Some("forwarded")
        );
    }

    #[test]
    fn slow_injection_keeps_only_the_latest_pointer_position() {
        struct Slow(Mutex<Vec<i64>>);
        impl Backend for Slow {
            fn open(&self) -> Result<(Box<dyn Grabber>, u32), String> {
                Err("no".into())
            }
            fn can_inject(&self) -> bool {
                true
            }
            fn inject(&self, ev: &Value) {
                std::thread::sleep(Duration::from_millis(5));
                self.0.lock().unwrap().push(ev["x"].as_i64().unwrap_or(-1));
            }
        }
        let inner = Arc::new(Slow(Mutex::new(vec![])));
        let q = QueuedBackend::new(inner.clone());
        for x in 0..1000 {
            q.inject(&json!({"k": "ptr", "a": "move", "x": x, "y": 0}));
            assert!(q.pending() <= 2, "옛 위치가 쌓이면 안 된다");
        }
        let end = Instant::now() + Duration::from_secs(10);
        while q.pending() > 0 && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(5));
        }
        let log = inner.0.lock().unwrap();
        assert_eq!(log.last(), Some(&999), "마지막 위치는 반드시 간다");
    }

    #[test]
    fn a_stroke_keeps_its_points_and_its_exact_end_but_stays_short() {
        let (open, gate) = channel();
        let inner = Arc::new(Stuck {
            gate: Mutex::new(gate),
            log: Mutex::new(vec![]),
        });
        let q = QueuedBackend::new(inner.clone());
        let jobs = |q: &QueuedBackend| -> Vec<i64> {
            let g = q.shared.q();
            g.jobs
                .iter()
                .filter_map(|j| match j {
                    Job::Inject(ev) if ev["a"] == "move" => ev["x"].as_i64(),
                    _ => None,
                })
                .collect()
        };
        let mv = |x: i64| q.inject(&json!({"k": "ptr", "a": "move", "x": x, "y": 0}));
        q.inject(&json!({"k": "hang"}));
        let end = Instant::now() + Duration::from_secs(5);
        while !q.shared.q().jobs.is_empty() && Instant::now() < end {
            std::thread::sleep(Duration::from_millis(1));
        }
        q.inject(&json!({"k": "ptr", "a": "down", "x": 0, "y": 0}));
        (1..=10).for_each(mv);
        assert_eq!(jobs(&q), (1..=10).collect::<Vec<_>>(), "획의 점이 남는다");
        (11..=500).for_each(mv);
        let kept = jobs(&q);
        assert!(kept.len() <= MAX_STROKE && kept.last() == Some(&500));
        q.inject(&json!({"k": "ptr", "a": "up", "x": 500, "y": 0}));
        (601..=700).for_each(mv);
        assert_eq!(jobs(&q).len(), kept.len() + 1, "뗀 뒤에는 새 자리만");
        assert_eq!(jobs(&q).last(), Some(&700));
        open.send(()).unwrap();
    }

    #[test]
    fn moves_are_merged_but_never_across_a_button() {
        let mut a = json!({"k": "rel", "dx": 400, "dy": 1});
        assert!(merge(&mut a, &json!({"k": "rel", "dx": 400, "dy": 1})));
        assert_eq!(a, json!({"k": "rel", "dx": 600, "dy": 2}));
        let mut b = json!({"k": "btn", "b": "l", "a": "down"});
        assert!(!merge(
            &mut b,
            &json!({"k": "ptr", "a": "move", "x": 1, "y": 1})
        ));
        let mut h = json!({"k": "ptr", "a": "move", "x": 1, "y": 1, "hold": true});
        assert!(!merge(
            &mut h,
            &json!({"k": "ptr", "a": "move", "x": 2, "y": 2})
        ));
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
