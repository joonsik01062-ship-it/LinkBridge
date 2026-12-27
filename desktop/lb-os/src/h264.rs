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
    pub fn encode(
        &mut self,
        _nv12: &[u8],
        _pts_us: u64,
        _key: bool,
    ) -> Result<Vec<H264Unit>, String> {
        Err("지원하지 않아요.".into())
    }
    pub fn set_bitrate(&mut self, _bps: u32) {}
}

#[cfg(windows)]
mod imp {
    use super::{nal_types, H264Unit};
    use std::mem::ManuallyDrop;
    use windows::core::{Interface, PCWSTR, VARIANT};
    use windows::Win32::Media::MediaFoundation::*;
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER,
        COINIT_MULTITHREADED,
    };
    use windows::Win32::System::LibraryLoader::LoadLibraryW;

    /// COM·Media Foundation 초기화를 짝 맞춰 푼다(인코더 객체보다 뒤에 버려지도록 마지막 필드로 둔다).
    struct Runtime {
        com: bool,
        mf: bool,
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

    /// 비트레이트 버퍼(바이트): 세 장 분량. 작게 잡아야 장면이 바뀔 때 한 장이 터무니없이 커져 뒤 장들을 막지 않는다.
    fn buffer_bytes(bitrate: u32, fps: u32) -> u32 {
        bitrate / 8 / fps.max(1) * 3
    }

    fn pair(a: u32, b: u32) -> u64 {
        (u64::from(a) << 32) | u64::from(b)
    }

    fn err(what: &str, e: windows::core::Error) -> String {
        format!("H.264 {what} 실패(0x{:08X})", e.code().0 as u32)
    }

    impl H264Encoder {
        /// `width`·`height`는 짝수여야 한다.
        pub fn new(width: u32, height: u32, fps: u32, bitrate: u32) -> Result<Self, String> {
            if width < 64
                || height < 64
                || !width.is_multiple_of(2)
                || !height.is_multiple_of(2)
                || fps == 0
            {
                return Err("H.264 화면 크기가 맞지 않아요.".into());
            }
            // SAFETY: windows 크레이트의 형이 있는 COM·MF 호출이다. 실패는 모두 `Err`로 나가고 `Runtime`이 초기화를 되돌린다.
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
                set(
                    &CODECAPI_AVEncCommonBufferSize,
                    VARIANT::from(buffer_bytes(bitrate, fps)),
                );
                // 0(빠름)~100(고움): 한 박자(16.7ms) 안에 끝나는 것이 먼저다.
                set(&CODECAPI_AVEncCommonQualityVsSpeed, VARIANT::from(33u32));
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
                let _ = self.api.SetValue(
                    &CODECAPI_AVEncCommonBufferSize,
                    &VARIANT::from(buffer_bytes(bps, self.fps)),
                );
            }
        }

        /// NV12 한 장(`width * height * 3 / 2` 바이트)을 압축한다. `force_key`면 키프레임(IDR)으로 만든다.
        pub fn encode(
            &mut self,
            nv12: &[u8],
            pts_us: u64,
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
                sample
                    .SetSampleTime(pts_us as i64 * 10)
                    .map_err(|e| err("시각", e))?;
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
            let out = enc.encode(&frame, i * 33_333, i == 10).expect("압축");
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

    /// 측정용: 1080p 영상 같은 움직임을 압축하는 데 한 장에 몇 ms 걸리나(`--ignored --nocapture`).
    #[cfg(windows)]
    #[test]
    #[ignore = "측정용"]
    fn bench_encode_1080p() {
        let (w, h) = (1920usize, 1080usize);
        let mut enc = H264Encoder::new(w as u32, h as u32, 60, 16_000_000).expect("인코더");
        let mut frame = vec![128u8; w * h * 3 / 2];
        let mut t = Vec::new();
        for i in 0..240usize {
            for y in 0..h {
                for x in 0..w {
                    let v = (x + i * 6) ^ (y + i * 2);
                    frame[y * w + x] = ((v >> 2) + ((x * y) >> 9)) as u8;
                }
            }
            let s = std::time::Instant::now();
            let _ = enc.encode(&frame, i as u64 * 16_667, i == 0).expect("압축");
            t.push(s.elapsed().as_micros() as u64);
        }
        t.sort_unstable();
        println!(
            "BENCH H.264 1080p 한 장: 가운데 {:.1}ms 느린 5% {:.1}ms",
            t[120] as f64 / 1000.0,
            t[228] as f64 / 1000.0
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
            out.extend(enc.encode(&frame, i * 33_333, i == 0).expect("압축"));
        }
        assert!(out.first().is_some_and(|u| u.key));
    }
}
