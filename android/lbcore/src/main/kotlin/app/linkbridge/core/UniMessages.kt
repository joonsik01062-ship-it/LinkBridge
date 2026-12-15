package app.linkbridge.core

/**
 * 통합 입력(노트북 키보드·마우스로 폰 조작, 규격 2.11, 0x0801~0x0807)의 만들기·읽기. 화면·네트워크 없이 시험한다.
 * 이 폰이 **조종당하는 쪽**이다: 노트북이 UNI_START·UNI_FOCUS·INPUT_EVENT·UNI_CLIP 을 보내고, 폰이 UNI_ACCEPT·UNI_STATE·UNI_BEAT·UNI_FOCUS(돌아가기)·UNI_STOP 을 보낸다.
 * 입력 내용(키·글자)은 어디에도 기록하지 않는다.
 */
object UniMessages {
    const val FEATURE = "unified_input"

    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun Json.Obj.str(k: String): String? = (this[k] as? Json.Str)?.v
    private fun Json.Obj.bool(k: String): Boolean? = (this[k] as? Json.Bool)?.v
    private fun Json.Obj.int(k: String): Int? = (this[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt()

    private fun validId(s: String?): String? = s?.takeIf { it.isNotEmpty() && it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c == '-' } }?.lowercase()

    // ── 노트북 → 폰 ──
    class Start(val uniId: String, val peerSide: String, val emergency: String, val clip: Boolean, val hangul: Boolean)

    fun parseStart(body: ByteArray): Start? = runCatching {
        val o = Json.parseObject(body)
        val id = validId(o.str("uni_id")) ?: return null
        val side = ((o["layout"] as? Json.Obj)?.str("peer_side")) ?: return null
        if (side !in SIDES) return null
        val caps = o["caps"] as? Json.Obj
        val ime = (caps?.get("ime") as? Json.Arr)?.items?.any { (it as? Json.Str)?.v == "hangul2" } ?: false
        Start(id, side, (o.str("emergency") ?: "").take(40), caps?.bool("clip") ?: false, ime)
    }.getOrNull()

    class Focus(val uniId: String, val seq: Long, val to: String, val edge: String, val pos: Int, val reason: String)

    fun parseFocus(body: ByteArray): Focus? = runCatching {
        val o = Json.parseObject(body)
        val id = validId(o.str("uni_id")) ?: return null
        val to = o.str("to") ?: return null
        if (to != "peer" && to != "local") return null
        Focus(id, (o["seq"] as? Json.Num)?.text?.toDoubleOrNull()?.toLong() ?: 0, to, o.str("edge") ?: "left", (o.int("pos") ?: 5000).coerceIn(0, 10000), o.str("reason") ?: "")
    }.getOrNull()

    /** 신호(하트비트)·중단에서 세션 번호만 읽는다. */
    fun parseUniId(body: ByteArray): String? = runCatching { validId(Json.parseObject(body).str("uni_id")) }.getOrNull()

    class Stop(val uniId: String, val reason: String)

    fun parseStop(body: ByteArray): Stop? = runCatching {
        val o = Json.parseObject(body)
        Stop(validId(o.str("uni_id")) ?: return null, o.str("reason") ?: "")
    }.getOrNull()

    class Clip(val uniId: String, val text: String)

    /** 노트북이 보낸 공용 클립보드 글자(32 KiB 이하만). */
    fun parseClip(body: ByteArray): Clip? = runCatching {
        val o = Json.parseObject(body)
        val t = o.str("text") ?: return null
        if (o.str("kind") != "text" || t.isEmpty() || t.toByteArray(Charsets.UTF_8).size > 32 * 1024) return null
        Clip(validId(o.str("uni_id")) ?: return null, t)
    }.getOrNull()

    class Input(val sessionId: String, val events: List<Json.Obj>)

    /** INPUT_EVENT 본문(최대 32개). 세션 번호가 없으면 null. */
    fun parseInput(body: ByteArray): Input? = runCatching {
        val o = Json.parseObject(body)
        val sid = validId(o.str("session_id")) ?: return null
        val ev = (o["events"] as? Json.Arr)?.items?.filterIsInstance<Json.Obj>()?.take(32) ?: return null
        Input(sid, ev)
    }.getOrNull()

    // ── 폰 → 노트북 ──
    /** 폰 -> 노트북 공유 클립보드 글자(32 KiB 이하의 비지 않은 글자만, 아니면 null). 앱이 앞에 있을 때 사용자가 단추를 눌러야만 만든다. */
    fun clipOut(uniId: String, text: String): ByteArray? {
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > 32 * 1024) return null
        return obj("uni_id" to Json.Str(uniId), "kind" to Json.Str("text"), "text" to Json.Str(text)).toBytes()
    }

    fun accept(uniId: String, accept: Boolean, reason: String?, width: Int, height: Int, density: Float, rotation: Int, overlayOk: Boolean, clip: Boolean, hangul: Boolean, lang: String): ByteArray {
        val m = linkedMapOf<String, Json>("uni_id" to Json.Str(uniId), "accept" to Json.Bool(accept))
        if (!accept) m["reason"] = Json.Str(reason ?: "denied")
        else {
            m["width"] = n(width); m["height"] = n(height); m["density"] = n(density); m["rotation"] = n(rotation); m["overlay_ok"] = Json.Bool(overlayOk)
            m["caps"] = obj("clip" to Json.Bool(clip), "ime" to Json.Arr(if (hangul) listOf(Json.Str("hangul2")) else emptyList()))
            m["lang"] = Json.Str(lang)
        }
        return Json.Obj(m).toBytes()
    }

    /** 폰이 입력을 노트북으로 돌려보낸다(`to`=local): [edge]는 폰의 노트북 쪽 변, [pos]는 그 변을 따른 위치(0~10000). */
    fun focusLocal(uniId: String, seq: Long, edge: String, pos: Int, reason: String): ByteArray =
        obj("uni_id" to Json.Str(uniId), "seq" to n(seq), "to" to Json.Str("local"), "edge" to Json.Str(edge), "pos" to n(pos.coerceIn(0, 10000)), "reason" to Json.Str(reason)).toBytes()

    fun beat(uniId: String, t: Long, ack: Long): ByteArray = obj("uni_id" to Json.Str(uniId), "t" to n(t), "ack" to n(ack)).toBytes()

    /** 폰 상태. 앱 이름·화면 내용은 보내지 않는다. [screen]: on·off·locked. */
    fun state(uniId: String, lang: String, sensitive: Boolean, rotation: Int, screen: String): ByteArray =
        obj("uni_id" to Json.Str(uniId), "lang" to Json.Str(lang), "sensitive" to Json.Bool(sensitive), "rotation" to n(rotation), "screen" to Json.Str(screen)).toBytes()

    fun stop(uniId: String, reason: String): ByteArray = obj("uni_id" to Json.Str(uniId), "reason" to Json.Str(reason)).toBytes()

    val SIDES = setOf("left", "right", "top", "bottom")

    /** 노트북이 폰을 마주 보는 변(`peer_side`가 right면 폰의 왼쪽 변). */
    fun facingEdge(peerSide: String): String = when (peerSide) {
        "left" -> "right"; "right" -> "left"; "top" -> "bottom"; else -> "top"
    }
}
