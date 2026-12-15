package app.linkbridge.link

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import app.linkbridge.core.Json
import app.linkbridge.core.UniScroll

/**
 * 노트북이 보낸 입력(규격 2.7 events)을 폰에 넣는다(접근성 서비스의 제스처·전역 동작·글자 입력).
 * 좌표는 0~10000 정규화 → 실제 화면 픽셀. 끌기는 누른 채로 움직이는 동안 실시간으로 이어 보낸다(continueStroke).
 * 입력 내용은 로그에 남기지 않는다.
 */
class RemoteInput(private val size: () -> Pair<Int, Int>) {
    private val screenW get() = size().first
    private val screenH get() = size().second

    private fun px(x: Double, y: Double) = (x / 10000.0 * screenW).toFloat() to (y / 10000.0 * screenH).toFloat()
    private fun Json.Obj.num(k: String): Double = (this[k] as? Json.Num)?.text?.toDoubleOrNull() ?: 0.0
    private fun Json.Obj.str(k: String): String? = (this[k] as? Json.Str)?.v

    fun handle(events: List<Json.Obj>) {
        for (e in events) {
            when (e.str("k")) {
                "ptr" -> pointer(e)
                "click" -> {
                    // 왼쪽 클릭 = 탭, 오른쪽 클릭 = 뒤로 가기
                    val c = px(e.num("x"), e.num("y"))
                    if (e.str("b") == "r") UrlReaderService.global(AccessibilityService.GLOBAL_ACTION_BACK)
                    else if (inNavZone(c.second)) navAction(c.first)
                    else UrlReaderService.performStroke(listOf(c), 40)
                }
                "scroll" -> scroll(e)
                "key" -> key(e)
                "text" -> e.str("text")?.take(256)?.let { UrlReaderService.editText(it, false) }
            }
        }
    }

    /** 폰의 내비게이션 줄(최근·홈·뒤로)을 눌렀는지 — 노트북 화면에 비친 폰 버튼을 그대로 누를 수 있게 한다. */
    private var navDownX = -1f

    private fun inNavZone(y: Float): Boolean {
        val z = UrlReaderService.navZonePx(screenH)
        return z > 0 && y >= screenH - z
    }

    /** 세션이 끝나거나 끊길 때: 끌던 중이면 손가락을 뗀다(터치가 굳는 것 방지). */
    fun release() {
        if (dragging) { dragging = false; UrlReaderService.dragTo(lastPoint, true) }
        navDownX = -1f
    }

    private var dragging = false
    private var lastPoint = 0f to 0f

    private fun navAction(x: Float) {
        val a = when {
            x < screenW * 0.38f -> AccessibilityService.GLOBAL_ACTION_RECENTS
            x > screenW * 0.62f -> AccessibilityService.GLOBAL_ACTION_BACK
            else -> AccessibilityService.GLOBAL_ACTION_HOME
        }
        UrlReaderService.global(a)
    }

    private fun pointer(e: Json.Obj) {
        val p = px(e.num("x"), e.num("y"))
        when (e.str("a")) {
            "down" -> {
                if (p.second >= screenH - UrlReaderService.navZonePx(screenH).coerceAtLeast(0) && UrlReaderService.navZonePx(screenH) > 0) navDownX = p.first
                else { navDownX = -1f; dragging = true; lastPoint = p; UrlReaderService.dragBegin(p) }
            }
            "move" -> if (navDownX < 0f) { lastPoint = p; UrlReaderService.dragTo(p, false, hold = (e["hold"] as? Json.Bool)?.v == true) }
            "up" -> if (navDownX >= 0f) { navAction(navDownX); navDownX = -1f } else { dragging = false; UrlReaderService.dragTo(p, true) }
        }
    }

    /** dy > 0 이면 내용이 위로 올라가도록(손가락은 아래로) 민다. 한 칸에 화면 높이의 20%, 최대 5칸. */
    private fun scroll(e: Json.Obj) {
        val dy = e.num("dy").toInt()
        val dx = e.num("dx").toInt()
        if (dy == 0 && dx == 0) return
        // 위치를 안 보내면(규격 허용) 화면 가운데에서 민다.
        val (x, y) = if (e["x"] == null || e["y"] == null) (screenW / 2f to screenH / 2f) else px(e.num("x"), e.num("y"))
        if (dy != 0) UrlReaderService.performStroke(listOf(x to y, x to UniScroll.endY(y, dy, screenH)), 140)
        // 가로: dx > 0 이면 화면이 오른쪽으로 스크롤(손가락은 왼쪽으로).
        if (dx != 0) UrlReaderService.performStroke(listOf(x to y, UniScroll.endX(x, dx, screenW) to y), 140)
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
