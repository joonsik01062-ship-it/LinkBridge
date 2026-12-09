package app.linkbridge.link

import android.accessibilityservice.AccessibilityService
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
        val root = rootInActiveWindow ?: return null
        try {
            val ids = BrowserUrl.ADDRESS_BAR_IDS[root.packageName?.toString()] ?: return null
            for (id in ids) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                try {
                    val url = nodes.firstNotNullOfOrNull { BrowserUrl.fromAddressBarText(it.text?.toString()) }
                    if (url != null) return url
                } finally { nodes.forEach { it.recycleCompat() } }
            }
            return null
        } finally { root.recycleCompat() }
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.recycleCompat() { if (android.os.Build.VERSION.SDK_INT < 33) recycle() }

    companion object {
        @Volatile private var instance: UrlReaderService? = null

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
    }
}
