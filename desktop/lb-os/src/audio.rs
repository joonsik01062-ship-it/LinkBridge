//! 노트북에서 나는 소리를 가로채 읽기(WASAPI loopback). Windows만 동작하고, 다른 OS는 [`start_loopback`]이 항상 오류를 돌려준다(맥은 미지원).
//! 기본 출력 장치(스피커·이어폰)에서 **지금 나는 소리**를 그대로 복사해 읽을 뿐이라 노트북 소리는 줄이거나 끄지 않는다.
//! 알림: 장치가 소리를 내고 있지 않으면 엔진이 조각을 주지 않으므로 아무 데이터도 오지 않는다(오류가 아니다).
//! 보호된 콘텐츠(DRM)는 Windows가 loopback에서 빼거나 무음으로 줄 수 있다(실기기에서 확인 필요).
//! `unsafe`는 이 파일의 Windows 구현 안에만 있다(직접 COM vtable 호출; 새 의존성 없음).
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::JoinHandle;

/// 읽어 온 소리 조각의 형식(장치의 "혼합 형식"; 보통 48000Hz 또는 44100Hz, 2채널).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct LoopFormat {
    pub rate: u32,
    pub channels: u16,
}

/// 샘플 하나의 저장 방식.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SampleKind {
    F32,
    I16,
    I24,
    I32,
}

impl SampleKind {
    /// 샘플 하나의 바이트 수.
    pub fn bytes(self) -> usize {
        match self {
            SampleKind::F32 | SampleKind::I32 => 4,
            SampleKind::I16 => 2,
            SampleKind::I24 => 3,
        }
    }
}

/// 장치가 준 바이트를 -1.0~1.0 실수 샘플로 바꿔 `out` 뒤에 붙인다(모자란 끝 바이트는 버린다).
pub fn to_f32(kind: SampleKind, bytes: &[u8], out: &mut Vec<f32>) {
    let n = kind.bytes();
    let count = bytes.len() / n;
    out.reserve(count);
    for i in 0..count {
        let b = &bytes[i * n..i * n + n];
        let v = match kind {
            SampleKind::F32 => {
                let f = f32::from_le_bytes([b[0], b[1], b[2], b[3]]);
                if f.is_finite() {
                    f
                } else {
                    0.0
                }
            }
            SampleKind::I16 => f32::from(i16::from_le_bytes([b[0], b[1]])) / 32768.0,
            SampleKind::I24 => {
                let raw = (i32::from(b[2] as i8) << 16) | (i32::from(b[1]) << 8) | i32::from(b[0]);
                raw as f32 / 8_388_608.0
            }
            SampleKind::I32 => {
                i32::from_le_bytes([b[0], b[1], b[2], b[3]]) as f32 / 2_147_483_648.0
            }
        };
        out.push(v);
    }
}

/// 읽는 중인 소리 가로채기. 버리면(drop) 멈추고 읽는 스레드가 끝날 때까지 기다린다.
pub struct Loopback {
    stop: Arc<AtomicBool>,
    join: Option<JoinHandle<()>>,
}

impl Drop for Loopback {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }
}

/// 소리 조각을 받는 함수(읽는 스레드에서 불린다: 오래 걸리면 안 된다). 인터리브된 실수 샘플.
pub type OnSamples = Box<dyn FnMut(LoopFormat, &[f32]) + Send>;
/// 읽다가 장치 오류로 끝났을 때 한 번 불린다(쉬운 말 이유). 직접 멈춘 경우에는 불리지 않는다.
pub type OnEnd = Box<dyn FnOnce(String) + Send>;

/// 이 OS에서 소리 가로채기가 구현돼 있는가.
pub const AUDIO_SUPPORTED: bool = cfg!(windows);

/// 기본 출력 장치의 소리를 읽기 시작한다. 장치를 못 열면 쉬운 말 `Err`.
#[cfg(not(windows))]
pub fn start_loopback(_on: OnSamples, _end: OnEnd) -> Result<Loopback, String> {
    Err("이 컴퓨터(Windows가 아님)에서는 소리를 가져올 수 없어요.".to_string())
}

