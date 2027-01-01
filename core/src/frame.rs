//! 프레임: 34바이트 헤더, 길이 검사 순서, 인증 전 화이트리스트(규격 1장).

use crate::error::ErrorCode;

pub const MAGIC: [u8; 2] = [0x4C, 0x42];
pub const VERSION: u8 = 1;
pub const HEADER_LEN: usize = 34;
pub const CONTROL_MAX: u32 = 64 * 1024;
pub const DATA_MAX: u32 = 1024 * 1024;
pub const PREAUTH_MAX: u32 = 16 * 1024;
/// FILE_DATA 앞머리(1.5) 크기.
pub const DATA_PRELUDE_LEN: usize = 56;
/// 청크 데이터 최대 = 1 MiB - 56.
pub const MAX_CHUNK_DATA: usize = DATA_MAX as usize - DATA_PRELUDE_LEN;

pub const FLAG_DATA: u8 = 0b001;
pub const FLAG_RESPONSE: u8 = 0b010;
/// 비트2~7은 예약(0). 이전 초안의 "마지막 조각" 비트는 쓰지 않는다(수신 시 무시, 송신 시 0).
const FLAG_MASK: u8 = 0b011;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Channel {
    Control,
    Data,
}

/// 메시지 유형(2.1 표).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u16)]
pub enum MsgType {
    Ping = 0x0001,
    Pong = 0x0002,
    DeviceInfo = 0x0003,
    Error = 0x0004,
    Bye = 0x0005,
    PairRequest = 0x0101,
    PairAccept = 0x0102,
    PairReject = 0x0103,
    PairConfirm = 0x0104,
    Unpair = 0x0105,
    RelayKey = 0x0106,
    PairReveal = 0x0107,
    FileOffer = 0x0201,
    FileAccept = 0x0202,
    FileData = 0x0203,
    ChunkAck = 0x0204,
    TransferComplete = 0x0205,
    TransferCancel = 0x0206,
    TransferPause = 0x0207,
    TransferResume = 0x0208,
    TransferStatus = 0x0209,
    FileEnd = 0x020A,
    ClipboardUpdate = 0x0301,
    PageHandoff = 0x0302,
    PageHandoffAck = 0x0303,
    Notification = 0x0401,
    NotificationDismiss = 0x0402,
    NotificationReply = 0x0403,
    CallState = 0x0410,
    CallAction = 0x0411,
    CallDial = 0x0412,
    SmsListRequest = 0x0420,
    SmsList = 0x0421,
    SmsNew = 0x0422,
    SmsSend = 0x0423,
    SmsSendResult = 0x0424,
    ScreenStartRequest = 0x0501,
    ScreenStartAccept = 0x0502,
    ScreenStop = 0x0503,
    ScreenStatus = 0x0504,
    ScreenData = 0x0505,
    InputEvent = 0x0506,
    /// 화면 영상 한 장의 조각(소리를 보내는 동안, 폰 `features`에 `screen_parts`).
    ScreenPart = 0x0507,
    SettingsSync = 0x0601,
    SettingsSyncResult = 0x0602,
    LayoutListRequest = 0x0603,
    LayoutList = 0x0604,
    LayoutApply = 0x0605,
    LayoutResult = 0x0606,
    LayoutUndo = 0x0607,
    DeviceStatus = 0x0610,
    WebTabsRequest = 0x0701,
    WebTabs = 0x0702,
    WebCmd = 0x0703,
    WebResult = 0x0704,
    QuickSend = 0x0901,
    QuickResult = 0x0902,
    /// 소리 넘겨받기(0x0C01~0x0C05, 직접 연결 전용, features `audio_cast`).
    AudioStartRequest = 0x0C01,
    AudioStartAccept = 0x0C02,
    AudioStop = 0x0C03,
    AudioData = 0x0C04,
    AudioState = 0x0C05,
    VaultStatusRequest = 0x0B01,
    VaultStatus = 0x0B02,
    VaultOffer = 0x0B03,
    VaultWant = 0x0B04,
    VaultData = 0x0B05,
    VaultRestore = 0x0B06,
    VaultRestoreResult = 0x0B07,
    VaultPin = 0x0B08,
    // 제작팀 B(규격 2.20): 노트북 지킴이·상태 기능. 번호 대역 0x0A00~0x0AFF, 모두 직접 연결만.
    GuardCmd = 0x0A01,
    GuardState = 0x0A02,
    WatchCmd = 0x0A11,
    WatchState = 0x0A12,
    PerfCmd = 0x0A21,
    PerfState = 0x0A22,
    PowerCmd = 0x0A31,
    PowerState = 0x0A32,
    RescueData = 0x0A33,
    FocusState = 0x0A41,
    FocusCtl = 0x0A42,
    ApprovalRequest = 0x0A51,
    ApprovalDecision = 0x0A52,
    ApprovalCancel = 0x0A53,
    /// 조건 예약(제작팀 Z): 폰 -> 노트북 추가·목록·삭제, 노트북 -> 폰 목록·발동 알림.
    SchedCmd = 0x0A61,
    SchedState = 0x0A62,
    /// 글과 명령 실행(규격 2.21, 직접 연결만, features `cmd`): 폰 -> 노트북 요청, 노트북 -> 폰 상태·결과.
    CmdReq = 0x0D01,
    CmdState = 0x0D02,
    /// 작업 바통·타임캡슐·동작 녹화(제작팀 D, 규격 2.21): 직접 연결만.
    CapsuleCmd = 0x1101,
    CapsuleState = 0x1102,
    /// 통합 입력(노트북 키보드·마우스로 폰 조종, 규격 2.11): 직접 연결만.
    UniStart = 0x0801,
    UniAccept = 0x0802,
    UniFocus = 0x0803,
    UniState = 0x0804,
    UniBeat = 0x0805,
    UniStop = 0x0806,
    UniClip = 0x0807,
    /// 필요할 때만 켜기(제작팀 N): 노트북 대기 모드 상태·깨우기 정보(0x0E01~0x0E02, 직접 연결 전용, features `standby`).
    StandbyState = 0x0E01,
    StandbyCmd = 0x0E02,
    /// 화면 영상 수신확인(0x0E11, 직접 연결 전용, features `screen_ack`).
    ScreenAck = 0x0E11,
    /// 말로 조작(0x0E21~0x0E22, 직접 연결 전용, features `voice`): 폰 -> 노트북 단계 목록, 노트북 -> 폰 결과.
    VoiceRun = 0x0E21,
    VoiceState = 0x0E22,
    /// 말로 조작: 노트북이 보내는 단추 그림 모음(직접 연결 전용, features `voice_look`).
    VoicePic = 0x0E23,
    /// 말로 조작: 폰이 '소리로 대답'을 껐을 때 노트북에 보일 답 글(직접 연결 전용, features `voice_note`).
    VoiceNote = 0x0E24,
    /// 노트북에서 복사한 글을 폰 클립보드로(노트북 -> 폰, 직접 연결 전용·중계 금지, 폰이 features `clip_push`일 때만). `{"text": "..."}`.
    ClipPush = 0x0E25,
    /// 내 자료 찾기·질문(0x1301~0x1306, 직접 연결 전용, features `find`·`ask_docs`·`snap`).
    FindReq = 0x1301,
    FindRes = 0x1302,
    SnapReq = 0x1303,
    SnapRes = 0x1304,
    BlobReq = 0x1305,
    BlobRes = 0x1306,
    /// 화면 지연 줄이기(0x1501~0x1504, 직접 연결 전용, features `screen_cursor`): 커서 위치·시계 맞춤·장별 시간.
    ScreenCursor = 0x1501,
    ScreenClockPing = 0x1502,
    ScreenClockPong = 0x1503,
    ScreenFrameTiming = 0x1504,
    /// 완성 라운드(0x1401~0x14FF): 큰 파일 전송·밀어 보내기(features `quick_big`), 금고 관리(`vault_admin`), 동작 묶음(`macro_safe`), 잊은 파일 소환(`summon`, 중계 허용).
    BigReq = 0x1401,
    BigRes = 0x1402,
    BigPush = 0x1403,
    VaultAdmin = 0x1411,
    VaultAdminRes = 0x1412,
    MacroCmd = 0x1421,
    MacroState = 0x1422,
    SummonReq = 0x1431,
    SummonRes = 0x1432,
    /// 노트북에서 폰의 최근 사진·영상 보기(직접 연결 전용, 폰 features `media_browse`): 노트북 -> 폰 요청, 폰 -> 노트북 답.
    MediaReq = 0x0E31,
    MediaRes = 0x0E32,
    ExtMessage = 0x0F01,
}

