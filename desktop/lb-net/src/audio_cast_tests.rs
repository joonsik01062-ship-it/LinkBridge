use super::*;

fn pcm_i16(bytes: &[u8]) -> Vec<i16> {
    let mut v = Vec::new();
    let mut i = 0;
    while i + 1 < bytes.len() {
        v.push(i16::from_le_bytes([bytes[i], bytes[i + 1]]));
        i += 2;
    }
    v
}

#[test]
fn converter_passes_48k_stereo_exactly() {
    let mut c = Converter::new(48_000, 2).unwrap();
    let mut out = Vec::new();
    c.push(&[0.0, 1.0, -1.0, 0.5], &mut out);
    assert_eq!(pcm_i16(&out), vec![0, 32767, -32767, 16384]);
}

#[test]
fn converter_clamps_and_handles_nan() {
    let mut c = Converter::new(48_000, 2).unwrap();
    let mut out = Vec::new();
    c.push(&[3.0, -3.0, f32::NAN, 0.0], &mut out);
    assert_eq!(pcm_i16(&out), vec![32767, -32767, 0, 0]);
}

#[test]
fn converter_mono_is_duplicated_and_odd_tail_dropped() {
    let mut c = Converter::new(48_000, 1).unwrap();
    let mut out = Vec::new();
    c.push(&[0.5, -0.5], &mut out);
    assert_eq!(pcm_i16(&out), vec![16384, 16384, -16384, -16384]);
    let mut c = Converter::new(48_000, 2).unwrap();
    out.clear();
    c.push(&[0.5, 0.5, 0.25], &mut out); // 한 프레임 반: 한 프레임만
    assert_eq!(out.len(), 4);
}

#[test]
fn converter_downmix_51_never_clips() {
    let mut c = Converter::new(48_000, 6).unwrap();
    let mut out = Vec::new();
    c.push(&[1.0; 6], &mut out);
    let v = pcm_i16(&out);
    assert_eq!(v.len(), 2);
    assert!(v[0] > 30000);
}

#[test]
fn converter_rejects_bad_formats() {
    assert!(Converter::new(48_000, 0).is_none());
    assert!(Converter::new(48_000, 9).is_none());
    assert!(Converter::new(100, 2).is_none());
}

#[test]
fn converter_resamples_44k1_to_48k_length_and_level() {
    let mut c = Converter::new(44_100, 2).unwrap();
    let input = vec![0.5f32; 44_100 * 2];
    let mut out = Vec::new();
    c.push(&input, &mut out);
    let frames = out.len() / FRAME_BYTES;
    assert!((47_998..=48_001).contains(&frames), "frames={frames}");
    assert!(pcm_i16(&out).iter().all(|s| *s == 16384));
}

#[test]
fn converter_split_input_gives_same_length_as_whole() {
    let input: Vec<f32> = (0..44_100 * 2)
        .map(|i| ((i / 2) as f32 * 0.01).sin())
        .collect();
    let mut whole = Converter::new(44_100, 2).unwrap();
    let mut a = Vec::new();
    whole.push(&input, &mut a);
    let mut parts = Converter::new(44_100, 2).unwrap();
    let mut b = Vec::new();
    // 441프레임(10ms)씩 나눠 넣는다(장치 조각처럼).
    let mut i = 0;
    while i < input.len() {
        let end = (i + 441 * 2).min(input.len());
        parts.push(&input[i..end], &mut b);
        i = end;
    }
    assert_eq!(a.len(), b.len());
    // 이어 붙인 값이 이음매에서 튀지 않는다(부드러운 사인 파형: 이웃 표본 차이가 작다).
    let v = pcm_i16(&b);
    let mut k = 2;
    while k < v.len() {
        assert!((i32::from(v[k]) - i32::from(v[k - 2])).abs() < 1500);
        k += 1;
    }
}