#[cfg(windows)]
pub fn start_loopback(on: OnSamples, end: OnEnd) -> Result<Loopback, String> {
    let stop = Arc::new(AtomicBool::new(false));
    let (tx, rx) = std::sync::mpsc::channel::<Result<(), String>>();
    let st = stop.clone();
    let join = std::thread::Builder::new()
        .name("lb-audio-loop".into())
        .spawn(move || imp::run(on, end, st, tx))
        .map_err(|_| "소리 읽기 스레드를 만들지 못했어요.".to_string())?;
    match rx.recv_timeout(std::time::Duration::from_secs(5)) {
        Ok(Ok(())) => Ok(Loopback {
            stop,
            join: Some(join),
        }),
        Ok(Err(e)) => {
            let _ = join.join();
            Err(e)
        }
        Err(_) => {
            stop.store(true, Ordering::SeqCst);
            Err("소리 장치가 5초 안에 열리지 않았어요.".to_string())
        }
    }
}

#[cfg(windows)]
mod imp {
    use super::{to_f32, LoopFormat, OnEnd, OnSamples, SampleKind};
    use std::ffi::c_void;
    use std::mem::transmute;
    use std::ptr::{null, null_mut};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::mpsc::Sender;
    use std::sync::Arc;
    use std::time::Duration;

    #[repr(C)]
    #[derive(Clone, Copy, PartialEq, Eq)]
    struct Guid {
        d1: u32,
        d2: u16,
        d3: u16,
        d4: [u8; 8],
    }

    const CLSID_MM_DEVICE_ENUMERATOR: Guid = Guid {
        d1: 0xBCDE0395,
        d2: 0xE52F,
        d3: 0x467C,
        d4: [0x8E, 0x3D, 0xC4, 0x57, 0x92, 0x91, 0x69, 0x2E],
    };
    const IID_IMM_DEVICE_ENUMERATOR: Guid = Guid {
        d1: 0xA95664D2,
        d2: 0x9614,
        d3: 0x4F35,
        d4: [0xA7, 0x46, 0xDE, 0x8D, 0xB6, 0x36, 0x17, 0xE6],
    };
    const IID_IAUDIO_CLIENT: Guid = Guid {
        d1: 0x1CB9AD4C,
        d2: 0xDBFA,
        d3: 0x4C32,
        d4: [0xB1, 0x78, 0xC2, 0xF5, 0x68, 0xA7, 0x03, 0xB2],
    };
    const IID_IAUDIO_CAPTURE_CLIENT: Guid = Guid {
        d1: 0xC8ADBD64,
        d2: 0xE71E,
        d3: 0x48A0,
        d4: [0xA4, 0xDE, 0x18, 0x5C, 0x39, 0x5C, 0xD3, 0x17],
    };

    /// WAVEFORMATEX(Windows 헤더는 1바이트 정렬).
    #[repr(C, packed)]
    #[derive(Clone, Copy)]
    struct WaveFormat {
        tag: u16,
        channels: u16,
        rate: u32,
        avg_bytes: u32,
        block_align: u16,
        bits: u16,
        cb_size: u16,
    }

    #[link(name = "ole32")]
    extern "system" {
        fn CoInitializeEx(reserved: *mut c_void, coinit: u32) -> i32;
        fn CoUninitialize();
        fn CoCreateInstance(
            clsid: *const Guid,
            outer: *mut c_void,
            ctx: u32,
            iid: *const Guid,
            out: *mut *mut c_void,
        ) -> i32;
        fn CoTaskMemFree(p: *mut c_void);
    }
    #[link(name = "winmm")]
    extern "system" {
        fn timeBeginPeriod(ms: u32) -> u32;
        fn timeEndPeriod(ms: u32) -> u32;
    }

    const CLSCTX_ALL: u32 = 0x17;
    const COINIT_MULTITHREADED: u32 = 0;
    const AUDCLNT_STREAMFLAGS_LOOPBACK: u32 = 0x0002_0000;
    const AUDCLNT_BUFFERFLAGS_SILENT: u32 = 0x2;
    /// 엔진 버퍼 길이: 200ms(100ns 단위). 읽기가 잠깐 늦어도 조각을 잃지 않는다.
    const BUFFER_HNS: i64 = 2_000_000;
    const WAVE_FORMAT_PCM: u16 = 1;
    const WAVE_FORMAT_IEEE_FLOAT: u16 = 3;
    const WAVE_FORMAT_EXTENSIBLE: u16 = 0xFFFE;

