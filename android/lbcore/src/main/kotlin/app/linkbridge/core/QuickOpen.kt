package app.linkbridge.core

import java.net.URLEncoder

/**
 * "노트북에서 열기·검색" 폰 쪽 순수 규칙: 입력(주소 또는 검색어) -> 열 주소, 보낸 기록(다시 열기·비공개).
 * 실제 보내기는 기존 PAGE_HANDOFF(0x0302) 경로를 그대로 쓴다. 노트북 쪽 검사·신뢰 목록·같은 주소 합치기도 그대로다.
 */
object QuickOpen {
    enum class Engine(val label: String, val template: String) {
        GOOGLE("구글", "https://www.google.com/search?q="),
        NAVER("네이버", "https://search.naver.com/search.naver?query="),
        DUCK("덕덕고", "https://duckduckgo.com/?q="),
    }

    /** 입력이 "주소처럼" 보이는가: 스킴이 http(s)이거나, 공백 없이 점이 있고 마지막 조각이 영문 2자 이상(예 example.com/a). */
    private fun looksLikeAddress(t: String): Boolean {
        if (t.any { it.isWhitespace() }) return false
        val lower = t.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return true
        val host = t.takeWhile { it != '/' && it != '?' && it != '#' }.substringBefore(':')
        if (host.equals("localhost", true)) return true
        if (!host.contains('.') || host.startsWith('.') || host.endsWith('.')) return false
        val tld = host.substringAfterLast('.')
        return tld.length >= 2 && tld.all { it in 'a'..'z' || it in 'A'..'Z' } || host.all { it.isDigit() || it == '.' }
    }

    /**
     * 열 주소를 만든다. 주소처럼 보이면 스킴이 없을 때 `https://`를 붙이고, 아니면 [engine] 검색 주소로 바꾼다.
     * `javascript:`·`file:` 같은 다른 스킴은 주소로 쓰지 않고 검색어로 본다(그래서 열리지 않는다). 검사를 통과하지 못하면 null.
     */
    fun toUrl(input: String, engine: Engine): String? {
        val t = input.trim()
        if (t.isEmpty()) return null
        val lower = t.lowercase()
        val otherScheme = Regex("^[a-z][a-z0-9+.-]*:").containsMatchIn(lower) && !lower.startsWith("http://") && !lower.startsWith("https://") &&
            !Regex("^[^/]+:\\d+(/|$)").containsMatchIn(lower)
        val url = if (!otherScheme && looksLikeAddress(t)) {
            if (lower.startsWith("http://") || lower.startsWith("https://")) t else "https://$t"
        } else {
            if (t.codePointCount(0, t.length) > 300) return null
            engine.template + URLEncoder.encode(t, "UTF-8")
        }
        return if (PageHandoff.validateUrl(url).ok) url else null
    }

    /** 보낸 기록 한 건. */
    data class Entry(val url: String, val at: Long)

    const val HISTORY_MAX = 30

    /** 새 기록을 맨 앞에 넣는다. 같은 주소는 하나로 합치고(맨 앞으로), 30개를 넘으면 오래된 것부터 버린다. [private]이면 아무것도 바꾸지 않는다. */
    fun record(history: List<Entry>, url: String, at: Long, private: Boolean): List<Entry> {
        if (private) return history
        return (listOf(Entry(url, at)) + history.filter { it.url != url }).take(HISTORY_MAX)
    }

    fun remove(history: List<Entry>, url: String): List<Entry> = history.filter { it.url != url }

    // 저장 형식: JSON 배열 [{"u":..., "t":...}]. 읽을 때 검사를 통과하지 못한 주소는 버린다.
    fun encode(history: List<Entry>): String =
        String(Json.Arr(history.map { Json.Obj(linkedMapOf("u" to Json.Str(it.url), "t" to Json.num(it.at))) }).toBytes(), Charsets.UTF_8)

    fun decode(text: String?): List<Entry> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            (Json.parse(text.toByteArray(Charsets.UTF_8)) as Json.Arr).items.mapNotNull { j ->
                val o = j as? Json.Obj ?: return@mapNotNull null
                val u = (o["u"] as? Json.Str)?.v ?: return@mapNotNull null
                if (!PageHandoff.validateUrl(u).ok) return@mapNotNull null
                Entry(u, (o["t"] as? Json.Num)?.text?.toLongOrNull() ?: 0L)
            }.take(HISTORY_MAX)
        }.getOrDefault(emptyList())
    }
}
