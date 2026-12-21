package app.linkbridge

import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import java.util.Collections
import java.util.WeakHashMap

/**
 * 조종 화면(화면 보기·터치패드·화면 나누기)의 몰입 모드를 한 곳에서 건다.
 *
 * 원인: Android 11+ 에서 행동을 정하지 않으면 기본값(BEHAVIOR_DEFAULT = "터치하면 시스템바 표시")이라
 * 상단을 건드릴 때마다 상태표시줄이 내려와 터치가 끊겼다. 스와이프로만 잠깐 나타나는
 * BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE 로 바꾸고, 바가 나타나면 잠시 뒤 다시 숨긴다.
 * 한계: OS 의 알림창 끌어내림(상단 스와이프)을 앱이 완전히 막을 수는 없다. 앱 고정(설정)을 켜야 막힌다.
 */
object ImmersiveBars {
    /** 바가 나타난 뒤 다시 숨기기까지(터치는 그대로 앱에 전달된다). */
    const val REHIDE_MS = 1_200L
    private val installed: MutableSet<View> = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap()))

    fun apply(window: Window) {
        val decor = window.decorView
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                it.hide(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
        if (installed.add(decor)) {
            val rehide = Runnable { apply(window) }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                decor.setOnApplyWindowInsetsListener { v, insets ->
                    if (insets.isVisible(WindowInsets.Type.systemBars())) { v.removeCallbacks(rehide); v.postDelayed(rehide, REHIDE_MS) }
                    v.onApplyWindowInsets(insets)
                }
            } else {
                @Suppress("DEPRECATION")
                decor.setOnSystemUiVisibilityChangeListener { vis ->
                    if (vis and View.SYSTEM_UI_FLAG_FULLSCREEN == 0) { decor.removeCallbacks(rehide); decor.postDelayed(rehide, REHIDE_MS) }
                }
            }
        }
    }
}