    /// COM 객체 하나(소멸 때 Release). vtable 번호는 각 인터페이스 정의 순서다.
    struct Com(*mut c_void);

    impl Com {
        /// vtable의 `idx`번째 함수 주소.
        unsafe fn slot(&self, idx: usize) -> *const c_void {
            let vtbl = *(self.0 as *const *const *const c_void);
            *vtbl.add(idx)
        }
    }

    impl Drop for Com {
        fn drop(&mut self) {
            if !self.0.is_null() {
                // SAFETY: IUnknown::Release는 vtable 2번.
                unsafe {
                    let f = transmute::<*const c_void, unsafe extern "system" fn(*mut c_void) -> u32>(
                        self.slot(2),
                    );
                    f(self.0);
                }
            }
        }
    }

    fn hr_err(what: &str, hr: i32) -> String {
        format!("{what} 실패(0x{:08X})", hr as u32)
    }

    struct TimerPeriod;
    impl TimerPeriod {
        fn new() -> Self {
            // SAFETY: 단순 호출. 짝이 되는 timeEndPeriod는 Drop에서.
            unsafe {
                timeBeginPeriod(1);
            }
            TimerPeriod
        }
    }
    impl Drop for TimerPeriod {
        fn drop(&mut self) {
            // SAFETY: 위 timeBeginPeriod(1)과 같은 값.
            unsafe {
                timeEndPeriod(1);
            }
        }
    }

    /// 열린 장치(읽을 준비가 끝난 상태). 필드 순서가 곧 해제 순서다.
    struct Opened {
        capture: Com,
        client: Com,
        _device: Com,
        _enum: Com,
        fmt: LoopFormat,
        kind: SampleKind,
        frame_bytes: usize,
    }