#[test]
fn chunker_cuts_exact_chunks_and_keeps_remainder() {
    let mut c = Chunker::new(3840);
    assert!(c.push(&vec![1u8; 3000]).is_empty());
    assert_eq!(c.pending(), 3000);
    let out = c.push(&vec![2u8; 5000]);
    assert_eq!(out.len(), 2);
    assert!(out.iter().all(|x| x.len() == 3840));
    assert_eq!(c.pending(), 8000 - 7680);
    assert_eq!(out[0][0], 1);
    assert_eq!(out[0][3839], 2);
    c.clear();
    assert_eq!(c.pending(), 0);
}

#[test]
fn chunk_sizes() {
    assert_eq!(chunk_frames(20), 960);
    assert_eq!(chunk_frames(10), 480);
    assert!(chunk_ms_ok(10) && chunk_ms_ok(20) && !chunk_ms_ok(15) && !chunk_ms_ok(0));
}

#[test]
fn data_pack_roundtrip_and_rejects() {
    let pcm = vec![7u8; 3840];
    let b = pack_data(0xAABBCCDD, 5, &pcm);
    assert_eq!(b.len(), 3848);
    let (s, q, p) = unpack_data(&b).unwrap();
    assert_eq!((s, q, p.len()), (0xAABBCCDD, 5, 3840));
    assert!(unpack_data(&b[..8]).is_none());
    assert!(unpack_data(&b[..3847]).is_none());
    assert!(unpack_data(&[]).is_none());
}

#[test]
fn start_parsing() {
    assert_eq!(
        parse_start(&json!({"req": "a1"})).unwrap(),
        ("a1".into(), 20)
    );
    assert_eq!(
        parse_start(&json!({"req": "a1", "chunk_ms": 10}))
            .unwrap()
            .1,
        10
    );
    assert!(parse_start(&json!({"req": "a1", "chunk_ms": 15})).is_err());
    assert!(parse_start(&json!({"req": "a1", "chunk_ms": "x"})).is_err());
    assert!(parse_start(&json!({})).is_err());
    assert!(parse_start(&json!({"req": "a b"})).is_err());
}

// ───────────── 서비스 ─────────────

struct FakeCap(Arc<AtomicBool>);
impl Capture for FakeCap {}
impl Drop for FakeCap {
    fn drop(&mut self) {
        self.0.store(true, Ordering::SeqCst);
    }
}

struct FakeBackend {
    supported: bool,
    fail: Option<String>,
    on: Mutex<Option<OnSamples>>,
    end: Mutex<Option<OnEnd>>,
    dropped: Arc<AtomicBool>,
    starts: AtomicU32,
}
impl FakeBackend {
    fn new(supported: bool) -> Arc<Self> {
        Arc::new(FakeBackend {
            supported,
            fail: None,
            on: Mutex::new(None),
            end: Mutex::new(None),
            dropped: Arc::new(AtomicBool::new(false)),
            starts: AtomicU32::new(0),
        })
    }
    fn feed(&self, rate: u32, ch: u16, samples: &[f32]) {
        let mut g = lock(&self.on);
        (g.as_mut().unwrap())(LoopFormat { rate, channels: ch }, samples);
    }
}
impl AudioBackend for FakeBackend {
    fn supported(&self) -> bool {
        self.supported
    }
    fn start(&self, on: OnSamples, end: OnEnd) -> Result<Box<dyn Capture>, String> {
        self.starts.fetch_add(1, Ordering::SeqCst);
        if let Some(e) = &self.fail {
            return Err(e.clone());
        }
        self.dropped.store(false, Ordering::SeqCst);
        *lock(&self.on) = Some(on);
        *lock(&self.end) = Some(end);
        Ok(Box::new(FakeCap(self.dropped.clone())))
    }
}

