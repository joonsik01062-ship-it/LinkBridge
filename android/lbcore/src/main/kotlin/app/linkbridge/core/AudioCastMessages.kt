package app.linkbridge.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 소리 넘겨받기(노트북 소리 -> 폰) 메시지의 만들기·읽기와 쉬운 말 변환(0x0C01~0x0C05, features `audio_cast`). 화면·네트워크 없이 시험한다.
 * 소리는 무손실 PCM(48kHz·16비트·스테레오)을 20ms(3840바이트) 조각으로 받는다. 데이터 본문: 세션(u32) + 조각 번호(u32) + PCM (빅엔디언).
 * 직접 연결(같은 Wi-Fi)에서만 오간다.
 */
object AudioCastMessages {
    const val FEATURE = "audio_cast"
    /** 노트북 앱 [조종 허용] 탭의 실제 스위치 이름(`LaptopLabels.AUDIO` 와 같아야 한다; LaptopLabelsTest 가 대조). */
    const val LAPTOP_SWITCH = "폰의 소리 넘겨받기 허용"
    const val RATE = 48_000
    const val CHANNELS = 2
    const val BYTES_PER_FRAME = 4
    const val BYTES_PER_MS = RATE * BYTES_PER_FRAME / 1000 // 192
    const val CHUNK_MS = 20
    const val DATA_HEADER = 8

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    /** 요청 번호(영문·숫자·`-`·`_`, 64자 이하). */
    fun newReq(): String = "a${counter.incrementAndGet()}"

    fun startRequest(req: String, chunkMs: Int = CHUNK_MS): ByteArray =
        obj("v" to n(1), "req" to Json.Str(req), "chunk_ms" to n(chunkMs)).toBytes()

    /** 폰이 재생을 멈췄다/다시 시작했다고 알린다. 멈추면 노트북이 소리를 읽어 와도 보내지 않는다. */
    fun state(session: Long, playing: Boolean, reason: String? = null): ByteArray {
        val m = linkedMapOf<String, Json>("session" to n(session), "playing" to Json.Bool(playing))
        if (reason != null) m["reason"] = Json.Str(reason)
        return Json.Obj(m).toBytes()
    }

    fun stop(session: Long, reason: String): ByteArray = obj("session" to n(session), "reason" to Json.Str(reason)).toBytes()

    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun long(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toLong()

    /** AUDIO_START_ACCEPT. [ok]가 아니면 [status]·[message]가 이유다. */
    data class Accept(val req: String, val ok: Boolean, val status: String, val message: String?, val session: Long, val rate: Int, val channels: Int, val bits: Int, val chunkMs: Int)

    /** 폰이 이해하는 형식(48kHz·2채널·16비트·PCM)만 받는다. 아니면 null. */
    fun parseAccept(body: ByteArray): Accept? = runCatching {
        val o = Json.parseObject(body)
        val ok = (o["ok"] as? Json.Bool)?.v ?: return null
        val a = Accept(
            str(o, "req") ?: return null, ok, str(o, "status") ?: if (ok) "ok" else "error", str(o, "message"),
            long(o, "session") ?: -1L, long(o, "rate")?.toInt() ?: 0, long(o, "channels")?.toInt() ?: 0, long(o, "bits")?.toInt() ?: 0,
            long(o, "chunk_ms")?.toInt() ?: 0,
        )
        if (!ok) return a
        if (a.session !in 0..0xFFFF_FFFFL || a.rate != RATE || a.channels != CHANNELS || a.bits != 16 || str(o, "fmt") != "pcm_s16le") return null
        if (a.chunkMs !in 10..20) return null
        a
    }.getOrNull()

    /** AUDIO_STOP(노트북이 끝냈다). [session]이 없으면 -1. */
    data class Stop(val session: Long, val reason: String)

    fun parseStop(body: ByteArray): Stop? = runCatching {
        val o = Json.parseObject(body)
        Stop(long(o, "session") ?: -1L, str(o, "reason").orEmpty().take(40))
    }.getOrNull()

    /** AUDIO_DATA 본문 하나. [pcm]은 [offset]부터 끝까지가 16비트 스테레오 PCM이다(복사하지 않는다). */
    class Data(val session: Long, val seq: Long, val pcm: ByteArray, val offset: Int) {
        val pcmBytes: Int get() = pcm.size - offset
    }

    /** 앞머리만 있거나 PCM 길이가 4바이트(한 프레임) 배수가 아니면 null. */
    fun unpackData(body: ByteArray): Data? {
        if (body.size <= DATA_HEADER || (body.size - DATA_HEADER) % BYTES_PER_FRAME != 0) return null
        fun u32(i: Int) = ((body[i].toLong() and 0xFF) shl 24) or ((body[i + 1].toLong() and 0xFF) shl 16) or ((body[i + 2].toLong() and 0xFF) shl 8) or (body[i + 3].toLong() and 0xFF)
        return Data(u32(0), u32(4), body, DATA_HEADER)
    }

    /** 시험용: 노트북이 보내는 모양으로 만든다. */
    fun packData(session: Long, seq: Long, pcm: ByteArray): ByteArray {
        val out = ByteArray(DATA_HEADER + pcm.size)
        for (i in 0 until 4) {
            out[i] = (session shr (24 - 8 * i)).toByte()
            out[4 + i] = (seq shr (24 - 8 * i)).toByte()
        }
        System.arraycopy(pcm, 0, out, DATA_HEADER, pcm.size)
        return out
    }

    /** 노트북이 거절한 이유(status)를 쉬운 말로. */
    fun statusText(status: String, message: String?): String = when (status) {
        "disabled" -> "노트북에서 '$LAPTOP_SWITCH'가 꺼져 있어요. 노트북 앱 [조종 허용] 탭에서 켜 주세요."
        "unsupported" -> "이 노트북은 소리 보내기를 지원하지 않아요(지금은 Windows만 돼요)."
        "busy" -> message?.takeIf { it.isNotBlank() } ?: "노트북이 지금 바빠요. 잠시 뒤에 다시 시도해 주세요."
        "no_device" -> "노트북에서 소리를 가져오지 못했어요. ${message.orEmpty()}".trim()
        "invalid" -> "요청이 올바르지 않아요."
        "no_link" -> "같은 Wi-Fi로 직접 연결된 노트북이 없어요."
        "no_answer" -> "노트북이 답하지 않아요. 노트북 앱이 켜져 있는지 확인해 주세요."
        "send_failed" -> "노트북에 요청을 보내지 못했어요."
        else -> message?.takeIf { it.isNotBlank() } ?: "소리를 시작하지 못했어요."
    }

    /** 노트북이 끝낸 이유(AUDIO_STOP.reason)를 쉬운 말로. */
    fun stopText(reason: String): String = when (reason) {
        "disabled" -> "노트북에서 '$LAPTOP_SWITCH'를 꺼서 멈췄어요."
        "user" -> "노트북에서 소리 보내기를 멈췄어요."
        "capture_error" -> "노트북에서 소리를 읽다가 문제가 생겨 멈췄어요."
        else -> "노트북이 소리 보내기를 끝냈어요."
    }
}
