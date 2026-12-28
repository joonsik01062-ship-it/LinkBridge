package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.ScreenMessages
import app.linkbridge.core.ScreenPerf
import app.linkbridge.link.ScreenPerfPrefs
import app.linkbridge.link.ScreenViewer
import app.linkbridge.ui.CursorArt
import app.linkbridge.ui.DialAction
import app.linkbridge.ui.DialMenuView
import app.linkbridge.ui.DialModel
import app.linkbridge.ui.AndroidRingHost
import app.linkbridge.ui.RingCatalog
import app.linkbridge.ui.RingEnvs
import app.linkbridge.ui.RingMode
import app.linkbridge.ui.KeyboardPanel
import app.linkbridge.ui.KeySpec
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 폰이 조종 주인일 때 노트북 화면을 가로로 보며 조작하는 화면(규격 2.7). 세션은 링의 [나가기] 또는 뒤로가기 두 번으로 끝낸다(우상단 버튼은 누르기 어려워 뺐다).
 * 조작: 한 번 탭 = 클릭, 길게 누름 = 우클릭, 한 손가락 끌기 = 드래그, 두 손가락 위아래 = 스크롤, ⌨ 버튼 = 글자·단축키.
 * 앱 고정(화면 고정)은 설정에서 켠 사람에게만 건다(기본 꺼짐, [ScreenLockPrefs]).
 * 연결이 끊기면 화면을 둔 채 다시 잇는다([app.linkbridge.ui.ResumeDriver]). 끝내기는 다이얼의 [나가기]. 왼쪽 위 [← 나가기]는 노트북 화면이 없을 때(연결 중·끊김)만 보인다.
 * 화면을 떠나면: 링에서 다른 조종 화면(화면 나누기·웹·명령·창 목록·세부 설정·도구 탭)으로 갈 때는 세션을 유지하고(최대 [KEEP_MS]),
 * 홈·최근 앱 등으로 나가면 [GRACE_MS] 안에 돌아오지 않을 때 세션을 끝낸다(영상 전송이 계속 돌지 않게). 돌아오면 [도구] 탭 배너로 다시 열 수 있다.
 */