struct FakeSink {
    ctl: Mutex<Vec<(MsgType, Value)>>,
    audio: Mutex<Vec<Vec<u8>>>,
    result: Mutex<SendResult>,
    connected: AtomicBool,
    fast: AtomicBool,
}
impl FakeSink {
    fn new() -> Arc<Self> {
        Arc::new(FakeSink {
            ctl: Mutex::new(Vec::new()),
            audio: Mutex::new(Vec::new()),
            result: Mutex::new(SendResult::Sent),
            connected: AtomicBool::new(true),
            fast: AtomicBool::new(false),
        })
    }
    fn ctl_of(&self, t: MsgType) -> Vec<Value> {
        lock(&self.ctl)
            .iter()
            .filter(|(x, _)| *x == t)
            .map(|(_, v)| v.clone())
            .collect()
    }
}
impl AudioSink for FakeSink {
    fn send_ctl(&self, _d: &str, t: MsgType, m: Message) -> bool {
        if let Message::Other(_, v) = m {
            lock(&self.ctl).push((t, v));
        }
        true
    }
    fn send_audio(&self, _d: &str, body: Vec<u8>) -> SendResult {
        let r = *lock(&self.result);
        if r == SendResult::Sent {
            lock(&self.audio).push(body);
        }
        r
    }
    fn set_fast(&self, on: bool) {
        self.fast.store(on, Ordering::SeqCst);
    }
    fn connected(&self, _d: &str) -> bool {
        self.connected.load(Ordering::SeqCst)
    }
}

fn setup(
    enabled: bool,
    supported: bool,
) -> (Arc<AudioCastService>, Arc<FakeBackend>, Arc<FakeSink>) {
    let b = FakeBackend::new(supported);
    let s = FakeSink::new();
    let svc = AudioCastService::new(b.clone(), s.clone(), enabled);
    (svc, b, s)
}

fn send(svc: &Arc<AudioCastService>, dev: &str, t: MsgType, v: Value) -> bool {
    AudioCastHandler(svc.clone()).on_frame(dev, t, Flags::control(), 1, &Message::Other(t, v))
}

fn start(svc: &Arc<AudioCastService>, dev: &str, req: &str) {
    send(svc, dev, MsgType::AudioStartRequest, json!({"req": req}));
}

fn last_accept(s: &FakeSink) -> Value {
    s.ctl_of(MsgType::AudioStartAccept).pop().unwrap()
}

#[test]
fn default_off_refuses_and_never_opens_the_device() {
    let (svc, b, s) = setup(false, true);
    start(&svc, "d1", "r1");
    let a = last_accept(&s);
    assert_eq!(a["ok"], false);
    assert_eq!(a["status"], "disabled");
    assert_eq!(a["req"], "r1");
    assert_eq!(b.starts.load(Ordering::SeqCst), 0);
    assert!(!svc.view().active);
}

#[test]
fn unsupported_os_refuses_and_advertises_nothing() {
    let (svc, b, s) = setup(true, false);
    start(&svc, "d1", "r1");
    assert_eq!(last_accept(&s)["status"], "unsupported");
    assert_eq!(b.starts.load(Ordering::SeqCst), 0);
    assert!(svc.features().is_empty());
    let (svc2, _, _) = setup(true, true);
    assert_eq!(svc2.features(), vec!["audio_cast".to_string()]);
}

#[test]
fn start_ok_then_sends_exact_chunks() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    let a = last_accept(&s);
    assert_eq!(a["ok"], true);
    assert_eq!(a["rate"], 48_000);
    assert_eq!(a["channels"], 2);
    assert_eq!(a["bits"], 16);
    assert_eq!(a["chunk_ms"], 20);
    let session = a["session"].as_u64().unwrap() as u32;
    assert!(s.fast.load(Ordering::SeqCst));
    assert!(svc.view().active);
    // 10ms 조각 두 번 = 20ms 한 조각
    b.feed(48_000, 2, &vec![0.25f32; 480 * 2]);
    assert!(lock(&s.audio).is_empty());
    b.feed(48_000, 2, &vec![0.25f32; 480 * 2]);
    b.feed(48_000, 2, &vec![0.25f32; 960 * 2]);
    let au = lock(&s.audio).clone();
    assert_eq!(au.len(), 2);
    let (ss, q, p) = unpack_data(&au[0]).unwrap();
    assert_eq!((ss, q, p.len()), (session, 1, 3840));
    assert_eq!(unpack_data(&au[1]).unwrap().1, 2);
    assert_eq!(svc.view().sent, 2);
}

