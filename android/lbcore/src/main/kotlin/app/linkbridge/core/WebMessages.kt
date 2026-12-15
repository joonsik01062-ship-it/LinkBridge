package app.linkbridge.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 웹 조작 메시지(규격 2.10, 0x0701~0x0704)의 만들기·읽기와 쉬운 말 변환. 화면·네트워크 없이 시험한다.
 * 폰이 요청(WEB_TABS_REQUEST·WEB_CMD)을 보내고, 노트북이 결과(WEB_TABS·WEB_RESULT)를 돌려준다. 요청과 결과는 `req` 문자열로 짝을 짓는다.
 * 노트북 앱이 한 번 더 검사하지만, 폰도 보내기 전에 같은 한도(글자 500자·주소 2000자)로 막는다.
 */
object WebMessages {
    const val FEATURE = "web"
    const val MAX_TEXT = 500
    const val MAX_URL = 2000
    const val MAX_ELEMENTS = 80

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    /** 요청 번호(영문·숫자·`-`·`_`, 64자 이하). */
    fun newReq(): String = "p${counter.incrementAndGet()}"

    fun tabsRequest(req: String): ByteArray = obj("req" to Json.Str(req)).toBytes()

    /** 모든 명령의 공통 모양. [tabId]는 새 탭(`new_tab`)만 null. */
    fun cmd(req: String, cmd: String, tabId: Long?, args: Json.Obj = obj()): ByteArray {
        val m = linkedMapOf<String, Json>("req" to Json.Str(req), "cmd" to Json.Str(cmd))
        if (tabId != null) m["tab_id"] = n(tabId)
        m["args"] = args
        return Json.Obj(m).toBytes()
    }

    fun snapshot(req: String, tab: Long) = cmd(req, "snapshot", tab)
    fun click(req: String, tab: Long, snap: Long, el: Int) = cmd(req, "click", tab, obj("snap" to n(snap), "el" to n(el)))

    /** 글자 입력. 500자를 넘으면 null(보내지 않는다). */
    fun type(req: String, tab: Long, snap: Long, el: Int, text: String, enter: Boolean, append: Boolean = false): ByteArray? {
        if (text.codePointCount(0, text.length) > MAX_TEXT) return null
        if (text.any { it.isISOControl() && it != '\n' }) return null
        return cmd(req, "type", tab, obj("snap" to n(snap), "el" to n(el), "text" to Json.Str(text), "enter" to Json.Bool(enter), "append" to Json.Bool(append)))
    }

    /** [dir]: up·down·top·bottom. [px]는 1~10000(없으면 화면의 80%). */
    fun scroll(req: String, tab: Long, dir: String, px: Int? = null): ByteArray {
        val a = linkedMapOf<String, Json>("dir" to Json.Str(dir))
        if (px != null) a["px"] = n(px.coerceIn(1, 10_000))
        return cmd(req, "scroll", tab, Json.Obj(a))
    }

    fun reload(req: String, tab: Long) = cmd(req, "reload", tab)
    fun back(req: String, tab: Long) = cmd(req, "back", tab)
    fun forward(req: String, tab: Long) = cmd(req, "forward", tab)
    fun closeTab(req: String, tab: Long) = cmd(req, "close_tab", tab)
    fun screenshot(req: String, tab: Long) = cmd(req, "screenshot", tab)

    /** 앞으로 가져오기. [restore]가 참이면 최소화된 창도 복원한다(기본은 창을 그대로 둔다). */
    fun activate(req: String, tab: Long, restore: Boolean = false) = cmd(req, "activate_tab", tab, obj("restore" to Json.Bool(restore)))

    /** 주소 열기: http·https만. 아니면 null. 스킴이 없으면 `https://`를 붙인다. */
    fun navigate(req: String, tab: Long, input: String): ByteArray? {
        val u = normalizeUrl(input) ?: return null
        return cmd(req, "navigate", tab, obj("url" to Json.Str(u)))
    }

    fun newTab(req: String, input: String?, windowId: Long? = null): ByteArray? {
        val a = linkedMapOf<String, Json>()
        if (!input.isNullOrBlank()) a["url"] = Json.Str(normalizeUrl(input) ?: return null)
        if (windowId != null) a["window_id"] = n(windowId)
        return cmd(req, "new_tab", null, Json.Obj(a))
    }

