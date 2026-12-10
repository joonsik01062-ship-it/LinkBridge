package app.linkbridge.link

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.linkbridge.core.BrowserUrl

/**
 * 접근성 서비스: **요청이 있을 때만** 지금 앞에 있는 브라우저의 주소창 글 한 줄을 읽는다.
 * 화면 내용을 저장·전송·기록하지 않고 이벤트 내용도 읽지 않는다. 알려진 브라우저([BrowserUrl.ADDRESS_BAR_IDS])의 주소창만 본다.
 */
class UrlReaderService : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: android.content.Intent?): Boolean { if (instance === this) instance = null; return super.onUnbind(intent) }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    private fun readUrl(): String? {
        val root = rootInActiveWindow ?: run { lastPackage = "(창 없음)"; return null }
        try {
            val pkg = root.packageName?.toString()
            lastPackage = pkg
            val ids = BrowserUrl.ADDRESS_BAR_IDS[pkg] ?: return null
            for (id in ids) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                try {
                    val url = nodes.firstNotNullOfOrNull { BrowserUrl.fromAddressBarText(it.text?.toString()) }
                    if (url != null) return url
                } finally { nodes.forEach { it.recycleCompat() } }
            }
            // 브라우저가 주소창 이름을 바꿨을 때를 위한 대비: 알려진 브라우저 안에서 이름에 url/location이 든 칸의 글만 본다.
            return scanForUrl(root, 0, intArrayOf(0))
        } finally { root.recycleCompat() }
    }

    private fun scanForUrl(n: AccessibilityNodeInfo, depth: Int, count: IntArray): String? {
        if (depth > 14 || count[0]++ > 600) return null
        val name = n.viewIdResourceName?.lowercase()
        if (name != null && ("url" in name || "location" in name) && n.childCount == 0) {
            BrowserUrl.fromAddressBarText(n.text?.toString())?.let { return it }
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            try { scanForUrl(c, depth + 1, count)?.let { return it } } finally { c.recycleCompat() }
        }
        return null
    }

    private fun barNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val ids = BrowserUrl.ADDRESS_BAR_IDS[root.packageName?.toString()] ?: return null
        for (id in ids) root.findAccessibilityNodeInfosByViewId(id).firstOrNull()?.let { return it }
        return null
    }

    private fun hasPath(url: String): Boolean {
        val rest = url.substringAfter("://")
        return rest.substringAfter('/', "").isNotEmpty() || '?' in rest
    }

    /**
     * 크롬 등은 평소 주소창에 도메인만 보여 줘서(예: m.youtube.com) 동영상·글 주소를 못 얻는다.
     * 도메인만 읽혔으면 주소창을 한 번 눌러 전체 주소가 나오게 한 뒤 다시 읽고, 포커스를 풀어 원래대로 돌린다.
     */
    private fun readFull(cb: (String?) -> Unit) {
        val first = readUrl()
        if (first == null || hasPath(first)) { cb(first); return }
        val root = rootInActiveWindow
        val node = root?.let { barNode(it) }
        if (node == null) { cb(first); return }
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        mainHandler.postDelayed({
            val full = readUrl()
            rootInActiveWindow?.let { r -> barNode(r)?.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS) }
            cb(if (full != null && hasPath(full)) full else first)
        }, 450)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 손가락 하나의 움직임을 한 번에 재생한다(탭이면 점 하나). 주 스레드에서 부른다. */
    private fun stroke(points: List<Pair<Float, Float>>, durationMs: Long) {
        val path = Path()
        points.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        if (points.size == 1) path.lineTo(points[0].first + 0.1f, points[0].second)
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(20, 3_000))).build()
        runCatching { dispatchGesture(g, null, null) }
    }

    /** 입력 칸(포커스)에 글자를 붙이거나(`text`) 마지막 글자를 지운다(`backspace`). */
    private fun editFocused(text: String?, backspace: Boolean): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            val cur = n.text?.toString().orEmpty()
            val next = if (backspace) cur.dropLast(1) else cur + (text ?: "")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally { n.recycleCompat() }
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.recycleCompat() { if (android.os.Build.VERSION.SDK_INT < 33) recycle() }

    companion object {
        @Volatile private var instance: UrlReaderService? = null
        /** 마지막으로 읽으려 한 앞 앱 이름(주소를 못 읽었을 때 안내용). */
        @Volatile var lastPackage: String? = null

        /** 서비스가 켜져 있고 연결됐는가. */
        fun isRunning(): Boolean = instance != null

        /** 시스템 설정에서 이 서비스를 켰는가(연결 전에도 알 수 있다). */
        fun isEnabled(c: Context): Boolean {
            val me = "${c.packageName}/${UrlReaderService::class.java.name}"
            val list = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals(me, true) || it.equals("${c.packageName}/.link.UrlReaderService", true) }
        }

        /** 지금 앞 브라우저의 주소. 서비스가 꺼져 있거나 알려진 브라우저가 아니면 null. */
        fun currentUrl(): String? = instance?.readUrl()

        /** [currentUrl]에 더해, 도메인만 보이는 브라우저는 주소창을 눌러 전체 주소를 읽는다(0.5초쯤). 결과는 주 스레드로 온다. */
        fun currentUrlFull(cb: (String?) -> Unit) { val i = instance; if (i == null) cb(null) else i.readFull(cb) }

        /** 조작(제스처)을 넣을 수 있는가: 서비스가 켜져 있어야 한다. */
        fun canControl(): Boolean = instance != null

        fun performStroke(points: List<Pair<Float, Float>>, durationMs: Long) { instance?.stroke(points, durationMs) }
        fun global(action: Int): Boolean = instance?.performGlobalAction(action) == true
        fun editText(text: String?, backspace: Boolean): Boolean = instance?.editFocused(text, backspace) == true
    }
}
