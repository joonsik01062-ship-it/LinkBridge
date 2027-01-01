package app.linkbridge.core

import java.nio.ByteBuffer

/** 규격 1장: 34바이트 고정 헤더, 크기 제한, 수신 검사 순서(1.4), 데이터 앞머리(1.5). */
object Frame {
    val MAGIC = byteArrayOf(0x4C, 0x42)
    const val VERSION = 1
    const val HEADER_LEN = 34
    const val CONTROL_MAX = 64 * 1024L
    const val DATA_MAX = 1024 * 1024L
    const val PREAUTH_MAX = 16 * 1024L
    const val DATA_PRELUDE_LEN = 56
    const val MAX_CHUNK_DATA = (DATA_MAX - DATA_PRELUDE_LEN).toInt() // 1,048,520
    const val FLAG_DATA = 0b001
    const val FLAG_RESPONSE = 0b010
    private const val FLAG_MASK = 0b011 // 비트2~7 예약: 보낼 때 0, 받을 때 무시
}

/** 메시지 유형(규격 2.1). */
enum class MsgType(val value: Int, val isData: Boolean = false) {
    PING(0x0001), PONG(0x0002), DEVICE_INFO(0x0003), ERROR(0x0004), BYE(0x0005),
    PAIR_REQUEST(0x0101), PAIR_ACCEPT(0x0102), PAIR_REJECT(0x0103), PAIR_CONFIRM(0x0104),
    UNPAIR(0x0105), RELAY_KEY(0x0106), PAIR_REVEAL(0x0107),
    FILE_OFFER(0x0201), FILE_ACCEPT(0x0202), FILE_DATA(0x0203, true), CHUNK_ACK(0x0204),
    TRANSFER_COMPLETE(0x0205), TRANSFER_CANCEL(0x0206), TRANSFER_PAUSE(0x0207),
    TRANSFER_RESUME(0x0208), TRANSFER_STATUS(0x0209), FILE_END(0x020A),
    CLIPBOARD_UPDATE(0x0301), PAGE_HANDOFF(0x0302), PAGE_HANDOFF_ACK(0x0303),
    NOTIFICATION(0x0401), NOTIFICATION_DISMISS(0x0402), NOTIFICATION_REPLY(0x0403),
    CALL_STATE(0x0410), CALL_ACTION(0x0411), CALL_DIAL(0x0412),
    SMS_LIST_REQUEST(0x0420), SMS_LIST(0x0421), SMS_NEW(0x0422), SMS_SEND(0x0423),
    SMS_SEND_RESULT(0x0424),
    SCREEN_START_REQUEST(0x0501), SCREEN_START_ACCEPT(0x0502), SCREEN_STOP(0x0503),
    SCREEN_STATUS(0x0504), SCREEN_DATA(0x0505, true), INPUT_EVENT(0x0506), SCREEN_PART(0x0507, true),
    // 규격 2.1(초안 4): 설정 동기화·기기 상태. 인증 전에는 어느 상태에서도 허용하지 않는다(ConnState.allows).
    SETTINGS_SYNC(0x0601), SETTINGS_SYNC_RESULT(0x0602), DEVICE_STATUS(0x0610),
    // 규격 2.9: 화면 나누기(창 배치). 0x0601·0x0602는 설정 동기화가 쓰므로 0x0603부터.
    LAYOUT_LIST_REQUEST(0x0603), LAYOUT_LIST(0x0604), LAYOUT_APPLY(0x0605), LAYOUT_RESULT(0x0606), LAYOUT_UNDO(0x0607),
    // 규격 2.20: 제작팀 B(노트북 지킴이·상태), 0x0A00~0x0AFF, 직접 연결만.
    GUARD_CMD(0x0A01), GUARD_STATE(0x0A02), WATCH_CMD(0x0A11), WATCH_STATE(0x0A12), PERF_CMD(0x0A21), PERF_STATE(0x0A22), POWER_CMD(0x0A31), POWER_STATE(0x0A32), RESCUE_DATA(0x0A33), FOCUS_STATE(0x0A41), FOCUS_CTL(0x0A42), APPROVAL_REQUEST(0x0A51), APPROVAL_DECISION(0x0A52), APPROVAL_CANCEL(0x0A53), SCHED_CMD(0x0A61), SCHED_STATE(0x0A62),
    // 규격 2.21: 글과 명령 실행(폰이 친 명령을 노트북이 실행). 0x0D01~0x0D02, 직접 연결만, `features`에 `cmd`.
    CMD_REQ(0x0D01), CMD_STATE(0x0D02),
    // 규격 2.9: 웹 조작(브라우저 확장). 직접 연결에서만, `features`에 `web`.
    WEB_TABS_REQUEST(0x0701), WEB_TABS(0x0702), WEB_CMD(0x0703), WEB_RESULT(0x0704),
    // 규격 2.11: 빠른 전달(글·서명 그림을 노트북으로). 직접 연결에서만, `features`에 `quick_file`·`quick_clip`.
    QUICK_SEND(0x0901), QUICK_RESULT(0x0902),
    // 소리 넘겨받기(노트북 소리 -> 폰, 직접 연결만, features `audio_cast`). AUDIO_DATA는 데이터 채널 프레임이다.
    AUDIO_START_REQUEST(0x0C01), AUDIO_START_ACCEPT(0x0C02), AUDIO_STOP(0x0C03), AUDIO_DATA(0x0C04, true), AUDIO_STATE(0x0C05),
    // 규격 2.11: 과제 안전 금고·실수 되돌리기(폴더 변경 보관). 직접 연결에서만, `features`에 `vault`.
    VAULT_STATUS_REQUEST(0x0B01), VAULT_STATUS(0x0B02), VAULT_OFFER(0x0B03), VAULT_WANT(0x0B04), VAULT_DATA(0x0B05),
    VAULT_RESTORE(0x0B06), VAULT_RESTORE_RESULT(0x0B07), VAULT_PIN(0x0B08),
    // 규격 2.11: 통합 입력(노트북 키보드·마우스로 폰 조종). 직접 연결에서만, `features`에 `unified_input`.
    UNI_START(0x0801), UNI_ACCEPT(0x0802), UNI_FOCUS(0x0803), UNI_STATE(0x0804), UNI_BEAT(0x0805), UNI_STOP(0x0806), UNI_CLIP(0x0807),
    // 필요할 때만 켜기(제작팀 N): 대기 모드 상태·깨우기 정보(직접 연결만, features `standby`), 화면 영상 수신확인(features `screen_ack`).
    STANDBY_STATE(0x0E01), STANDBY_CMD(0x0E02), SCREEN_ACK(0x0E11),
    // 말로 조작: 폰이 해석한 단계 목록과 노트북의 진행 상태. 직접 연결만, `features`에 `voice`.
    VOICE_RUN(0x0E21), VOICE_STATE(0x0E22),
    // 말로 조작: 노트북이 보내는 단추 그림 모음(직접 연결만, `features`에 `voice_look`).
    VOICE_PIC(0x0E23),
    // 말로 조작: '소리로 대답'을 끈 폰이 보내는 답 글(직접 연결만, `features`에 `voice_note`).
    VOICE_NOTE(0x0E24),
    // 노트북에서 복사한 글(노트북 -> 폰, 직접 연결만, 폰 `features`에 `clip_push`).
    CLIP_PUSH(0x0E25),
    // 노트북에서 폰의 최근 사진·영상 보기(직접 연결만, 폰 `features`에 `media_browse`).
    MEDIA_REQ(0x0E31), MEDIA_RES(0x0E32),
    // 규격 2.24: 제작팀 D(작업 바통·타임캡슐·동작 녹화), 0x1101~0x11FF, 직접 연결만, `features`에 `capsule`.
    CAPSULE_CMD(0x1101), CAPSULE_STATE(0x1102),
    // 규격 2.25: 내 자료 찾기·질문·화면 조준(노트북 -> 폰 덩어리 받기 포함). 직접 연결에서만, `features`에 `find`·`ask_docs`·`snap`.
    FIND_REQ(0x1301), FIND_RES(0x1302), SNAP_REQ(0x1303), SNAP_RES(0x1304), BLOB_REQ(0x1305), BLOB_RES(0x1306),
    // 규격 2.40: 화면 지연 줄이기(커서·시계 맞춤·장별 시간). 직접 연결에서만, `features`에 `screen_cursor`.
    SCREEN_CURSOR(0x1501), SCREEN_CLOCK_PING(0x1502), SCREEN_CLOCK_PONG(0x1503), SCREEN_FRAME_TIMING(0x1504),
    // 완성 라운드(규격 2.30~2.35): 큰 파일·금고 관리·동작 묶음·잊은 파일 소환. 소환만 중계 허용.
    BIG_REQ(0x1401), BIG_RES(0x1402), BIG_PUSH(0x1403), VAULT_ADMIN(0x1411), VAULT_ADMIN_RES(0x1412),
    MACRO_CMD(0x1421), MACRO_STATE(0x1422), SUMMON_REQ(0x1431), SUMMON_RES(0x1432),
    EXT_MESSAGE(0x0F01);

