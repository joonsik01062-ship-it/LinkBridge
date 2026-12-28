//! H.264 압축(Windows Media Foundation의 마이크로소프트 H.264 인코더 MFT, 동기 방식). 화면 영상에 쓴다(규격 2.7 `codec: h264`).
//! 입력은 NV12(BT.709 제한 범위) 한 장, 출력은 Annex B(시작 코드) 접근 단위 하나. 낮은 지연 모드·B 프레임 없음이라 넣으면 곧바로 한 장이 나온다.
//! 지금은 운영체제에 들어 있는 소프트웨어 인코더만 쓴다(하드웨어 MFT는 비동기 방식이고 확인할 장치가 없어 켜지 않았다).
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

/// 인코더 손잡이. `None`이면 인코더의 처음 값을 그대로 둔다.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Tune {
    /// 0(빠름)~100(고움).
    pub speed: Option<u32>,
    /// 한 장이 뭉개질 수 있는 한도(0~51, 클수록 뭉갬). 넘치게 어려운 장면에서는 비트를 더 쓰고, 넘친 만큼은 보내기 문이 장을 건너뛴다.
    pub max_qp: Option<u32>,
    /// 비트레이트 버퍼(장 수). 장면이 바뀌면 한 장에 이만큼까지 몰아 쓸 수 있다.
    pub vbv_frames: Option<u32>,
}

impl Default for Tune {
    fn default() -> Self {
        Tune {
            // 50이 더 고울 수 있지만 한 박자(16.7ms) 안에 끝나는지 아직 재지 못했다(측정: `bench_video_quality`).
            speed: Some(33),
            max_qp: Some(40),
            // 너무 작으면(전에는 3장) 장면이 바뀔 때 뭉개지고, 너무 크면 한 장이 길을 오래 막는다.
            vbv_frames: Some(6),
        }
    }
}

/// 이 OS에서 H.264 압축이 구현돼 있는가.
pub const H264_SUPPORTED: bool = cfg!(windows);

#[cfg(windows)]
pub use imp::H264Encoder;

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
}

