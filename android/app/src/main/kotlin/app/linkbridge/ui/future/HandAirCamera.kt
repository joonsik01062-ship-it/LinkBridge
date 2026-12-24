package app.linkbridge.ui.future

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.linkbridge.core.AirEngine
import app.linkbridge.core.AirMode
import app.linkbridge.core.AirOut
import app.linkbridge.core.CamLifecycleModel
import app.linkbridge.core.HandIdleLock
import app.linkbridge.core.HandPt
import app.linkbridge.ui.tools.cam.camBg
import app.linkbridge.ui.tools.cam.uprightBitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer

/** 카메라를 못 켠 이유(사용자에게 한국어로 그대로 보여 준다). */
enum class AirFail(val msg: String) {
    PERMISSION("카메라 권한이 없어요. 설정 > 앱 > LinkBridge > 권한에서 카메라를 허용해 주세요."),
    IN_USE("다른 앱이 카메라를 쓰고 있어요. 그 앱을 닫고 다시 켜 주세요."),
    DISABLED("카메라가 꺼져 있어요(기기 정책·방해 금지·개인정보 보호 설정일 수 있어요)."),
    UNSUPPORTED("이 폰에는 쓸 수 있는 앞 카메라가 없어요."),
    MODEL("손 인식 모델을 불러오지 못했어요. 앱을 다시 켜 보세요."),
    OTHER("카메라를 시작하지 못했어요. 잠시 뒤 다시 시도해 주세요."),
}

/** MediaPipe Gesture Recognizer 번들(assets/models/gesture_recognizer.task)로 **최대 두 손**의 랜드마크 21개씩을 읽는다. 분석 스레드 하나에서만 부른다. */
class HandAirTracker(ctx: Context) : AutoCloseable {
    private var rec: GestureRecognizer? = null
    var error: String? = null; private set
    private var lastTs = 0L
    val ready: Boolean get() = rec != null

    init {
        try {
            val o = GestureRecognizer.GestureRecognizerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("models/gesture_recognizer.task").build())
                .setRunningMode(RunningMode.VIDEO).setNumHands(2)
                .setMinHandDetectionConfidence(0.5f).setMinHandPresenceConfidence(0.5f).setMinTrackingConfidence(0.5f).build()
            rec = GestureRecognizer.createFromOptions(ctx.applicationContext, o)
        } catch (t: Throwable) { error = "손 인식 모델을 불러오지 못했어요(${t.javaClass.simpleName})" }
    }

    /** 똑바로 선 비트맵 → 손마다 랜드마크. 실패하면 빈 목록. */
    fun process(bmp: Bitmap): List<List<HandPt>> {
        val r = rec ?: return emptyList()
        val ts = maxOf(SystemClock.uptimeMillis(), lastTs + 1).also { lastTs = it }
        return try { r.recognizeForVideo(BitmapImageBuilder(bmp).build(), ts).landmarks().map { l -> l.map { HandPt(it.x(), it.y()) } } } catch (t: Throwable) { emptyList() }
    }

    override fun close() { runCatching { rec?.close() }; rec = null }
}

/**
 * CameraX 에 줄 수명주기. 상태 이동 규칙은 lbcore [CamLifecycleModel] 이 정한다:
 * androidx lifecycle 2.8.7 의 LifecycleRegistry 는 INITIALIZED 에서 곧바로 DESTROYED 로 가면 IllegalStateException
 * ("State must be at least CREATED to move to DESTROYED")을 던지므로, 모델 로드 중·모델 실패 뒤 stop() 도 한 단계씩 간다. 메인 스레드에서만 부른다.
 */
private class AirLifecycle : LifecycleOwner {
    private val reg = LifecycleRegistry(this)
    private val model = CamLifecycleModel()
    override val lifecycle: Lifecycle get() = reg
    fun start() { if (model.startTarget() != null) reg.currentState = Lifecycle.State.STARTED }
    fun stop() {
        for (s in model.stopSteps()) {
            runCatching { reg.currentState = when (s) { CamLifecycleModel.S.CREATED -> Lifecycle.State.CREATED; else -> Lifecycle.State.DESTROYED } }
        }
    }
}

/**
 * 미래 터치의 허공 포인터용 카메라: CameraX(앞 카메라, **미리보기 없이 분석만**) + [HandAirTracker] + lbcore [AirEngine].
 * - 분석 약 25fps, 손이 1.5초 이상 안 보이면 5fps 로 낮춤(전력·발열). 켜 있는 동안만 돌고 [stop] 이 카메라를 풀고 눌린 버튼을 뗀다.
 * - 영상은 저장·전송하지 않는다(프레임은 분석 뒤 버림). 화면에는 [HandAirOverlay] 의 골격만 그린다.
 * - 엔진은 메인 스레드에서만 만진다(분석 스레드는 랜드마크만 넘김). [onOut] 은 메인 스레드, 잠금 중에도 버튼 떼기는 반드시 전달돼야 한다.
 * - 실패는 [AirFail] 이유로 [onFail] 에 알린다. [AirFail.MODEL] 이면 호출 쪽이 간이 Camera2 모드로 바꾼다.
 */
