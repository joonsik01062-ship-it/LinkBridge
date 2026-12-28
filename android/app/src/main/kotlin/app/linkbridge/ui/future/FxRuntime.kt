package app.linkbridge.ui.future

import app.linkbridge.ui.ExitLabels
import app.linkbridge.ui.ExitViews
import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.FaceDetector
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.linkbridge.ClipboardSendActivity
import app.linkbridge.MainActivity
import app.linkbridge.R
import app.linkbridge.ScreenConsentActivity
import app.linkbridge.ScreenViewerActivity
import app.linkbridge.ShareReceiverActivity
import app.linkbridge.TouchpadActivity
import app.linkbridge.ui.DialMenuView
import app.linkbridge.ui.RingCatalog
import app.linkbridge.ui.busyNow
import app.linkbridge.ui.tools.cam.camBg
import app.linkbridge.ui.tools.cam.uprightBitmap
import app.linkbridge.ui.voice.VoiceChip
import app.linkbridge.ui.voice.VoiceControl

/**
 * 미래 도구를 **앱 전체에서** 돌리는 곳: [FxController] 하나를 갖고, 지금 상황에 맞춰 센서·마이크·카메라를 켜고 끄며,
 * 어느 화면에서든 결과가 보이게 배너(앱이 뒤에 있으면 알림)를 띄운다.
 *
 * 안드로이드 제약을 그대로 따른다:
 * - 움직임 센서: 앱이 화면에 있거나, 상시 연결 서비스가 돌고 있을 때. 화면이 꺼지면 모두 쉰다.
 * - 마이크(박수)·카메라(자리 지킴이): 앱이 화면에 있을 때만(백그라운드에서는 시스템이 막는다).
 * - 던져서 보내기·당겨서 가져오기: 앱이 화면에 있을 때만(다른 앱을 쓰는 중에 복사되지 않게).
 * - 눕혔을 때 마우스 화면 열기: 앱이 뒤에 있으면 '다른 앱 위에 표시' 권한이 있을 때만 바로 열고, 없으면 알림을 띄운다.
 */
object FxRuntime : Application.ActivityLifecycleCallbacks {
    private const val CHANNEL = "fx_events"
    private const val NOTIF_ID = 41
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Application
    private var controller: FxController? = null
    private var current: Activity? = null
    private var started = 0
    private var screenOn = true
    private var serviceUp = false
    private val cameraHolds = HashSet<Any>()
    private val micHolds = HashSet<Any>()
    private var camera: PresenceCamera? = null

    /** 상시 알림을 다시 그리게 한다(서비스가 넣어 준다). */
    @Volatile var onLabelsChanged: (() -> Unit)? = null

    private val hidden = Runnable { if (started <= 0) refresh() }
    /** 화면이 앞에 있는 동안 가끔 상황을 다시 본다(권한 허용·다른 기능의 센서 사용 시작/끝). */
    private val watch = object : Runnable {
        override fun run() { if (started > 0) { refresh(); current?.let { decorate(it) }; main.postDelayed(this, 1000) } }
    }