impl MsgType {
    pub fn from_u16(v: u16) -> Option<MsgType> {
        use MsgType::*;
        Some(match v {
            0x0001 => Ping,
            0x0002 => Pong,
            0x0003 => DeviceInfo,
            0x0004 => Error,
            0x0005 => Bye,
            0x0101 => PairRequest,
            0x0102 => PairAccept,
            0x0103 => PairReject,
            0x0104 => PairConfirm,
            0x0105 => Unpair,
            0x0106 => RelayKey,
            0x0107 => PairReveal,
            0x0201 => FileOffer,
            0x0202 => FileAccept,
            0x0203 => FileData,
            0x0204 => ChunkAck,
            0x0205 => TransferComplete,
            0x0206 => TransferCancel,
            0x0207 => TransferPause,
            0x0208 => TransferResume,
            0x0209 => TransferStatus,
            0x020A => FileEnd,
            0x0301 => ClipboardUpdate,
            0x0302 => PageHandoff,
            0x0303 => PageHandoffAck,
            0x0401 => Notification,
            0x0402 => NotificationDismiss,
            0x0403 => NotificationReply,
            0x0410 => CallState,
            0x0411 => CallAction,
            0x0412 => CallDial,
            0x0420 => SmsListRequest,
            0x0421 => SmsList,
            0x0422 => SmsNew,
            0x0423 => SmsSend,
            0x0424 => SmsSendResult,
            0x0501 => ScreenStartRequest,
            0x0502 => ScreenStartAccept,
            0x0503 => ScreenStop,
            0x0504 => ScreenStatus,
            0x0505 => ScreenData,
            0x0506 => InputEvent,
            0x0507 => ScreenPart,
            0x0601 => SettingsSync,
            0x0602 => SettingsSyncResult,
            0x0603 => LayoutListRequest,
            0x0604 => LayoutList,
            0x0605 => LayoutApply,
            0x0606 => LayoutResult,
            0x0607 => LayoutUndo,
            0x0610 => DeviceStatus,
            0x0701 => WebTabsRequest,
            0x0702 => WebTabs,
            0x0703 => WebCmd,
            0x0704 => WebResult,
            0x0901 => QuickSend,
            0x0902 => QuickResult,
            0x0C01 => AudioStartRequest,
            0x0C02 => AudioStartAccept,
            0x0C03 => AudioStop,
            0x0C04 => AudioData,
            0x0C05 => AudioState,
            0x0B01 => VaultStatusRequest,
            0x0B02 => VaultStatus,
            0x0B03 => VaultOffer,
            0x0B04 => VaultWant,
            0x0B05 => VaultData,
            0x0B06 => VaultRestore,
            0x0B07 => VaultRestoreResult,
            0x0B08 => VaultPin,
            0x0A01 => GuardCmd,
            0x0A02 => GuardState,
            0x0A11 => WatchCmd,
            0x0A12 => WatchState,
            0x0A21 => PerfCmd,
            0x0A22 => PerfState,
            0x0A31 => PowerCmd,
            0x0A32 => PowerState,
            0x0A33 => RescueData,
            0x0A41 => FocusState,
            0x0A42 => FocusCtl,
            0x0A51 => ApprovalRequest,
            0x0A52 => ApprovalDecision,
            0x0A53 => ApprovalCancel,
            0x0A61 => SchedCmd,
            0x0A62 => SchedState,
            0x0D01 => CmdReq,
            0x0D02 => CmdState,
            0x1101 => CapsuleCmd,
            0x1102 => CapsuleState,
            0x0801 => UniStart,
            0x0802 => UniAccept,
            0x0803 => UniFocus,
            0x0804 => UniState,
            0x0805 => UniBeat,
            0x0806 => UniStop,
            0x0807 => UniClip,
            0x0E01 => StandbyState,
            0x0E02 => StandbyCmd,
            0x0E11 => ScreenAck,
            0x0E21 => VoiceRun,
            0x0E22 => VoiceState,
            0x0E23 => VoicePic,
            0x0E24 => VoiceNote,
            0x0E25 => ClipPush,
            0x1301 => FindReq,
            0x1302 => FindRes,
            0x1303 => SnapReq,
            0x1304 => SnapRes,
            0x1305 => BlobReq,
            0x1306 => BlobRes,
            0x1501 => ScreenCursor,
            0x1502 => ScreenClockPing,
            0x1503 => ScreenClockPong,
            0x1504 => ScreenFrameTiming,
            0x1401 => BigReq,
            0x1402 => BigRes,
            0x1403 => BigPush,
            0x1411 => VaultAdmin,
            0x1412 => VaultAdminRes,
            0x1421 => MacroCmd,
            0x1422 => MacroState,
            0x1431 => SummonReq,
            0x1432 => SummonRes,
            0x0E31 => MediaReq,
            0x0E32 => MediaRes,
            0x0F01 => ExtMessage,
            _ => return None,
        })
    }

