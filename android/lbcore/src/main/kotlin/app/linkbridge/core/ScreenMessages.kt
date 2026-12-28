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

    /** 시작 요청: 가로 모드 폰이 노트북 화면을 본다(`control`이면 조작도 한다). 코덱은 mjpeg, [h264]면 h264를 먼저 원한다고 알린다. */
    fun startRequest(sessionId: String, maxW: Int, maxH: Int, maxFps: Int, control: Boolean, video: Boolean = true, screenAck: Boolean = false, cursor: Boolean = false, perf: Boolean = false, quality: String? = null, h264: Boolean = false): ByteArray = obj(
        "session_id" to Json.Str(sessionId), "max_width" to n(maxW), "max_height" to n(maxH), "max_fps" to n(maxFps),
        "codecs" to Json.Arr(listOfNotNull(if (h264) Json.Str("h264") else null, Json.Str("mjpeg"))), "control" to Json.Bool(control), "orientation" to Json.Str("landscape"),
        "video" to Json.Bool(video),
        *(if (screenAck) arrayOf("screen_ack" to Json.Bool(true)) else emptyArray()), // 수신확인 협상(옛 상대는 모르는 필드를 무시한다)
        *(if (cursor) arrayOf("cursor" to Json.Bool(true)) else emptyArray()), // 커서 따로 받기(규격 2.40)
        *(if (perf) arrayOf("perf" to Json.Bool(true)) else emptyArray()), // 장별 시간 받기(지연 표시줄)
        *(if (quality != null) arrayOf("quality" to Json.Str(quality)) else emptyArray()), // 화질 단계(규격 2.40.3; 옛 노트북은 무시)
    ).toBytes()

    fun stop(sessionId: String, reason: String): ByteArray = obj("session_id" to Json.Str(sessionId), "reason" to Json.Str(reason)).toBytes()

    class Accept(val sessionId: String, val accept: Boolean, val reason: String?, val codec: String?, val width: Int, val height: Int, val fps: Int, val controlGranted: Boolean, val screenAck: Boolean = false, val cursor: Boolean = false, val perf: Boolean = false, val capture: String? = null, val quality: String? = null)

    /** 수락/거절 읽기. 모르는 필드는 무시하고, 모양이 틀리면 null. */
    fun parseAccept(body: ByteArray): Accept? = runCatching {
        val o = Json.parseObject(body)
        val sid = (o["session_id"] as? Json.Str)?.v ?: return null
        val ok = (o["accept"] as? Json.Bool)?.v ?: return null
        fun int(k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: 0
        Accept(sid.lowercase(), ok, (o["reason"] as? Json.Str)?.v, (o["codec"] as? Json.Str)?.v, int("width"), int("height"), int("fps"), (o["control_granted"] as? Json.Bool)?.v ?: false, (o["screen_ack"] as? Json.Bool)?.v ?: false,
            (o["cursor"] as? Json.Bool)?.v ?: false, (o["perf"] as? Json.Bool)?.v ?: false, (o["capture"] as? Json.Str)?.v, (o["quality"] as? Json.Str)?.v)
    }.getOrNull()

    class Stop(val sessionId: String, val reason: String?)

    fun parseStop(body: ByteArray): Stop? = runCatching {
        val o = Json.parseObject(body)
        Stop((o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null, (o["reason"] as? Json.Str)?.v)
    }.getOrNull()

    // ── 입력 이벤트(좌표는 0~10000 정규화) ──
    fun click(x: Int, y: Int, button: Char = 'l') = obj("k" to Json.Str("click"), "x" to n(x), "y" to n(y), "b" to Json.Str(button.toString()))
    fun pointer(action: String, x: Int, y: Int) = obj("k" to Json.Str("ptr"), "a" to Json.Str(action), "x" to n(x), "y" to n(y))
    /** 끌기 끝: 영상 안이면 그 위치에서 놓고, 영상 밖([at]이 null)이면 위치 없이 왼쪽 버튼을 놓는다. */
    fun dragEnd(at: Pair<Int, Int>?) = if (at != null) pointer("up", at.first, at.second) else btn('l', "up")
    fun scroll(x: Int, y: Int, dy: Int, dx: Int = 0) = obj("k" to Json.Str("scroll"), "x" to n(x), "y" to n(y), "dx" to n(dx), "dy" to n(dy))
    /** 끌기 첫 이동에서 "길게 누른 뒤 끌기"로 시작하라는 표시(통합 입력). */
    fun pointerHold(x: Int, y: Int) = obj("k" to Json.Str("ptr"), "a" to Json.Str("move"), "x" to n(x), "y" to n(y), "hold" to Json.Bool(true))
    /** 옛 노트북은 상대 이동 한 이벤트를 한 축 이만큼에서 자른다(한 묶음 합계는 600까지 받는다). */
    const val REL_EVENT_MAX = 300

    /** 빠른 이동을 [REL_EVENT_MAX] 이하 조각으로 나눈다: 노트북이 다시 더하므로 잘려 사라지지 않는다. */
    fun relParts(dx: Int, dy: Int): List<Json.Obj> {
        val k = maxOf(1, (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) + REL_EVENT_MAX - 1) / REL_EVENT_MAX)
        return (1..k).map { i -> rel(dx * i / k - dx * (i - 1) / k, dy * i / k - dy * (i - 1) / k) }
    }

    /** 커서를 움직이거나 누르는 조작인가(글자·키는 아니다). */
    fun isPointing(e: Json.Obj): Boolean = (e["k"] as? Json.Str)?.v in setOf("ptr", "rel", "btn", "click", "scroll", "center")

    /** 핸드폰 마우스: 지금 커서에서 (dx, dy) 픽셀만큼 상대 이동. */
    fun rel(dx: Int, dy: Int) = obj("k" to Json.Str("rel"), "dx" to n(dx.coerceIn(-1000, 1000)), "dy" to n(dy.coerceIn(-1000, 1000)))
    /** 위치 없는 버튼: [action]은 down·up·click. */
    fun btn(button: Char, action: String) = obj("k" to Json.Str("btn"), "b" to Json.Str(button.toString()), "a" to Json.Str(action))
    /** 위치 없는 휠(위로 = 양수). */
    fun wheel(dy: Int) = obj("k" to Json.Str("scroll"), "dx" to n(0), "dy" to n(dy))
    /** 확대(+1)·축소(-1) 한 칸 = Ctrl+휠. 커서 아래 창이 받는다(노트북과 같은 규약). */
    fun zoomWheel(dir: Int) = obj("k" to Json.Str("scroll"), "dx" to n(0), "dy" to n(if (dir > 0) 1 else -1), "mods" to Json.Arr(listOf(Json.Str("ctrl"))))
    fun key(name: String, mods: List<String> = emptyList()) = obj(
        "k" to Json.Str("key"), "key" to Json.Str(name), "mods" to Json.Arr(mods.map { Json.Str(it) }), "a" to Json.Str("press"),
    )
    fun text(t: String) = obj("k" to Json.Str("text"), "text" to Json.Str(t.take(256)))

    /** 폰 [가운데] 버튼: 노트북이 눌린 버튼을 놓고 커서를 주 모니터 가운데로 옮긴다(포인터 상태 초기화). */
    fun center() = obj("k" to Json.Str("center"))

    /**
     * 입력 묶음. 한 번에 최대 32개(넘으면 앞의 32개). [tsMs]는 보내는 순간 폰의 단조 시계(ms, 0 이상): 노트북이 이것으로 늦게 도착한
     * 이동을 알아채 버린다(모르는 노트북은 무시한다). 음수면 싣지 않는다.
     */
    fun inputEvent(sessionId: String, seq: Long, events: List<Json.Obj>, tsMs: Long = -1): ByteArray = obj(
        "session_id" to Json.Str(sessionId), "seq" to n(seq), "events" to Json.Arr(events.take(32)),
        *(if (tsMs >= 0) arrayOf("ts" to n(tsMs)) else emptyArray()),
    ).toBytes()

    /** 영상 조각이 H.264(Annex B 시작 코드)인가. JPEG는 `FF D8`로 시작하므로 장마다 가릴 수 있다(노트북이 중간에 JPEG로 바꿔도 된다). */
    fun isH264(data: ByteArray, off: Int): Boolean =
        data.size - off > 4 && data[off].toInt() == 0 && data[off + 1].toInt() == 0 &&
            (data[off + 2].toInt() == 1 || (data[off + 2].toInt() == 0 && data[off + 3].toInt() == 1))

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
        val sb = StringBuilder(36) // 장마다 불리므로 String.format 을 쓰지 않는다
        for (i in 0 until 16) {
            if (i == 4 || i == 6 || i == 8 || i == 10) sb.append('-')
            val v = b[off + i].toInt() and 0xFF
            sb.append("0123456789abcdef"[v shr 4]).append("0123456789abcdef"[v and 15])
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

    // ───────── 이 기기가 보여 주는 쪽(source)일 때(노트북이 폰 화면을 본다) ─────────
    class StartRequest(val sessionId: String, val maxW: Int, val maxH: Int, val maxFps: Int, val control: Boolean, val screenAck: Boolean = false)

    fun parseStartRequest(body: ByteArray): StartRequest? = runCatching {
        val o = Json.parseObject(body)
        fun int(k: String, d: Int) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: d
        StartRequest(
            (o["session_id"] as? Json.Str)?.v?.lowercase()?.takeIf { it.length == 36 } ?: return null,
            int("max_width", 1920).coerceIn(160, 4096), int("max_height", 1080).coerceIn(90, 4096), int("max_fps", 20).coerceIn(1, 60),
            (o["control"] as? Json.Bool)?.v ?: false,
            (o["screen_ack"] as? Json.Bool)?.v ?: false,
        )
    }.getOrNull()

    fun reject(sessionId: String, reason: String): ByteArray =
        obj("session_id" to Json.Str(sessionId), "accept" to Json.Bool(false), "reason" to Json.Str(reason)).toBytes()

    fun accept(sessionId: String, w: Int, h: Int, fps: Int, control: Boolean, screenAck: Boolean = false): ByteArray = obj(
        "session_id" to Json.Str(sessionId), "accept" to Json.Bool(true), "codec" to Json.Str("mjpeg"),
        "width" to n(w), "height" to n(h), "fps" to n(fps), "control_granted" to Json.Bool(control), "source_os" to Json.Str("android"), "monitor" to n(1),
        *(if (screenAck) arrayOf("screen_ack" to Json.Bool(true)) else emptyArray()),
    ).toBytes()

    class Input(val sessionId: String, val events: List<Json.Obj>)

    /** 입력 묶음 읽기(한 번에 최대 32개). 모양이 틀리면 null. */
    fun parseInput(body: ByteArray): Input? = runCatching {
        val o = Json.parseObject(body)
        Input(
            (o["session_id"] as? Json.Str)?.v?.lowercase() ?: return null,
            ((o["events"] as? Json.Arr)?.items ?: return null).filterIsInstance<Json.Obj>().take(32),
        )
    }.getOrNull()

    /** 화면 크기를 한도 안으로 줄인다(비율 유지, 확대 없음, 짝수). 세로 폰은 긴 변을 큰 한도에, 짧은 변을 작은 한도에 맞춘다. */
    fun fitSize(w: Int, h: Int, maxW: Int, maxH: Int): Pair<Int, Int> {
        val longLimit = maxOf(maxW, maxH); val shortLimit = minOf(maxW, maxH)
        val long = maxOf(w, h); val short = minOf(w, h)
        val s = minOf(1.0, longLimit.toDouble() / long, shortLimit.toDouble() / short)
        fun ev(v: Double) = maxOf(2, (v.toInt() / 2) * 2)
        return ev(w * s) to ev(h * s)
    }

    /** SCREEN_DATA 본문(세션 16바이트 + 번호 + 시각 + 플래그 + JPEG). 본문이 1MiB를 넘으면 null. */
    fun packData(sessionId: String, seq: Long, ptsMs: Long, flags: Int, jpeg: ByteArray, len: Int = jpeg.size): ByteArray? {
        if (HEADER_LEN + len > 1_048_576) return null
        val out = ByteArray(HEADER_LEN + len)
        val hex = sessionId.replace("-", "")
        if (hex.length != 32) return null
        for (i in 0 until 16) out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        fun put(o: Int, v: Long) { out[o] = (v shr 24).toByte(); out[o + 1] = (v shr 16).toByte(); out[o + 2] = (v shr 8).toByte(); out[o + 3] = v.toByte() }
        put(16, seq and 0xFFFFFFFFL); put(20, ptsMs and 0xFFFFFFFFL); out[24] = flags.toByte()
        System.arraycopy(jpeg, 0, out, HEADER_LEN, len)
        return out
    }
}