    companion object {
        private val byValue = entries.associateBy { it.value }
        fun fromValue(v: Int): MsgType? = byValue[v]
    }
}

/** 연결의 인증 상태(규격 1.4 표). */
enum class ConnState {
    PAIRING_PRE_AUTH, PAIRING_CONFIRMED, NORMAL_FIRST_FRAME, NORMAL_PRE_DEVICE_INFO, AUTHENTICATED;

    val isPreAuth: Boolean get() = this != AUTHENTICATED

    fun allows(t: MsgType): Boolean = when (this) {
        PAIRING_PRE_AUTH -> t in PAIRING_SET
        PAIRING_CONFIRMED -> t in PAIRING_SET || t == MsgType.RELAY_KEY
        NORMAL_FIRST_FRAME -> t == MsgType.DEVICE_INFO || t == MsgType.ERROR || t == MsgType.BYE || t == MsgType.UNPAIR
        NORMAL_PRE_DEVICE_INFO -> t == MsgType.DEVICE_INFO || t == MsgType.ERROR || t == MsgType.BYE
        AUTHENTICATED -> true
    }

    private companion object {
        val PAIRING_SET = setOf(
            MsgType.PAIR_REQUEST, MsgType.PAIR_ACCEPT, MsgType.PAIR_REJECT, MsgType.PAIR_REVEAL,
            MsgType.PAIR_CONFIRM, MsgType.ERROR, MsgType.BYE,
        )
    }
}

