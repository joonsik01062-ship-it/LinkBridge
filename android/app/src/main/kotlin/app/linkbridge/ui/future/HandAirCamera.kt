package app.linkbridge.ui.future

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.linkbridge.core.AirDiag
import app.linkbridge.core.AirEngine
import app.linkbridge.core.AirOut
import app.linkbridge.core.CamLifecycleModel
import app.linkbridge.core.HandFrame
import app.linkbridge.core.HandIdleLock
import app.linkbridge.core.MoveSmoother
import app.linkbridge.ui.tools.cam.HandTracker
import app.linkbridge.ui.tools.cam.camBg
import app.linkbridge.ui.tools.cam.uprightBitmap

/** 카메라를 못 켠 이유(사용자에게 한국어로 그대로 보여 준다). */
enum class AirFail(val msg: String) {
    PERMISSION("카메라 권한이 없어요. 설정 > 앱 > LinkBridge > 권한에서 카메라를 허용해 주세요."),
    IN_USE("다른 앱이 카메라를 쓰고 있어요. 그 앱을 닫고 다시 켜 주세요."),
    DISABLED("카메라가 꺼져 있어요(기기 정책·방해 금지·개인정보 보호 설정일 수 있어요)."),
    UNSUPPORTED("이 폰에는 쓸 수 있는 앞 카메라가 없어요."),
    MODEL("손 인식 모델을 불러오지 못해 카메라 손짓을 켤 수 없어요. 앱을 다시 켜 보세요."),
    OTHER("카메라를 시작하지 못했어요. 잠시 뒤 다시 시도해 주세요."),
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
 * 미래 터치의 허공 포인터용 카메라: CameraX(앞 카메라, 미리보기 + 분석) + [HandTracker] + lbcore [AirEngine].
 * - 손이 보이면 카메라가 주는 프레임을 모두(최대 약 30fps) 분석, 1.5초 이상 안 보이면 약 6fps 로 낮춤(전력·발열). 커서 이동은 [MoveSmoother] 로 약 60Hz 로 나눠 보낸다. 켜 있는 동안만 돌고 [stop] 이 카메라를 풀고 눌린 버튼을 뗀다.
 * - 영상은 저장·전송하지 않는다(프레임은 분석 뒤 버림). 화면 아래에 [HandPanel](미리보기·관절 점·큰 상태 글)을 띄운다.
 * - 엔진은 메인 스레드에서만 만진다(분석 스레드는 랜드마크만 넘김). [onOut] 은 메인 스레드, 잠금 중에도 버튼 떼기는 반드시 전달돼야 한다.
 * - 실패는 [AirFail] 이유로 [onFail] 에 알린다.
 */
class HandAirCamera(
    private val act: Activity,
    private val onOut: (List<AirOut>) -> Unit,
    private val onFail: (AirFail) -> Unit,
    private val onSeen: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val panel = HandPanel(act)
    val engine = AirEngine(3)
    private var life: AirLifecycle? = null
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var tracker: HandTracker? = null
    @Volatile private var gen = 0
    @Volatile private var lastAnalyze = 0L
    @Volatile private var lastHandAt = 0L
    private var lastRotCheck = 0L
    private var lastLightAt = 0L
    /** 메인 스레드에서만. */
    private val smooth = MoveSmoother()
    private val diag = AirDiag()
    private var smoothPosted = false
    private val smoothRun = object : Runnable { override fun run() {
        smoothPosted = false
        smooth.tick(SystemClock.uptimeMillis())?.let { onOut(listOf(AirOut.Move(it.first, it.second))) }
        postSmooth()
    } }
    private fun postSmooth() { if (!smoothPosted && smooth.pending) { smoothPosted = true; main.postDelayed(smoothRun, MoveSmoother.STEP_MS) } }
    @Volatile private var gpu = false
    var running = false; private set
    /** 손이 [HandIdleLock.afterMs] 동안 안 보이면(옵션) 호출 쪽이 미래 터치를 잠그게 알린다. 손이 한 번 보인 뒤부터만 센다. */
    val idleLock = HandIdleLock(3000L)
    @Volatile var autoLockOnIdle = true
    var onIdleLock: () -> Unit = {}
    private val tickRun = object : Runnable { override fun run() { if (running) {
        val now = SystemClock.uptimeMillis()
        send(engine.tick(now))
        panel.stats(diag.line(now, engine.mode, gpu))
        if (idleLock.shouldLock(now, autoLockOnIdle)) { onIdleLock(); if (!running) return }
        main.postDelayed(this, 250)
    } } }

    fun attach(root: FrameLayout) = panel.attach(root)

    fun setSensitivity(level: Int) = engine.setSensitivity(level)
    /** 분석 스레드 밖(메인)에서만 부른다. */

    /** 이동은 잘게 나눠, 버튼·휠은 앞선 이동을 마저 보낸 뒤 바로. */
    private fun send(o: List<AirOut>) {
        for (e in o) {
            if (e is AirOut.Move) {
                val now = SystemClock.uptimeMillis()
                smooth.offer(now, e.dx, e.dy)
                smooth.tick(now)?.let { onOut(listOf(AirOut.Move(it.first, it.second))) }
                postSmooth()
            } else {
                smooth.flush()?.let { onOut(listOf(AirOut.Move(it.first, it.second))) }
                onOut(listOf(e))
            }
        }
    }

    private fun stopSmooth() { main.removeCallbacks(smoothRun); smoothPosted = false; smooth.clear() }

    /** 손가락이 닿는 등 지금 바로 멈춰야 할 때: 남은 이동은 버리고, 눌린 버튼을 떼는 출력만 돌려준다. */
    fun releaseNow(): List<AirOut> { stopSmooth(); return engine.release() }

    private fun display(): Int = act.window.decorView.display?.rotation ?: android.view.Surface.ROTATION_0

    fun start() {
        if (running) return
        if (!act.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)) { onFail(AirFail.UNSUPPORTED); return }
        running = true
        idleLock.reset()
        val my = ++gen
        val lo = AirLifecycle().also { life = it }
        camBg.execute {
            val t = tracker ?: HandTracker(act, CONFIDENCE, tryGpu = true).also { tracker = it }
            gpu = t.gpu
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
                // 미리보기와 분석을 같은 4:3 으로 맞춰 관절 점이 영상 위 손에 겹치게 한다.
                val ratio = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
                val prev = Preview.Builder().setResolutionSelector(ratio).setTargetRotation(display()).build().also { it.surfaceProvider = panel.preview.surfaceProvider }
                // 손 모델 입력은 작아서 640×480 이면 충분하다. 더 크면 변환·회전만 느려진다.
                val small = ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
                val an = ImageAnalysis.Builder().setResolutionSelector(small).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).setTargetRotation(display()).build()
                an.setAnalyzer(camBg) { img -> try { if (due(my)) analyze(img.uprightBitmap(), my) } catch (_: Throwable) { } finally { img.close() } }
                analysis = an
                p.unbindAll()
                lo.start()
                panel.show() // 미리보기 표면이 만들어지려면 먼저 보여야 한다
                val cam = p.bindToLifecycle(lo, CameraSelector.DEFAULT_FRONT_CAMERA, prev, an)
                engine.release(); stopSmooth(); diag.reset()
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
            }.onFailure { running = false; panel.hide(); dropLife(); onFail(if (it is SecurityException) AirFail.PERMISSION else AirFail.OTHER) }
        }, ContextCompat.getMainExecutor(act))
    }

    /** 분석 스레드. 이번 프레임을 볼 차례인가: 비트맵 변환·회전 **전에** 거른다. */
    private fun due(my: Int): Boolean {
        if (my != gen) return false
        val now = SystemClock.uptimeMillis()
        // 30fps 프레임(33ms 간격)은 모두 통과시킨다. 문턱을 33ms 보다 크게 잡으면 절반이 버려진다.
        val gap = if (now - lastHandAt < 1500) 25L else 150L
        if (now - lastAnalyze < gap) return false
        lastAnalyze = now
        return true
    }

    /** 분석 스레드. */
    private fun analyze(bmp: Bitmap, my: Int) {
        try {
            val now = lastAnalyze
            if (now - lastRotCheck > 1000) { lastRotCheck = now; val r = display(); analysis?.let { if (it.targetRotation != r) it.targetRotation = r } }
            val light = if (now - lastLightAt > 500) { lastLightAt = now; luma(bmp) } else -1
            val t = tracker ?: return
            val r = t.process(bmp)
            gpu = t.gpu
            val done = SystemClock.uptimeMillis()
            if (r != null) lastHandAt = now
            val w = bmp.width; val h = bmp.height
            main.post {
                if (my != gen) return@post
                // 손이 있는지는 모델의 존재·추적 문턱이 이미 거른다. 결과의 score 는 '왼손/오른손' 확신도라서 여기서 쓰면 보이는 손을 버리게 된다.
                val outs = engine.feed(now, r?.let { HandFrame(it.landmarks, it.world, 1f, w.toFloat() / h) })
                diag.ran(done, done - now, r != null)
                if (light >= 0) diag.light(light)
                val mode = engine.mode
                panel.set(r?.landmarks, w, h, mode)
                if (mode.handSeen) { idleLock.seen(SystemClock.uptimeMillis()); onSeen() }
                send(outs)
            }
        } finally { bmp.recycle() }
    }

    /** 화면 평균 밝기(0~255): 16×12 점만 뽑는다. */
    private fun luma(b: Bitmap): Int {
        var sum = 0
        for (j in 0 until 12) for (i in 0 until 16) {
            val c = b.getPixel((2 * i + 1) * b.width / 32, (2 * j + 1) * b.height / 24)
            sum += (((c shr 16) and 255) * 3 + ((c shr 8) and 255) * 6 + (c and 255)) / 10
        }
        return sum / 192
    }

    /** 시작하다 만 수명주기를 안전하게 정리한다(INITIALIZED 상태여도 크래시하지 않는다). */
    private fun dropLife() { runCatching { life?.stop() }; life = null }

    /** 카메라를 끄고 눌린 버튼을 뗀다. 몇 번 불러도 안전하다. */
    fun stop() {
        gen++
        val was = running
        running = false
        main.removeCallbacks(tickRun)
        stopSmooth()
        runCatching { provider?.unbindAll() }
        dropLife(); analysis = null
        panel.hide()
        val rel = engine.release()
        if (was || rel.isNotEmpty()) send(rel)
    }

    /** 모델·네이티브 자원까지 놓는다(화면을 완전히 떠날 때). */
    fun release() { stop(); camBg.execute { tracker?.close(); tracker = null } }

    private companion object { const val CONFIDENCE = 0.5f }
}