#[cfg(windows)]
mod imp {
    use super::{nal_types, H264Unit, Tune};
    use std::mem::ManuallyDrop;
    use windows::core::{Interface, PCWSTR, VARIANT};
    use windows::Win32::Media::MediaFoundation::*;
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER,
        COINIT_MULTITHREADED,
    };
    use windows::Win32::System::LibraryLoader::LoadLibraryW;

    /// COM·Media Foundation 초기화를 짝 맞춰 푼다(인코더 객체보다 뒤에 버려지도록 마지막 필드로 둔다).
    pub(super) struct Runtime {
        com: bool,
        mf: bool,
    }

    impl Runtime {
        pub(super) fn start() -> Result<Self, String> {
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

    pub struct H264Encoder {
        mft: IMFTransform,
        api: ICodecAPI,
        width: u32,
        height: u32,
        fps: u32,
        out_size: u32,
        frames: u64,
        _rt: Runtime,
    }

    pub(super) fn pair(a: u32, b: u32) -> u64 {
        (u64::from(a) << 32) | u64::from(b)
    }

    pub(super) fn err(what: &str, e: windows::core::Error) -> String {
        format!("H.264 {what} 실패(0x{:08X})", e.code().0 as u32)
    }

    impl H264Encoder {
        /// `width`·`height`는 짝수여야 한다. `bitrate`는 [한 장에 쓸 비트 × `fps`]로 넘긴다([`Self::encode`]의 시각 설명).
        pub fn new(width: u32, height: u32, fps: u32, bitrate: u32) -> Result<Self, String> {
            Self::with_tune(width, height, fps, bitrate, Tune::default())
        }

        pub fn with_tune(
            width: u32,
            height: u32,
            fps: u32,
            bitrate: u32,
            tune: Tune,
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
                let set = |k: &windows::core::GUID, v: VARIANT| {
                    let _ = api.SetValue(k, &v);
                };
                set(&CODECAPI_AVLowLatencyMode, VARIANT::from(true));
                set(
                    &CODECAPI_AVEncCommonRateControlMode,
                    VARIANT::from(eAVEncCommonRateControlMode_CBR.0 as u32),
                );
                set(&CODECAPI_AVEncCommonMeanBitRate, VARIANT::from(bitrate));
                // 버퍼(바이트)는 처음 정한 크기로 둔다: 도중에 비트레이트를 줄여도 장면이 바뀔 때 쓸 여유는 남긴다.
                if let Some(n) = tune.vbv_frames {
                    let bytes = bitrate / 8 / fps * n;
                    set(&CODECAPI_AVEncCommonBufferSize, VARIANT::from(bytes));
                }
                if let Some(v) = tune.speed {
                    set(&CODECAPI_AVEncCommonQualityVsSpeed, VARIANT::from(v));
                }
                if let Some(v) = tune.max_qp {
                    set(&CODECAPI_AVEncVideoMaxQP, VARIANT::from(v));
                }
                set(&CODECAPI_AVEncMPVDefaultBPictureCount, VARIANT::from(0u32));
                // 키프레임은 폰이 달라고 할 때만 만든다(주기적으로 넣으면 그때마다 큰 장이 길을 막아 툭 끊긴다). 사실상 끝없는 간격.
                set(&CODECAPI_AVEncMPVGOPSize, VARIANT::from(fps * 3600));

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
                Ok(H264Encoder {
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
                    continue;
                }
                let types = nal_types(&data);
                let key = types.contains(&5);
                if key && !types.contains(&7) {
                    // 키프레임에 SPS·PPS가 없으면 폰이 중간부터 풀 수 없다: 형식에 있는 것을 앞에 붙인다.
                    if let Some(mut head) = self.sequence_header() {
                        head.append(&mut data);
                        data = head;
                    }
                }
                units.push(H264Unit { data, key });
                if units.len() >= 8 {
                    return Ok(units);
                }
            }
        }

        /// # Safety
        /// 인코더를 만든 스레드에서만 부른다.
        unsafe fn sequence_header(&self) -> Option<Vec<u8>> {
            let t = self.mft.GetOutputCurrentType(0).ok()?;
            let n = t.GetBlobSize(&MF_MT_MPEG_SEQUENCE_HEADER).ok()?;
            let mut v = vec![0u8; n as usize];
            t.GetBlob(&MF_MT_MPEG_SEQUENCE_HEADER, &mut v, None).ok()?;
            Some(v)
        }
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
    use super::imp::{err, pair, Runtime};
    use super::{H264Encoder, H264Unit, Tune};
    use std::mem::ManuallyDrop;
    use std::time::Instant;
    use windows::Win32::Media::MediaFoundation::*;
    use windows::Win32::System::Com::{CoCreateInstance, CLSCTX_INPROC_SERVER};

    /// 60장/초 1초 분량. 이만큼을 되풀이해 넣는다(되풀이하는 곳도 장면 바뀜).
    const CLIP: usize = 60;
    const CUT: usize = 35;

    /// 글자가 굴러가고, 부드러운 색이 흐르고, 잔무늬 상자가 움직이는 화면. `CUT`번째 장에서 장면이 바뀐다.
    fn clip(w: usize, h: usize) -> Vec<Vec<u8>> {
        let mix = |a: usize, b: usize| {
            let v = (a as u32).wrapping_mul(0x9E37_79B1) ^ (b as u32).wrapping_mul(0x85EB_CA77);
            (v ^ (v >> 15)).wrapping_mul(0x2C1B_3C6D) >> 16
        };
        // 어두운 배경의 나뭇잎 같은 잔무늬(4점 덩어리 + 1점 덩어리).
        let tex: Vec<u8> = (0..512 * 512)
            .map(|i| {
                let (x, y) = (i % 512, i / 512);
                (60 + mix(x / 4, y / 4) % 90 + mix(x, y) % 24) as u8
            })
            .collect();
        (0..CLIP)
            .map(|i| {
                let second = i >= CUT;
                let mut f = vec![128u8; w * h * 3 / 2];
                for y in 0..h {
                    let row = &mut f[y * w..(y + 1) * w];
                    for (x, p) in row.iter_mut().enumerate() {
                        *p = if x < w / 3 {
                            // 위로 굴러가는 글자: 8x16 칸마다 점을 뿌린다(장마다 3점).
                            let yy = y + i * 3 + usize::from(second) * 7_777;
                            let ink = yy % 20 < 14
                                && x % 10 < 7
                                && mix(x / 10 * 8 + x % 10 / 2, yy / 20 * 8 + yy % 20 / 2) & 1 == 1;
                            if ink {
                                30
                            } else {
                                225
                            }
                        } else if (y / (h / 3)) % 2 == usize::from(second) {
                            // 옆으로 흐르는 잔무늬(장마다 5점, 장면이 바뀌면 거꾸로).
                            let dx = if second { 512 * 9 - i * 5 } else { i * 5 };
                            tex[(y + i) % 512 * 512 + (x + dx) % 512]
                        } else {
                            let v = (x + i * 4) / 6 + (y + i * 2) / 5;
                            let v = v % 340;
                            (40 + if v < 170 { v } else { 339 - v }) as u8
                        };
                    }
                }
                f
            })
            .collect()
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

        /// 한 장을 넣고, 나온 장마다 (넣을 때의 번호, NV12)로 `f`를 부른다. `unit`이 없으면 남은 장을 모두 꺼낸다.
        fn feed(
            &self,
            unit: Option<(usize, &[u8])>,
            f: &mut dyn FnMut(usize, &[u8]),
        ) -> Result<(), String> {
            // SAFETY: 버퍼는 잠근 동안에만 그 길이 안에서 읽고 쓴다. 나머지는 형이 있는 COM 호출이다.
            unsafe {
                if let Some((n, data)) = unit {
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
                    // 번호를 시각에 실어 보낸다: 디코더가 나온 장에 그대로 붙여 준다.
                    let _ = s.SetSampleTime(n as i64 * 166_667);
                    let _ = s.SetSampleDuration(166_667);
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
                    let n = s.GetSampleTime().map_err(|e| err("시각", e))?;
                    let flat = s
                        .ConvertToContiguousBuffer()
                        .map_err(|e| err("모으기", e))?;
                    let (mut ptr, mut len) = (std::ptr::null_mut(), 0u32);
                    flat.Lock(&mut ptr, None, Some(&mut len))
                        .map_err(|e| err("잠금", e))?;
                    let n = (n as f64 / 166_667.0).round() as usize;
                    f(n, std::slice::from_raw_parts(ptr, len as usize));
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

    struct Case {
        name: &'static str,
        /// 인코더에 알리는 장 수와 한 장의 비트.
        fps: u32,
        bits: u32,
        /// 60장/초 화면에서 몇 장마다 하나를 넣나(2 = 30장/초).
        step: usize,
        /// 인코더에 실제 시각을 알린다(예전 방식).
        real_time: bool,
        tune: Tune,
    }

    fn run(clip: &[Vec<u8>], w: usize, h: usize, c: &Case) -> Result<(), String> {
        let bps = c.bits * c.fps;
        let mut enc = H264Encoder::with_tune(w as u32, h as u32, c.fps, bps, c.tune)?;
        let dec = Decoder::new(w as u32, h as u32)?;
        let (mut ms, mut bits, mut like) = (vec![], vec![], vec![]);
        let mut empty = 0;
        let mut look = |n: usize, d: &[u8]| {
            // 재는 시간을 아끼려고 60장/초는 하나 걸러 본다(장면이 바뀐 바로 뒤도 들어간다).
            if n.is_multiple_of(2) {
                like.push(psnr(&clip[n % CLIP], d, w, h));
            }
        };
        for n in (0..CLIP * 3 / 2).step_by(c.step) {
            let t = Instant::now();
            let units: Vec<H264Unit> = if c.real_time {
                enc.encode_at(&clip[n % CLIP], n as i64 * 166_667, n == 0)?
            } else {
                enc.encode(&clip[n % CLIP], n == 0)?
            };
            ms.push(t.elapsed().as_secs_f64() * 1e3);
            empty += u32::from(units.is_empty());
            for u in units {
                bits.push(u.data.len() * 8);
                dec.feed(Some((n, &u.data)), &mut look)?;
            }
        }
        dec.feed(None, &mut look)?;
        if like.is_empty() || bits.is_empty() {
            return Err("나온 장이 없어요.".into());
        }
        let avg = bits.iter().sum::<usize>() / bits.len();
        println!(
            "BENCH {w}x{h} {}: 한 장 평균 {}k 최대 {}k비트(목표 {}k), 실제 {:.1}Mbps, 압축 가운데 {:.1}ms 느린 5% {:.1}ms, 빈 장 {empty}, PSNR 평균 {:.1} 나쁜 5% {:.1}dB",
            c.name,
            avg / 1000,
            bits.iter().max().unwrap() / 1000,
            c.bits / 1000,
            avg as f64 * 60.0 / c.step as f64 / 1e6,
            at(&mut ms, 50),
            at(&mut ms, 95),
            like.iter().sum::<f64>() / like.len() as f64,
            at(&mut like, 5),
        );
        Ok(())
    }

    #[test]
    #[ignore = "측정용"]
    fn bench_video_quality() {
        let new = Tune::default();
        let before = Tune {
            speed: Some(33),
            max_qp: None,
            vbv_frames: Some(3),
        };
        let first = Tune {
            speed: None,
            max_qp: None,
            vbv_frames: None,
        };
        // (너비, 높이, 옛 30장의 한 장, 60장·30장·바닥의 한 장). 뒤의 셋은 `screen_perf::FrameBits`와 같은 값.
        for (w, h, old, at60, at30, floor) in [
            (1920, 1080, 311_040, 311_040, 414_720, 220_000),
            (2560, 1440, 533_333, 400_000, 533_334, 330_000),
        ] {
            let clip = clip(w, h);
            let case = |name, fps, bits, step, real_time, tune| Case {
                name,
                fps,
                bits,
                step,
                real_time,
                tune,
            };
            let speed = |v| Tune {
                speed: Some(v),
                ..new
            };
            let no_qp = Tune {
                max_qp: None,
                ..new
            };
            for c in [
                case("옛것 30장", 30, old, 2, true, first),
                case("앞것 60장 16M", 60, 266_667, 1, true, before),
                case("앞것 60장 설정에 30장 영상", 60, 266_667, 2, true, before),
                case("앞것 60장 바닥 4M", 60, 66_667, 1, true, before),
                case("지금 60장", 60, at60, 1, false, new),
                case("지금 30장", 60, at30, 2, false, new),
                case("지금 30장 바닥", 60, floor, 2, false, new),
                case("지금 60장 고움50", 60, at60, 1, false, speed(50)),
                case("지금 60장 최대QP 없음", 60, at60, 1, false, no_qp),
            ] {
                if let Err(e) = run(&clip, w, h, &c) {
                    println!("BENCH {w}x{h} {}: 재지 못함 - {e}", c.name);
                }
            }
        }
    }

    /// 도중에 바꾼 비트레이트가 정말 먹는가: 70장마다 한 장의 비트를 바꾸고 실제로 나온 크기를 본다.
    #[test]
    #[ignore = "측정용"]
    fn bench_live_bitrate() {
        let (w, h) = (1920usize, 1080usize);
        let clip = clip(w, h);
        let mut enc = H264Encoder::new(w as u32, h as u32, 60, 414_720 * 60).expect("인코더");
        println!("BENCH 처음 설정: {}", enc.settings());
        for (round, want) in [414_720u32, 220_000, 414_720].into_iter().enumerate() {
            enc.set_bitrate(want * 60);
            let mut sizes = vec![];
            for f in clip[..CUT].iter().chain(&clip[..CUT]) {
                for u in enc.encode(f, false).expect("압축") {
                    sizes.push(u.data.len() * 8);
                }
            }
            // 바꾼 직후 몇 장은 자리를 잡는 중이라 뺀다.
            let tail = &sizes[sizes.len().min(15)..];
            println!(
                "BENCH 도중에 바꾸기 {}: 한 장 목표 {}k → 실제 {}k비트 ({})",
                round + 1,
                want / 1000,
                tail.iter().sum::<usize>() / tail.len().max(1) / 1000,
                enc.settings()
            );
        }
    }
}