class HandAirCamera(
    private val act: Activity,
    private val onOut: (List<AirOut>) -> Unit,
    private val onFail: (AirFail) -> Unit,
    private val onSeen: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    val overlay = HandAirOverlay(act)
    val engine = AirEngine(3)
    private var life: AirLifecycle? = null
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var tracker: HandAirTracker? = null
    @Volatile private var gen = 0
    @Volatile private var lastAnalyze = 0L
    @Volatile private var lastHandAt = 0L
    private var lastRotCheck = 0L
    var running = false; private set
    /** 손이 [HandIdleLock.afterMs] 동안 안 보이면(옵션) 호출 쪽이 미래 터치를 잠그게 알린다. 손이 한 번 보인 뒤부터만 센다. */
    val idleLock = HandIdleLock(3000L)
    @Volatile var autoLockOnIdle = true
    var onIdleLock: () -> Unit = {}
    private val tickRun = object : Runnable { override fun run() { if (running) {
        val now = SystemClock.uptimeMillis()
        send(engine.tick(now))
        if (idleLock.shouldLock(now, autoLockOnIdle)) { onIdleLock(); if (!running) return }
        main.postDelayed(this, 250)
    } } }

    fun attach(root: FrameLayout) { root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }

    fun setSensitivity(level: Int) = engine.setSensitivity(level)
    /** 분석 스레드 밖(메인)에서만 부른다. */

    private fun send(o: List<AirOut>) { if (o.isNotEmpty()) onOut(o) }

    private fun display(): Int = act.window.decorView.display?.rotation ?: android.view.Surface.ROTATION_0

    fun start() {
        if (running) return
        if (!act.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) { onFail(AirFail.UNSUPPORTED); return }
        running = true
        idleLock.reset()
        val my = ++gen
        val lo = AirLifecycle().also { life = it }
        camBg.execute {
            val t = tracker ?: HandAirTracker(act).also { tracker = it }
            if (!t.ready) { main.post { if (my == gen) { running = false; dropLife(); onFail(AirFail.MODEL) } }; return@execute }
            main.post { if (my == gen) bind(lo, my) }
        }
    }

    private fun bind(lo: AirLifecycle, my: Int) {
        val fut = ProcessCameraProvider.getInstance(act)
        fut.addListener({
            if (my != gen) return@addListener
            runCatching {
                val p = fut.get(); provider = p
                if (!p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) { running = false; dropLife(); onFail(AirFail.UNSUPPORTED); return@addListener }
                val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).setTargetRotation(display()).build()
                an.setAnalyzer(camBg) { img -> try { analyze(img.uprightBitmap(), my) } catch (_: Throwable) { } finally { img.close() } }
                analysis = an
                p.unbindAll()
                lo.start()
                val cam = p.bindToLifecycle(lo, CameraSelector.DEFAULT_FRONT_CAMERA, an)
                engine.release()
                main.removeCallbacks(tickRun); main.postDelayed(tickRun, 250)
                cam.cameraInfo.cameraState.observe(lo) { st ->
                    val e = st.error ?: return@observe
                    if (my != gen) return@observe
                    val why = when (e.code) {
                        CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE -> AirFail.IN_USE
                        CameraState.ERROR_CAMERA_DISABLED, CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> AirFail.DISABLED
                        CameraState.ERROR_STREAM_CONFIG -> AirFail.UNSUPPORTED
                        else -> AirFail.OTHER
                    }
                    if (e.code != CameraState.ERROR_OTHER_RECOVERABLE_ERROR) { stop(); onFail(why) } // 복구 가능한 오류는 CameraX 가 스스로 다시 시도
                }
            }.onFailure { running = false; dropLife(); onFail(if (it is SecurityException) AirFail.PERMISSION else AirFail.OTHER) }
        }, ContextCompat.getMainExecutor(act))
    }

    /** 분석 스레드. 간격 25fps(손이 보이면) / 5fps(한동안 안 보이면). */
    private fun analyze(bmp: Bitmap, my: Int) {
        try {
            if (my != gen) return
            val now = SystemClock.uptimeMillis()
            val gap = if (now - lastHandAt < 1500) 38L else 190L
            if (now - lastAnalyze < gap) return
            lastAnalyze = now
            if (now - lastRotCheck > 1000) { lastRotCheck = now; val r = display(); analysis?.let { if (it.targetRotation != r) it.targetRotation = r } }
            val t = tracker ?: return
            val hs = t.process(bmp)
            if (hs.isNotEmpty()) lastHandAt = now
            val w = bmp.width; val h = bmp.height
            main.post {
                if (my != gen) return@post
                val outs = engine.feed(now, hs)
                val mode = engine.mode
                overlay.set(hs, w, h, mode, engine.progress, (if (hs.isEmpty()) AirMode.IDLE.label else mode.label))
                if (hs.isNotEmpty()) { idleLock.seen(SystemClock.uptimeMillis()); onSeen() }
                if (outs.any { it is AirOut.Button && it.action != "up" || it is AirOut.Key || it is AirOut.Zoom }) overlay.burst()
                send(outs)
            }
        } finally { bmp.recycle() }
    }

    /** 시작하다 만 수명주기를 안전하게 정리한다(INITIALIZED 상태여도 크래시하지 않는다). */
    private fun dropLife() { runCatching { life?.stop() }; life = null }

    /** 카메라를 끄고 눌린 버튼을 뗀다. 몇 번 불러도 안전하다. */
    fun stop() {
        gen++
        val was = running
        running = false
        main.removeCallbacks(tickRun)
        runCatching { provider?.unbindAll() }
        dropLife(); analysis = null
        overlay.clear()
        val rel = engine.release()
        if (was || rel.isNotEmpty()) send(rel)
    }

    /** 모델·네이티브 자원까지 놓는다(화면을 완전히 떠날 때). */
    fun release() { stop(); camBg.execute { tracker?.close(); tracker = null } }
}
