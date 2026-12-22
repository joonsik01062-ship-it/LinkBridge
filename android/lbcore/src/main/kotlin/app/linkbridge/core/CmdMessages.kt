package app.linkbridge.core

import java.security.SecureRandom

/**
 * 글과 명령 실행(규격 2.21, 0x0D01 CMD_REQ / 0x0D02 CMD_STATE)의 만들기·읽기와 폰 쪽 기록 규칙. 화면·네트워크 없이 시험한다.
 * 같은 Wi-Fi 직접 연결만(중계 금지). 검사 규칙은 노트북과 같다(노트북이 한 번 더 검사한다).
 */
object CmdMessages {
    const val FEATURE = "cmd"
    const val MAX_CHARS = 2000
    const val HISTORY_MAX = 20

    private val rng = SecureRandom()

    /** 요청 번호: `c` + 무작위 16자리 16진수(8~64자 영문·숫자·`_-` 규칙을 만족). 한 번 쓰면 다시 쓰지 않는다. */
    fun newReq(): String {
        val b = ByteArray(8).also { rng.nextBytes(it) }
        return "c" + b.joinToString("") { "%02x".format(it) }
    }

    fun validReq(s: String): Boolean = s.length in 8..64 && s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }

    private fun badChar(c: Char): Boolean =
        c.isISOControl() || c in '\u200B'..'\u200F' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069' || c == '\uFEFF' || c == '\u2028' || c == '\u2029'

    /** 보낼 수 있는 글인가: 한 줄, 1~2000자, 제어문자·방향 조작 문자 없음(탭은 허용). 이유는 [textProblem]. */
    fun textProblem(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return "명령을 입력해 주세요."
        if (t.codePointCount(0, t.length) > MAX_CHARS) return "명령이 너무 길어요(${MAX_CHARS}자까지)."
        if (t.any { it == '\n' || it == '\r' }) return "명령은 한 줄만 보낼 수 있어요."
        if (t.any { it != '\t' && badChar(it) }) return "보이지 않는 제어 글자가 들어 있어요."
        return null
    }

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    /** 자유 명령. 글이 올바르지 않으면 null(보내지 않는다). */
    fun run(req: String, text: String): ByteArray? {
        if (!validReq(req) || textProblem(text) != null) return null
        return obj("req" to Json.Str(req), "kind" to Json.Str("run"), "text" to Json.Str(text.trim())).toBytes()
    }

    val SAFE_ACTIONS = setOf("open_url", "lock", "volume_up", "volume_down", "volume_mute", "registered", "quick")

    /** 안전형 동작(내장 동작·등록 번호). 모르는 동작이거나 인자가 길면 null. */
    fun safe(req: String, action: String, arg: String = ""): ByteArray? {
        if (!validReq(req) || action !in SAFE_ACTIONS || arg.length > MAX_CHARS) return null
        return obj("req" to Json.Str(req), "kind" to Json.Str("safe"), "action" to Json.Str(action), "arg" to Json.Str(arg)).toBytes()
    }

    fun list(req: String): ByteArray? = if (validReq(req)) obj("req" to Json.Str(req), "kind" to Json.Str("list")).toBytes() else null

    fun cancel(req: String, target: String): ByteArray? =
        if (validReq(req) && validReq(target)) obj("req" to Json.Str(req), "kind" to Json.Str("cancel"), "target" to Json.Str(target)).toBytes() else null

    /** 노트북이 돌려준 상태. [status]: list·approval_wait·running·done·cancel_ok·error. */
    data class State(
        val req: String?,
        val status: String,
        val error: String? = null,
        val message: String? = null,
        val exit: Int? = null,
        val out: String = "",
        val truncated: Boolean = false,
        val timedOut: Boolean = false,
        val cancelled: Boolean = false,
        val ms: Long = 0,
        val mode: String? = null,
        val via: String? = null,
        val busy: Boolean = false,
        val danger: Boolean = false,
        val registered: List<Reg> = emptyList(),
        /** 노트북이 정해 둔 빠른 실행 목록(`list` 답). 옛 노트북은 비어 있다. */
        val quick: List<Reg> = emptyList(),
        /** 끝난 결과를 풀어 쓴 설명(종료 코드·시간 초과·찾지 못함 등). 없으면 null. */
        val hint: String? = null,
        /** 창을 띄우고 계속 도는 프로그램이라 끝을 기다리지 않았다. */
        val launched: Boolean = false,
        /** 승인 기다림의 제한 시간(초). */
        val secs: Int = 0,
    ) {
        /** 이 요청이 끝났는가(더 기다릴 상태가 없다). */
        val terminal get() = status == "done" || status == "error" || status == "cancel_ok"
    }

    data class Reg(val id: String, val name: String)

    fun parseState(body: ByteArray): State? = runCatching {
        val o = Json.parseObject(body)
        val status = (o["status"] as? Json.Str)?.v ?: return null
        fun s(k: String) = (o[k] as? Json.Str)?.v
        fun b(k: String) = (o[k] as? Json.Bool)?.v ?: false
        val exit = (o["exit"] as? Json.Num)?.text?.toIntOrNull()
        fun regList(k: String, max: Int) = ((o[k] as? Json.Arr)?.items ?: emptyList()).mapNotNull {
            val r = it as? Json.Obj ?: return@mapNotNull null
            val id = (r["id"] as? Json.Str)?.v ?: return@mapNotNull null
            Reg(id.take(32), ((r["name"] as? Json.Str)?.v ?: id).take(40))
        }.take(max)
        val regs = regList("registered", 20)
        State(
            req = s("req")?.takeIf { validReq(it) },
            status = status, error = s("error"), message = s("message")?.take(300), exit = exit,
            out = (s("out") ?: "").take(9000), truncated = b("truncated"), timedOut = b("timed_out"), cancelled = b("cancelled"),
            ms = (o["ms"] as? Json.Num)?.asU64()?.toLong() ?: 0, mode = s("mode"), via = s("via"), busy = b("busy"), danger = b("danger"), registered = regs,
            quick = regList("quick", 40), hint = s("hint")?.take(400), launched = b("launched"),
            secs = (o["secs"] as? Json.Num)?.text?.toDoubleOrNull()?.toInt() ?: 0,
        )
    }.getOrNull()

    /** 오류 코드를 쉬운 말로. */
    fun errorText(code: String?, msg: String?): String = when (code) {
        "disabled" -> "노트북 앱 [조종 허용] 탭에서 ‘폰이 보낸 명령 실행 허용’ 스위치를 켜 주세요."
        "mode_denied" -> "노트북이 '안전형'이라 자유 명령은 안 돼요. 등록된 동작만 쓸 수 있어요."
        "denied" -> "노트북 또는 폰에서 거절해서 실행하지 않았어요."
        "approval_expired" -> "시간 안에 승인이 오지 않아 실행하지 않았어요."
        "approval_cancelled", "cancelled" -> "승인이 취소돼 실행하지 않았어요."
        "approval_off" -> "노트북에서 '지문으로 승인'을 켜지 않아 폰 승인을 쓸 수 없어요."
        "approval_no_phone" -> "승인을 받을 폰 연결이 없어요."
        "approval_busy", "busy" -> "다른 명령을 처리하는 중이에요. 끝난 뒤에 다시 해 주세요."
        "rate_limited" -> "요청이 너무 잦아요. 잠시 뒤에 다시 해 주세요."
        "replay" -> "이미 보낸 요청이에요."
        "phone_too_long" -> "폰 승인 전용이라 긴 명령은 받지 않아요."
        "elevated" -> "노트북 앱이 관리자 권한이라 실행하지 않았어요."
        "not_found" -> "노트북에 없는 동작이에요."
        "bad_url" -> "열 수 없는 주소예요(http·https만)."
        "unsupported" -> "이 노트북에서는 할 수 없어요."
        "spawn_failed" -> msg ?: "프로그램을 시작하지 못했어요. 이름의 철자를 확인하세요."
        "too_long", "empty", "multi_line", "bad_chars" -> msg ?: "명령을 보낼 수 없어요."
        else -> msg ?: "실행하지 못했어요."
    }

    /** 결과 화면 머리글: 끝난 모양(성공·종료 코드·시간 초과·띄움)을 한 줄로. [hint]가 있으면 그것도 보인다. */
    fun resultHead(exit: Int?, timedOut: Boolean, launched: Boolean): String = when {
        launched -> "프로그램을 띄웠어요"
        timedOut -> "시간이 지나 끝냈어요"
        exit == 0 -> "끝났어요 (종료 코드 0)"
        exit != null -> "오류로 끝났어요 (종료 코드 $exit)"
        else -> "끝났어요 (종료 코드를 알 수 없어요)"
    }

    /** 폰에 남기는 기록 한 줄(명령 글과 한 줄 결과). 출력은 저장하지 않는다. */
    data class Entry(val at: Long, val text: String, val result: String)

    /** 새 기록을 맨 앞에 넣고 같은 명령은 하나로 합쳐 20개만 남긴다. */
    fun addHistory(list: List<Entry>, e: Entry): List<Entry> =
        (listOf(e) + list.filterNot { it.text == e.text }).take(HISTORY_MAX)

    fun historyToJson(list: List<Entry>): String =
        obj("h" to Json.Arr(list.take(HISTORY_MAX).map { obj("at" to Json.num(it.at), "t" to Json.Str(it.text), "r" to Json.Str(it.result)) })).toBytes().toString(Charsets.UTF_8)

    fun historyFromJson(s: String?): List<Entry> = runCatching {
        val a = Json.parseObject((s ?: "{}").toByteArray(Charsets.UTF_8))["h"] as? Json.Arr ?: return emptyList()
        a.items.mapNotNull {
            val o = it as? Json.Obj ?: return@mapNotNull null
            val t = (o["t"] as? Json.Str)?.v ?: return@mapNotNull null
            Entry((o["at"] as? Json.Num)?.asU64()?.toLong() ?: 0, t.take(MAX_CHARS), ((o["r"] as? Json.Str)?.v ?: "").take(120))
        }.take(HISTORY_MAX)
    }.getOrDefault(emptyList())
}
