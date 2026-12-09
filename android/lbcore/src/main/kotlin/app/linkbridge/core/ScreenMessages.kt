package app.linkbridge.core

import java.util.UUID

/**
 * 화면 공유·원격 조작 메시지(규격 2.7, 5단계)의 만들기·읽기와 좌표 변환. 화면·네트워크 없이 시험한다.
 * 이 기기가 조종하는 쪽(controller)일 때 쓴다: 시작 요청·입력·종료를 만들고, 수락·영상 조각을 읽는다.
 */
object ScreenMessages {
    const val HEADER_LEN = 25
    const val FLAG_KEY = 1
    const val FLAG_CONFIG = 2

    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    fun newSessionId(): String = UUID.randomUUID().toString()

    /** 시작 요청: 가로 모드 폰이 노트북 화면을 본다(`control`이면 조작도 한다). 코덱은 mjpeg만(첫 버전). */
    fun startRequest(sessionId: String, maxW: Int, maxH: Int, maxFps: Int, control: Boolean): ByteArray = obj(
        "session_id" to Json.Str(sessionId), "max_width" to n(maxW), "max_height" to n(maxH), "max_fps" to n(maxFps),
        "codecs" to Json.Arr(listOf(Json.Str("mjpeg"))), "control" to Json.Bool(control), "orientation" to Json.Str("landscape"),
    ).toBytes()

    fun stop(sessionId: String, reason: String): ByteArray = obj("session_id" to Json.Str(sessionId), "reason" to Json.Str(reason)).toBytes()

    class Accept(val sessionId: String, val accept: Boolean, val reason: String?, val codec: String?, val width: Int, val height: Int, val fps: Int, val controlGranted: Boolean)

    /** 수락/거절 읽기. 모르는 필드는 무시하고, 모양이 틀리면 null. */
    fun parseAccept(body: ByteArray): Accept? = runCatching {
        val o = Json.parseObject(body)
        val sid = (o["session_id"] as? Json.Str)?.v ?: return null
        val ok = (o["accept"] as? Json.Bool)?.v ?: return null
        fun int(k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: 0
        Accept(sid.lowercase(), ok, (o["reason"] as? Json.Str)?.v, (o["codec"] as? Json.Str)?.v, int("width"), int("height"), int("fps"), (o["control_granted"] as? Json.Bool)?.v ?: false)
    }.getOrNull()

    class Stop(val sessionId: String, val reason: String?)

    fun parseStop(body: ByteArray): Stop? = runCatching {
        val o = Json.parseObject(body)
        Stop((o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null, (o["reason"] as? Json.Str)?.v)
    }.getOrNull()

    // ── 입력 이벤트(좌표는 0~10000 정규화) ──
    fun click(x: Int, y: Int, button: Char = 'l') = obj("k" to Json.Str("click"), "x" to n(x), "y" to n(y), "b" to Json.Str(button.toString()))
    fun pointer(action: String, x: Int, y: Int) = obj("k" to Json.Str("ptr"), "a" to Json.Str(action), "x" to n(x), "y" to n(y))
    fun scroll(x: Int, y: Int, dy: Int) = obj("k" to Json.Str("scroll"), "x" to n(x), "y" to n(y), "dx" to n(0), "dy" to n(dy))
    fun key(name: String, mods: List<String> = emptyList()) = obj(
        "k" to Json.Str("key"), "key" to Json.Str(name), "mods" to Json.Arr(mods.map { Json.Str(it) }), "a" to Json.Str("press"),
    )
    fun text(t: String) = obj("k" to Json.Str("text"), "text" to Json.Str(t.take(256)))

    /** 입력 묶음. 한 번에 최대 32개(넘으면 앞의 32개). */
    fun inputEvent(sessionId: String, seq: Long, events: List<Json.Obj>): ByteArray =
        obj("session_id" to Json.Str(sessionId), "seq" to n(seq), "events" to Json.Arr(events.take(32))).toBytes()

    /** 영상 조각(SCREEN_DATA 본문). 짧거나 다른 세션이면 null. */
    class Frame(val seq: Long, val ptsMs: Long, val flags: Int, val data: ByteArray, val dataOffset: Int)

    fun unpackData(body: ByteArray, sessionId: String): Frame? {
        if (body.size < HEADER_LEN) return null
        val sid = uuidFromBytes(body, 0)
        if (!sid.equals(sessionId, ignoreCase = true)) return null
        fun u32(o: Int) = ((body[o].toLong() and 0xFF) shl 24) or ((body[o + 1].toLong() and 0xFF) shl 16) or ((body[o + 2].toLong() and 0xFF) shl 8) or (body[o + 3].toLong() and 0xFF)
        return Frame(u32(16), u32(20), body[24].toInt() and 0xFF, body, HEADER_LEN)
    }

    private fun uuidFromBytes(b: ByteArray, off: Int): String {
        val sb = StringBuilder()
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            sb.append("%02x".format(b[off + i].toInt() and 0xFF))
        }
        return sb.toString()
    }

    /**
     * 뷰 안의 손가락 위치(px)를 영상 기준 0~10000 정규화 좌표로 바꾼다. 영상은 뷰 안에 비율을 지켜 가운데 맞춤(letterbox)으로 그려진다고 본다.
     * 영상 밖(검은 띠)이면 null.
     */
    fun toNormalized(px: Float, py: Float, viewW: Int, viewH: Int, imgW: Int, imgH: Int): Pair<Int, Int>? {
        if (viewW <= 0 || viewH <= 0 || imgW <= 0 || imgH <= 0) return null
        val s = minOf(viewW.toFloat() / imgW, viewH.toFloat() / imgH)
        val dw = imgW * s
        val dh = imgH * s
        val ox = (viewW - dw) / 2f
        val oy = (viewH - dh) / 2f
        val x = (px - ox) / dw
        val y = (py - oy) / dh
        if (x < -0.002f || x > 1.002f || y < -0.002f || y > 1.002f) return null
        return Pair((x * 10_000).toInt().coerceIn(0, 10_000), (y * 10_000).toInt().coerceIn(0, 10_000))
    }
}