/** 프로토콜 오류. [needMore]가 있으면 오류가 아니라 "바이트가 더 필요"다. */
class FrameException(val error: ErrorCode) : Exception(error.name)

/** 바이트가 모자랄 때(오류 아님). */
class IncompleteException(val needed: Int) : Exception("incomplete: $needed")

/** 헤더 파싱 결과. [requestId]는 uint64를 부호 없는 의미로 담은 Long(문자열은 [requestIdString]). */
class Header(
    val flags: Int,
    val msgType: Int,
    val senderId: ByteArray,
    val requestId: Long,
    val length: Long,
) {
    val isData: Boolean get() = (flags and Frame.FLAG_DATA) != 0
    val isResponse: Boolean get() = (flags and Frame.FLAG_RESPONSE) != 0
    val requestIdString: String get() = java.lang.Long.toUnsignedString(requestId)

    fun encode(): ByteArray {
        require(senderId.size == 16) { "sender_id는 16바이트" }
        val b = ByteBuffer.allocate(Frame.HEADER_LEN) // 기본 빅엔디언
        b.put(Frame.MAGIC).put(Frame.VERSION.toByte())
        b.put((flags and 0b011).toByte()) // 예약 비트는 항상 0으로 보낸다(8장 9항)
        b.putShort(msgType.toShort())
        b.put(senderId)
        b.putLong(requestId)
        b.putInt(length.toInt()) // uint32
        return b.array()
    }

    /**
     * 1.4 단계 3~4. 본문을 읽기 전에 호출한다. 실패 시 [FrameException].
     * 길이 검사가 유형 검사보다 먼저다.
     */
    fun validate(state: ConnState): MsgType {
        val chMax = if (isData) Frame.DATA_MAX else Frame.CONTROL_MAX
        val max = if (state.isPreAuth) minOf(chMax, Frame.PREAUTH_MAX) else chMax
        if (length > max) throw FrameException(ErrorCode.ERR_FRAME_TOO_LARGE)
        val t = MsgType.fromValue(msgType)
        if (state.isPreAuth && (t == null || !state.allows(t))) {
            throw FrameException(ErrorCode.ERR_PRE_AUTH_TYPE)
        }
        if (t == null) throw FrameException(ErrorCode.ERR_UNKNOWN_TYPE)
        if (t.isData != isData) throw FrameException(ErrorCode.ERR_MALFORMED)
        return t
    }

    companion object {
        /**
         * 1.4 단계 1~2. magic은 도착한 바이트만으로 즉시 확인한다(34바이트를 기다리지 않음).
         * 모자라면 [IncompleteException], 오류면 [FrameException].
         */
        fun decode(buf: ByteArray): Header {
            for (i in 0 until 2) {
                if (buf.size > i && buf[i] != Frame.MAGIC[i]) throw FrameException(ErrorCode.ERR_BAD_MAGIC)
            }
            if (buf.size < Frame.HEADER_LEN) throw IncompleteException(Frame.HEADER_LEN - buf.size)
            if ((buf[2].toInt() and 0xff) != Frame.VERSION) throw FrameException(ErrorCode.ERR_VERSION_UNSUPPORTED)
            val bb = ByteBuffer.wrap(buf)
            val flags = buf[3].toInt() and 0b011 // 예약 비트 무시
            val type = bb.getShort(4).toInt() and 0xffff
            val sender = buf.copyOfRange(6, 22)
            val rid = bb.getLong(22)
            val len = bb.getInt(30).toLong() and 0xffffffffL
            return Header(flags, type, sender, rid, len)
        }
    }
}

