//! H.264 압축(Windows Media Foundation의 마이크로소프트 H.264 인코더 MFT, 동기 방식). 화면 영상에 쓴다(규격 2.7 `codec: h264`).
//! 입력은 NV12(BT.709 제한 범위) 한 장, 출력은 Annex B(시작 코드) 접근 단위 하나. 낮은 지연 모드·B 프레임 없음이라 넣으면 곧바로 한 장이 나온다.
//! 그래픽 칩의 하드웨어 인코더(`h264_hw.rs`, 비동기 MFT)를 먼저 써 보고, 만들지 못하거나 시험 압축에 실패하거나 도중에 실패하면
//! 운영체제의 소프트웨어 인코더로 되돌아간다.
//! 만들지 못하면(Windows가 아님·미디어 기능 없는 N 판·초기화 실패) `Err`이며 호출 쪽은 JPEG로 되돌아간다.
//! 만든 객체는 만든 스레드에서만 쓴다(COM). `unsafe`는 이 파일의 Windows 구현 안에만 있다.

/// 압축 결과 한 장.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct H264Unit {
    /// Annex B 바이트(키프레임이면 SPS·PPS가 앞에 붙어 있다).
    pub data: Vec<u8>,
    pub key: bool,
}

/// Annex B 바이트 안의 NAL 유형들(5 = IDR, 7 = SPS, 8 = PPS, 1 = 그 밖의 조각).
pub fn nal_types(data: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut i = 0;
    while i + 3 < data.len() {
        if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
            out.push(data[i + 3] & 0x1F);
            i += 4;
        } else {
            i += 1;
        }
    }
    out
}

/// 키프레임 사이의 장 수. 폰은 필요하면 따로 부탁하므로 드물어야 좋다(큰 장이 길을 막는다). 너무 크게 잡으면 인코더가 비트를 아껴
/// 화질이 떨어진다(윈도우에서 잰 값, 1080p 30장: 1,800이면 300과 똑같은 44.4dB, 108,000이면 목표의 1/3만 쓰고 42.7dB).
#[cfg(windows)]
const GOP: u32 = 1_800;

/// 이 OS에서 H.264 압축이 구현돼 있는가.
pub const H264_SUPPORTED: bool = cfg!(windows);

#[cfg(windows)]
pub use imp::H264Encoder;

/// 하드웨어 인코더가 없었거나 시험·도중에 실패했으면 참: 이 실행 동안에는 다시 쓰지 않는다
/// (인코더를 새로 만들 때마다 시험을 되풀이하면 화면이 끊긴다).
#[cfg(windows)]
static HW_BROKEN: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

#[cfg(not(windows))]
pub struct H264Encoder;

#[cfg(not(windows))]
impl H264Encoder {
    pub fn new(_w: u32, _h: u32, _fps: u32, _bitrate: u32) -> Result<Self, String> {
        Err("이 컴퓨터(Windows가 아님)에서는 H.264 압축을 쓸 수 없어요.".into())
    }
    pub fn encode(&mut self, _nv12: &[u8], _key: bool) -> Result<Vec<H264Unit>, String> {
        Err("지원하지 않아요.".into())
    }
    pub fn set_bitrate(&mut self, _bps: u32) {}
    pub fn is_hardware(&self) -> bool {
        false
    }
}