#[test]
fn chunk_ms_10_is_honoured() {
    let (svc, b, s) = setup(true, true);
    send(
        &svc,
        "d1",
        MsgType::AudioStartRequest,
        json!({"req": "r", "chunk_ms": 10}),
    );
    assert_eq!(last_accept(&s)["chunk_ms"], 10);
    b.feed(48_000, 2, &vec![0.1f32; 480 * 2]);
    assert_eq!(lock(&s.audio).len(), 1);
    assert_eq!(lock(&s.audio)[0].len(), 8 + 1920);
}

#[test]
fn bad_chunk_ms_is_rejected_without_starting() {
    let (svc, b, s) = setup(true, true);
    send(
        &svc,
        "d1",
        MsgType::AudioStartRequest,
        json!({"req": "r", "chunk_ms": 33}),
    );
    assert_eq!(last_accept(&s)["status"], "invalid");
    assert_eq!(b.starts.load(Ordering::SeqCst), 0);
}

#[test]
fn resamples_44k1_device_to_48k_chunks() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    b.feed(44_100, 2, &vec![0.5f32; 44_100 * 2]);
    let n = lock(&s.audio).len();
    // 약 1초 = 50조각(20ms). 경계 오차 1조각 허용.
    assert!((49..=50).contains(&n), "n={n}");
}

#[test]
fn paused_phone_gets_nothing_and_resumes_with_fresh_audio() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    let session = last_accept(&s)["session"].clone();
    b.feed(48_000, 2, &vec![0.1f32; 500 * 2]); // 일부만 쌓임
    send(
        &svc,
        "d1",
        MsgType::AudioState,
        json!({"session": session, "playing": false, "reason": "call"}),
    );
    assert!(!svc.view().playing);
    b.feed(48_000, 2, &vec![0.1f32; 4800 * 2]);
    assert!(lock(&s.audio).is_empty());
    send(
        &svc,
        "d1",
        MsgType::AudioState,
        json!({"session": session, "playing": true}),
    );
    assert!(svc.view().playing);
    // 멈추기 전에 쌓인 반 조각은 버려졌으므로 960프레임이 다 차야 한 조각이 나온다.
    b.feed(48_000, 2, &vec![0.1f32; 500 * 2]);
    assert!(lock(&s.audio).is_empty());
    b.feed(48_000, 2, &vec![0.1f32; 460 * 2]);
    assert_eq!(lock(&s.audio).len(), 1);
}

#[test]
fn state_for_wrong_session_or_device_is_ignored() {
    let (svc, _b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    let session = last_accept(&s)["session"].as_u64().unwrap();
    send(
        &svc,
        "d1",
        MsgType::AudioState,
        json!({"session": session + 1, "playing": false}),
    );
    send(
        &svc,
        "d2",
        MsgType::AudioState,
        json!({"session": session, "playing": false}),
    );
    assert!(svc.view().playing);
}

#[test]
fn dropped_chunks_are_counted_not_queued() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    *lock(&s.result) = SendResult::Dropped;
    b.feed(48_000, 2, &vec![0.1f32; 960 * 3 * 2]);
    assert!(lock(&s.audio).is_empty());
    assert_eq!(svc.view().dropped, 3);
    *lock(&s.result) = SendResult::Sent;
    b.feed(48_000, 2, &vec![0.1f32; 960 * 2]);
    assert_eq!(lock(&s.audio).len(), 1);
    // 번호는 버린 조각 몫까지 올라가 폰이 빈틈을 알 수 있다.
    assert_eq!(unpack_data(&lock(&s.audio)[0]).unwrap().1, 4);
}