/** 데이터 프레임 본문(1.5). */
class DataBody(
    val transferId: ByteArray,
    val fileIndex: Long,
    val chunkIndex: Long,
    val chunkSha256: ByteArray,
    val data: ByteArray,
) {
    /** 해시가 전부 0이면 "생략"(직접 경로에서만 허용, 5.3). */
    val hashOmitted: Boolean get() = chunkSha256.all { it == 0.toByte() }

    fun encode(): ByteArray {
        require(transferId.size == 16 && chunkSha256.size == 32)
        if (data.size > Frame.MAX_CHUNK_DATA) throw FrameException(ErrorCode.ERR_FRAME_TOO_LARGE)
        val b = ByteBuffer.allocate(Frame.DATA_PRELUDE_LEN + data.size)
        b.put(transferId).putInt(fileIndex.toInt()).putInt(chunkIndex.toInt()).put(chunkSha256).put(data)
        return b.array()
    }

    companion object {
        /** 56바이트 미만이면 ERR_MALFORMED(1004), 본문이 1 MiB 초과면 ERR_FRAME_TOO_LARGE(1003). */
        fun parse(body: ByteArray): DataBody {
            if (body.size < Frame.DATA_PRELUDE_LEN) throw FrameException(ErrorCode.ERR_MALFORMED)
            if (body.size.toLong() > Frame.DATA_MAX) throw FrameException(ErrorCode.ERR_FRAME_TOO_LARGE)
            val bb = ByteBuffer.wrap(body)
            return DataBody(
                transferId = body.copyOfRange(0, 16),
                fileIndex = bb.getInt(16).toLong() and 0xffffffffL,
                chunkIndex = bb.getInt(20).toLong() and 0xffffffffL,
                chunkSha256 = body.copyOfRange(24, 56),
                data = body.copyOfRange(56, body.size),
            )
        }
    }
}