#[cfg(windows)]
pub(crate) mod imp {
    use super::{nal_types, H264Unit, GOP, HW_BROKEN};
    use crate::h264_hw::HwEncoder;
    use std::mem::ManuallyDrop;
    use std::sync::atomic::Ordering;
    use windows::core::GUID;
    use windows::core::{Interface, PCWSTR, VARIANT};
    use windows::Win32::Media::MediaFoundation::*;
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER,
        COINIT_MULTITHREADED,
    };
    use windows::Win32::System::LibraryLoader::LoadLibraryW;

    /// COM·Media Foundation 초기화를 짝 맞춰 푼다(인코더 객체보다 뒤에 버려지도록 마지막 필드로 둔다).
    pub(crate) struct Runtime {
        com: bool,
        mf: bool,
    }

    impl Runtime {
        pub(crate) fn start() -> Result<Self, String> {
            // SAFETY: 형이 있는 호출이다. 성공한 초기화만 `Drop`이 되돌린다.
            unsafe {
                // 미디어 기능이 없는 Windows(N 판)에는 mfplat.dll이 없다. 앱이 늦게 불러오도록 링크하므로 먼저 확인한다.
                let dll: Vec<u16> = "mfplat.dll\0".encode_utf16().collect();
                LoadLibraryW(PCWSTR(dll.as_ptr())).map_err(|e| err("미디어 기능 확인", e))?;
                let mut rt = Runtime {
                    com: CoInitializeEx(None, COINIT_MULTITHREADED).is_ok(),
                    mf: false,
                };
                MFStartup(MF_VERSION, MFSTARTUP_LITE).map_err(|e| err("시작", e))?;
                rt.mf = true;
                Ok(rt)
            }
        }
    }

    impl Drop for Runtime {
        fn drop(&mut self) {
            // SAFETY: 이 스레드에서 성공한 초기화만 한 번씩 되돌린다.
            unsafe {
                if self.mf {
                    let _ = MFShutdown();
                }
                if self.com {
                    CoUninitialize();
                }
            }
        }
    }

    /// 하드웨어를 먼저, 안 되면 소프트웨어로.
    pub struct H264Encoder {
        hw: Option<HwEncoder>,
        soft: Option<SoftEncoder>,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: u32,
    }

    impl H264Encoder {
        /// `width`·`height`는 짝수여야 한다. `bitrate`는 [한 장에 쓸 비트 × `fps`]로 넘긴다([`SoftEncoder::encode`]의 시각 설명).
        pub fn new(width: u32, height: u32, fps: u32, bitrate: u32) -> Result<Self, String> {
            if width < 64
                || height < 64
                || !width.is_multiple_of(2)
                || !height.is_multiple_of(2)
                || fps == 0
            {
                return Err("H.264 화면 크기가 맞지 않아요.".into());
            }
            let hw = if HW_BROKEN.load(Ordering::Relaxed) {
                None
            } else {
                let made = HwEncoder::new(width, height, fps, bitrate);
                if made.is_err() {
                    HW_BROKEN.store(true, Ordering::Relaxed);
                }
                made.ok()
            };
            let soft = match hw {
                Some(_) => None,
                None => Some(SoftEncoder::new(width, height, fps, bitrate)?),
            };
            Ok(H264Encoder {
                hw,
                soft,
                width,
                height,
                fps,
                bitrate,
            })
        }

        pub fn is_hardware(&self) -> bool {
            self.hw.is_some()
        }

        pub fn set_bitrate(&mut self, bps: u32) {
            self.bitrate = bps;
            if let Some(h) = &mut self.hw {
                h.set_bitrate(bps);
            }
            if let Some(s) = &mut self.soft {
                s.set_bitrate(bps);
            }
        }

        /// NV12 한 장을 압축한다. 하드웨어가 실패하면 소프트웨어 인코더를 만들어 같은 장을 키프레임으로 다시 넣는다.
        pub fn encode(&mut self, nv12: &[u8], force_key: bool) -> Result<Vec<H264Unit>, String> {
            if let Some(h) = &mut self.hw {
                match h.encode(nv12, force_key) {
                    Ok(units) => return Ok(units),
                    Err(_) => {
                        HW_BROKEN.store(true, Ordering::Relaxed);
                        self.hw = None;
                        self.soft = Some(SoftEncoder::new(
                            self.width,
                            self.height,
                            self.fps,
                            self.bitrate,
                        )?);
                    }
                }
            }
            match &mut self.soft {
                Some(s) => s.encode(nv12, force_key),
                None => Err("H.264 인코더가 없어요.".into()),
            }
        }
    }

    pub struct SoftEncoder {
        mft: IMFTransform,
        api: ICodecAPI,
        width: u32,
        height: u32,
        fps: u32,
        out_size: u32,
        frames: u64,
        _rt: Runtime,
    }

    pub(crate) fn pair(a: u32, b: u32) -> u64 {
        (u64::from(a) << 32) | u64::from(b)
    }

    pub(crate) fn err(what: &str, e: windows::core::Error) -> String {
        format!("H.264 {what} 실패(0x{:08X})", e.code().0 as u32)
    }

    impl SoftEncoder {
        pub fn new(width: u32, height: u32, fps: u32, bitrate: u32) -> Result<Self, String> {
            Self::with_extra(width, height, fps, bitrate, &[])
        }

        /// `extra`는 보통 설정 뒤에 덧씌울 값(측정할 때만 쓴다).
        pub(super) fn with_extra(
            width: u32,
            height: u32,
            fps: u32,
            bitrate: u32,
            extra: &[(GUID, u32)],
        ) -> Result<Self, String> {
            if width < 64
                || height < 64
                || !width.is_multiple_of(2)
                || !height.is_multiple_of(2)
                || fps == 0
            {
                return Err("H.264 화면 크기가 맞지 않아요.".into());
            }
            let rt = Runtime::start()?;
            // SAFETY: windows 크레이트의 형이 있는 COM·MF 호출이다. 실패는 모두 `Err`로 나가고 `Runtime`이 초기화를 되돌린다.
            unsafe {
                let mft: IMFTransform =
                    CoCreateInstance(&CMSH264EncoderMFT, None, CLSCTX_INPROC_SERVER)
                        .map_err(|e| err("인코더 만들기", e))?;
                let api: ICodecAPI = mft.cast().map_err(|e| err("설정 창구", e))?;
                // 설정은 되는 것만 쓴다(인코더 판마다 없는 항목이 있어 실패는 무시).
                let set = |k: &GUID, v: VARIANT| {
                    let _ = api.SetValue(k, &v);
                };
                set(&CODECAPI_AVLowLatencyMode, VARIANT::from(true));
                set(
                    &CODECAPI_AVEncCommonRateControlMode,
                    VARIANT::from(eAVEncCommonRateControlMode_CBR.0 as u32),
                );
                set(&CODECAPI_AVEncCommonMeanBitRate, VARIANT::from(bitrate));
                // 버퍼·속도·최대 QP는 일부러 건드리지 않는다. 지연을 줄이려고 버퍼(`AVEncCommonBufferSize`)를 작게 잡으면 장면이 바뀔 때
                // 그림이 무너져 돌아오지 못한다(1080p PSNR: 그대로 44.4dB, 15장 44.3, 6장 39.8, 3장 33.5dB). 속도 33은 이미 처음 값이고
                // 50은 +0.2dB에 3ms가 더 들며, 최대 QP 40은 아무것도 바꾸지 않았다. 다시 바꾸려면 `bench_`로 먼저 잰다.
                set(&CODECAPI_AVEncMPVDefaultBPictureCount, VARIANT::from(0u32));
                set(&CODECAPI_AVEncMPVGOPSize, VARIANT::from(GOP));
                for (key, v) in extra {
                    set(key, VARIANT::from(*v));
                }

                let video = |sub: &GUID| -> windows::core::Result<IMFMediaType> {
                    let t = MFCreateMediaType()?;
                    t.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
                    t.SetGUID(&MF_MT_SUBTYPE, sub)?;
                    t.SetUINT64(&MF_MT_FRAME_SIZE, pair(width, height))?;
                    t.SetUINT64(&MF_MT_FRAME_RATE, pair(fps, 1))?;
                    t.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pair(1, 1))?;
                    t.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)?;
                    Ok(t)
                };
                // 마이크로소프트 인코더는 출력 형식을 먼저 정해야 한다.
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
                Ok(SoftEncoder {
                    mft,
                    api,
                    width,
                    height,
                    fps,
                    out_size: info.cbSize.max(width * height),
                    frames: 0,
                    _rt: rt,
                })
            }
        }

        /// 비트레이트를 도중에 바꾼다. 못 바꾸는 인코더 판이면 그대로 둔다.
        pub fn set_bitrate(&mut self, bps: u32) {
            // SAFETY: 형이 있는 COM 호출이며 값은 호출 동안 살아 있다.
            unsafe {
                let _ = self
                    .api
                    .SetValue(&CODECAPI_AVEncCommonMeanBitRate, &VARIANT::from(bps));
            }
        }

        /// 인코더가 실제로 쓰고 있는 설정 값(측정용). 못 읽는 항목은 `-`.
        #[cfg(test)]
        pub(super) fn settings(&self) -> String {
            [
                ("비트레이트", CODECAPI_AVEncCommonMeanBitRate),
                ("버퍼", CODECAPI_AVEncCommonBufferSize),
                ("고움", CODECAPI_AVEncCommonQualityVsSpeed),
                ("최대QP", CODECAPI_AVEncVideoMaxQP),
                ("키 간격", CODECAPI_AVEncMPVGOPSize),
                ("B", CODECAPI_AVEncMPVDefaultBPictureCount),
                ("조절 방식", CODECAPI_AVEncCommonRateControlMode),
            ]
            .map(|(name, key)| {
                // SAFETY: 형이 있는 COM 호출이다.
                let v = unsafe { self.api.GetValue(&key) };
                let v = v.ok().and_then(|v| u32::try_from(&v).ok());
                format!("{name} {}", v.map_or("-".into(), |v| v.to_string()))
            })
            .join(", ")
        }

        /// NV12 한 장(`width * height * 3 / 2` 바이트)을 압축한다. `force_key`면 키프레임(IDR)으로 만든다.
        ///
        /// 인코더에는 실제 시각 대신 [몇 번째 장 ÷ `fps`]를 알린다. 실제 장 수가 24든 60이든 인코더가 보는 시간은 늘 고르므로
        /// 한 장에 `비트레이트 ÷ fps`만큼을 온전히 쓴다. 폰은 이 시각을 쓰지 않는다(장의 앞머리에 실제 시각이 따로 있다).
        pub fn encode(&mut self, nv12: &[u8], force_key: bool) -> Result<Vec<H264Unit>, String> {
            let time = (self.frames * 10_000_000 / u64::from(self.fps)) as i64;
            self.encode_at(nv12, time, force_key)
        }

        /// `time`은 100ns 단위.
        pub(super) fn encode_at(
            &mut self,
            nv12: &[u8],
            time: i64,
            force_key: bool,
        ) -> Result<Vec<H264Unit>, String> {
            let want = self.width as usize * self.height as usize * 3 / 2;
            if nv12.len() != want {
                return Err("H.264 입력 크기가 맞지 않아요.".into());
            }
            // SAFETY: 버퍼를 잠근 동안에만 그 길이(`want`) 안에 복사한다. 나머지는 형이 있는 COM 호출이다.
            unsafe {
                if force_key || self.frames == 0 {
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
                sample.SetSampleTime(time).map_err(|e| err("시각", e))?;
                sample
                    .SetSampleDuration(10_000_000 / i64::from(self.fps))
                    .map_err(|e| err("길이", e))?;
                self.mft
                    .ProcessInput(0, &sample, 0)
                    .map_err(|e| err("넣기", e))?;
                self.frames += 1;
                self.drain()
            }
        }

        /// 나온 장을 모두 꺼낸다.
        ///
        /// # Safety
        /// 인코더를 만든 스레드에서만 부른다.
        unsafe fn drain(&mut self) -> Result<Vec<H264Unit>, String> {
            let mut units = Vec::new();
            let mut changes = 0;
            loop {
                let sample = MFCreateSample().map_err(|e| err("출력 장", e))?;
                let buf = MFCreateMemoryBuffer(self.out_size).map_err(|e| err("출력 버퍼", e))?;
                sample.AddBuffer(&buf).map_err(|e| err("출력 채우기", e))?;
                let mut out = [MFT_OUTPUT_DATA_BUFFER {
                    dwStreamID: 0,
                    pSample: ManuallyDrop::new(Some(sample)),
                    dwStatus: 0,
                    pEvents: ManuallyDrop::new(None),
                }];
                let mut status = 0u32;
                let r = self.mft.ProcessOutput(0, &mut out, &mut status);
                // ManuallyDrop: 결과와 상관없이 여기서 한 번만 놓는다.
                let sample = ManuallyDrop::take(&mut out[0].pSample);
                drop(ManuallyDrop::take(&mut out[0].pEvents));
                match r {
                    Ok(()) => {}
                    Err(e) if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT => return Ok(units),
                    Err(e) if e.code() == MF_E_TRANSFORM_STREAM_CHANGE && changes < 2 => {
                        changes += 1;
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
                let Some(sample) = sample else {
                    return Ok(units);
                };
                let Some(unit) = read_unit(&self.mft, &sample)? else {
                    continue;
                };
                units.push(unit);
                if units.len() >= 8 {
                    return Ok(units);
                }
            }
        }
    }

    /// 나온 장 하나를 바이트로 읽는다(빈 장은 None).
    ///
    /// # Safety
    /// `mft`를 만든 스레드에서만 부른다.
    pub(crate) unsafe fn read_unit(
        mft: &IMFTransform,
        sample: &IMFSample,
    ) -> Result<Option<H264Unit>, String> {
        let flat = sample
            .ConvertToContiguousBuffer()
            .map_err(|e| err("출력 모으기", e))?;
        let mut ptr = std::ptr::null_mut();
        let mut len = 0u32;
        flat.Lock(&mut ptr, None, Some(&mut len))
            .map_err(|e| err("출력 잠금", e))?;
        let mut data = std::slice::from_raw_parts(ptr, len as usize).to_vec();
        flat.Unlock().map_err(|e| err("출력 풀기", e))?;
        if data.is_empty() {
            return Ok(None);
        }
        let types = nal_types(&data);
        let key = types.contains(&5);
        if key && !types.contains(&7) {
            // 키프레임에 SPS·PPS가 없으면 폰이 중간부터 풀 수 없다: 형식에 있는 것을 앞에 붙인다.
            if let Some(mut head) = sequence_header(mft) {
                head.append(&mut data);
                data = head;
            }
        }
        Ok(Some(H264Unit { data, key }))
    }

    /// # Safety
    /// `mft`를 만든 스레드에서만 부른다.
    unsafe fn sequence_header(mft: &IMFTransform) -> Option<Vec<u8>> {
        let t = mft.GetOutputCurrentType(0).ok()?;
        let n = t.GetBlobSize(&MF_MT_MPEG_SEQUENCE_HEADER).ok()?;
        let mut v = vec![0u8; n as usize];
        t.GetBlob(&MF_MT_MPEG_SEQUENCE_HEADER, &mut v, None).ok()?;
        Some(v)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nal_types_reads_start_codes() {
        let d = [
            0, 0, 0, 1, 0x67, 9, 0, 0, 1, 0x68, 9, 0, 0, 0, 1, 0x65, 1, 2, 3,
        ];
        assert_eq!(nal_types(&d), vec![7, 8, 5]);
        assert!(nal_types(&[0xFF, 0xD8, 0xFF, 0xE0]).is_empty());
    }

    /// Windows에서 실제 인코더에 몇 장을 넣어 NAL이 나오는지 본다(CI windows-latest).
    #[cfg(windows)]
    #[test]
    fn h264_encoder_emits_keyframe_then_delta_and_honors_force_key() {
        let (w, h) = (640u32, 480u32);
        let mut enc =
            H264Encoder::new(w, h, 30, 2_000_000).expect("H.264 인코더를 만들 수 있어야 한다");
        let mut units = Vec::new();
        let mut frame = vec![128u8; (w * h * 3 / 2) as usize];
        for i in 0..20u64 {
            for y in 0..h as usize {
                for x in 0..w as usize {
                    frame[y * w as usize + x] = ((x + y + i as usize * 8) % 220) as u8;
                }
            }
            if i == 5 {
                enc.set_bitrate(1_500_000); // 도중에 바꿔도 계속 나와야 한다
            }
            let out = enc.encode(&frame, i == 10).expect("압축");
            units.extend(out.into_iter().map(|u| (i, u)));
        }
        let first = &units[0].1;
        let t = nal_types(&first.data);
        assert!(
            first.key && t.contains(&7) && t.contains(&8) && t.contains(&5),
            "{t:?}"
        );
        assert!(
            units.iter().any(|(_, u)| !u.key),
            "뒤 장은 차이 장이어야 한다"
        );
        assert!(
            units.iter().any(|(i, u)| (10..13).contains(i) && u.key),
            "요청한 장이 키프레임이어야 한다"
        );
    }

    /// 1080p(16의 배수가 아닌 높이)도 만들어진다.
    #[cfg(windows)]
    #[test]
    fn h264_encoder_accepts_1080p() {
        let mut enc = H264Encoder::new(1920, 1080, 30, 10_000_000).expect("1080p 인코더");
        let frame = vec![128u8; 1920 * 1080 * 3 / 2];
        let mut out = Vec::new();
        for i in 0..5u64 {
            out.extend(enc.encode(&frame, i == 0).expect("압축"));
        }
        assert!(out.first().is_some_and(|u| u.key));
    }
}

/// 측정용(`cargo test --release -p lb-os --lib bench_ -- --ignored --nocapture`): 영상 같은 움직임을 압축했다가 마이크로소프트 디코더로
/// 다시 풀어, 한 장의 비트·걸린 시간·원본과 닮은 정도(PSNR, dB: 클수록 좋다. 1dB 차이면 눈에 띈다)를 설정마다 견준다.
#[cfg(all(test, windows))]
mod bench {
    use super::imp::SoftEncoder as H264Encoder;
    use super::imp::{err, pair, Runtime};
    use super::H264Unit;
    use std::mem::ManuallyDrop;
    use std::time::Instant;
    use windows::core::GUID;
    use windows::Win32::Media::MediaFoundation::*;
    use windows::Win32::System::Com::{CoCreateInstance, CLSCTX_INPROC_SERVER};

    /// 견주어 볼 인코더 값. `None`이면 실제로 쓰는 설정 그대로.
    #[derive(Clone, Copy, Default)]
    struct Tune {
        speed: Option<u32>,
        max_qp: Option<u32>,
        vbv_bytes: Option<u32>,
        gop: Option<u32>,
    }

    impl Tune {
        fn list(&self) -> Vec<(GUID, u32)> {
            [
                (CODECAPI_AVEncCommonQualityVsSpeed, self.speed),
                (CODECAPI_AVEncVideoMaxQP, self.max_qp),
                (CODECAPI_AVEncCommonBufferSize, self.vbv_bytes),
                (CODECAPI_AVEncMPVGOPSize, self.gop),
            ]
            .into_iter()
            .filter_map(|(key, v)| Some((key, v?)))
            .collect()
        }
    }

    /// 예전 설정: 키프레임이 300장마다.
    const OLD: Tune = Tune {
        speed: None,
        max_qp: None,
        vbv_bytes: None,
        gop: Some(300),
    };

    /// 60장/초 1초 분량. 이만큼을 되풀이해 넣는다(되풀이하는 곳도 장면 바뀜).
    const CLIP: usize = 60;
    const CUT: usize = 35;

    fn mix(a: usize, b: usize) -> u32 {
        let v = (a as u32).wrapping_mul(0x9E37_79B1) ^ (b as u32).wrapping_mul(0x85EB_CA77);
        (v ^ (v >> 15)).wrapping_mul(0x2C1B_3C6D) >> 16
    }

    fn frames(
        w: usize,
        h: usize,
        range: std::ops::Range<usize>,
        px: impl Fn(usize, usize, usize) -> u8,
    ) -> Vec<Vec<u8>> {
        range
            .map(|i| {
                let mut f = vec![128u8; w * h * 3 / 2];
                for (k, p) in f[..w * h].iter_mut().enumerate() {
                    *p = px(i, k % w, k / w);
                }
                f
            })
            .collect()
    }

    /// 굴러가는 글자: 획 굵기 2점짜리 글자 칸(12x22)에 빈칸과 줄 간격이 있다.
    fn text(x: usize, y: usize) -> u8 {
        let (cx, cy, gx, gy) = (x / 12, y / 22, x % 12 / 2, y % 22 / 2);
        let glyph = mix(cx, cy) as usize;
        // 칸의 여섯에 하나는 띄어쓰기, 글자는 세로획·가로획의 모음.
        let ink = !glyph.is_multiple_of(6)
            && gx < 5
            && gy < 7
            && ((gx == 0 && glyph & 8 > 0)
                || (gx == 4 && glyph & 16 > 0)
                || (gy == 0 && glyph & 32 > 0)
                || (gy == 3 && glyph & 64 > 0)
                || (gy == 6 && glyph & 128 > 0));
        if ink {
            30
        } else {
            235
        }
    }

    const TILE: usize = 1024;

    /// 사진 같은 무늬(이어 붙는 정사각형): 큰 얼룩은 진하고 잔무늬일수록 옅다.
    fn photo(seed: usize) -> Vec<f32> {
        let mut out = vec![128f32; TILE * TILE];
        for (size, amp) in [
            (128, 60f32),
            (64, 34.0),
            (32, 20.0),
            (16, 11.0),
            (8, 6.0),
            (4, 3.0),
        ] {
            let n = TILE / size;
            let knot = |x: usize, y: usize| {
                (mix((x % n) + size * 31 + seed * 977, y % n) % 1000) as f32 / 500.0 - 1.0
            };
            for (k, p) in out.iter_mut().enumerate() {
                let (x, y) = (k % TILE, k / TILE);
                let smooth = |v: usize| {
                    let t = (v % size) as f32 / size as f32;
                    t * t * (3.0 - 2.0 * t)
                };
                let (tx, ty) = (smooth(x), smooth(y));
                let (kx, ky) = (x / size, y / size);
                let up = knot(kx, ky) * (1.0 - tx) + knot(kx + 1, ky) * tx;
                let down = knot(kx, ky + 1) * (1.0 - tx) + knot(kx + 1, ky + 1) * tx;
                *p += amp * (up * (1.0 - ty) + down * ty);
            }
        }
        out
    }

    /// 실제 화면을 닮은 그림: 왼쪽은 굴러가는 글자, 오른쪽은 영상(배경이 소수점 빠르기로 흐르고, 앞에 다른 물체가 지나가고,
    /// 카메라 잔알갱이가 장마다 다르다), 맨 아래는 안 움직이는 띠. `CUT`번째 장에서 장면이 바뀐다.
    fn natural(w: usize, h: usize, range: std::ops::Range<usize>) -> Vec<Vec<u8>> {
        let tex = [photo(1), photo(2), photo(3)];
        let pick = |t: &[f32], x: f32, y: f32| {
            let (ix, iy) = (x as usize, y as usize);
            let (fx, fy) = (x - ix as f32, y - iy as f32);
            let g = |x: usize, y: usize| t[y % TILE * TILE + x % TILE];
            let up = g(ix, iy) * (1.0 - fx) + g(ix + 1, iy) * fx;
            let down = g(ix, iy + 1) * (1.0 - fx) + g(ix + 1, iy + 1) * fx;
            up * (1.0 - fy) + down * fy
        };
        frames(w, h, range, |i, x, y| {
            if y >= h - 48 {
                return if x % 60 < 40 { 70 } else { 40 };
            }
            if x < w / 4 {
                return text(x, y + i * 3);
            }
            let t = i as f32;
            let (dx, dy) = (
                x as f32 - w as f32 * (0.4 + t * 0.004),
                y as f32 - h as f32 * 0.5,
            );
            let r = h as f32 * 0.2;
            let v = if dx * dx + dy * dy < r * r {
                pick(&tex[2], dx + 600.0, dy + 600.0 + t * 0.5)
            } else if i < CUT {
                pick(&tex[0], x as f32 + t * 3.7, y as f32 + t * 0.6)
            } else {
                pick(&tex[1], x as f32 + 900.0 - t * 2.3, y as f32 + t * 1.4)
            };
            let grain = (mix(x + i * 4_099, y) % 5) as f32 - 2.0;
            (v + grain).clamp(16.0, 235.0) as u8
        })
    }

    /// 일부러 어렵게 만든 그림: 점마다 제멋대로인 무늬가 흐른다(움직임을 못 찾으면 바로 티가 난다).
    fn noisy(w: usize, h: usize) -> Vec<Vec<u8>> {
        frames(w, h, 0..CLIP, |i, x, y| {
            let second = i >= CUT;
            if x < w / 3 {
                return text(x, y + i * 3 + usize::from(second) * 7_777);
            }
            if (y / (h / 3)) % 2 == usize::from(second) {
                // 장마다 5점씩 옆으로, 장면이 바뀌면 거꾸로.
                let x = x + if second { 512 * 9 - i * 5 } else { i * 5 };
                let (x, y) = (x % 512, (y + i) % 512);
                return (60 + mix(x / 4, y / 4) % 90 + mix(x, y) % 24) as u8;
            }
            let v = ((x + i * 4) / 6 + (y + i * 2) / 5) % 340;
            (40 + if v < 170 { v } else { 339 - v }) as u8
        })
    }

    struct Decoder {
        mft: IMFTransform,
        _rt: Runtime,
    }

    impl Decoder {
        fn new(w: u32, h: u32) -> Result<Self, String> {
            let rt = Runtime::start()?;
            // SAFETY: 형이 있는 COM 호출이다.
            unsafe {
                let mft: IMFTransform =
                    CoCreateInstance(&CMSH264DecoderMFT, None, CLSCTX_INPROC_SERVER)
                        .map_err(|e| err("디코더 만들기", e))?;
                let t = MFCreateMediaType().map_err(|e| err("형식", e))?;
                let _ = t.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video);
                let _ = t.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_H264);
                let _ = t.SetUINT64(&MF_MT_FRAME_SIZE, pair(w, h));
                mft.SetInputType(0, &t, 0)
                    .map_err(|e| err("디코더 입력 형식", e))?;
                let d = Decoder { mft, _rt: rt };
                d.pick_nv12()?;
                Ok(d)
            }
        }

        /// # Safety
        /// 만든 스레드에서만 부른다.
        unsafe fn pick_nv12(&self) -> Result<(), String> {
            for i in 0.. {
                let t = self
                    .mft
                    .GetOutputAvailableType(0, i)
                    .map_err(|e| err("디코더 출력 형식", e))?;
                if t.GetGUID(&MF_MT_SUBTYPE).ok() == Some(MFVideoFormat_NV12) {
                    return self
                        .mft
                        .SetOutputType(0, &t, 0)
                        .map_err(|e| err("디코더 출력 형식 정하기", e));
                }
            }
            Err("NV12가 없어요.".into())
        }

        /// 한 장을 넣고, 나온 장(NV12)마다 `f`를 부른다. B 프레임이 없어 넣은 차례 그대로 나온다. `unit`이 없으면 남은 장을 모두 꺼낸다.
        fn feed(&self, unit: Option<&[u8]>, f: &mut dyn FnMut(&[u8])) -> Result<(), String> {
            // SAFETY: 버퍼는 잠근 동안에만 그 길이 안에서 읽고 쓴다. 나머지는 형이 있는 COM 호출이다.
            unsafe {
                if let Some(data) = unit {
                    let len = data.len() as u32;
                    let buf = MFCreateMemoryBuffer(len).map_err(|e| err("버퍼", e))?;
                    let mut ptr = std::ptr::null_mut();
                    buf.Lock(&mut ptr, None, None)
                        .map_err(|e| err("버퍼 잠금", e))?;
                    std::ptr::copy_nonoverlapping(data.as_ptr(), ptr, data.len());
                    let _ = buf.Unlock();
                    let _ = buf.SetCurrentLength(len);
                    let s = MFCreateSample().map_err(|e| err("장", e))?;
                    s.AddBuffer(&buf).map_err(|e| err("장 채우기", e))?;
                    self.mft
                        .ProcessInput(0, &s, 0)
                        .map_err(|e| err("디코더 넣기", e))?;
                } else {
                    self.mft
                        .ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0)
                        .map_err(|e| err("디코더 비우기", e))?;
                }
                loop {
                    let info = self
                        .mft
                        .GetOutputStreamInfo(0)
                        .map_err(|e| err("디코더 출력 정보", e))?;
                    let s = MFCreateSample().map_err(|e| err("장", e))?;
                    let buf = MFCreateMemoryBuffer(info.cbSize).map_err(|e| err("버퍼", e))?;
                    s.AddBuffer(&buf).map_err(|e| err("장 채우기", e))?;
                    let mut out = [MFT_OUTPUT_DATA_BUFFER {
                        dwStreamID: 0,
                        pSample: ManuallyDrop::new(Some(s)),
                        dwStatus: 0,
                        pEvents: ManuallyDrop::new(None),
                    }];
                    let mut status = 0u32;
                    let r = self.mft.ProcessOutput(0, &mut out, &mut status);
                    let s = ManuallyDrop::take(&mut out[0].pSample);
                    drop(ManuallyDrop::take(&mut out[0].pEvents));
                    match r {
                        Ok(()) => {}
                        Err(e) if e.code() == MF_E_TRANSFORM_NEED_MORE_INPUT => return Ok(()),
                        Err(e) if e.code() == MF_E_TRANSFORM_STREAM_CHANGE => {
                            self.pick_nv12()?;
                            continue;
                        }
                        Err(e) => return Err(err("디코더 꺼내기", e)),
                    }
                    let Some(s) = s else { return Ok(()) };
                    let flat = s
                        .ConvertToContiguousBuffer()
                        .map_err(|e| err("모으기", e))?;
                    let (mut ptr, mut len) = (std::ptr::null_mut(), 0u32);
                    flat.Lock(&mut ptr, None, Some(&mut len))
                        .map_err(|e| err("잠금", e))?;
                    f(std::slice::from_raw_parts(ptr, len as usize));
                    let _ = flat.Unlock();
                }
            }
        }
    }

    /// 밝기만, 세 줄마다 하나씩 견준다.
    fn psnr(a: &[u8], b: &[u8], w: usize, h: usize) -> f64 {
        if b.len() < w * h {
            return 0.0;
        }
        let (mut sum, mut n) = (0u64, 0u64);
        for y in (0..h).step_by(3) {
            let at = y * w..(y + 1) * w;
            for (p, q) in a[at.clone()].iter().zip(&b[at]) {
                sum += u64::from(p.abs_diff(*q)).pow(2);
            }
            n += w as u64;
        }
        10.0 * (255.0f64 * 255.0 * n as f64 / sum.max(1) as f64).log10()
    }

    fn at<T: Copy + PartialOrd>(v: &mut [T], p: usize) -> T {
        v.sort_by(|a, b| a.partial_cmp(b).unwrap());
        v[(v.len() - 1) * p / 100]
    }

    #[derive(Clone, Copy)]
    struct Case {
        /// 인코더에 알리는 장 수와 한 장의 비트.
        fps: u32,
        bits: u32,
        /// 60장/초 화면에서 몇 장마다 하나를 넣나(2 = 30장/초).
        step: usize,
        /// 인코더에 실제 시각을 알린다(예전 방식).
        real_time: bool,
        tune: Tune,
        /// 넣을 장 수와, 키프레임을 부탁할 장(0이면 없음).
        count: usize,
        ask_key: usize,
    }

    fn run(clip: &[Vec<u8>], w: usize, h: usize, name: &str, c: Case) {
        if let Err(e) = measure(clip, w, h, name, c) {
            println!("BENCH {w}x{h} {name}: 재지 못함 - {e}");
        }
    }

    /// 한 장마다의 PSNR을 돌려준다.
    fn measure(
        clip: &[Vec<u8>],
        w: usize,
        h: usize,
        name: &str,
        c: Case,
    ) -> Result<Vec<f64>, String> {
        let mut enc = {
            let (w, h) = (w as u32, h as u32);
            H264Encoder::with_extra(w, h, c.fps, c.bits * c.fps, &c.tune.list())?
        };
        let dec = Decoder::new(w as u32, h as u32)?;
        let (mut ms, mut bits, mut like, mut keys) = (vec![], vec![], vec![], vec![]);
        let (mut empty, mut out, mut shifted) = (0, 0usize, 0);
        let mut look = |d: &[u8]| {
            let n = out * c.step;
            out += 1;
            let same = psnr(&clip[n % clip.len()], d, w, h);
            // 앞뒤 장과 더 닮았으면 짝을 잘못 지은 것이다(측정기 자체의 검사).
            if out % 9 == 5 {
                let near = [n + c.step, n + clip.len() - c.step];
                shifted += u32::from(
                    near.iter()
                        .any(|k| psnr(&clip[k % clip.len()], d, w, h) > same),
                );
            }
            like.push(same);
        };
        for k in 0..c.count {
            let n = k * c.step;
            let key = k == 0 || (c.ask_key > 0 && k == c.ask_key);
            let t = Instant::now();
            let units: Vec<H264Unit> = if c.real_time {
                enc.encode_at(&clip[n % clip.len()], n as i64 * 166_667, key)?
            } else {
                enc.encode(&clip[n % clip.len()], key)?
            };
            ms.push(t.elapsed().as_secs_f64() * 1e3);
            empty += u32::from(units.is_empty());
            for u in units {
                if u.key {
                    keys.push(k);
                }
                bits.push(u.data.len() * 8 / 1000);
                dec.feed(Some(&u.data), &mut look)?;
            }
        }
        dec.feed(None, &mut look)?;
        if like.is_empty() || bits.is_empty() {
            return Err("나온 장이 없어요.".into());
        }
        let avg = bits.iter().sum::<usize>() / bits.len();
        // 오래 돌리면 나빠지는지: 뒤쪽 1/4만 따로.
        let tail = &like[like.len() * 3 / 4..];
        let tail = tail.iter().sum::<f64>() / tail.len() as f64;
        println!(
            "BENCH {w}x{h} {name}: PSNR 평균 {:.1} 나쁜 5% {:.1} 끝 1/4 {tail:.1}dB | 한 장 목표 {}k 평균 {avg}k 가운데 {}k 최대 {}k비트 | {:.1}Mbps | 압축 {:.1}/{:.1}ms | 키 {keys:?} 빈 장 {empty} 나온 장 {}/{} 어긋남 {shifted} | {}",
            like.iter().sum::<f64>() / like.len() as f64,
            at(&mut like.clone(), 5),
            c.bits / 1000,
            at(&mut bits.clone(), 50),
            bits.iter().max().unwrap(),
            avg as f64 * 60.0 / c.step as f64 / 1e3,
            at(&mut ms, 50),
            at(&mut ms, 95),
            like.len(),
            c.count,
            enc.settings(),
        );
        Ok(like)
    }

    /// 화질이 다시 무너지지 않게 지키는 시험(평소 시험에서도 돈다): 작은 화면에 실제로 쓰는 설정으로 압축해, 장면이 바뀐 뒤에도 또렷한지 본다.
    /// 한 점당 비트를 1080p와 같게 줘서 큰 화면에서 무너지던 설정(작은 버퍼)이 여기서도 드러나게 한다.
    #[test]
    fn the_picture_stays_sharp_even_after_a_scene_cut() {
        let (w, h) = (640, 360);
        let clip = natural(w, h, CUT - 10..CUT + 14);
        let c = Case {
            fps: 60,
            bits: 640 * 360 * 15 / 100,
            step: 1,
            real_time: false,
            tune: Tune::default(),
            count: clip.len(),
            ask_key: 0,
        };
        let like = measure(&clip, w, h, "지킴이", c).expect("압축하고 풀기");
        assert_eq!(like.len(), clip.len(), "넣은 만큼 나와야 한다");
        let avg = |v: &[f64]| v.iter().sum::<f64>() / v.len() as f64;
        assert!(avg(&like) > 38.0, "{like:.1?}");
        assert!(
            avg(&like[like.len() - 6..]) > 38.0,
            "장면이 바뀐 뒤: {like:.1?}"
        );
        // 작은 버퍼(세 장)가 얼마나 다른지는 알림으로만 남긴다.
        let mut small = c;
        small.tune.vbv_bytes = Some(c.bits / 8 * 3);
        run(&clip, w, h, "지킴이, 버퍼 3장", small);
    }

    /// 예전(화질이 좋던) 1080p 설정에서 **한 가지씩만** 바꿔 무엇이 그림을 망치는지 가린다.
    #[test]
    #[ignore = "측정용"]
    fn bench_1_one_change_at_a_time() {
        let (w, h) = (1920, 1080);
        let clip = natural(w, h, 0..CLIP);
        let old = Case {
            fps: 30,
            bits: 311_040,
            step: 2,
            real_time: true,
            tune: OLD,
            count: 45,
            ask_key: 0,
        };
        let go = |name: &str, c: Case| run(&clip, w, h, name, c);
        let tuned = |name: &str, f: &dyn Fn(&mut Tune)| {
            let mut c = old;
            f(&mut c.tune);
            go(name, c);
        };
        go("예전 그대로", old);
        go(
            "고른 시각",
            Case {
                real_time: false,
                ..old
            },
        );
        for n in [3u32, 6, 15] {
            let frame = old.bits / 8;
            tuned(&format!("버퍼 {n}장(바이트)"), &|t| {
                t.vbv_bytes = Some(frame * n)
            });
        }
        tuned("버퍼 6장(비트로)", &|t| {
            t.vbv_bytes = Some(old.bits * 6)
        });
        for v in [33, 50, 70, 100] {
            tuned(&format!("고움 {v}"), &|t| t.speed = Some(v));
        }
        for v in [1_800, 108_000, 0] {
            tuned(&format!("키 간격 {v}"), &|t| t.gop = Some(v));
        }
        tuned("최대QP 40", &|t| t.max_qp = Some(40));
        let sixty = Case {
            fps: 60,
            step: 1,
            count: 90,
            tune: Tune::default(),
            ..old
        };
        for (name, bits) in [("16M", 266_667), ("한 장 311k", 311_040), ("24M", 400_000)] {
            go(&format!("60장 {name}"), Case { bits, ..sixty });
        }
        // 바로 앞 판(0960bac)의 설정 전부.
        let before = Tune {
            speed: Some(33),
            max_qp: None,
            vbv_bytes: Some(100_000),
            gop: Some(60 * 3600),
        };
        let bits = 266_667;
        go(
            "앞 판 전부",
            Case {
                bits,
                tune: before,
                ..sixty
            },
        );
    }

    /// 지금 쓰는 설정(고른 시각, 60장이라고 알림)을 두 크기·두 그림에서. 뒤의 비트 셋은 `screen_perf::FrameBits`와 같은 값.
    #[test]
    #[ignore = "측정용"]
    fn bench_2_standard() {
        for (w, h, old, at60, at30, floor) in [
            (1920, 1080, 311_040, 311_040, 414_720, 220_000),
            (2560, 1440, 533_333, 400_000, 533_334, 330_000),
        ] {
            let clip = natural(w, h, 0..CLIP);
            let sixty = Case {
                fps: 60,
                bits: at60,
                step: 1,
                real_time: false,
                tune: Tune::default(),
                count: 90,
                ask_key: 0,
            };
            let thirty = Case {
                bits: at30,
                step: 2,
                count: 45,
                ..sixty
            };
            let before = Case {
                fps: 30,
                bits: old,
                real_time: true,
                tune: OLD,
                ..thirty
            };
            run(&clip, w, h, "예전 30장", before);
            run(&clip, w, h, "지금 60장", sixty);
            run(&clip, w, h, "지금 30장", thirty);
            let bits = floor;
            run(&clip, w, h, "지금 30장 바닥", Case { bits, ..thirty });
            let mut fine = sixty;
            fine.tune.speed = Some(70);
            run(&clip, w, h, "지금 60장 고움 70", fine);
            if h == 1080 {
                // 길게: 200번째에 키프레임을 부탁한다.
                let long = Case {
                    count: 420,
                    ask_key: 200,
                    ..sixty
                };
                run(&clip, w, h, "지금 60장 길게", long);
                let mut often = long;
                often.tune.gop = Some(600);
                run(&clip, w, h, "지금 60장 길게, 키 간격 600", often);
                let clip = noisy(w, h);
                run(&clip, w, h, "어려운 그림, 예전 30장", before);
                run(&clip, w, h, "어려운 그림, 지금 60장", sixty);
                run(&clip, w, h, "어려운 그림, 지금 30장", thirty);
            }
        }
    }

    /// 도중에 바꾼 비트레이트가 정말 먹는가: 70장마다 한 장의 비트를 바꾸고 실제로 나온 크기를 본다.
    #[test]
    #[ignore = "측정용"]
    fn bench_3_live_bitrate() {
        let (w, h) = (1920usize, 1080usize);
        let clip = natural(w, h, 0..CLIP);
        let mut enc = H264Encoder::new(w as u32, h as u32, 60, 414_720 * 60).expect("인코더");
        for want in [414_720u32, 220_000, 100_000, 414_720] {
            enc.set_bitrate(want * 60);
            let mut sizes = vec![];
            // 장면이 바뀌는 큰 장이 섞이지 않게 앞뒤로 오간다.
            for f in clip[..CUT].iter().chain(clip[..CUT].iter().rev()) {
                for u in enc.encode(f, false).expect("압축") {
                    sizes.push(u.data.len() * 8 / 1000);
                }
            }
            let part = |a: usize, b: usize| {
                let p = &sizes[a.min(sizes.len())..b.min(sizes.len())];
                p.iter().sum::<usize>() / p.len().max(1)
            };
            println!(
                "BENCH 도중에 바꾸기: 한 장 목표 {}k → 첫 10장 {}k, 그다음 {}k, 끝 {}k비트 ({})",
                want / 1000,
                part(0, 10),
                part(10, 40),
                part(40, 70),
                enc.settings()
            );
        }
    }
}
