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
pub const FLAG_LAST: u8 = 0b100;
const FLAG_MASK: u8 = 0b111;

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
            MsgType::FileData | MsgType::ScreenData => Channel::Data,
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
    /// ALPN `lb/1`, TLS 지문 통과 후 DEVICE_INFO 교환 전.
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
                    PairRequest | PairAccept | PairReject | PairConfirm | Error | Bye
                )
            }
            ConnState::PairingConfirmed => matches!(
                t,
                PairRequest | PairAccept | PairReject | PairConfirm | Error | Bye | RelayKey
            ),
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
    pub fn with_last(self) -> Self {
        Flags(self.0 | FLAG_LAST)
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
    pub fn is_last(self) -> bool {
        self.0 & FLAG_LAST != 0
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

    /// 1.4 단계 1~2: 헤더 34바이트 읽기, magic, version 확인.
    /// 34바이트 미만이면 `Incomplete`. 예약 flags 비트는 무시한다.
    pub fn decode(buf: &[u8]) -> Result<Header, FrameError> {
        if buf.len() < HEADER_LEN {
            return Err(FrameError::Incomplete {
                needed: HEADER_LEN - buf.len(),
            });
        }
        if buf[0..2] != MAGIC {
            return Err(ErrorCode::BadMagic.into());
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

/// 프레임 직렬화. 채널 한도를 넘는 본문은 만들지 않는다(`FrameTooLarge`).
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
    let max = match flags.channel() {
        Channel::Control => CONTROL_MAX,
        Channel::Data => DATA_MAX,
    } as usize;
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