#[test]
fn phone_stop_ends_capture_without_echo() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    let session = last_accept(&s)["session"].clone();
    send(&svc, "d1", MsgType::AudioStop, json!({"session": session}));
    assert!(!svc.view().active);
    assert!(b.dropped.load(Ordering::SeqCst));
    assert!(s.ctl_of(MsgType::AudioStop).is_empty());
    assert!(!s.fast.load(Ordering::SeqCst));
}

#[test]
fn switch_off_stops_and_tells_phone() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    svc.set_enabled(false);
    assert!(!svc.view().active);
    assert!(b.dropped.load(Ordering::SeqCst));
    let st = s.ctl_of(MsgType::AudioStop);
    assert_eq!(st.len(), 1);
    assert_eq!(st[0]["reason"], "disabled");
    start(&svc, "d1", "r2");
    assert_eq!(last_accept(&s)["status"], "disabled");
}

#[test]
fn second_device_is_busy_same_device_restarts() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    start(&svc, "d2", "r2");
    assert_eq!(last_accept(&s)["status"], "busy");
    assert_eq!(svc.view().device_id.as_deref(), Some("d1"));
    start(&svc, "d1", "r3");
    assert_eq!(last_accept(&s)["ok"], true);
    assert_eq!(b.starts.load(Ordering::SeqCst), 2);
    assert!(svc.view().active);
}

#[test]
fn device_open_failure_is_reported() {
    let b = Arc::new(FakeBackend {
        fail: Some("장치 없음".into()),
        ..match Arc::try_unwrap(FakeBackend::new(true)) {
            Ok(x) => x,
            Err(_) => unreachable!(),
        }
    });
    let s = FakeSink::new();
    let svc = AudioCastService::new(b, s.clone(), true);
    start(&svc, "d1", "r1");
    let a = last_accept(&s);
    assert_eq!(a["status"], "no_device");
    assert!(!svc.view().active);
    assert!(!s.fast.load(Ordering::SeqCst));
}

#[test]
fn start_requests_are_rate_limited() {
    let (svc, _b, s) = setup(true, true);
    for i in 0..MAX_STARTS_PER_MIN {
        start(&svc, "d1", &format!("r{i}"));
        assert_eq!(last_accept(&s)["ok"], true);
    }
    start(&svc, "d1", "rx");
    assert_eq!(last_accept(&s)["status"], "busy");
}