    /** 사용자가 쓴 주소를 다듬는다. http(s)만, 공백·제어 문자 없음, 2000자 이하. 아니면 null. */
    fun normalizeUrl(input: String): String? {
        val t = input.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() || it.isISOControl() || it == '\\' || it == '"' }) return null
        val lower = t.lowercase()
        val u = when {
            lower.startsWith("http://") || lower.startsWith("https://") -> t
            Regex("^[a-z][a-z0-9+.-]*:").containsMatchIn(lower) && !Regex("^[^/]+:\\d+(/|$)").containsMatchIn(lower) -> return null // javascript:·file: 등
            else -> "https://$t"
        }
        if (u.length > MAX_URL) return null
        val rest = u.substringAfter("://")
        val host = rest.takeWhile { it != '/' && it != '?' && it != '#' }
        if (host.isEmpty() || host.contains('@')) return null
        return u
    }

    // ───────────── 받은 결과 ─────────────

    data class Tab(val id: Long, val windowId: Long, val title: String, val host: String, val path: String, val active: Boolean, val minimized: Boolean)
    data class Element(val n: Int, val role: String, val label: String, val kind: String)
    data class Snapshot(val snap: Long, val title: String, val host: String, val truncated: Boolean, val elements: List<Element>)
    class Shot(val jpeg: ByteArray, val width: Int, val height: Int)

    /** WEB_TABS. [status]가 `ok`일 때만 [tabs]가 의미 있다. [enabled]·[extension]은 노트북의 현재 상태. */
    data class TabsReply(val req: String, val status: String, val message: String?, val enabled: Boolean, val extension: Boolean, val tabs: List<Tab>)

    /** WEB_RESULT. 명령에 따라 [snapshot]·[newTabId]·[shot] 중 하나가 채워질 수 있다. */
    class Result(
        val req: String, val cmd: String, val status: String, val message: String?, val enabled: Boolean, val extension: Boolean,
        val snapshot: Snapshot?, val newTabId: Long?, val shot: Shot?,
    ) {
        val ok get() = status == "ok"
    }

    private fun str(o: Json.Obj, k: String) = (o[k] as? Json.Str)?.v
    private fun bool(o: Json.Obj, k: String, d: Boolean = false) = (o[k] as? Json.Bool)?.v ?: d
    private fun long(o: Json.Obj, k: String) = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toLong()

    fun parseTabs(body: ByteArray): TabsReply? = runCatching {
        val o = Json.parseObject(body)
        val tabs = (o["tabs"] as? Json.Arr)?.items.orEmpty().mapNotNull { j ->
            val t = j as? Json.Obj ?: return@mapNotNull null
            Tab(
                long(t, "id") ?: return@mapNotNull null, long(t, "window_id") ?: 0L, str(t, "title").orEmpty(), str(t, "host").orEmpty(),
                str(t, "path").orEmpty(), bool(t, "active"), bool(t, "minimized"),
            )
        }.take(50)
        TabsReply(str(o, "req") ?: return null, str(o, "status") ?: return null, str(o, "message"), bool(o, "enabled"), bool(o, "extension"), tabs)
    }.getOrNull()

    fun parseResult(body: ByteArray): Result? = runCatching {
        val o = Json.parseObject(body)
        val data = o["data"] as? Json.Obj
        val cmd = str(o, "cmd").orEmpty()
        val snap = if (cmd == "snapshot" && data != null) parseSnapshot(data) else null
        val newTab = if (cmd == "new_tab" && data != null) long(data, "tab_id")?.takeIf { it >= 0 } else null
        val shot = if (cmd == "screenshot" && data != null) parseShot(data) else null
        Result(
            str(o, "req") ?: return null, cmd, str(o, "status") ?: return null, str(o, "message"), bool(o, "enabled"), bool(o, "extension"),
            snap, newTab, shot,
        )
    }.getOrNull()

    private fun parseSnapshot(d: Json.Obj): Snapshot {
        val els = (d["elements"] as? Json.Arr)?.items.orEmpty().mapNotNull { j ->
            val e = j as? Json.Obj ?: return@mapNotNull null
            val num = long(e, "n")?.toInt()?.takeIf { it in 1..MAX_ELEMENTS } ?: return@mapNotNull null
            Element(num, str(e, "role") ?: "other", str(e, "label").orEmpty(), str(e, "kind").orEmpty())
        }.take(MAX_ELEMENTS)
        return Snapshot(long(d, "snap") ?: 0L, str(d, "title").orEmpty(), str(d, "host").orEmpty(), bool(d, "truncated"), els)
    }

    private fun parseShot(d: Json.Obj): Shot? {
        if (str(d, "mime") != "image/jpeg") return null
        val b64 = str(d, "b64")?.takeIf { it.isNotEmpty() && it.length <= 60_000 } ?: return null
        val bytes = runCatching { java.util.Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
        return Shot(bytes, long(d, "w")?.toInt() ?: 0, long(d, "h")?.toInt() ?: 0)
    }

    // ───────────── 쉬운 말 ─────────────

    /** 결과 상태 -> 폰 화면에 보일 한 줄(성공 포함). [message]는 노트북·확장이 보낸 이유(있으면 뒤에 붙인다). */
    fun statusText(status: String, message: String? = null): String {
        val base = when (status) {
            "ok" -> "됐어요."
            "disabled" -> "노트북 앱의 [조종 허용] → 웹 조작 카드에서 [폰이 웹 페이지 조작 허용] 스위치를 켜 주세요."
            "no_extension" -> "노트북 브라우저에 확장(웹 조작·탭 알리미)이 연결돼 있지 않아요. 노트북 앱의 [조종 허용] → 웹 조작 카드의 설치 방법을 따라 하고, 브라우저를 켜 주세요."
            "timeout" -> "노트북 브라우저가 10초 안에 답하지 않았어요. 다시 해 보세요."
            "rate_limited" -> "너무 빨리 눌렀어요. 잠시 뒤에 다시 해 보세요."
            "busy" -> "노트북이 아직 다른 명령을 처리하고 있어요. 잠시 뒤에 다시 해 보세요."
            "invalid" -> "보낼 수 없는 값이에요."
            "too_large" -> "결과가 너무 커서 받지 못했어요."
            "tab_not_found" -> "그 탭이 없어졌어요. 탭 목록을 새로 불러와 주세요."
            "stale" -> "페이지가 바뀌었어요. 요소를 다시 불러와 주세요."
            "loading" -> "페이지가 아직 로딩 중이에요. 잠시 뒤에 다시 해 보세요."
            "blocked" -> "이 페이지는 보호돼 조작할 수 없어요."
            "no_extension_permission" -> "확장에 이 사이트를 조작할 권한이 없어요."
            "unsupported" -> "이 상태에서는 할 수 없어요."
            "error" -> "실패했어요."
            "no_link" -> "노트북과 같은 Wi-Fi로 직접 연결돼 있지 않아요."
            "send_failed" -> "노트북으로 명령을 보내지 못했어요."
            "no_answer" -> "노트북이 답하지 않았어요. 연결을 확인하고 다시 해 보세요."
            else -> "알 수 없는 결과($status)예요."
        }
        val m = message?.trim()?.takeIf { it.isNotEmpty() && status != "ok" && !base.contains(it) }
        return if (m != null && status in DETAIL_STATUSES) "$base ($m)" else base
    }

    /** 이유를 덧붙여 보이는 상태(나머지는 고정 문구가 더 알아보기 쉽다). */
    private val DETAIL_STATUSES = setOf("error", "unsupported", "invalid")

    /** 다시 해 보면 될 만한 실패인가(재시도 버튼을 보인다). */
    fun retryable(status: String): Boolean = status in setOf("timeout", "busy", "loading", "rate_limited", "no_answer", "send_failed", "stale", "no_extension", "tab_not_found")

    /** 명령이 이미 실행됐을 수 있는 실패(응답이 없었음). 누르기·글자 입력·탭 열기/닫기·이동은 자동 재시도하면 두 번 실행될 수 있다. */
    fun maybeExecuted(status: String): Boolean = status == "timeout" || status == "no_answer"

    /** 노트북 상태 한 줄(탭 목록 응답으로 판단). */
    fun connectionText(r: TabsReply?): String = when {
        r == null -> "확인하는 중…"
        !r.enabled -> "노트북에서 [폰이 웹 페이지 조작 허용]이 꺼져 있어요. 노트북 앱 [조종 허용] → 웹 조작 카드에서 켜 주세요."
        !r.extension -> "브라우저 확장이 연결돼 있지 않아요. 노트북 앱 [조종 허용] → 웹 조작 카드의 설치 방법을 따라 하세요."
        else -> "브라우저 확장 연결됨"
    }

    /** 요소 이름 검색(대소문자·앞뒤 공백 무시). 빈 검색어는 전체. */
    fun filter(elements: List<Element>, query: String): List<Element> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return elements
        return elements.filter { it.label.lowercase().contains(q) || roleText(it.role).contains(q) }
    }

    /** 요소 종류를 쉬운 말로. */
    fun roleText(role: String): String = when (role) {
        "button" -> "버튼"; "link" -> "링크"; "input" -> "입력칸"; "textarea" -> "긴 입력칸"; "select" -> "선택 목록"
        "checkbox" -> "체크"; "radio" -> "선택"; "tab" -> "탭 메뉴"; else -> "항목"
    }

    /** 글자를 넣을 수 있는 요소인가. */
    fun isTextField(e: Element): Boolean = e.role == "input" || e.role == "textarea"
}