    pub fn as_u16(self) -> u16 {
        self as u16
    }

    /// 2.1 표의 채널 열.
    pub fn channel(self) -> Channel {
        match self {
            MsgType::FileData
            | MsgType::ScreenData
            | MsgType::ScreenPart
            | MsgType::AudioData => Channel::Data,
            _ => Channel::Control,
        }
    }
}

/// 연결의 인증 상태(1.4 표).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnState {
    /// ALPN `lb-pair/1`, 페어링 완료 전.
    PairingPreAuth,
    /// ALPN `lb-pair/1`, 양쪽 PAIR_CONFIRM 검증 완료 후.
    PairingConfirmed,
    /// ALPN `lb/1`, TLS 지문 통과 후 **아직 아무 프레임도 오가지 않은 첫 프레임**.
    /// 호출 측은 첫 프레임을 처리한 뒤 `NormalPreDeviceInfo`로 넘어간다. 이 상태에서만
    /// UNPAIR가 허용된다(4.7: 보류된 UNPAIR 재전달).
    NormalFirstFrame,
    /// ALPN `lb/1`, 첫 프레임 처리 후 DEVICE_INFO 교환 전.
    NormalPreDeviceInfo,
    /// ALPN `lb/1`, DEVICE_INFO 교환 후(협상된 features 검사는 호출 측).
    Authenticated,
}