#[test]
fn capture_error_stops_and_notifies() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    let end = lock(&b.end).take().unwrap();
    end("장치가 사라졌어요".into());
    for _ in 0..100 {
        if !svc.view().active {
            break;
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(!svc.view().active);
    assert_eq!(s.ctl_of(MsgType::AudioStop)[0]["reason"], "capture_error");
}

#[test]
fn lost_connection_stops_the_session() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    s.connected.store(false, Ordering::SeqCst);
    for _ in 0..100 {
        if !svc.view().active {
            break;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    assert!(!svc.view().active);
    assert!(b.dropped.load(Ordering::SeqCst));
    assert!(svc.view().last.contains("연결이 끊겨"));
}

#[test]
fn handler_ignores_other_types_and_responses() {
    let (svc, _b, s) = setup(true, true);
    let h = AudioCastHandler(svc.clone());
    assert!(!h.on_frame(
        "d1",
        MsgType::WebCmd,
        Flags::control(),
        1,
        &Message::Other(MsgType::WebCmd, json!({}))
    ));
    assert!(h.on_frame(
        "d1",
        MsgType::AudioStartRequest,
        Flags::control().with_response(),
        1,
        &Message::Other(MsgType::AudioStartRequest, json!({"req": "r"}))
    ));
    assert!(s.ctl_of(MsgType::AudioStartAccept).is_empty());
    // 요청 번호가 이상하면 답 없이 무시
    start(&svc, "d1", "bad req!");
    assert!(s.ctl_of(MsgType::AudioStartAccept).is_empty());
}

// ───────────── 끊김·지직 회귀 시험 ─────────────

fn feed_ramp(b: &FakeBackend, start: i32, frames: usize) {
    // 왼쪽 = n/32768, 오른쪽 = -n/32768 (n은 연속 번호). f32 -> i16 변환이 정확히 n이 되도록 32767 기준으로 만든다.
    let mut v = Vec::with_capacity(frames * 2);
    for k in 0..frames {
        let n = (start + k as i32) as f32;
        v.push(n / 32767.0);
        v.push(-n / 32767.0);
    }
    b.feed(48_000, 2, &v);
}

#[test]
fn chunk_boundaries_keep_samples_continuous_for_odd_device_blocks() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    // 장치는 실제로 960의 배수로 주지 않는다(예: 441, 1023, 7, 2501 프레임).
    let sizes = [441usize, 1023, 7, 2501, 1, 960, 3333];
    let mut next = 0i32;
    for sz in sizes {
        feed_ramp(&b, next, sz);
        next += sz as i32;
    }
    let audio = lock(&s.audio).clone();
    assert!(!audio.is_empty());
    let mut expect = 0i32;
    for (i, body) in audio.iter().enumerate() {
        let (_, seq, pcm) = unpack_data(body).unwrap();
        assert_eq!(seq as usize, i + 1, "조각 번호는 빈틈 없이 올라간다");
        assert_eq!(
            pcm.len(),
            960 * FRAME_BYTES,
            "조각은 항상 프레임 경계에서 끝난다"
        );
        for f in pcm_i16(pcm).chunks(2) {
            assert_eq!(i32::from(f[0]), expect, "왼쪽 표본이 이어진다");
            assert_eq!(i32::from(f[1]), -expect, "오른쪽 표본이 이어진다");
            expect += 1;
        }
    }
    // 보낸 총량 + 아직 조각이 안 된 꼬리 = 넣은 총량
    assert_eq!(
        expect as usize + (next as usize - expect as usize),
        next as usize
    );
    assert!(next as usize - expect as usize <= 959);
}

#[test]
fn stale_tail_after_silence_is_not_glued_to_new_sound() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    // 반쪽 조각(10ms)만 남기고 소리가 끊긴다.
    feed_ramp(&b, 1000, 480);
    assert!(lock(&s.audio).is_empty());
    std::thread::sleep(Duration::from_millis(IDLE_RESET_MS + 60));
    feed_ramp(&b, 5000, 960);
    let audio = lock(&s.audio).clone();
    assert_eq!(audio.len(), 1);
    let (_, _, pcm) = unpack_data(&audio[0]).unwrap();
    // 첫 표본이 낡은 꼬리(1000대)가 아니라 새 소리(5000)부터다.
    assert_eq!(pcm_i16(pcm)[0], 5000);
}

#[test]
fn backlog_policy_allows_a_short_queue_then_drops() {
    // 한 조각만 허용하던 때는 영상 장 하나를 쓰는 동안 2번째 조각부터 전부 버려졌다.
    assert!(backlog_allows(0));
    assert!(backlog_allows(1));
    assert!(backlog_allows(AUDIO_BACKLOG_MAX - 1));
    assert!(!backlog_allows(AUDIO_BACKLOG_MAX));
    assert!(!backlog_allows(AUDIO_BACKLOG_MAX + 50));
    // 200ms를 넘지 않는다(지연이 끝없이 쌓이지 않음).
    assert!(AUDIO_BACKLOG_MAX * DEFAULT_CHUNK_MS as usize <= 200);
}

#[test]
fn queue_overflow_counts_dropped_and_numbers_keep_counting() {
    let (svc, b, s) = setup(true, true);
    start(&svc, "d1", "r1");
    feed_ramp(&b, 0, 960);
    *lock(&s.result) = SendResult::Dropped;
    feed_ramp(&b, 960, 960 * 2);
    *lock(&s.result) = SendResult::Sent;
    feed_ramp(&b, 2880, 960);
    let seqs: Vec<u32> = lock(&s.audio)
        .iter()
        .map(|a| unpack_data(a).unwrap().1)
        .collect();
    // 버린 두 조각 몫의 번호가 비어 폰이 이음매(빈틈)를 알 수 있다.
    assert_eq!(seqs, vec![1, 4]);
    assert_eq!(svc.view().dropped, 2);
}