    fun install(a: Application) {
        app = a
        a.registerActivityLifecycleCallbacks(this)
        screenOn = a.getSystemService(PowerManager::class.java)?.isInteractive != false
        ContextCompat.registerReceiver(a, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { screenOn = i.action == Intent.ACTION_SCREEN_ON; refresh() }
        }, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF) }, ContextCompat.RECEIVER_NOT_EXPORTED)
        a.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "폰 동작 결과", NotificationManager.IMPORTANCE_HIGH),
        )
        // 저장된 스위치가 있으면 바로 살린다(앱을 다시 켠 경우).
        if (FxPrefs(a).enabled.isNotEmpty()) controller()
    }

    fun controller(): FxController = controller ?: FxController(app, FxPrefs(app)).also { c ->
        controller = c
        c.say = { text, action -> say(text, action) }
        c.openPadRequest = { openPad(it) }
        c.appVisible = { started > 0 }
        c.motionBusy = { (current as? TouchpadActivity)?.motionBusy() == true }
        c.onChanged = { main.post { refresh(); current?.let { decorate(it) }; onLabelsChanged?.invoke() } }
        main.post { refresh() }
    }

    fun serviceRunning(up: Boolean) { main.post { serviceUp = up; refresh() } }
    fun userOff(page: String) { controller().userSet(page, false) }
    fun allOff() { controller?.allOff() }
    /** 상시 알림에 보일 켜진 기능 이름. */
    fun labels(): List<String> = controller?.onLabels().orEmpty()

    /** 다른 카메라 화면이 쓰는 동안 자리 지킴이 카메라를 놓는다(주 스레드). */
    fun holdCamera(who: Any, on: Boolean) { if (on) cameraHolds.add(who) else cameraHolds.remove(who); refresh() }
    /** 음성 인식 등이 마이크를 쓰는 동안 박수 듣기를 쉰다(주 스레드). */
    fun holdMic(who: Any, on: Boolean) { if (on) micHolds.add(who) else micHolds.remove(who); refresh(); onMicHolds?.invoke() }
    /** 마이크를 쓰는 곳이 바뀔 때(말로 조작이 비켜 주려고 본다). */
    var onMicHolds: (() -> Unit)? = null
    fun micHeldByOther(who: Any) = micHolds.any { it !== who }

    /** 어느 화면에서든 한 줄 알린다(단추는 있어도 되고 없어도 된다). [keep]이면 닫을 때까지 남는다. */
    fun tell(text: String, action: Pair<String, () -> Unit>? = null, keep: Boolean = false) = say(text, action, keep)
    /** 화면 위에 얹은 것(말로 조작 표시 등)을 지금 상태로 다시 그린다. */
    fun redraw() { current?.let { decorate(it) } }

    private fun granted(p: String) = app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun refresh() {
        val c = controller ?: return
        val visible = started > 0
        val motion = screenOn && (visible || serviceUp)
        c.sync(motion, motion && visible && micHolds.isEmpty() && granted(Manifest.permission.RECORD_AUDIO))
        val wantCamera = c.presenceOn && screenOn && visible && cameraHolds.isEmpty() &&
            (current as? TouchpadActivity)?.cameraBusy() != true && granted(Manifest.permission.CAMERA)
        if (wantCamera) (camera ?: PresenceCamera().also { camera = it }).ensure()
        else { camera?.close(); camera = null }
    }

    // ───── 알림 ─────
    private fun say(text: String, action: Pair<String, () -> Unit>?, keep: Boolean = false) {
        if (text.isBlank()) return
        val act = current
        if (act != null && screenOn) banner(act, text, action, keep) else notifyUser(text, null)
    }

    private fun notifyUser(text: String, open: Intent?) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val i = open ?: Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(app, NOTIF_ID, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        runCatching {
            nm.notify(NOTIF_ID, NotificationCompat.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_stat_link).setContentTitle("LinkBridge")
                .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(20_000).build())
        }
    }

    /** [asked]는 사용자가 단추로 직접 연 것(말로 조작이 켜져 있어도 연다). */
    private fun openPad(asked: Boolean) {
        val c = controller ?: return
        val act = current
        if (act is TouchpadActivity) return
        // 말로 조작은 폰을 내려놓고 쓰는 것이라, 켜져 있으면 눕혀도 그 화면을 그대로 둔다.
        if (!asked && VoiceControl.on) { say("말로 조작이 켜져 있어 마우스로 바꾸지 않았어요.", "마우스 열기" to { openPad(true) }); return }
        if (act is ScreenViewerActivity || busyNow()) { say("화면 보기 중에는 눕혀도 마우스로 바꾸지 않아요.", null); return }
        val d = c.device.ifBlank { say("노트북과 연결되면 눕혀서 마우스를 쓸 수 있어요.", null); return }
        val i = DialMenuView.build(app, RingCatalog.CLS_PAD, d)?.putExtra(FxController.EXTRA_AUTO_FLIP, true) ?: return
        when {
            act != null && started > 0 -> act.startActivity(i)
            Settings.canDrawOverlays(app) -> runCatching { app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            else -> notifyUser("눕혔어요. 누르면 핸드폰 마우스가 열려요.", i)
        }
    }

    // ───── 화면 위에 얹는 것(배너·그리기 단추·상태 줄) ─────
    private fun skip(a: Activity) = a is ShareReceiverActivity || a is ClipboardSendActivity || a is ScreenConsentActivity
    private fun dp(a: Context, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, a.resources.displayMetrics).toInt()
    private fun box(a: Context, color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(a, 14f).toFloat(); setStroke(dp(a, 1.5f), 0xFF00E5FF.toInt()) }

    private const val TAG_BANNER = "fx_banner"
    private const val TAG_PEN_CHIP = "fx_pen_chip"
    private const val TAG_PEN_PANEL = "fx_pen_panel"
    private const val TAG_HUD = "fx_hud"

    private fun root(a: Activity) = a.window?.decorView as? ViewGroup

    private fun banner(a: Activity, text: String, action: Pair<String, () -> Unit>?, keep: Boolean) {
        val root = root(a) ?: return
        root.findViewWithTag<View>(TAG_BANNER)?.let { root.removeView(it) }
        val row = LinearLayout(a).apply {
            tag = TAG_BANNER; orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; elevation = dp(a, 24f).toFloat()
            background = box(a, 0xF2102A43.toInt()); setPadding(dp(a, 14f), dp(a, 10f), dp(a, 10f), dp(a, 10f))
            addView(TextView(a).apply { this.text = text; textSize = 15f; setTextColor(Color.WHITE); maxLines = 3 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (action != null) addView(TextView(a).apply {
                this.text = action.first; textSize = 15f; setTextColor(0xFF00E5FF.toInt()); minHeight = dp(a, 44f); minWidth = dp(a, 64f); gravity = Gravity.CENTER
                setOnClickListener { action.second(); (this@apply.parent as? View)?.let { root.removeView(it) } }
            })
            if (keep) addView(TextView(a).apply {
                this.text = "닫기"; textSize = 15f; setTextColor(Color.WHITE); minHeight = dp(a, 48f); minWidth = dp(a, 56f); gravity = Gravity.CENTER
                setOnClickListener { (this@apply.parent as? View)?.let { root.removeView(it) } }
            })
            setOnClickListener { root.removeView(this) }
        }
        root.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { setMargins(dp(a, 12f), dp(a, 64f), dp(a, 12f), 0) })
        if (!keep) main.postDelayed({ root.removeView(row) }, 4500)
    }

    /** 지금 화면에 맞춰 그리기 단추·상태 줄·화면 켜 두기를 붙이거나 뗀다. 여러 번 불러도 같은 결과. */
    private fun decorate(a: Activity) {
        if (skip(a)) return
        val c = controller
        val root = root(a) ?: return
        VoiceChip.sync(a, root)
        val wantScreen = VoiceControl.on || c != null && (c.presenceOn || c.clapOn || (a is FxActivity && c.anyOn()))
        // 다른 화면이 스스로 켜 둔 '화면 켜 두기'는 건드리지 않는다: 내가 켠 것만 끈다.
        val marked = root.getTag(R.id.fx_keep_on) == true
        if (wantScreen && !marked) { root.setTag(R.id.fx_keep_on, a.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON == 0); if (root.getTag(R.id.fx_keep_on) == true) a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        else if (!wantScreen && marked) { root.setTag(R.id.fx_keep_on, null); a.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        if (c == null) return

        var hud = root.findViewWithTag<TextView>(TAG_HUD)
        val line = if (c.hudOn && a !is FxActivity) c.hudLine else ""
        if (line.isEmpty()) hud?.let { root.removeView(it) }
        else {
            if (hud == null) {
                hud = TextView(a).apply { tag = TAG_HUD; textSize = 12f; setTextColor(Color.WHITE); background = box(a, 0xCC102A43.toInt()); setPadding(dp(a, 8f), dp(a, 3f), dp(a, 8f), dp(a, 3f)); isClickable = false }
                root.addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(a, 8f), 0, 0, dp(a, 52f)) })
            }
            hud.text = line
        }

        val chip = root.findViewWithTag<View>(TAG_PEN_CHIP)
        val wantPen = c.penOn && a !is FxActivity
        if (!wantPen) { chip?.let { root.removeView(it) }; closePen(a) }
        else if (chip == null) {
            val v = TextView(a).apply {
                tag = TAG_PEN_CHIP; text = "✎ 그리기"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; minHeight = dp(a, 44f)
                background = box(a, 0xE6102A43.toInt()); setPadding(dp(a, 14f), 0, dp(a, 14f), 0); elevation = dp(a, 20f).toFloat()
                setOnClickListener { if (root.findViewWithTag<View>(TAG_PEN_PANEL) == null) openPen(a) else closePen(a) }
            }
            root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END).apply { rightMargin = dp(a, 4f) })
        }
    }

    private fun openPen(a: Activity) {
        val root = root(a) ?: return
        val pen = FxPenView(a)
        controller().attachPen(pen)
        val panel = FrameLayout(a).apply { tag = TAG_PEN_PANEL; elevation = dp(a, 22f).toFloat(); background = box(a, 0xF2000814.toInt()); addView(pen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { controller?.detachPen(pen) }
        })
        panel.addView(
            ExitViews.button(a, ExitLabels.CLOSE) { closePen(a) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START),
        )
        // 시스템 뒤로도 [✕ 닫기]와 같다.
        panel.isFocusableInTouchMode = true
        panel.setOnKeyListener { _, code, e -> if (code == android.view.KeyEvent.KEYCODE_BACK) { if (e.action == android.view.KeyEvent.ACTION_UP) closePen(a); true } else false }
        root.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 280f), Gravity.BOTTOM).apply { setMargins(dp(a, 8f), 0, dp(a, 8f), dp(a, 56f)) })
        panel.requestFocus()
    }

    private fun closePen(a: Activity) { val root = root(a) ?: return; root.findViewWithTag<View>(TAG_PEN_PANEL)?.let { root.removeView(it) } }

    // ───── 화면 수명 ─────
    override fun onActivityCreated(a: Activity, b: Bundle?) {
        // 핸드폰 마우스·화면 보기가 입력 세션을 열기 전에, 그리기가 잡고 있던 세션을 놓는다.
        if (a is TouchpadActivity || a is ScreenViewerActivity) controller?.releaseKeys()
    }
    override fun onActivityStarted(a: Activity) { started++; main.removeCallbacks(hidden); if (started == 1) { refresh(); main.removeCallbacks(watch); main.postDelayed(watch, 1000) } }
    override fun onActivityStopped(a: Activity) { started--; if (started <= 0) main.postDelayed(hidden, 700) }
    override fun onActivityResumed(a: Activity) { if (!skip(a)) { current = a; refresh(); main.post { if (current === a) decorate(a) } } }
    override fun onActivityPaused(a: Activity) { if (current === a) { closePen(a); current = null } }
    override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
    override fun onActivityDestroyed(a: Activity) {}

    // ───── 자리 지킴이 카메라(미리보기 없이 얼굴 있음/없음만) ─────
    private class PresenceCamera : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        private var provider: ProcessCameraProvider? = null
        private var use: ImageAnalysis? = null
        private var closed = false
        private var binding = false
        private var failures = 0
        @Volatile private var last = 0L

        fun ensure() {
            if (closed || binding) return
            val u = use
            if (u != null && provider?.isBound(u) == true) return
            binding = true
            val fut = ProcessCameraProvider.getInstance(app)
            fut.addListener({
                binding = false
                if (closed) return@addListener
                runCatching {
                    val p = fut.get(); provider = p
                    val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                    an.setAnalyzer(camBg) { img ->
                        try {
                            val now = SystemClock.elapsedRealtime()
                            if (!closed && now - last >= 330) { last = now; val n = countFaces(img); main.post { if (!closed) { if (n == null) controller?.onFacesUnknown() else controller?.onFaces(n) } } }
                        } finally { img.close() }
                    }
                    registry.currentState = Lifecycle.State.RESUMED
                    p.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, an)
                    use = an; failures = 0
                }.onFailure {
                    // 다른 화면이 카메라를 잠깐 쓰는 중일 수 있다: 1초마다 다시 해 보고 계속 안 되면 끈다.
                    if (++failures >= 10) controller?.cameraFailed("앞 카메라를 켜지 못했어요(다른 앱이 쓰는 중일 수 있어요).")
                }
            }, ContextCompat.getMainExecutor(app))
        }

        fun close() {
            if (closed) return
            closed = true
            use?.let { u -> runCatching { provider?.unbind(u) } }
            if (registry.currentState != Lifecycle.State.INITIALIZED) registry.currentState = Lifecycle.State.DESTROYED
        }
    }

    /** 한 프레임의 얼굴 수(영상은 이 함수 안에서만 쓰고 버린다). 분석 스레드에서 부른다. 실패하면 null('모름' — 얼굴 없음 0 과 다르다). */
    private fun countFaces(img: ImageProxy): Int? = try {
        val up = img.uprightBitmap()
        val w = 480; val h = (up.height * w / up.width.toFloat()).toInt().coerceAtLeast(2) and 1.inv()
        val scaled = Bitmap.createScaledBitmap(up, w, h, true)
        val rgb = scaled.copy(Bitmap.Config.RGB_565, false)
        if (scaled !== up) scaled.recycle(); up.recycle()
        val faces = arrayOfNulls<FaceDetector.Face>(4)
        val n = FaceDetector(w, h, 4).findFaces(rgb, faces)
        rgb.recycle()
        (0 until n).count { (faces[it]?.confidence() ?: 0f) >= 0.4f }
    } catch (_: Throwable) { null }
}
