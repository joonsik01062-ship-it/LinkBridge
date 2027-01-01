//! 그래픽 칩의 하드웨어 H.264 인코더(비동기 MFT). 순서는 마이크로소프트 "Asynchronous MFTs" 문서를 따른다:
//! 잠금 해제(`MF_TRANSFORM_ASYNC_UNLOCK`) → `METransformNeedInput`마다 한 장 넣기 → `METransformHaveOutput`마다 한 장 꺼내기.
//! 만들 때 회색 장 3장으로 시험한다: 넣은 장이 곧바로 나오고, 첫 장에 SPS·PPS·IDR이 있고, 키프레임 부탁이 들어야 쓴다.
//! 하나라도 어긋나면 `Err`이며 호출 쪽(`h264.rs`)은 소프트웨어 인코더를 쓴다.

use crate::h264::imp::{err, pair, read_unit, Runtime};
use crate::h264::{nal_types, H264Unit};
use std::mem::ManuallyDrop;
use std::time::{Duration, Instant};
use windows::core::{Interface, VARIANT};
use windows::Win32::Media::MediaFoundation::*;
use windows::Win32::System::Com::CoTaskMemFree;

/// 한 장을 넣거나 꺼내려고 기다리는 가장 긴 시간.
const STUCK: Duration = Duration::from_millis(500);
/// 다음 장을 달라고 하면서 이 장을 아직 안 주면 이만큼 더 기다리고 넘어간다(다음 번에 꺼낸다).
const LATE: Duration = Duration::from_millis(50);
/// 이만큼 연달아 아무것도 안 나오면 고장으로 본다. 화면 송출 쪽이 인코더를 새로 만드는 기준(15번,
/// `screen_source.rs` `H264_MAX_EMPTY`)보다 작아야 하드웨어 대신 소프트웨어로 바뀐다.
const MAX_EMPTY: u32 = 8;

pub(crate) struct HwEncoder {
    mft: IMFTransform,
    events: IMFMediaEventGenerator,
    api: ICodecAPI,
    activate: IMFActivate,
    need_input: u32,
    have_output: u32,
    provides_samples: bool,
    out_size: u32,
    width: u32,
    height: u32,
    fps: u32,
    frames: u64,
    empty: u32,
    force_next: bool,
    /// 위의 객체들보다 뒤에 버려져야 하므로 마지막에 둔다.
    _rt: Runtime,
}

impl Drop for HwEncoder {
    fn drop(&mut self) {
        // SAFETY: 만든 스레드에서 한 번만 부른다.
        unsafe {
            let _ = self.activate.ShutdownObject();
        }
    }
}

/// 이 컴퓨터의 하드웨어 H.264 인코더 목록(좋은 것부터).
///
/// # Safety
/// Media Foundation을 시작한 스레드에서 부른다.
unsafe fn candidates() -> Result<Vec<IMFActivate>, String> {
    let input = MFT_REGISTER_TYPE_INFO {
        guidMajorType: MFMediaType_Video,
        guidSubtype: MFVideoFormat_NV12,
    };
    let output = MFT_REGISTER_TYPE_INFO {
        guidMajorType: MFMediaType_Video,
        guidSubtype: MFVideoFormat_H264,
    };
    let mut list: *mut Option<IMFActivate> = std::ptr::null_mut();
    let mut count = 0u32;
    MFTEnumEx(
        MFT_CATEGORY_VIDEO_ENCODER,
        MFT_ENUM_FLAG(MFT_ENUM_FLAG_HARDWARE.0 | MFT_ENUM_FLAG_SORTANDFILTER.0),
        Some(&input),
        Some(&output),
        &mut list,
        &mut count,
    )
    .map_err(|e| err("하드웨어 인코더 찾기", e))?;
    if list.is_null() {
        return Ok(Vec::new());
    }
    // 배열의 참조를 하나씩 가져오고(가져온 것은 `Vec`이 놓는다) 배열만 푼다.
    let found = (0..count as usize)
        .filter_map(|i| std::ptr::read(list.add(i)))
        .collect();
    CoTaskMemFree(Some(list as *const _));
    Ok(found)
}