impl ConnState {
    pub fn is_pre_auth(self) -> bool {
        self != ConnState::Authenticated
    }

    /// 1.4의 화이트리스트. `Authenticated`는 모든 알려진 유형(features는 호출 측이 판단).
    pub fn allows(self, t: MsgType) -> bool {
        use MsgType::*;
        match self {
            ConnState::PairingPreAuth => {
                matches!(
                    t,
                    PairRequest | PairAccept | PairReject | PairReveal | PairConfirm | Error | Bye
                )
            }
            ConnState::PairingConfirmed => matches!(
                t,
                PairRequest
                    | PairAccept
                    | PairReject
                    | PairReveal
                    | PairConfirm
                    | Error
                    | Bye
                    | RelayKey
            ),
            ConnState::NormalFirstFrame => matches!(t, DeviceInfo | Error | Bye | Unpair),
            ConnState::NormalPreDeviceInfo => matches!(t, DeviceInfo | Error | Bye),
            ConnState::Authenticated => true,
        }
    }
}

/// 헤더 flags.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct Flags(pub u8);

impl Flags {
    pub fn control() -> Self {
        Flags(0)
    }
    pub fn data() -> Self {
        Flags(FLAG_DATA)
    }
    pub fn with_response(self) -> Self {
        Flags(self.0 | FLAG_RESPONSE)
    }
    pub fn channel(self) -> Channel {
        if self.0 & FLAG_DATA != 0 {
            Channel::Data
        } else {
            Channel::Control
        }
    }
    pub fn is_response(self) -> bool {
        self.0 & FLAG_RESPONSE != 0
    }
}

/// 고정 헤더 34바이트.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Header {
    pub flags: Flags,
    /// 알 수 없는 유형도 담기 위해 원시 값.
    pub msg_type: u16,
    pub sender_id: [u8; 16],
    pub request_id: u64,
    pub length: u32,
}

/// 프레임 파싱 오류.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameError {
    /// 바이트가 더 필요하다(최소 `needed`바이트를 더). 오류 아님.
    Incomplete {
        needed: usize,
    },
    Protocol(ErrorCode),
}

impl From<ErrorCode> for FrameError {
    fn from(c: ErrorCode) -> Self {
        FrameError::Protocol(c)
    }
}