    unsafe fn open() -> Result<Opened, String> {
        let mut p: *mut c_void = null_mut();
        let hr = CoCreateInstance(
            &CLSID_MM_DEVICE_ENUMERATOR,
            null_mut(),
            CLSCTX_ALL,
            &IID_IMM_DEVICE_ENUMERATOR,
            &mut p,
        );
        if hr < 0 || p.is_null() {
            return Err(hr_err("소리 장치 목록 열기", hr));
        }
        let en = Com(p);
        // IMMDeviceEnumerator::GetDefaultAudioEndpoint (vtable 4): eRender=0, eConsole=0
        type GetDefault = unsafe extern "system" fn(*mut c_void, u32, u32, *mut *mut c_void) -> i32;
        let f = transmute::<*const c_void, GetDefault>(en.slot(4));
        let mut d: *mut c_void = null_mut();
        let hr = f(en.0, 0, 0, &mut d);
        if hr < 0 || d.is_null() {
            return Err("노트북에 소리가 나오는 장치(스피커·이어폰)를 찾지 못했어요.".to_string());
        }
        let dev = Com(d);
        // IMMDevice::Activate (vtable 3)
        type Activate = unsafe extern "system" fn(
            *mut c_void,
            *const Guid,
            u32,
            *mut c_void,
            *mut *mut c_void,
        ) -> i32;
        let f = transmute::<*const c_void, Activate>(dev.slot(3));
        let mut c: *mut c_void = null_mut();
        let hr = f(dev.0, &IID_IAUDIO_CLIENT, CLSCTX_ALL, null_mut(), &mut c);
        if hr < 0 || c.is_null() {
            return Err(hr_err("소리 장치 열기", hr));
        }
        let client = Com(c);
        // IAudioClient::GetMixFormat (vtable 8)
        type GetMix = unsafe extern "system" fn(*mut c_void, *mut *mut WaveFormat) -> i32;
        let f = transmute::<*const c_void, GetMix>(client.slot(8));
        let mut wf: *mut WaveFormat = null_mut();
        let hr = f(client.0, &mut wf);
        if hr < 0 || wf.is_null() {
            return Err(hr_err("소리 형식 읽기", hr));
        }
        let w = std::ptr::read_unaligned(wf);
        let (tag, bits) = (w.tag, w.bits);
        // 확장 형식이면 WAVEFORMATEX 18바이트 뒤 22바이트(유효 비트 2 + 채널 마스크 4 + 하위 형식 GUID 16)의 GUID 앞 4바이트가 형식 번호.
        let sub = if tag == WAVE_FORMAT_EXTENSIBLE && w.cb_size >= 22 {
            let g = (wf as *const u8).add(18 + 6) as *const u32;
            std::ptr::read_unaligned(g) as u16
        } else {
            tag
        };
        let kind = match (sub, bits) {
            (WAVE_FORMAT_IEEE_FLOAT, 32) => Some(SampleKind::F32),
            (WAVE_FORMAT_PCM, 16) => Some(SampleKind::I16),
            (WAVE_FORMAT_PCM, 24) => Some(SampleKind::I24),
            (WAVE_FORMAT_PCM, 32) => Some(SampleKind::I32),
            _ => None,
        };
        let channels = w.channels;
        let rate = w.rate;
        let block = usize::from(w.block_align);
        // Initialize (vtable 3): 공유 모드(0) + loopback.
        type Init = unsafe extern "system" fn(
            *mut c_void,
            u32,
            u32,
            i64,
            i64,
            *const WaveFormat,
            *const Guid,
        ) -> i32;
        let init = transmute::<*const c_void, Init>(client.slot(3));
        let hr = if kind.is_some() && channels > 0 && channels <= 8 && rate > 0 {
            init(
                client.0,
                0,
                AUDCLNT_STREAMFLAGS_LOOPBACK,
                BUFFER_HNS,
                0,
                wf,
                null(),
            )
        } else {
            0
        };
        CoTaskMemFree(wf as *mut c_void);
        let Some(kind) = kind else {
            return Err("이 노트북의 소리 형식을 지원하지 않아요.".to_string());
        };
        if channels == 0 || channels > 8 || rate == 0 {
            return Err("이 노트북의 소리 형식을 지원하지 않아요.".to_string());
        }
        if hr < 0 {
            return Err(hr_err("소리 가로채기 시작", hr));
        }
        // GetService (vtable 14)
        type GetSvc = unsafe extern "system" fn(*mut c_void, *const Guid, *mut *mut c_void) -> i32;
        let f = transmute::<*const c_void, GetSvc>(client.slot(14));
        let mut cc: *mut c_void = null_mut();
        let hr = f(client.0, &IID_IAUDIO_CAPTURE_CLIENT, &mut cc);
        if hr < 0 || cc.is_null() {
            return Err(hr_err("소리 읽기 도구 얻기", hr));
        }
        let capture = Com(cc);
        // Start (vtable 10)
        type Start = unsafe extern "system" fn(*mut c_void) -> i32;
        let f = transmute::<*const c_void, Start>(client.slot(10));
        let hr = f(client.0);
        if hr < 0 {
            return Err(hr_err("소리 읽기 시작", hr));
        }
        Ok(Opened {
            capture,
            client,
            _device: dev,
            _enum: en,
            fmt: LoopFormat { rate, channels },
            kind,
            frame_bytes: block.max(kind.bytes() * usize::from(channels)),
        })
    }

