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
    const val REHIDE_MS = 2_800L
    /** 손가락이 닿아 있으면 다시 숨기기를 이만큼씩 미룬다. */
    private const val TOUCH_RETRY_MS = 500L
    private val installed: MutableSet<View> = Collections.newSetFromMap(Collections.synchronizedMap(WeakHashMap()))

    /** 자판이 올라오면 창을 밀거나 줄이지 않고, 패널이 자판 높이를 직접 읽어 그 위에 앉게 한다(키보드 패널). */
    fun fitKeyboard(window: Window) {
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        } else window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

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
            val touching = java.util.concurrent.atomic.AtomicBoolean(false)
            lateinit var rehide: Runnable
            rehide = Runnable { if (touching.get()) decor.postDelayed(rehide, TOUCH_RETRY_MS) else apply(window) }
            // 터치 중에는 재숨김을 미룬다(눌린 채 바가 사라지면 제스처가 끊겨 보인다).
            window.callback?.let { orig ->
                window.callback = object : Window.Callback by orig {
                    override fun dispatchTouchEvent(event: android.view.MotionEvent?): Boolean {
                        when (event?.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> touching.set(true)
                            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> touching.set(false)
                        }
                        return orig.dispatchTouchEvent(event)
                    }
                }
            }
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