impl Header {
    /// 34바이트로 직렬화. 예약 flags 비트는 항상 0으로 보낸다(8장 9항).
    pub fn encode(&self) -> [u8; HEADER_LEN] {
        let mut b = [0u8; HEADER_LEN];
        b[0..2].copy_from_slice(&MAGIC);
        b[2] = VERSION;
        b[3] = self.flags.0 & FLAG_MASK;
        b[4..6].copy_from_slice(&self.msg_type.to_be_bytes());
        b[6..22].copy_from_slice(&self.sender_id);
        b[22..30].copy_from_slice(&self.request_id.to_be_bytes());
        b[30..34].copy_from_slice(&self.length.to_be_bytes());
        b
    }

    /// 1.4 단계 1~2: 헤더 읽기, magic, version 확인. magic이 틀리면 34바이트가 다 오기 전에도
    /// (첫 1~2바이트만으로) 즉시 `BadMagic`. 그 밖에 34바이트 미만이면 `Incomplete`.
    /// 예약 flags 비트(비트2~7)는 무시한다.
    pub fn decode(buf: &[u8]) -> Result<Header, FrameError> {
        // magic은 도착한 바이트만으로 즉시 확인한다(34바이트를 기다리지 않음, 슬로우로리스 방어).
        for (i, m) in MAGIC.iter().enumerate() {
            if buf.get(i).is_some_and(|b| b != m) {
                return Err(ErrorCode::BadMagic.into());
            }
        }
        if buf.len() < HEADER_LEN {
            return Err(FrameError::Incomplete {
                needed: HEADER_LEN - buf.len(),
            });
        }
        if buf[2] != VERSION {
            return Err(ErrorCode::VersionUnsupported.into());
        }
        let mut sender_id = [0u8; 16];
        sender_id.copy_from_slice(&buf[6..22]);
        Ok(Header {
            flags: Flags(buf[3] & FLAG_MASK),
            msg_type: u16::from_be_bytes([buf[4], buf[5]]),
            sender_id,
            request_id: u64::from_be_bytes(buf[22..30].try_into().expect("8 bytes")),
            length: u32::from_be_bytes(buf[30..34].try_into().expect("4 bytes")),
        })
    }

    /// 1.4 단계 3~4. 본문을 읽기 **전에** 호출한다.
    ///
    /// * 길이: 채널별 한도와(인증 전이면) 16 KiB 한도 -> `FrameTooLarge`(치명, 본문을 읽지 말 것).
    /// * 인증 전: 화이트리스트 밖이면 `PreAuthType`(치명).
    /// * 인증 후: 모르는 유형이면 `UnknownType`(치명 아님: 길이 검사를 통과했으므로 본문을 읽어
    ///   버리고 연결 유지).
    /// * flags의 채널 비트가 유형의 채널과 다르면 `Malformed`.
    pub fn validate(&self, state: ConnState) -> Result<MsgType, ErrorCode> {
        let ch_max = match self.flags.channel() {
            Channel::Control => CONTROL_MAX,
            Channel::Data => DATA_MAX,
        };
        let max = if state.is_pre_auth() {
            ch_max.min(PREAUTH_MAX)
        } else {
            ch_max
        };
        if self.length > max {
            return Err(ErrorCode::FrameTooLarge);
        }
        let t = MsgType::from_u16(self.msg_type);
        if state.is_pre_auth() {
            match t {
                Some(t) if state.allows(t) => {}
                _ => return Err(ErrorCode::PreAuthType),
            }
        }
        let t = t.ok_or(ErrorCode::UnknownType)?;
        if t.channel() != self.flags.channel() {
            return Err(ErrorCode::Malformed);
        }
        Ok(t)
    }
}

/// 완성된 프레임(본문은 입력 버퍼를 빌려 쓴다).
#[derive(Debug, PartialEq, Eq)]
pub struct Frame<'a> {
    pub header: Header,
    pub msg_type: MsgType,
    pub payload: &'a [u8],
}

/// 버퍼 앞쪽에서 프레임 하나를 파싱한다. 헤더 검사는 본문이 다 도착하기 전에 수행한다
/// (길이 위반이면 본문을 기다리지 않고 바로 오류).
/// 성공하면 `(프레임, 소비한 바이트 수)`.
pub fn parse_frame(buf: &[u8], state: ConnState) -> Result<(Frame<'_>, usize), FrameError> {
    let header = Header::decode(buf)?;
    let msg_type = header.validate(state)?;
    let total = HEADER_LEN + header.length as usize;
    if buf.len() < total {
        return Err(FrameError::Incomplete {
            needed: total - buf.len(),
        });
    }
    Ok((
        Frame {
            header,
            msg_type,
            payload: &buf[HEADER_LEN..total],
        },
        total,
    ))
}