    /// 읽기 반복. 멈추라는 신호가 오거나 장치 오류가 나면 끝난다.
    unsafe fn pump(o: &Opened, on: &mut OnSamples, stop: &AtomicBool) -> Result<(), String> {
        type NextSize = unsafe extern "system" fn(*mut c_void, *mut u32) -> i32;
        type GetBuf = unsafe extern "system" fn(
            *mut c_void,
            *mut *mut u8,
            *mut u32,
            *mut u32,
            *mut u64,
            *mut u64,
        ) -> i32;
        type Release = unsafe extern "system" fn(*mut c_void, u32) -> i32;
        let next = transmute::<*const c_void, NextSize>(o.capture.slot(5));
        let get = transmute::<*const c_void, GetBuf>(o.capture.slot(3));
        let rel = transmute::<*const c_void, Release>(o.capture.slot(4));
        let mut samples: Vec<f32> = Vec::with_capacity(8192);
        let ch = usize::from(o.fmt.channels);
        while !stop.load(Ordering::SeqCst) {
            std::thread::sleep(Duration::from_millis(4));
            loop {
                let mut frames = 0u32;
                let hr = next(o.capture.0, &mut frames);
                if hr < 0 {
                    return Err("소리 장치가 바뀌었거나 사라졌어요.".to_string());
                }
                if frames == 0 {
                    break;
                }
                let mut data: *mut u8 = null_mut();
                let mut n = 0u32;
                let mut flags = 0u32;
                let hr = get(
                    o.capture.0,
                    &mut data,
                    &mut n,
                    &mut flags,
                    null_mut(),
                    null_mut(),
                );
                if hr < 0 {
                    return Err("소리 장치가 바뀌었거나 사라졌어요.".to_string());
                }
                samples.clear();
                if flags & AUDCLNT_BUFFERFLAGS_SILENT != 0 || data.is_null() {
                    samples.resize(n as usize * ch, 0.0);
                } else {
                    let bytes = std::slice::from_raw_parts(data, n as usize * o.frame_bytes);
                    to_f32(o.kind, bytes, &mut samples);
                }
                on(o.fmt, &samples);
                rel(o.capture.0, n);
                if stop.load(Ordering::SeqCst) {
                    break;
                }
            }
        }
        Ok(())
    }

    pub(super) fn run(
        mut on: OnSamples,
        end: OnEnd,
        stop: Arc<AtomicBool>,
        started: Sender<Result<(), String>>,
    ) {
        // SAFETY: COM은 이 스레드에서만 쓰고, 이 함수가 끝나기 전에 모든 객체를 해제한 뒤 CoUninitialize를 부른다.
        unsafe {
            let hr = CoInitializeEx(null_mut(), COINIT_MULTITHREADED);
            let inited = hr >= 0;
            let _timer = TimerPeriod::new();
            let opened = std::cell::Cell::new(false);
            let result = (|| {
                let o = open()?;
                opened.set(true);
                let _ = started.send(Ok(()));
                let r = pump(&o, &mut on, &stop);
                type Stop = unsafe extern "system" fn(*mut c_void) -> i32;
                let f = transmute::<*const c_void, Stop>(o.client.slot(11));
                f(o.client.0);
                r
            })();
            match result {
                Ok(()) => {}
                Err(e) => {
                    // 시작 전 실패면 시작한 쪽이 오류를 받고, 읽는 중 실패면 끝났다고 알린다.
                    if opened.get() {
                        end(e);
                    } else {
                        let _ = started.send(Err(e));
                    }
                }
            }
            if inited {
                CoUninitialize();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn f32_and_int_conversion() {
        let mut o = Vec::new();
        to_f32(SampleKind::F32, &0.5f32.to_le_bytes(), &mut o);
        assert_eq!(o, vec![0.5]);
        o.clear();
        to_f32(SampleKind::F32, &f32::NAN.to_le_bytes(), &mut o);
        assert_eq!(o, vec![0.0]);
        o.clear();
        to_f32(SampleKind::I16, &i16::MIN.to_le_bytes(), &mut o);
        assert_eq!(o, vec![-1.0]);
        o.clear();
        // 24비트: 0x400000 = 0.5, 0xC00000 = -0.5
        to_f32(
            SampleKind::I24,
            &[0x00, 0x00, 0x40, 0x00, 0x00, 0xC0],
            &mut o,
        );
        assert_eq!(o, vec![0.5, -0.5]);
        o.clear();
        to_f32(SampleKind::I32, &i32::MAX.to_le_bytes(), &mut o);
        assert!((o[0] - 1.0).abs() < 1e-6);
        o.clear();
        // 모자란 끝 바이트는 버린다.
        to_f32(SampleKind::I16, &[1, 0, 9], &mut o);
        assert_eq!(o.len(), 1);
    }

    #[cfg(not(windows))]
    #[test]
    fn unsupported_off_windows() {
        assert!(start_loopback(Box::new(|_, _| {}), Box::new(|_| {})).is_err());
    }
}