impl HwEncoder {
    pub(crate) fn new(width: u32, height: u32, fps: u32, bitrate: u32) -> Result<Self, String> {
        // 목록의 `IMFActivate`를 쓰는 동안 COM·MF가 켜져 있어야 한다.
        let _rt = Runtime::start()?;
        // SAFETY: 형이 있는 MF 호출이다.
        let found = unsafe { candidates()? };
        let mut last = "하드웨어 H.264 인코더가 없어요.".to_string();
        for activate in found {
            match Self::open(activate.clone(), width, height, fps, bitrate) {
                Ok(e) => return Ok(e),
                Err(e) => {
                    // 만들다 실패한 객체가 그래픽 칩 자원을 잡고 있지 않게 닫는다.
                    // SAFETY: 이 스레드에서 만든 것을 닫는다.
                    unsafe {
                        let _ = activate.ShutdownObject();
                    }
                    last = e;
                }
            }
        }
        Err(last)
    }

    fn open(
        activate: IMFActivate,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: u32,
    ) -> Result<Self, String> {
        let rt = Runtime::start()?;
        // SAFETY: windows 크레이트의 형이 있는 COM·MF 호출이다. 실패는 모두 `Err`로 나간다.
        let mut enc = unsafe {
            let mft: IMFTransform = activate
                .ActivateObject()
                .map_err(|e| err("하드웨어 인코더 만들기", e))?;
            let attrs = mft.GetAttributes().map_err(|e| err("속성", e))?;
            attrs
                .SetUINT32(&MF_TRANSFORM_ASYNC_UNLOCK, 1)
                .map_err(|e| err("비동기 잠금 풀기", e))?;
            let _ = attrs.SetUINT32(&MF_LOW_LATENCY, 1);
            let events: IMFMediaEventGenerator = mft.cast().map_err(|e| err("알림 창구", e))?;
            let api: ICodecAPI = mft.cast().map_err(|e| err("설정 창구", e))?;
            let set = |k: &windows::core::GUID, v: VARIANT| {
                let _ = api.SetValue(k, &v);
            };
            set(&CODECAPI_AVLowLatencyMode, VARIANT::from(true));
            set(
                &CODECAPI_AVEncCommonRateControlMode,
                VARIANT::from(eAVEncCommonRateControlMode_CBR.0 as u32),
            );
            set(&CODECAPI_AVEncCommonMeanBitRate, VARIANT::from(bitrate));
            set(&CODECAPI_AVEncMPVDefaultBPictureCount, VARIANT::from(0u32));
            set(&CODECAPI_AVEncMPVGOPSize, VARIANT::from(1_800u32));

            let video = |sub: &windows::core::GUID| -> windows::core::Result<IMFMediaType> {
                let t = MFCreateMediaType()?;
                t.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
                t.SetGUID(&MF_MT_SUBTYPE, sub)?;
                t.SetUINT64(&MF_MT_FRAME_SIZE, pair(width, height))?;
                t.SetUINT64(&MF_MT_FRAME_RATE, pair(fps, 1))?;
                t.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pair(1, 1))?;
                t.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)?;
                Ok(t)
            };
            let out = video(&MFVideoFormat_H264).map_err(|e| err("출력 형식", e))?;
            out.SetUINT32(&MF_MT_AVG_BITRATE, bitrate)
                .map_err(|e| err("비트레이트", e))?;
            out.SetUINT32(&MF_MT_MPEG2_PROFILE, eAVEncH264VProfile_Main.0 as u32)
                .map_err(|e| err("프로필", e))?;
            mft.SetOutputType(0, &out, 0)
                .map_err(|e| err("출력 형식 정하기", e))?;
            let inp = video(&MFVideoFormat_NV12).map_err(|e| err("입력 형식", e))?;
            mft.SetInputType(0, &inp, 0)
                .map_err(|e| err("입력 형식 정하기", e))?;
            mft.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0)
                .map_err(|e| err("시작 알림", e))?;
            mft.ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0)
                .map_err(|e| err("흐름 시작", e))?;
            let info = mft
                .GetOutputStreamInfo(0)
                .map_err(|e| err("출력 정보", e))?;
            HwEncoder {
                mft,
                events,
                api,
                activate,
                need_input: 0,
                have_output: 0,
                provides_samples: info.dwFlags
                    & (MFT_OUTPUT_STREAM_PROVIDES_SAMPLES.0
                        | MFT_OUTPUT_STREAM_CAN_PROVIDE_SAMPLES.0) as u32
                    != 0,
                out_size: info.cbSize.max(width * height),
                width,
                height,
                fps,
                frames: 0,
                empty: 0,
                force_next: false,
                _rt: rt,
            }
        };
        enc.probe()?;
        Ok(enc)
    }

    /// 넣은 장이 바로 나오는지, 키프레임 부탁이 듣는지 본다.
    fn probe(&mut self) -> Result<(), String> {
        let gray = vec![128u8; self.width as usize * self.height as usize * 3 / 2];
        for i in 0..3 {
            let units = self.encode(&gray, i == 2)?;
            let ok = units.len() == 1
                && match i {
                    0 => {
                        let t = nal_types(&units[0].data);
                        units[0].key && t.contains(&7) && t.contains(&8)
                    }
                    1 => true,
                    _ => units[0].key,
                };
            if !ok {
                return Err("하드웨어 H.264 인코더가 시험 압축을 통과하지 못했어요.".into());
            }
        }
        // 시험 장은 폰에 가지 않는다: 첫 진짜 장은 키프레임이어야 한다.
        self.force_next = true;
        Ok(())
    }

    pub(crate) fn set_bitrate(&mut self, bps: u32) {
        // SAFETY: 형이 있는 COM 호출이다.
        unsafe {
            let _ = self
                .api
                .SetValue(&CODECAPI_AVEncCommonMeanBitRate, &VARIANT::from(bps));
        }
    }

    /// 와 있는 알림 하나를 센다. 없으면 false(기다리지 않는다).
    fn poll(&mut self) -> Result<bool, String> {
        // SAFETY: 형이 있는 COM 호출이다.
        unsafe {
            let e = match self.events.GetEvent(MF_EVENT_FLAG_NO_WAIT) {
                Ok(e) => e,
                Err(e) if e.code() == MF_E_NO_EVENTS_AVAILABLE => return Ok(false),
                Err(e) => return Err(err("알림 읽기", e)),
            };
            e.GetStatus()
                .and_then(|s| s.ok())
                .map_err(|e| err("인코더 알림", e))?;
            let t = e.GetType().map_err(|e| err("알림 종류", e))?;
            if t == METransformNeedInput.0 as u32 {
                self.need_input += 1;
            } else if t == METransformHaveOutput.0 as u32 {
                self.have_output += 1;
            }
        }
        Ok(true)
    }

    /// 나왔다고 알린 장을 꺼낸다.
    fn take(&mut self, units: &mut Vec<H264Unit>) -> Result<(), String> {
        while self.have_output > 0 {
            self.have_output -= 1;
            // SAFETY: 버퍼 설명은 호출 동안 살아 있고, 나온 객체는 여기서 한 번만 놓는다.
            unsafe {
                let given = if self.provides_samples {
                    None
                } else {
                    let s = MFCreateSample().map_err(|e| err("출력 장", e))?;
                    let b = MFCreateMemoryBuffer(self.out_size).map_err(|e| err("출력 버퍼", e))?;
                    s.AddBuffer(&b).map_err(|e| err("출력 채우기", e))?;
                    Some(s)
                };
                let mut out = [MFT_OUTPUT_DATA_BUFFER {
                    dwStreamID: 0,
                    pSample: ManuallyDrop::new(given),
                    dwStatus: 0,
                    pEvents: ManuallyDrop::new(None),
                }];
                let mut status = 0u32;
                let r = self.mft.ProcessOutput(0, &mut out, &mut status);
                let sample = ManuallyDrop::take(&mut out[0].pSample);
                drop(ManuallyDrop::take(&mut out[0].pEvents));
                match r {
                    Ok(()) => {}
                    Err(e) if e.code() == MF_E_TRANSFORM_STREAM_CHANGE => {
                        let t = self
                            .mft
                            .GetOutputAvailableType(0, 0)
                            .map_err(|e| err("새 출력 형식", e))?;
                        self.mft
                            .SetOutputType(0, &t, 0)
                            .map_err(|e| err("새 출력 형식 정하기", e))?;
                        continue;
                    }
                    Err(e) => return Err(err("꺼내기", e)),
                }
                if let Some(s) = sample {
                    units.extend(read_unit(&self.mft, &s)?);
                }
            }
        }
        Ok(())
    }

    pub(crate) fn encode(&mut self, nv12: &[u8], force_key: bool) -> Result<Vec<H264Unit>, String> {
        let want = self.width as usize * self.height as usize * 3 / 2;
        if nv12.len() != want {
            return Err("H.264 입력 크기가 맞지 않아요.".into());
        }
        let mut units = Vec::new();
        let start = Instant::now();
        loop {
            while self.poll()? {}
            self.take(&mut units)?;
            if self.need_input > 0 {
                break;
            }
            if start.elapsed() > STUCK {
                return Err("하드웨어 인코더가 장을 받지 않아요.".into());
            }
            std::thread::sleep(Duration::from_micros(500));
        }
        let before = units.len();
        // SAFETY: 버퍼를 잠근 동안에만 그 길이(`want`) 안에 복사한다. 나머지는 형이 있는 COM 호출이다.
        unsafe {
            if std::mem::take(&mut self.force_next) || force_key {
                let _ = self
                    .api
                    .SetValue(&CODECAPI_AVEncVideoForceKeyFrame, &VARIANT::from(1u32));
            }
            let buf = MFCreateMemoryBuffer(want as u32).map_err(|e| err("버퍼", e))?;
            let mut ptr = std::ptr::null_mut();
            buf.Lock(&mut ptr, None, None)
                .map_err(|e| err("버퍼 잠금", e))?;
            std::ptr::copy_nonoverlapping(nv12.as_ptr(), ptr, want);
            buf.Unlock().map_err(|e| err("버퍼 풀기", e))?;
            buf.SetCurrentLength(want as u32)
                .map_err(|e| err("버퍼 길이", e))?;
            let sample = MFCreateSample().map_err(|e| err("장 만들기", e))?;
            sample.AddBuffer(&buf).map_err(|e| err("장 채우기", e))?;
            sample
                .SetSampleTime((self.frames * 10_000_000 / u64::from(self.fps)) as i64)
                .map_err(|e| err("시각", e))?;
            sample
                .SetSampleDuration(10_000_000 / i64::from(self.fps))
                .map_err(|e| err("길이", e))?;
            self.mft
                .ProcessInput(0, &sample, 0)
                .map_err(|e| err("넣기", e))?;
        }
        self.need_input -= 1;
        self.frames += 1;
        let sent = Instant::now();
        loop {
            while self.poll()? {}
            self.take(&mut units)?;
            if units.len() > before || (self.need_input > 0 && sent.elapsed() >= LATE) {
                break;
            }
            if sent.elapsed() > STUCK {
                return Err("하드웨어 인코더가 답이 없어요.".into());
            }
            std::thread::sleep(Duration::from_micros(500));
        }
        self.empty = if units.is_empty() { self.empty + 1 } else { 0 };
        if self.empty >= MAX_EMPTY {
            return Err("하드웨어 인코더에서 아무것도 안 나와요.".into());
        }
        Ok(units)
    }
}