impl MsgType {
    /// 인증 전 연결에서 쓰이는 유형(1.4 표)인지. 이런 프레임은 16 KiB를 넘게 만들지 않는다.
    /// ERROR/BYE는 인증 후에도 쓰이므로 여기에 넣지 않는다(상대의 인증 전 상태를 모르므로
    /// 송신 측은 작게 유지할 책임이 있다).
    pub fn is_preauth_type(self) -> bool {
        use MsgType::*;
        matches!(
            self,
            PairRequest
                | PairAccept
                | PairReject
                | PairReveal
                | PairConfirm
                | Unpair
                | RelayKey
                | DeviceInfo
        )
    }
}

/// 프레임 직렬화. 채널 한도를 넘는 본문은 만들지 않는다(`FrameTooLarge`). 인증 전에 쓰이는
/// 유형(`MsgType::is_preauth_type`)은 인증 전 한도 16 KiB를 넘는 본문도 만들지 않는다.
pub fn encode_frame(
    msg_type: MsgType,
    flags: Flags,
    sender_id: [u8; 16],
    request_id: u64,
    payload: &[u8],
) -> Result<Vec<u8>, ErrorCode> {
    let flags = Flags(
        (flags.0 & !FLAG_DATA)
            | if msg_type.channel() == Channel::Data {
                FLAG_DATA
            } else {
                0
            },
    );
    let mut max = match flags.channel() {
        Channel::Control => CONTROL_MAX,
        Channel::Data => DATA_MAX,
    } as usize;
    if msg_type.is_preauth_type() {
        max = max.min(PREAUTH_MAX as usize);
    }
    if payload.len() > max {
        return Err(ErrorCode::FrameTooLarge);
    }
    let h = Header {
        flags,
        msg_type: msg_type.as_u16(),
        sender_id,
        request_id,
        length: payload.len() as u32,
    };
    let mut v = Vec::with_capacity(HEADER_LEN + payload.len());
    v.extend_from_slice(&h.encode());
    v.extend_from_slice(payload);
    Ok(v)
}

/// FILE_DATA 본문(1.5).
#[derive(Debug, PartialEq, Eq)]
pub struct DataBody<'a> {
    pub transfer_id: [u8; 16],
    pub file_index: u32,
    pub chunk_index: u32,
    pub chunk_sha256: [u8; 32],
    pub data: &'a [u8],
}

impl DataBody<'_> {
    /// 해시가 전부 0이면 "생략"(직접 경로에서만 허용, 5.3).
    pub fn hash_omitted(&self) -> bool {
        self.chunk_sha256 == [0u8; 32]
    }
}

/// 데이터 프레임 본문을 파싱한다. 56바이트 미만이면 `Malformed`, 데이터가 1,048,520 초과면
/// `FrameTooLarge`.
pub fn parse_data_body(body: &[u8]) -> Result<DataBody<'_>, ErrorCode> {
    if body.len() < DATA_PRELUDE_LEN {
        return Err(ErrorCode::Malformed);
    }
    if body.len() - DATA_PRELUDE_LEN > MAX_CHUNK_DATA {
        return Err(ErrorCode::FrameTooLarge);
    }
    Ok(DataBody {
        transfer_id: body[0..16].try_into().expect("16"),
        file_index: u32::from_be_bytes(body[16..20].try_into().expect("4")),
        chunk_index: u32::from_be_bytes(body[20..24].try_into().expect("4")),
        chunk_sha256: body[24..56].try_into().expect("32"),
        data: &body[56..],
    })
}

/// 데이터 프레임 본문 직렬화.
pub fn encode_data_body(
    transfer_id: [u8; 16],
    file_index: u32,
    chunk_index: u32,
    chunk_sha256: [u8; 32],
    data: &[u8],
) -> Result<Vec<u8>, ErrorCode> {
    if data.len() > MAX_CHUNK_DATA {
        return Err(ErrorCode::FrameTooLarge);
    }
    let mut v = Vec::with_capacity(DATA_PRELUDE_LEN + data.len());
    v.extend_from_slice(&transfer_id);
    v.extend_from_slice(&file_index.to_be_bytes());
    v.extend_from_slice(&chunk_index.to_be_bytes());
    v.extend_from_slice(&chunk_sha256);
    v.extend_from_slice(data);
    Ok(v)
}
