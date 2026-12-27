package app.linkbridge.link

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import app.linkbridge.R
import app.linkbridge.ShareReceiverActivity
import app.linkbridge.core.HandleGesture

/**
 * 화면 옆 손잡이(다른 앱 위에 뜨는 얇은 세로 막대). 가장자리에서 안쪽으로 기준(기본 화면 너비의 1/3)만큼 당겨서 잠깐 멈췄다가(진동) 놓으면
 * 지금 앞에 있는 브라우저의 주소([UrlReaderService])를 노트북으로 보낸다(보내기·기기 고르기는 공유 창 [ShareReceiverActivity]를 그대로 쓴다).
 * 연결 서비스([LinkService])가 돌 때만 떠 있다. 터치 영역은 막대(1mm)보다 넓은 12dp.
 */
object HandleOverlay {
    private var view: HandleView? = null
    private val main = Handler(Looper.getMainLooper())

    fun canDraw(c: Context) = Settings.canDrawOverlays(c)

    /** "다른 앱 위에 표시" 허용 화면으로 안내한다(허용하고 돌아오면 설정 카드가 다시 확인한다). */
    fun openPermissionSettings(c: Context) {
        c.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** 설정에 맞춰 손잡이를 띄우거나 지우거나 다시 그린다. 어느 스레드에서 불러도 된다. */
    fun sync(c: Context) {
        val app = c.applicationContext
        main.post {
            remove(app)
            if (HandlePrefs.enabled(app) && canDraw(app)) add(app)
        }
    }

    fun stop(c: Context) { val app = c.applicationContext; main.post { remove(app) } }

    private fun remove(app: Context) {
        view?.let { runCatching { app.getSystemService(WindowManager::class.java).removeView(it) } }
        view = null
    }

    private fun add(app: Context) {
        val dm = app.resources.displayMetrics
        val touchPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, dm).toInt()
        val v = HandleView(app, HandlePrefs.rightSide(app), HandlePrefs.opacityPercent(app), HandlePrefs.pullFraction(app))
        val lp = WindowManager.LayoutParams(
            touchPx, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = (if (HandlePrefs.rightSide(app)) Gravity.END else Gravity.START) or Gravity.TOP }
        runCatching { app.getSystemService(WindowManager::class.java).addView(v, lp); view = v }
    }

    private fun toast(c: Context, res: Int) = Toast.makeText(c, res, Toast.LENGTH_LONG).show()

    private fun buzz(c: Context, ms: Long) {
        val vib = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(VibratorManager::class.java)?.defaultVibrator else @Suppress("DEPRECATION") c.getSystemService(Vibrator::class.java)
        runCatching { vib?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    /** 당기기가 끝났다: 주소를 읽어 공유 창으로 보낸다. */
    private fun fire(c: Context) {
        buzz(c, 40)
        if (!HandlePrefs.enabled(c)) return
        if (!PageHandoffPrefs.enabled(c)) { toast(c, R.string.handoff_disabled); return }
        UrlReaderService.currentUrlFull { url ->
            if (url != null) {
                c.startActivity(
                    Intent(c, ShareReceiverActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } else if (UrlReaderService.isEnabled(c) && !UrlReaderService.isRunning()) {
                Toast.makeText(c, "접근성 서비스가 멈춰 있어요. 설정에서 'LinkBridge 주소 읽기'를 껐다 켜 주세요.", Toast.LENGTH_LONG).show()
            } else if (UrlReaderService.isEnabled(c)) {
                // 브라우저가 아닌 앱(유튜브 앱 등): 클립보드에 복사해 둔 링크가 있으면 그걸 보내고, 없으면 방법을 알려 준다.
                c.startActivity(Intent(c, app.linkbridge.ClipboardSendActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } else toast(c, R.string.handle_need_accessibility)
        }
    }

    @SuppressLint("ViewConstructor")
    private class HandleView(val app: Context, val right: Boolean, opacity: Int, pull: Float) : View(app) {
        private val g = HandleGesture(app.resources.displayMetrics.widthPixels, pull)
        private val barPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, 1f, app.resources.displayMetrics)
        private val idle = Paint().apply { color = Color.argb((opacity * 255 / 100), 120, 120, 120) }
        private val pulling = Paint().apply { color = Color.argb(150, 33, 150, 243) }
        private val armed = Paint().apply { color = Color.argb(200, 76, 175, 80) }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (idle.alpha > 0) {
                if (right) canvas.drawRect(w - barPx, 0f, w, h, idle) else canvas.drawRect(0f, 0f, barPx, h, idle)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { removeCallbacks(armCheck); g.down(e.rawX, e.rawY, right) }
                MotionEvent.ACTION_MOVE -> {
                    val was = g.state
                    g.move(e.rawX, e.rawY, e.eventTime)
                    if (was != HandleGesture.State.HOLDING && g.state == HandleGesture.State.HOLDING) postDelayed(armCheck, HandleGesture.HOLD_MS + 1)
                    afterChange()
                }
                MotionEvent.ACTION_UP -> { removeCallbacks(armCheck); val send = g.up(); clearProgress(); if (send) fire(app) }
                MotionEvent.ACTION_CANCEL -> { removeCallbacks(armCheck); g.cancel(); clearProgress() }
            }
            return true
        }

        /** 손가락이 가만히 있으면 움직임이 안 오므로 시간이 되면 스스로 확인한다. */
        private val armCheck = Runnable { g.tick(android.os.SystemClock.uptimeMillis()); if (g.state != HandleGesture.State.IDLE) afterChange() }

        private fun afterChange() {
            if (g.justArmed) buzz(app, 20)
            if (g.state == HandleGesture.State.IDLE) clearProgress() else showProgress()
        }

        // 당기는 동안 막대가 안쪽으로 따라 늘어나는 느낌은 이 창이 12dp뿐이라 그리지 못한다: 색으로만 알린다(파랑 -> 초록).
        private fun showProgress() {
            idle.color = if (g.state == HandleGesture.State.ARMED) armed.color else pulling.color
            invalidate()
        }

        private fun clearProgress() {
            idle.color = Color.argb((HandlePrefs.opacityPercent(app) * 255 / 100), 120, 120, 120)
            invalidate()
        }
    }
}