class ScreenViewerActivity : Activity(), ScreenViewer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var view: FrameView
    private lateinit var status: TextView
    /** 지연 상태 표시줄(설정에서 켠 경우만 보인다). */
    private lateinit var perfText: TextView
    private val perfTick = object : Runnable {
        override fun run() {
            if (ended) return
            perfText.text = ScreenViewer.overlayText()
            main.postDelayed(this, 500)
        }
    }
    private lateinit var kbPanel: LinearLayout
    private lateinit var dial: DialMenuView
    private lateinit var exitBtn: View
    private lateinit var ringHost: app.linkbridge.ui.RingHost
    private var device: String? = null
    /** 링에서 다른 화면으로 가는 중이라 onStop 에서 세션을 유지할지. */
    private var keepOnStop = false
    private var hintShown = false
    private val graceEnd = Runnable {
        if (ended) return@Runnable
        if (ScreenViewer.active && resume?.ownsSession != false) ScreenViewer.stopBecause("bg_grace")
        else { Toast.makeText(applicationContext, R.string.session_left_ended, Toast.LENGTH_LONG).show(); exit() }
    }
    private var resume: app.linkbridge.ui.ResumeDriver? = null

    /** 사용자가 나간다: 다시 잇기를 버리고 바로 닫는다. */
    private fun exit() {
        val mine = resume?.ownsSession != false
        ended = true; resume?.cancel()
        if (::view.isInitialized) view.cancelDrag() // 끌던 버튼은 끝내기 전에 놓는다
        if (mine) ScreenViewer.stop()
        finish()
    }
    private fun lockOn() = app.linkbridge.link.ScreenLockPrefs.enabled(this)
    /** 우리가 건 앱 고정만 푼다(설정이 고정 중에 꺼져도 풀리고, 사용자가 직접 건 고정은 건드리지 않는다). */
    private fun releaseLock() {
        if (!weLocked) return
        weLocked = false
        runCatching { stopLockTask() }
    }

    private var lastFrameAt = 0L
    private var ended = false
    private val watchdog = object : Runnable {
        override fun run() {
            if (!ended && lastFrameAt != 0L) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrameAt > app.linkbridge.core.ScreenGrace.FRAME_SILENCE_MS) {
                    view.cancelDrag(); lastFrameAt = 0L
                    ScreenViewer.stopBecause("wifi_lost")
                } else if (gotFirstFrame) resume?.stalled(app.linkbridge.core.ResumePolicy.stalled(now, lastFrameAt))
            }
            main.postDelayed(this, 500)
        }
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 보안: 노트북 화면이 스크린샷·화면 녹화·최근 앱 미리보기에 남지 않게 한다.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        val device = intent.getStringExtra(EXTRA_DEVICE)
        this.device = device
        val control = intent.getBooleanExtra(EXTRA_CONTROL, true)
        // 돌아오기용 인텐트(세션이 이미 없어졌을 때)이거나 이미 세션이 있으면 이 화면은 곧바로 닫는다(세션은 건드리지 않는다).
        if (device == null || ScreenViewer.active) { duplicate = ScreenViewer.active; finish(); return }
        app.linkbridge.AppVisibility.addOnHidden(onAppHidden)
        view = FrameView(this)
        view.penOn = app.linkbridge.link.ScreenPenPrefs.enabled(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; text = getString(R.string.screen_connecting) }
        perfText = TextView(this).apply {
            setTextColor(Color.WHITE); setBackgroundColor(0x99000000.toInt()); textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE; setPadding(dp(6f).toInt(), dp(2f).toInt(), dp(6f).toInt(), dp(2f).toInt())
            visibility = if (ScreenPerfPrefs.overlay(this@ScreenViewerActivity)) View.VISIBLE else View.GONE
        }
        ImmersiveBars.fitKeyboard(window)
        // 키보드 패널·자판이 올라오면 노트북 화면을 그 위 남는 자리에 맞춘다.
        kbPanel = KeyboardPanel.build(this) { space -> liftAbove(space) }
        dial = DialMenuView(this).apply {
            host = object : DialMenuView.Host {
                override fun onKeys(keys: List<KeySpec>) {
                    // 연결 전·보기 전용(조작 거절)이면 보내지지 않는다: 이유를 알린다.
                    if (!ScreenViewer.active || !ScreenViewer.controlGranted) { Toast.makeText(this@ScreenViewerActivity, "아직 연결 중이거나 보기 전용이라 키를 보내지 못했어요.", Toast.LENGTH_SHORT).show(); return }
                    ScreenViewer.sendInput(keys.map { it.event() })
                    Toast.makeText(this@ScreenViewerActivity, "보냄: " + keys.joinToString(" ") { k -> (k.mods + k.key).joinToString("+") }, Toast.LENGTH_SHORT).show()
                }
                override fun onOpen(className: String) {
                    openClass(className)
                }
            }
            rightSide = getSharedPreferences("touchpad", MODE_PRIVATE).getBoolean("lefty", false) // 핸드폰 마우스의 왼손 모드를 따른다
            setItems(::buildDialItems)
            onOpenChanged = { opened -> if (opened) view.cancelDrag() }
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(perfText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f).toInt(), dp(64f).toInt(), 0, 0) })
            addView(app.linkbridge.ui.RttBadge(this@ScreenViewerActivity), app.linkbridge.ui.RttBadge.place(resources.displayMetrics.density, dial.rightSide))
            addView(kbPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(dial, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val d = app.linkbridge.ui.ResumeDriver(this@ScreenViewerActivity, device, { startSession(device, control) }) { exit() }
            resume = d
            addView(d.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(16f).toInt(), dp(64f).toInt(), dp(16f).toInt(), 0) })
            // 노트북 화면이 나오면 숨긴다(그 자리의 노트북 단추를 못 누르게 가린다): 그때는 다이얼의 [나가기]를 쓴다.
            exitBtn = app.linkbridge.ui.ExitViews.button(this@ScreenViewerActivity) { if (!view.isDragging) exit() }
            addView(exitBtn,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f).toInt(), dp(8f).toInt(), 0, 0) })
        }
        setContentView(root)
        // H.264 영상은 그림 화면([FrameView]) 뒤의 TextureView에 디코더가 바로 그린다(FrameView는 커서·터치를 맡는다).
        root.addView(videoView(), 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        hideBars()
        // 화면 가장자리 끌기가 시스템(뒤로가기 제스처 등)이나 우리 손잡이에 먹히지 않게 한다.
        app.linkbridge.link.HandleOverlay.stop(this)
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            view.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
                v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t))
            }
        }
        // 이 화면은 한 번 시작에만 쓴다. 시작 요청은 백그라운드 스레드가 보낸다.
        val perf = ScreenPerfPrefs.overlay(this)
        startSession(device, control)
        main.postDelayed(watchdog, 1_000)
        if (perf) main.post(perfTick)
    }

    private fun hideBars() = ImmersiveBars.apply(window)

    private fun startSession(device: String, control: Boolean): Boolean =
        ScreenViewer.start(device, control, this, perf = ScreenPerfPrefs.overlay(this), quality = ScreenPerfPrefs.quality(this), h264 = true)

    /** 화면(그림·영상)의 아래를 [space]px 비운다. */
    private fun liftAbove(space: Int) {
        for (v in listOfNotNull(if (::view.isInitialized) view else null, video)) {
            val lp = v.layoutParams as? FrameLayout.LayoutParams ?: continue
            if (lp.bottomMargin != space) { view.cancelDrag(); lp.bottomMargin = space; v.layoutParams = lp }
        }
    }

    private val wifiLock by lazy { app.linkbridge.link.LinkWifiLock(this, "linkbridge:viewer") }

    override fun onStart() {
        super.onStart()
        wifiLock.acquire(); app.linkbridge.link.RefreshRequest.apply(this)
        main.removeCallbacks(graceEnd); keepOnStop = false
        if (!ended && !duplicate) {
            ScreenViewer.inputHeld = false; resume?.setVisible(true)
            // 가려져 있던 동안은 장을 안 받았을 수 있으니 '영상 끊김' 감시는 지금부터 다시 센다.
            if (lastFrameAt != 0L) lastFrameAt = SystemClock.elapsedRealtime()
            ScreenViewer.setVideoPaused(false)
            main.removeCallbacks(watchdog); main.postDelayed(watchdog, 1_000)
        }
        applyLock()
    }

    /** 설정에서 켠 사람만: 앱 고정으로 알림창·뒤로가기를 막는다. 아직 고정이 안 됐으면 한 번 안내한다. 꺼져 있으면 아무것도 하지 않는다. */
    private fun applyLock() {
        if (ended || duplicate || !lockOn()) return
        // 이미 고정 중(사용자가 직접 걸었거나 우리가 앞서 걸었음)이면 우리가 건 것으로 치지 않는다. 처음 걸 때만 기억한다.
        val before = getSystemService(android.app.ActivityManager::class.java).lockTaskModeState
        runCatching { startLockTask() }.onSuccess { if (before == android.app.ActivityManager.LOCK_TASK_MODE_NONE) weLocked = true }
        if (!hintShown) {
            hintShown = true
            main.postDelayed({
                val am = getSystemService(android.app.ActivityManager::class.java)
                if (!ended && am.lockTaskModeState == android.app.ActivityManager.LOCK_TASK_MODE_NONE) Toast.makeText(this, R.string.screen_pin_hint, Toast.LENGTH_LONG).show()
            }, 1_500)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() else if (::view.isInitialized) view.cancelDrag() }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        // 허락은 났지만 첫 화면이 올 때까지는 안내를 유지한다(검은 화면으로 보이지 않게). 첫 장이 오면 onFrame 이 지운다.
        if (!gotFirstFrame && resume?.down != true) status.text = getString(R.string.screen_waiting_frame)
        lastFrameAt = SystemClock.elapsedRealtime()
        if (!controlGranted) app.linkbridge.ui.Notice.show(this, getString(R.string.screen_view_only))
    }

    private var gotFirstFrame = false
    private var video: TextureView? = null
    private var videoW = 0
    private var videoH = 0

    private fun videoView(): TextureView = TextureView(this).also { tv ->
        video = tv
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            private var surface: Surface? = null
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (duplicate) return
                surface = Surface(st).also { ScreenViewer.setVideoSurface(it) }
                fitVideo()
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fitVideo()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (!duplicate) ScreenViewer.setVideoSurface(null)
                surface?.release(); surface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** 영상을 그림 화면과 같은 자리(비율 유지, 가운데)에 맞춘다: 터치 좌표 계산과 어긋나지 않아야 한다. */
    private var fitted: List<Int>? = null

    private fun fitVideo() {
        val tv = video ?: return
        if (videoW <= 0 || videoH <= 0 || tv.width <= 0 || tv.height <= 0) return
        val now = listOf(System.identityHashCode(tv), videoW, videoH, tv.width, tv.height)
        if (now == fitted) return // 장마다 불린다: 크기가 그대로면 할 일이 없다
        fitted = now
        val s = min(tv.width.toFloat() / videoW, tv.height.toFloat() / videoH)
        tv.setTransform(Matrix().apply { setScale(videoW * s / tv.width, videoH * s / tv.height, tv.width / 2f, tv.height / 2f) })
    }

    override fun onVideoHidden() { lastFrameAt = SystemClock.elapsedRealtime() }

    override fun onVideoFrame(width: Int, height: Int) {
        if (!gotFirstFrame) firstFrame()
        lastFrameAt = SystemClock.elapsedRealtime()
        videoW = width; videoH = height
        video?.alpha = 1f
        fitVideo() // 크기가 같으면 값도 같다(링·회전으로 화면 크기가 바뀐 경우도 따라간다)
        view.setVideo(width, height)
    }

    override fun onFrame(bmp: Bitmap) {
        if (!gotFirstFrame) firstFrame()
        lastFrameAt = SystemClock.elapsedRealtime()
        video?.alpha = 0f // 노트북이 JPEG로 보낸다: 남은 옛 영상은 가린다
        view.setFrame(bmp)
    }

    private fun firstFrame() {
        gotFirstFrame = true; status.visibility = View.GONE; exitBtn.visibility = View.GONE
        view.held = false
        resume?.live()
    }

    override fun onCursor() { view.postInvalidateOnAnimation() }

    override fun onInputBlocked(reason: String) {
        app.linkbridge.core.ScreenPerf.BlockNotice.message(reason)?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
    }

    override fun onEnded(reason: String) {
        if (ended) return
        // 끌기·누르고 있던 손가락은 버린다: 다시 이어진 뒤 옛 손짓이 클릭·끌기가 되지 않게.
        view.cancelDrag(); view.held = true; backConfirm.reset()
        if (resume?.lost(reason) == true) { gotFirstFrame = false; lastFrameAt = 0L; status.visibility = View.GONE; exitBtn.visibility = View.VISIBLE; return }
        ended = true
        val msg = when (reason) {
            "user" -> null
            "bg_grace" -> R.string.screen_bg_ended
            "wifi_lost" -> R.string.screen_lost
            "busy" -> R.string.screen_end_busy
            "disabled" -> R.string.screen_end_disabled
            "unsupported" -> R.string.screen_end_unsupported
            "timeout" -> R.string.screen_end_timeout
            "send_failed" -> R.string.screen_end_send
            else -> R.string.screen_end_other
        }
        msg?.let { Toast.makeText(applicationContext, it, Toast.LENGTH_LONG).show() }
        finish()
    }

    private var duplicate = false

    /** 앱 전체가 뒤로 갔다(홈 등): 이 화면이 멈춰 있는 동안이면 유예를 60초로 줄인다(도구 탭에서 홈으로 나간 경우 10분을 기다리지 않게). */
    private val onAppHidden: () -> Unit = {
        if (!ended && !duplicate) { ScreenViewer.inputHeld = true; main.removeCallbacks(graceEnd); main.postDelayed(graceEnd, app.linkbridge.core.ScreenGrace.GRACE_MS) }
    }

    override fun onPause() {
        // 화면 보기를 벗어나면 누르고 있던 끌기를 놓는다(뗌 이벤트가 안 올 수 있다).
        if (::view.isInitialized) view.cancelDrag()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        // 의도: keepOnStop(링에서 다른 조종 화면으로 가는 중)이어도 와이파이 잠금·주사율 요청은 여기서 푼다.
        // 가는 화면(터치패드 등)이 자기 잠금을 잡고, 도구 탭처럼 잠금이 필요 없는 곳에서는 최대 10분 동안 배터리를 쓰지 않게 하려는 것이다.
        // 돌아오면 onStart 가 다시 잡는다. 실기기에서 전환 직후 지연이 튀는지는 확인하지 못했다.
        wifiLock.release(); app.linkbridge.link.RefreshRequest.clear(this)
        resume?.setVisible(false)
        // 링에서 간 화면은 이 세션으로 키를 보낼 수 있다. 홈·전원 버튼으로 벗어난 것이면 입력을 막는다.
        if (!ended && !duplicate && !keepOnStop) ScreenViewer.inputHeld = true
        // 안 보이는 동안 영상이 연결을 차지해 다른 기능이 밀리지 않게 쉰다.
        if (!ended && !duplicate) { main.removeCallbacks(watchdog); ScreenViewer.setVideoPaused(true) }
        // 앱을 떠나도 바로 끊지 않는다(도구 탭을 쓰고 돌아올 수 있게). 돌아오지 않으면 시간이 지난 뒤 끝낸다(영상이 계속 오지 않게).
        if (!ended && !duplicate) { main.removeCallbacks(graceEnd); main.postDelayed(graceEnd, app.linkbridge.core.ScreenGrace.graceMs(keepOnStop, !app.linkbridge.AppVisibility.visible)) }
    }

    override fun onDestroy() {
        wifiLock.release()
        app.linkbridge.AppVisibility.removeOnHidden(onAppHidden)
        main.removeCallbacks(watchdog); main.removeCallbacks(perfTick); main.removeCallbacks(graceEnd)
        // 이미 떠 있는 다른 화면이 세션을 쥐고 있으면(이 화면은 중복으로 곧바로 닫힌 것) 건드리지 않는다.
        if (!duplicate) {
            val mine = resume?.ownsSession != false
            resume?.cancel()
            // 화면이 사라졌는데 세션이 남아 있으면(화면이 시스템에 의해 닫힘 등) 끝낸다.
            if (!ended && mine) ScreenViewer.stop()
            ScreenViewer.detach(this)
            releaseLock()
            // 다른 화면으로 이동 중이면(새 세션이 이미 시작됐으면) 손잡이를 다시 띄우지 않는다.
            if (!ScreenViewer.active) app.linkbridge.link.HandleOverlay.sync(this)
        }
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (dial.handleBack()) { backConfirm.reset(); return } // 링을 닫는 뒤로가기는 '한 번 더' 시간에 넣지 않는다
        if (kbPanel.visibility == View.VISIBLE) { KeyboardPanel.toggle(kbPanel); backConfirm.reset(); return }
        // 연결 중·화면을 기다리는 중에는 확인 없이 바로 끝낸다. 링이 닫혀 있을 때는 첫 번째는 안내, 2초 안에 다시 누르면 나가기.
        if (backConfirm.shouldExit(android.os.SystemClock.elapsedRealtime(), connected = gotFirstFrame)) exit()
        else { backToast?.cancel(); backToast = android.widget.Toast.makeText(this, app.linkbridge.core.BackConfirm.HINT, android.widget.Toast.LENGTH_SHORT).also { it.show() } }
    }
    private val backConfirm = app.linkbridge.core.BackConfirm()
    private var backToast: Toast? = null

    // ───────── 도넛 다이얼 ─────────
    /**
     * 링(2단계): 구조는 [RingCatalog.build](시험 대상), 여기서는 이 화면의 동작만 연결한다.
     * 핸드폰 마우스 전용 항목(마우스 쪽: 커서 속도·진동 / 미래 쪽: 공중 마우스·미래 터치·허공 지휘봉·카메라 손짓)은 [핸드폰 마우스]·[미래 터치]로 가서 쓰도록 이동 항목이 대신한다. 못 쓰는 항목은 회색 + 이유.
     */
    private fun buildDialItems(): List<DialAction> {
        val host = object : AndroidRingHost(this, device) {
            override fun kbOn() = kbPanel.visibility == View.VISIBLE
            override fun toggleKb() { KeyboardPanel.toggle(kbPanel) }
            override fun scrollOn() = view.scrollMode
            override fun toggleScroll() { view.scrollMode = !view.scrollMode }
            override fun qualityLabel() = app.linkbridge.core.ScreenQuality.label(ScreenPerfPrefs.quality(this@ScreenViewerActivity))
            override fun cycleQuality() {
                val ids = app.linkbridge.core.ScreenQuality.ids
                val next = ids[(ids.indexOf(ScreenPerfPrefs.quality(this@ScreenViewerActivity)) + 1) % ids.size]
                ScreenPerfPrefs.setQuality(this@ScreenViewerActivity, next)
                app.linkbridge.ui.Notice.show(this@ScreenViewerActivity, "화질: " + app.linkbridge.core.ScreenQuality.label(next) + " (다음에 화면 보기를 시작할 때부터 적용돼요)")
            }
            override fun exitScreen() { exit() }
            override fun padReason() = RingEnvs.openReason(this@ScreenViewerActivity, device, RingCatalog.CLS_PAD)
            override fun openFuture() {
                val d = device ?: return
                app.linkbridge.ui.DialNav.goIntent(this@ScreenViewerActivity, main, TouchpadActivity.intent(this@ScreenViewerActivity, d).putExtra(TouchpadActivity.EXTRA_FUTURE, "future"), { releaseLock() }, comeBack = false)
                if (resume?.down == true) exit()
            }
        }
        // 노트북이 받지 않는 키 조합은 뺀다. 아직 없는 화면·노트북이 안 받는 기능으로 가는 항목은 회색으로 남긴다.
        ringHost = host
        return DialModel.resolve(RingCatalog.build(RingMode.VIEWER, host), RingEnvs.env(this, device, hasGyro = false))
    }

    /**
     * 링에서 다른 화면으로 간다. 핸드폰 마우스·화면 보기는 같은 화면 세션을 써서 한 번에 하나만 되므로 세션을 끝내고 옮기고,
     * 그 밖의 화면(화면 나누기·창 목록·웹 조작·글과 명령)은 별도 통로를 써서 화면 보기 세션을 그대로 둔 채 그 위에 연다(돌아오면 이어짐).
     */
    private fun openClass(className: String) {
        if (className == RingCatalog.CLS_PAD || className == RingCatalog.CLS_VIEW || className == RingCatalog.CLS_HOLO) { // 창 카드의 확대는 화면 세션을 직접 쓴다
            app.linkbridge.ui.DialNav.go(this, main, className, device) { releaseLock() }
            // 끊긴 동안에는 끝날 세션이 없어 종료 알림이 오지 않는다: 여기서 닫는다.
            if (resume?.down == true) exit()
            return
        }
        val dev = device
        val intent = if (dev == null) null else DialMenuView.build(this, className, dev)
        if (intent == null) { Toast.makeText(this, R.string.dial_open_failed, Toast.LENGTH_LONG).show(); return }
        openKeeping(intent)
    }

    /** 화면 보기 세션을 유지한 채 [intent] 화면을 위에 연다(뒤로 가면 이 화면으로 돌아온다). */
    private fun openKeeping(intent: Intent) {
        releaseLock()
        runCatching { startActivity(intent) }
            .onSuccess { keepOnStop = true }
            .onFailure { Toast.makeText(this, R.string.dial_open_failed, Toast.LENGTH_LONG).show(); applyLock() }
    }

    // ───────── 화면과 터치 ─────────
    private class FrameView(ctx: Context) : View(ctx) {
        private var bmp: Bitmap? = null
        /** 보이는 영상 크기(JPEG 장 또는 H.264 영상). 0이면 아직 없음. */
        private var cw = 0
        private var ch = 0
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val dst = RectF()
        private val main = Handler(Looper.getMainLooper())
        private val slop = ViewConfigurationSlop.of(ctx)
        private var downX = 0f; private var downY = 0f
        /** 이번 끌기에서 노트북에 '누름'을 실제로 보냈는가(검은 띠에서 시작한 끌기는 보내지 않는다). */
        private var pressed = false
        private var mode = 0 // 0 대기, 1 드래그, 2 긴 누름 처리됨, 3 두 손가락 스크롤
        private var lastTapAt = 0L; private var lastTapX = 0f; private var lastTapY = 0f
        private var scrollAcc = 0f; private var lastAvgY = 0f
        /** 끊긴 동안과 그때 닿아 있던 손가락은 무시한다. */
        var held = false
            set(v) { field = v; if (v) swallow = true }
        private var swallow = false
        val isDragging get() = mode == 1 || penTracker.active
        /** 켜면 한 손가락 끌기가 드래그 대신 스크롤이 된다(다이얼 [스크롤 모드]). */
        var scrollMode = false
        private val longPress = Runnable {
            if (mode == 0) {
                mode = 2
                norm(downX, downY)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.click(x, y, 'r'))) }
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }

        private var shownSeq = -1L; private var shownNs = 0L; private var firstDrawPending = false

        fun setFrame(b: Bitmap) {
            bmp = b; cw = b.width; ch = b.height
            shownSeq = ScreenViewer.lastSeq; shownNs = ScreenViewer.lastDecodedNs; firstDrawPending = true
            postInvalidateOnAnimation()
        }

        /** H.264 영상이 뒤 화면에 그려졌다: 그림은 지우고 커서·터치만 맡는다. */
        fun setVideo(w: Int, h: Int) {
            val changed = bmp != null || w != cw || h != ch
            bmp = null; cw = w; ch = h
            if (ScreenViewer.lastSeq != shownSeq) { shownSeq = ScreenViewer.lastSeq; shownNs = ScreenViewer.lastDecodedNs; ScreenViewer.frameShown(shownSeq, shownNs) }
            if (changed) postInvalidateOnAnimation()
        }

        private fun fit() {
            val s = min(width.toFloat() / cw, height.toFloat() / ch)
            val w = cw * s; val h = ch * s
            dst.set((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
        }

        private val hideCursor = Runnable { postInvalidateOnAnimation() }

        override fun onDraw(c: Canvas) {
            if (cw <= 0 || ch <= 0) return
            fit()
            val b = bmp
            if (b != null) {
                c.drawBitmap(b, null, dst, paint)
                if (firstDrawPending) { firstDrawPending = false; ScreenViewer.frameShown(shownSeq, shownNs) }
            }
            // 노트북 커서는 영상과 따로 받아 폰이 직접 그린다(영상이 늦어도 커서는 바로 움직인다). 손가락이 닿은 동안은 손가락 위치를 바로 보인다(예측).
            if (ScreenViewer.cursorOn) {
                val p = ScreenViewer.cursor.position(SystemClock.elapsedRealtime())
                if (p != null && p.visible) {
                    val d = resources.displayMetrics.density
                    CursorArt.draw(c, p.shape, dst.left + dst.width() * p.x / 65535f, dst.top + dst.height() * p.y / 65535f, d * 0.9f, width.toFloat(), height.toFloat())
                    // 손가락을 뗀 뒤 예측을 놓는 때에 한 번 더 그린다.
                    if (p.local) postInvalidateDelayed(ScreenPerf.CursorPredictor.HOLD_MS + 20)
                    // 노트북은 숨겼다는데 조종 중이라 보여 주고 있다: 그 시간이 끝나면 다시 그려 숨긴다(예약은 하나만).
                    val left = ScreenViewer.cursor.hideInMs(SystemClock.elapsedRealtime())
                    if (left > 0) { main.removeCallbacks(hideCursor); main.postDelayed(hideCursor, left + 20) }
                }
                // 보간 중이면(표본 사이를 따라가는 동안) 다음 화면 갱신에도 다시 그린다: 표본 도착 때만 그리면 120Hz 표본도 60Hz·끊김으로 보인다.
                if (ScreenViewer.cursor.animating(SystemClock.elapsedRealtime())) postInvalidateOnAnimation()
            }
        }

        /** 손가락 위치를 0~65535 정규화 좌표로(영상 영역 밖이면 가장자리로 자른다). */
        private fun n65535(x: Float, y: Float): Pair<Int, Int>? {
            if (cw <= 0 || ch <= 0) return null
            fit()
            if (dst.width() <= 0f || dst.height() <= 0f) return null
            val nx = ((x - dst.left) / dst.width()).coerceIn(0f, 1f); val ny = ((y - dst.top) / dst.height()).coerceIn(0f, 1f)
            return (nx * 65535f).toInt() to (ny * 65535f).toInt()
        }

        private fun localCursor(e: MotionEvent) {
            if (!ScreenViewer.cursorOn) return
            n65535(e.x, e.y)?.let { (x, y) -> ScreenViewer.cursor.onLocal(x, y, SystemClock.elapsedRealtime()) }
            postInvalidateOnAnimation()
        }

        private fun norm(x: Float, y: Float): Pair<Int, Int>? {
            if (cw <= 0 || ch <= 0) return null
            return ScreenMessages.toNormalized(x, y, width, height, cw, ch)
        }

        private fun clamped(x: Float, y: Float): Pair<Int, Int>? {
            if (cw <= 0 || ch <= 0) return null
            fit()
            return norm(x.coerceIn(dst.left, dst.right), y.coerceIn(dst.top, dst.bottom))
        }

        /** 끄는 중의 위치: 손가락이 검은 띠로 나가면 가장자리에 붙인다(안 그러면 커서가 끝까지 안 가고 멈춘다). */
        private fun sendMove(x: Float, y: Float) {
            clamped(x, y)?.let { (nx, ny) -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("move", nx, ny))) }
        }

        /** S펜 호버·닿음(켜져 있을 때만). 손가락 경로는 건드리지 않는다. */
        var penOn = true
        // 솎아 내기는 [ScreenViewer.sendInput] 이 한다(최신 위치만, 8ms 간격). 여기서 솎으면 마지막 위치가 빠져 커서가 덜 간 자리에 선다.
        private val pen = app.linkbridge.core.PenHover(hoverIntervalMs = 0, moveIntervalMs = 0)
        private val penTracker = app.linkbridge.core.PenTouchTracker()

        private fun penSend(o: app.linkbridge.core.PenHover.Out?) {
            when (o) {
                is app.linkbridge.core.PenHover.Out.Move -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("move", o.x, o.y)))
                is app.linkbridge.core.PenHover.Out.Down -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("down", o.x, o.y)))
                is app.linkbridge.core.PenHover.Out.Up -> ScreenViewer.sendInput(listOf(ScreenMessages.pointer("up", o.x, o.y)))
                is app.linkbridge.core.PenHover.Out.RightClick -> ScreenViewer.sendInput(listOf(ScreenMessages.click(o.x, o.y, 'r')))
                null -> {}
            }
        }

        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            if (held || !penOn || e.pointerCount < 1 || e.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return super.onGenericMotionEvent(e)
            // 손가락으로 끄는 중(mode != 0)에는 펜 호버가 손가락 경로의 이동·커서를 덮어쓰지 않게 무시한다.
            if (!app.linkbridge.core.PenGuard.hoverAllowed(mode)) return super.onGenericMotionEvent(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    norm(e.x, e.y)?.let { (x, y) -> penSend(pen.hover(x, y, SystemClock.uptimeMillis())) }
                    localCursor(e)
                    return true
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    pen.hoverExit()
                    penEnd()
                    return true
                }
            }
            return super.onGenericMotionEvent(e)
        }

        private fun penEnd() {
            if (ScreenViewer.cursorOn) { ScreenViewer.cursor.onLocalEnd(SystemClock.elapsedRealtime()); postInvalidateOnAnimation() }
        }

        /** 펜 포인터 기준으로 처리한다(손바닥이 같이 닿아도 펜 id 만 따른다). */
        private fun penTouch(e: MotionEvent): Boolean {
            val idx = if (penTracker.active) e.findPointerIndex(penTracker.penId) else e.actionIndex
            // 닿은 채 띠로 나가면 가장자리에 붙인다. 띠에서 새로 닿는 것은 누름이 아니다.
            val p = if (idx < 0) null else if (pen.touching) clamped(e.getX(idx), e.getY(idx)) else norm(e.getX(idx), e.getY(idx))
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    // 손바닥이 먼저 닿아 손가락 경로가 시작됐으면 그것을 마감하고 펜 경로로 넘어온다.
                    main.removeCallbacks(longPress)
                    if (mode == 1) endDrag(downX, downY)
                    mode = 0
                    if (p != null && penTracker.onPointerDown(e.getPointerId(e.actionIndex), true)) {
                        pen.down(p.first, p.second, e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0).forEach { penSend(it) }
                    }
                    localCursor(e)
                }
                MotionEvent.ACTION_MOVE -> if (p != null) { penSend(pen.move(p.first, p.second, SystemClock.uptimeMillis())); localCursor(e) }
                MotionEvent.ACTION_POINTER_UP -> {
                    // 펜이 먼저 떨어지면 반드시 마감(안 하면 노트북에 누름이 남는다). 손바닥이 떨어지는 것은 무시.
                    if (penTracker.onPointerUp(e.getPointerId(e.actionIndex), e.pointerCount - 1)) {
                        penSend(if (p != null) pen.up(p.first, p.second) else pen.cancel()); penEnd()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    penSend(if (p != null) pen.up(p.first, p.second) else pen.cancel())
                    penTracker.onAllUp(); penEnd()
                }
                MotionEvent.ACTION_CANCEL -> { penSend(pen.cancel()); penTracker.onAllUp(); penEnd() }
            }
            return true
        }

        /** 끌기를 끝낸다. 손가락이 영상 밖(검은 띠)에서 떨어져도 '떼기'는 반드시 간다(안 그러면 노트북 버튼이 눌린 채 남는다). */
        private fun endDrag(x: Float, y: Float) {
            ScreenViewer.sendInput(listOf(ScreenMessages.dragEnd(norm(x, y))))
        }

        /** 화면을 벗어날 때(뒤로 감·다른 화면·세션 끝): 진행 중인 손가락·펜 끌기를 놓고 상태를 처음으로. */
        fun cancelDrag() {
            main.removeCallbacks(longPress)
            if (mode == 1) endDrag(downX, downY)
            mode = 0
            penSend(pen.cancel()); penTracker.reset()
        }

        override fun onDetachedFromWindow() {
            main.removeCallbacks(longPress); main.removeCallbacks(hideCursor)
            penSend(pen.cancel()); penTracker.reset()
            super.onDetachedFromWindow()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val am = e.actionMasked
            if (am == MotionEvent.ACTION_DOWN && !held) swallow = false
            if (swallow) return true
            // 터치·펜을 화면 박자에 묶지 않고 오는 대로 받는다.
            if (am == MotionEvent.ACTION_DOWN) requestUnbufferedDispatch(e)
            if (penTracker.active) return penTouch(e)
            if (penOn && (am == MotionEvent.ACTION_DOWN || am == MotionEvent.ACTION_POINTER_DOWN) && e.getToolType(e.actionIndex) == MotionEvent.TOOL_TYPE_STYLUS) {
                if (penTouch(e) && penTracker.active) return true
            }
            // 펜이 끝난 뒤 남은 손바닥의 나머지 이벤트는 클릭·스크롤로 바뀌지 않게 삼킨다.
            if (!penTracker.fingerMayHandle(am == MotionEvent.ACTION_DOWN, am == MotionEvent.ACTION_UP || am == MotionEvent.ACTION_CANCEL)) return true
            if (e.pointerCount == 1 && (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_MOVE)) localCursor(e)
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (ScreenViewer.cursorOn) { ScreenViewer.cursor.onLocalEnd(SystemClock.elapsedRealtime()); postInvalidateOnAnimation() }
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; mode = 0
                    // 노트북 커서를 닿은 자리로 바로 데려온다(누르지는 않는다): 끌기로 정해질 때까지 기다리면 움직이기 시작할 때 커서가 훌쩍 건너뛴다.
                    if (e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && norm(e.x, e.y) != null) sendMove(e.x, e.y)
                    main.postDelayed(longPress, 500)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    main.removeCallbacks(longPress)
                    if (mode == 1) endDrag(e.getX(0), e.getY(0))
                    mode = 3; scrollAcc = 0f; lastAvgY = (e.getY(0) + e.getY(1)) / 2f
                }
                MotionEvent.ACTION_MOVE -> {
                    if (mode == 3 && e.pointerCount >= 2) {
                        val avg = (e.getY(0) + e.getY(1)) / 2f
                        scrollAcc += avg - lastAvgY; lastAvgY = avg
                        val step = 40f * resources.displayMetrics.density
                        val n = (scrollAcc / step).toInt()
                        if (n != 0) {
                            scrollAcc -= n * step
                            norm(e.getX(0), e.getY(0))?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.scroll(x, y, n))) }
                        }
                    } else if (mode == 4) {
                        scrollAcc += e.y - lastAvgY; lastAvgY = e.y
                        val step = 40f * resources.displayMetrics.density
                        val n = (scrollAcc / step).toInt()
                        if (n != 0) {
                            scrollAcc -= n * step
                            norm(e.x, e.y)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.scroll(x, y, n))) }
                        }
                    } else if (mode == 0 && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) {
                        main.removeCallbacks(longPress)
                        if (scrollMode) { mode = 4; scrollAcc = 0f; lastAvgY = downY }
                        // 짧은 탭의 손 미끄러짐은 끌기로 치지 않는다(뗄 때 누른 자리를 클릭).
                        else if (app.linkbridge.core.TouchRules.startsDrag(e.eventTime - e.downTime, max(abs(e.x - downX), abs(e.y - downY)), slop)) {
                            mode = 1
                            pressed = false
                            norm(downX, downY)?.let { (x, y) -> pressed = true; ScreenViewer.sendInput(listOf(ScreenMessages.pointer("down", x, y))) }
                            if (pressed) sendMove(e.x, e.y) // 기다리는 동안 손가락이 간 만큼 바로 따라간다
                        }
                    } else if (mode == 1) {
                        if (pressed) sendMove(e.x, e.y) // 보내는 쪽이 최신 위치만 8ms 간격으로 내보내므로 여기서는 솎지 않는다
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    when (mode) {
                        0 -> {
                            // 두 번 빠르게 탭하면 첫 탭 위치에 한 번 더 클릭해 윈도우가 더블클릭(앱 열기)으로 받게 한다.
                            val now = SystemClock.uptimeMillis()
                            val dbl = now - lastTapAt < 400 && abs(downX - lastTapX) < slop * 4 && abs(downY - lastTapY) < slop * 4
                            val (px, py) = if (dbl) lastTapX to lastTapY else downX to downY
                            norm(px, py)?.let { (x, y) -> ScreenViewer.sendInput(listOf(ScreenMessages.click(x, y))) }
                            if (dbl) lastTapAt = 0L else { lastTapAt = now; lastTapX = downX; lastTapY = downY }
                        }
                        1 -> endDrag(e.x, e.y)
                    }
                    mode = 0
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (mode == 1) endDrag(e.x, e.y)
                    mode = 0
                }
            }
            return true
        }
    }

    private object ViewConfigurationSlop {
        fun of(c: Context): Float = max(8f, android.view.ViewConfiguration.get(c).scaledTouchSlop.toFloat())
    }

    companion object {
        /** 이 앱이 건 앱 고정이 남아 있는가(화면이 다시 만들어져도 이어진다). */
        @Volatile private var weLocked = false
        const val EXTRA_DEVICE = "device"
        const val EXTRA_CONTROL = "control"
        /** 홈·최근 앱으로 나간 뒤 이만큼 안 돌아오면 세션을 끝낸다. */
        const val GRACE_MS = app.linkbridge.core.ScreenGrace.GRACE_MS
        /** 링에서 도구·다른 조종 화면으로 간 뒤 이만큼 안 돌아오면 세션을 끝낸다. */
        const val KEEP_MS = 10 * 60_000L
        /** 이미 열려 있는 화면 보기로 돌아가는 인텐트(세션이 없으면 아무것도 하지 않고 닫힌다). */
        fun resumeIntent(c: Context): Intent =
            // 지금 세션이 핸드폰 마우스(영상 없음)면 그 화면으로: 화면 보기가 그 세션을 열면 그림 없는 화면이 된다.
            if (ScreenViewer.videoSession) Intent(c, ScreenViewerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            else Intent(c, TouchpadActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        @JvmOverloads fun intent(c: Context, deviceId: String, control: Boolean = true) =
            Intent(c, ScreenViewerActivity::class.java).putExtra(EXTRA_DEVICE, deviceId).putExtra(EXTRA_CONTROL, control)
    }
}
