package app.linkbridge.core

/**
 * 브라우저 주소창에 보이는 글자를 열 수 있는 http/https 주소로 바꾸는 규칙(접근성 서비스가 쓴다).
 * 주소창은 흔히 `https://`를 떼고 보여 준다. 스킴이 없으면 `https://`를 붙인다(실제가 http인 사이트는 https로 열려 못 열릴 수 있다: 한계).
 * 검색어처럼 주소가 아닌 글(공백이 있거나 점이 없는 글)은 null. 결과는 노트북 쪽 검사([PageHandoff])를 다시 거친다.
 */
object BrowserUrl {
    /** 주소창 항목의 (패키지 → 뷰 id) 목록. 알려진 브라우저만: 다른 앱은 주소가 없는 것으로 본다. */
    val ADDRESS_BAR_IDS: Map<String, List<String>> = mapOf(
        "com.android.chrome" to listOf("com.android.chrome:id/url_bar"),
        "com.chrome.beta" to listOf("com.chrome.beta:id/url_bar"),
        "com.sec.android.app.sbrowser" to listOf(
            "com.sec.android.app.sbrowser:id/location_bar_edit_text",
            "com.sec.android.app.sbrowser:id/sbrowser_url_bar",
        ),
        "org.mozilla.firefox" to listOf("org.mozilla.firefox:id/mozac_browser_toolbar_url_view", "org.mozilla.firefox:id/url_bar_title"),
        "com.microsoft.emmx" to listOf("com.microsoft.emmx:id/url_bar"),
        "com.brave.browser" to listOf("com.brave.browser:id/url_bar"),
        "com.opera.browser" to listOf("com.opera.browser:id/url_field"),
        "com.naver.whale" to listOf("com.naver.whale:id/url_bar"),
    )

    fun fromAddressBarText(raw: String?): String? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t.length > 4096) return null
        if (t.any { it.isWhitespace() || it.isISOControl() }) return null
        val lower = t.lowercase()
        val url = when {
            lower.startsWith("http://") || lower.startsWith("https://") -> t
            "://" in t -> return null
            else -> {
                val host = t.substringBefore('/').substringBefore('?').substringBefore('#').substringBefore(':')
                if ('.' !in host || host.startsWith('.') || host.endsWith('.')) return null
                "https://$t"
            }
        }
        return runCatching { java.net.URI(url) }.getOrNull()?.takeIf { !it.host.isNullOrEmpty() }?.let { url }
    }
}
