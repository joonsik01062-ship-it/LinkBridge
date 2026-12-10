package app.linkbridge.link

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import app.linkbridge.core.Json

/**
 * 노트북이 보낸 입력(규격 2.7 events)을 폰에 넣는다(접근성 서비스의 제스처·전역 동작·글자 입력).
 * 좌표는 0~10000 정규화 → 실제 화면 픽셀. 끌기는 놓을 때 한 번에 재생한다(눌러서 끄는 동안 실시간으로 따라가지는 않는다).
 * 입력 내용은 로그에 남기지 않는다.
 */
class RemoteInput(private val size: () -> Pair<Int, Int>) {
    private val screenW get() = size().first
    private val screenH get() = size().second
    private var path = ArrayList<Pair<Float, Float>>()
    private var downAt = 0L

    private fun px(x: Double, y: Double) = (x / 10000.0 * screenW).toFloat() to (y / 10000.0 * screenH).toFloat()
    private fun Json.Obj.num(k: String): Double = (this[k] as? Json.Num)?.text?.toDoubleOrNull() ?: 0.0
    private fun Json.Obj.str(k: String): String? = (this[k] as? Json.Str)?.v

    fun handle(events: List<Json.Obj>) {
        for (e in events) {
            when (e.str("k")) {
                "ptr" -> pointer(e)
                "click" -> {
                    // 왼쪽 클릭 = 탭, 오른쪽 클릭 = 뒤로 가기
                    if (e.str("b") == "r") UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_BACK)
                    else UrlReaderService.performStroke(listOf(px(e.num("x"), e.num("y"))), 40)
                }
                "scroll" -> scroll(e)
                "key" -> key(e)
                "text" -> e.str("text")?.take(256)?.let { UrlReaderService.editText(it, false) }
            }
        }
    }

    private fun pointer(e: Json.Obj) {
        val p = px(e.num("x"), e.num("y"))
        when (e.str("a")) {
            "down" -> { path = arrayListOf(p); downAt = SystemClock.uptimeMillis() }
            "move" -> if (path.isNotEmpty() && path.size < 400) path.add(p)
            "up" -> {
                if (path.isEmpty()) return
                path.add(p)
                val held = SystemClock.uptimeMillis() - downAt
                val pts = if (path.size > 60) path.filterIndexed { i, _ -> i % (path.size / 60 + 1) == 0 || i == path.size - 1 } else path
                UrlReaderService.performStroke(pts, held)
                path = ArrayList()
            }
        }
    }

    /** dy > 0 이면 내용이 위로 올라가도록(손가락은 아래로) 민다. 한 칸에 화면 높이의 20%, 최대 5칸. */
    private fun scroll(e: Json.Obj) {
        val dy = e.num("dy").coerceIn(-5.0, 5.0)
        if (dy == 0.0) return
        val (x, y) = px(e.num("x"), e.num("y"))
        val d = (screenH * 0.2f * dy).toFloat()
        val y2 = (y + d).coerceIn(2f, screenH - 2f)
        UrlReaderService.performStroke(listOf(x to y, x to y2), 220)
    }

    private fun key(e: Json.Obj) {
        when (e.str("key")) {
            "Back", "Escape" -> UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_BACK)
            "Home" -> UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_HOME)
            "Recents" -> UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            "Backspace" -> UrlReaderService.editText(null, true)
            "Enter" -> UrlReaderService.editText("\n", false)
            else -> {}
        }
    }
}
