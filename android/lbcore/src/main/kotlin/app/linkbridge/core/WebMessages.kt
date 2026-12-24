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
    const val MAX_TABS = 80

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

    /** 확장 없이 노트북의 앞 브라우저 주소(없으면 클립보드 글)를 달라고 한다. 노트북이 [FEATURE_PULL] 을 알릴 때만. */
    fun pullUrl(req: String) = cmd(req, "pull_url", null)

    class Pull(val url: String?, val title: String, val text: String?)

    const val FEATURE_PULL = "web_pull"

    /** 노트북이 준 값도 다시 검사한다: 주소는 http/https·길이 제한, 글은 4000자. */
    internal fun parsePull(d: Json.Obj): Pull? {
        val url = (d["url"] as? Json.Str)?.v?.takeIf { (it.startsWith("https://") || it.startsWith("http://")) && it.length <= 2048 && it.none { c -> c.isWhitespace() || c.isISOControl() } }
        val text = (d["text"] as? Json.Str)?.v?.takeIf { it.isNotBlank() && it.length <= 2 * QuickMessages.MAX_TEXT }
        if (url == null && text == null) return null
        return Pull(url, (d["title"] as? Json.Str)?.v.orEmpty().take(80), text)
    }

    fun snapshot(req: String, tab: Long) = cmd(req, "snapshot", tab)

    /** 요소 누르기. [trusted]가 참이면 브라우저가 만든 진짜 마우스 클릭으로 누른다(확장은 노트북에서 '진짜 클릭 허용'을 켠 경우만). */
    fun click(req: String, tab: Long, snap: Long, el: Int, trusted: Boolean = false): ByteArray {
        val a = linkedMapOf<String, Json>("snap" to n(snap), "el" to n(el))
        if (trusted) a["trusted"] = Json.Bool(true)
        return cmd(req, "click", tab, Json.Obj(a))
    }

    /** 노트북의 "전용 창"(앱이 따로 띄우는 브라우저)에서 주소를 연다. 주소가 없으면 빈 탭. 주소가 올바르지 않으면 null. */
    fun openDedicated(req: String, input: String?): ByteArray? {
        val a = linkedMapOf<String, Json>()
        if (!input.isNullOrBlank()) a["url"] = Json.Str(normalizeUrl(input) ?: return null)
        return cmd(req, "open_dedicated", null, Json.Obj(a))
    }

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

    /**
     * [browser]는 `edge`·`chrome`…·`dedicated`(전용 창), [browserName]은 화면에 보일 이름("Edge", "Edge 2", "전용 창 (Edge)"), [backend]는 `ext`(확장)·`cdp`(전용 창).
     * 옛 노트북 앱은 이 셋을 보내지 않는다(빈 값·`ext`).
     */
    data class Tab(
        val id: Long, val windowId: Long, val title: String, val host: String, val path: String, val active: Boolean, val minimized: Boolean,
        val browser: String = "", val browserName: String = "", val backend: String = "ext",
    )
    data class Element(val n: Int, val role: String, val label: String, val kind: String)
    data class Snapshot(val snap: Long, val title: String, val host: String, val truncated: Boolean, val elements: List<Element>)
    class Shot(val jpeg: ByteArray, val width: Int, val height: Int)

    /** 연결된 확장(브라우저·프로필) 한 개. */
    data class ExtBrowser(val browser: String, val name: String, val connected: Boolean)

    /** 노트북이 알려 주는 길별 상태. [cdp]: `off`·`stopped`·`running`·`no_browser`·`failed`. */
    data class Backends(val ext: List<ExtBrowser>, val cdp: String, val cdpAllowed: Boolean) {
        val extConnected get() = ext.count { it.connected }
    }

    /**
     * WEB_TABS. [status]가 `ok`일 때만 [tabs]가 의미 있다. [enabled]·[extension]은 노트북의 현재 상태.
     * [why]는 노트북이 가려낸 이유 코드(없으면 빈 문자열), [dedicated]는 전용 창이 열려 있는가, [backends]는 길별 상태(옛 노트북은 null).
     */
    data class TabsReply(
        val req: String, val status: String, val message: String?, val enabled: Boolean, val extension: Boolean, val tabs: List<Tab>,
        val why: String = "", val dedicated: Boolean = false, val backends: Backends? = null,
        /** 전용 창을 못 열었거나 여는 중일 때 노트북이 알려 주는 구체적 이유·진행 안내(옛 노트북은 빈 문자열). */
        val whyDetail: String = "",
        /** 전용 창이 떠 있을 때의 방식: `normal`(창 있음)·`headless`(창 없는 모드), 모르면 빈 문자열. */
        val dedicatedMode: String = "",
    )

    /** WEB_RESULT. 명령에 따라 [snapshot]·[newTabId]·[shot] 중 하나가 채워질 수 있다. */
    class Result(
        val req: String, val cmd: String, val status: String, val message: String?, val enabled: Boolean, val extension: Boolean,
        val snapshot: Snapshot?, val newTabId: Long?, val shot: Shot?,
        val why: String = "", val dedicated: Boolean = false,
        val whyDetail: String = "", val dedicatedMode: String = "",
        /** [pullUrl] 의 답: 노트북 브라우저의 주소 또는 (브라우저가 없을 때) 클립보드 글. */
        val pull: Pull? = null,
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
                str(t, "browser").orEmpty(), str(t, "browser_name").orEmpty(), if (str(t, "backend") == "cdp") "cdp" else "ext",
            )
        }.take(MAX_TABS)
        TabsReply(
            str(o, "req") ?: return null, str(o, "status") ?: return null, str(o, "message"), bool(o, "enabled"), bool(o, "extension"), tabs,
            str(o, "why").orEmpty(), bool(o, "dedicated"), parseBackends(o["backends"] as? Json.Obj),
            detailWithStep(str(o, "why"), str(o, "why_detail"), str(o, "why_step")), str(o, "dedicated_mode").orEmpty().take(16),
        )
    }.getOrNull()

    private fun parseBackends(b: Json.Obj?): Backends? {
        b ?: return null
        val ext = (b["ext"] as? Json.Arr)?.items.orEmpty().mapNotNull { j ->
            val e = j as? Json.Obj ?: return@mapNotNull null
            ExtBrowser(str(e, "browser").orEmpty(), str(e, "name").orEmpty(), bool(e, "connected"))
        }
        return Backends(ext, str(b, "cdp") ?: "off", bool(b, "cdp_allowed"))
    }

    fun parseResult(body: ByteArray): Result? = runCatching {
        val o = Json.parseObject(body)
        val data = o["data"] as? Json.Obj
        val cmd = str(o, "cmd").orEmpty()
        val snap = if (cmd == "snapshot" && data != null) parseSnapshot(data) else null
        val newTab = if ((cmd == "new_tab" || cmd == "open_dedicated") && data != null) long(data, "tab_id")?.takeIf { it >= 0 } else null
        val shot = if (cmd == "screenshot" && data != null) parseShot(data) else null
        Result(
            str(o, "req") ?: return null, cmd, str(o, "status") ?: return null, str(o, "message"), bool(o, "enabled"), bool(o, "extension"),
            snap, newTab, shot, str(o, "why").orEmpty(), bool(o, "dedicated"),
            detailWithStep(str(o, "why"), str(o, "why_detail"), str(o, "why_step")), str(o, "dedicated_mode").orEmpty().take(16),
            if (cmd == "pull_url" && data != null) parsePull(data) else null,
        )
    }.getOrNull()

    /**
     * 전용 창을 여는 중(`cdp_starting`)이면 노트북이 보낸 진행 단계(`why_step`, 예 "2/4")를 "2/4단계"로 이유 문장 앞에 붙인다
     * (옛 노트북은 단계를 보내지 않는다: 그대로). 형식이 `숫자/숫자`가 아니면 무시한다.
     */
    fun detailWithStep(why: String?, detail: String?, step: String?): String {
        val d = cleanDetail(detail)
        if (why != "cdp_starting") return d
        val st = step.orEmpty().trim()
        if (!Regex("""\d{1,2}/\d{1,2}""").matches(st)) return d
        return if (d.isEmpty()) "${st}단계" else "${st}단계 · $d"
    }

    /** 노트북이 보낸 이유 문장을 화면용으로: 줄바꿈·제어문자를 없애고 200자까지. */
    fun cleanDetail(d: String?): String = d.orEmpty().filter { !it.isISOControl() }.trim().take(200)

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

    /**
     * 노트북이 가려낸 이유 코드(`why`) -> 정확한 다음 행동이 담긴 쉬운 말. 모르는 코드는 빈 문자열(그러면 상태 문구를 쓴다).
     * 화면 이름은 노트북 앱의 [조종 허용] 탭 → "폰이 브라우저 페이지를 조작하게 허용" 카드.
     */
    fun whyText(why: String): String = when (why) {
        "switch_off" -> "노트북 앱의 웹 조작 카드에서 ‘폰이 웹 페이지 조작 허용’ 스위치가 꺼져 있어요. 켜 주세요."
        "browser_closed" -> "노트북의 브라우저(크롬·엣지)가 꺼져 있어요. 브라우저를 켜 주세요. 창은 최소화해 둬도 돼요."
        "ext_never" -> "웹 조작 확장이 연결돼 있지 않고 전용 창도 꺼져 있어요. 아래 [전용 창에서 열기]를 누르면 확장 없이 바로 쓸 수 있어요. 평소 로그인을 쓰고 싶으면 노트북 앱 웹 조작 카드의 [확장 설치 도우미]로 확장을 설치하세요(선택)."
        "ext_lost" -> "확장 연결이 잠시 끊겼어요. 브라우저가 켜져 있는지 보고 몇 초 뒤 다시 해 보세요."
        "ext_no_token" -> "확장에 연결 암호가 없어요. 노트북 앱에서 [연결 암호 복사]를 누르고 확장 옵션에 붙여 넣거나, 설치 도우미로 다시 설치하세요."
        "ext_bad_token" -> "확장의 연결 암호가 노트북 앱과 달라요. 노트북 앱의 설치 도우미를 다시 누르거나 [연결 암호 복사] 후 확장 옵션에 붙여 넣으세요."
        "browser_slow" -> "브라우저가 10초 안에 답하지 않았어요. 다시 해 보세요."
        "no_tab" -> "그 탭이 없어졌어요. 탭 목록을 새로 불러와 주세요."
        "page_changed" -> "페이지가 바뀌었어요. 요소를 다시 불러와 주세요."
        "page_loading" -> "페이지가 아직 로딩 중이에요. 잠시 뒤에 다시 해 보세요."
        "protected_page" -> "이 페이지는 보호돼 조작할 수 없어요."
        "no_site_permission" -> "확장에 이 사이트를 조작할 권한이 없어요. 확장 세부 정보에서 ‘모든 사이트’를 허용해 주세요."
        "cdp_off" -> "노트북 앱 웹 조작 카드에서 ‘폰이 웹 페이지 조작 허용’ 스위치를 켜 주세요. 켜면 확장이 없어도 전용 창으로 쓸 수 있어요."
        "cdp_starting" -> "노트북이 전용 창을 여는 중이에요. 몇 초 뒤 자동으로 다시 확인해요."
        "cdp_no_browser" -> "노트북에서 크롬이나 엣지를 찾지 못했어요. 둘 중 하나를 설치해 주세요."
        "cdp_failed" -> "전용 창을 열지 못했어요. [전용 창에서 열기]를 다시 눌러 보세요. 그래도 안 되면 노트북 앱 [조종 허용] 탭의 웹 조작 칸에서 상태를 확인하세요."
        else -> ""
    }

    /**
     * 이유 코드 안내에 노트북이 알려 준 구체적 이유([detail])를 붙인다.
     * 전용 창을 못 연 경우(`cdp_failed`)는 "이유: …" 한 줄과, 노트북이 이미 여러 방법을 자동으로 시도했다는 안내(같은 [다시 시도]만 반복하지 않게)를 준다.
     * 여는 중(`cdp_starting`)이면 "(새 프로필로 다시 여는 중이에요.)" 같은 진행 안내를 덧붙인다. 이유가 없으면(옛 노트북) 기본 안내.
     */
    fun whyTextWith(why: String, detail: String): String {
        val base = whyText(why)
        val d = cleanDetail(detail)
        if (base.isEmpty() || d.isEmpty()) return base
        return when (why) {
            "cdp_failed" -> "전용 창을 열지 못했어요.\n이유: $d\n노트북이 새 프로필·다른 브라우저·창 없는 모드까지 자동으로 시도했어요. 노트북에서 크롬·엣지 창을 모두 닫은 뒤 폰에서 [다시 확인]을 눌러 보세요. 그래도 안 되면 위 ‘이유’ 문장을 알려 주세요."
            "cdp_starting" -> "$base ($d)"
            else -> base
        }
    }

    /** 결과 상태 + 이유 코드 -> 폰 화면에 보일 한 줄. 이유 코드가 있으면 그 안내를 우선한다(실패일 때만). */
    fun statusText(status: String, message: String?, why: String, whyDetail: String = ""): String {
        if (status != "ok" && why.isNotEmpty()) whyTextWith(why, whyDetail).takeIf { it.isNotEmpty() }?.let { return it }
        return statusText(status, message)
    }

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
            "cdp_off" -> whyText("cdp_off")
            "cdp_no_browser" -> whyText("cdp_no_browser")
            "cdp_failed" -> whyText("cdp_failed")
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
    fun retryable(status: String): Boolean = status in setOf("timeout", "busy", "loading", "rate_limited", "no_answer", "send_failed", "stale", "no_extension", "tab_not_found", "cdp_failed", "cdp_starting")

    /** 명령이 이미 실행됐을 수 있는 실패(응답이 없었음). 누르기·글자 입력·탭 열기/닫기·이동은 자동 재시도하면 두 번 실행될 수 있다. */
    fun maybeExecuted(status: String): Boolean = status == "timeout" || status == "no_answer"

    /** 노트북 상태 한 줄(탭 목록 응답으로 판단). 이유는 노트북이 알려 준 코드로 정확히 말한다. */
    fun connectionText(r: TabsReply?): String = when {
        r == null -> "확인하는 중…"
        !r.enabled -> whyText("switch_off")
        r.dedicated || r.extension -> connectedText(r)
        else -> whyTextWith(r.why, r.whyDetail).ifEmpty { whyText("ext_never") }
    }

    /**
     * 화면 맨 위에 보일 짧은 상태(자세한 이유는 오류 카드에 한 번만 보인다 — 같은 문장이 위·카드·아래에 겹치지 않게).
     * 연결돼 있으면 [connectedText], 아니면 "연결 안 됨".
     */
    fun headline(r: TabsReply?): String = when {
        r == null -> "확인하는 중…"
        r.enabled && (r.dedicated || r.extension) -> connectedText(r)
        else -> "연결 안 됨"
    }

    /** 이 응답의 오류 안내를 폰 화면 어디에 보여야 하나: 탭 응답이 실패일 때 카드 한 곳에만. 연결 끊김 계열은 아래 상태 줄. */
    fun errorShownInCard(status: String): Boolean = status != "ok" && status != "no_link" && status != "no_answer" && status != "send_failed"

    /** 연결돼 있을 때의 한 줄: "연결됨 · 확장: Edge 1개 · 전용 창 켜짐". */
    fun connectedText(r: TabsReply): String {
        val b = r.backends
        if (r.dedicated && !r.extension && (b == null || b.extConnected == 0)) {
            if (r.dedicatedMode == "headless") return "전용 창으로 연결됨 (창 없는 모드: 일반 창이 안 떠서 자동으로 바꿨어요. 화면 사진은 볼 수 있어요)"
            return "전용 창으로 연결됨 (로그인이 필요한 사이트는 그 창에서 한 번 로그인해요)"
        }
        val parts = mutableListOf<String>()
        if (b != null && b.extConnected > 0) {
            parts += "확장 연결됨(" + b.ext.filter { it.connected }.joinToString(", ") { it.name } + ")"
        } else if (r.extension) parts += "확장 연결됨"
        if (r.dedicated || b?.cdp == "running") parts += "전용 창 열림"
        return if (parts.isEmpty()) "연결됨" else parts.joinToString(" · ")
    }

    /** 앞에 붙는 길 이름표: 확장 / 전용 창. */
    fun backendLabel(t: Tab): String = if (t.backend == "cdp") "전용 창" else "확장"

    /** 탭 목록의 한 묶음(브라우저 하나). */
    data class TabGroup(val key: String, val label: String, val backend: String, val tabs: List<Tab>)

    /** 탭을 브라우저(프로필)별로 묶는다. 순서는 처음 나온 순서, 전용 창은 맨 뒤. 이름이 비어 있으면(옛 노트북) "브라우저" 하나로. */
    fun groupTabs(tabs: List<Tab>): List<TabGroup> {
        val order = linkedMapOf<String, MutableList<Tab>>()
        for (t in tabs) order.getOrPut(if (t.backend == "cdp") "cdp:${t.browser}" else "ext:${t.browser}:${t.browserName}") { mutableListOf() }.add(t)
        val groups = order.map { (k, v) ->
            val first = v.first()
            val name = first.browserName.ifEmpty { if (first.backend == "cdp") "전용 창" else "브라우저" }
            TabGroup(k, name, first.backend, v)
        }
        return groups.filter { it.backend != "cdp" } + groups.filter { it.backend == "cdp" }
    }

    /** 폰에서 "이 주소를 전용 창에서 열기"를 보일 수 있는가: 노트북이 전용 창을 허용했다고 알린 경우(옛 노트북은 알리지 않으므로 숨긴다). */
    fun canOpenDedicated(r: TabsReply?): Boolean = r?.backends?.cdpAllowed == true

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