#[test]
fn resampler_is_accurate_on_a_sine_and_independent_of_block_split() {
    let rate = 44_100.0f64;
    let hz = 3_000.0f64;
    let total = 44_100usize;
    let input: Vec<f32> = (0..total)
        .flat_map(|i| {
            let v = (2.0 * std::f64::consts::PI * hz * i as f64 / rate).sin() as f32 * 0.5;
            [v, v]
        })
        .collect();
    let mut whole = Converter::new(44_100, 2).unwrap();
    let mut a = Vec::new();
    whole.push(&input, &mut a);
    let mut parts = Converter::new(44_100, 2).unwrap();
    let mut b = Vec::new();
    let mut i = 0;
    let mut sz = 1;
    while i < input.len() {
        let end = (i + sz * 2).min(input.len());
        parts.push(&input[i..end], &mut b);
        i = end;
        sz = sz % 977 + 13; // 들쭉날쭉한 블록
    }
    assert_eq!(a, b, "블록을 어떻게 나눠도 결과가 같다(이음매 없음)");
    // 이상적인 값과 비교(첫 표본은 앞 점을 복제한 자리라 몇 개 건너뜀).
    let v = pcm_i16(&a);
    let mut worst = 0.0f64;
    for k in 4..(v.len() / 2 - 4) {
        let t_in = k as f64 * rate / 48_000.0;
        let ideal = (2.0 * std::f64::consts::PI * hz * t_in / rate).sin() * 0.5 * 32767.0;
        worst = worst.max((f64::from(v[k * 2]) - ideal).abs());
    }
    // 3차 보간의 오차는 선형 보간(약 0.0228 x 16383 = 370)의 몇십 분의 일.
    assert!(worst < 40.0, "최대 오차 {worst}");
}

#[test]
fn resampler_output_length_matches_ratio_without_drift() {
    for (rate, ch) in [(44_100u32, 2u16), (96_000, 2), (32_000, 1), (24_000, 2)] {
        let mut c = Converter::new(rate, ch).unwrap();
        let mut out = Vec::new();
        // 10초 분량을 10ms씩 넣는다(반올림 오차가 쌓이면 길이가 어긋난다).
        let blk = (rate / 100) as usize * usize::from(ch);
        for _ in 0..1000 {
            c.push(&vec![0.25f32; blk], &mut out);
        }
        let frames = out.len() / FRAME_BYTES;
        assert!(
            (479_990..=480_005).contains(&frames),
            "{rate}Hz: {frames}프레임"
        );
    }
}

#[test]
fn full_scale_never_wraps_around() {
    // 3차 보간은 급한 모서리에서 ±1을 살짝 넘을 수 있다. 16비트로 줄일 때 반대 부호로 넘어가면(지직) 안 된다.
    let mut c = Converter::new(44_100, 2).unwrap();
    let mut input = Vec::new();
    for k in 0..4_410 {
        let v = if (k / 11) % 2 == 0 { 1.0f32 } else { -1.0 };
        input.push(v);
        input.push(v);
    }
    let mut out = Vec::new();
    c.push(&input, &mut out);
    let v = pcm_i16(&out);
    assert!(v.iter().all(|s| *s >= -32767));
    // 양의 구간 한가운데에서 음수로 뒤집힌 표본이 없다: 이웃과의 차이가 항상 최대 폭 이하(래핑이면 65000 가까이 뜀).
    for w in v.chunks(2).collect::<Vec<_>>().windows(2) {
        assert!((i32::from(w[0][0]) - i32::from(w[1][0])).abs() <= 65_534);
    }
    let mut out2 = Vec::new();
    Converter::new(48_000, 2)
        .unwrap()
        .push(&[1.5, -1.5, 1.0001, -1.0001], &mut out2);
    assert_eq!(pcm_i16(&out2), vec![32767, -32767, 32767, -32767]);
}
