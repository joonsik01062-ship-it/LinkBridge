package app.linkbridge.ui.tools.cam

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import app.linkbridge.core.FillCenter
import app.linkbridge.core.HandGesture
import app.linkbridge.core.HandOut
import app.linkbridge.core.HandPt
import app.linkbridge.core.HandRemote
import app.linkbridge.core.HandShape
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer

/**
 * MediaPipe Gesture Recognizer(번들 모델 assets/models/gesture_recognizer.task)로 한 손의 21개 랜드마크를 읽는다.
 * 모양 판정은 MediaPipe 의 기본 제스처 이름이 아니라 lbcore 의 [HandGesture] 가 랜드마크로 직접 한다(시험 가능). 기본 이름은 화면 표시용으로만 쓴다.
 * 모델을 못 불러오면 [error] 에 이유가 남고 [process] 는 null 만 준다 — 호출 쪽이 간이 모드로 바꾼다.
 */
class HandTracker(ctx: Context) : AutoCloseable {
    class Result(val landmarks: List<HandPt>, val cannedName: String?, val imgW: Int, val imgH: Int)

    private var rec: GestureRecognizer? = null
    var error: String? = null; private set
    private var lastTs = 0L

    init {
        try {
            val opts = GestureRecognizer.GestureRecognizerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.5f).setMinHandPresenceConfidence(0.5f).setMinTrackingConfidence(0.5f)
                .build()
            rec = GestureRecognizer.createFromOptions(ctx.applicationContext, opts)
        } catch (t: Throwable) {
            error = "손 인식 모델을 불러오지 못했어요(${t.javaClass.simpleName})"
        }
    }

    val ready: Boolean get() = rec != null

    /** 똑바로 선 비트맵 한 장 → 손이 있으면 랜드마크. 분석 스레드 하나에서만 부른다. */
    fun process(bmp: Bitmap): Result? {
        val r = rec ?: return null
        val ts = maxOf(SystemClock.uptimeMillis(), lastTs + 1).also { lastTs = it }
        return try {
            val res = r.recognizeForVideo(BitmapImageBuilder(bmp).build(), ts)
            val lm = res.landmarks().firstOrNull() ?: return null
            Result(lm.map { HandPt(it.x(), it.y()) }, res.gestures().firstOrNull()?.firstOrNull()?.categoryName(), bmp.width, bmp.height)
        } catch (t: Throwable) { null }
    }

    override fun close() { runCatching { rec?.close() }; rec = null }

    companion object { const val MODEL = "models/gesture_recognizer.task" }
}

/** 아이언맨 풍 손 오버레이: 21개 점·뼈대·손끝 강조·1초 유지 진행 링. 영상 위에 겹쳐 그린다(PreviewView 와 같은 크기, FILL_CENTER). */
class HandOverlayView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x5500E5FF; strokeWidth = 7f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E5FF.toInt(); strokeWidth = 2.2f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val tip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFC107.toInt(); style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF5252.toInt(); strokeWidth = 4f * d; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f * d; setShadowLayer(3f * d, 0f, 0f, Color.BLACK) }
    private var lms: List<HandPt>? = null
    private var iw = 0; private var ih = 0
    private var label = ""
    private var prog = 0f
    var mirror = true

    /** 메인 스레드에서 부른다. */
    fun set(l: List<HandPt>?, imgW: Int, imgH: Int, text: String, progress: Float) {
        lms = l; iw = imgW; ih = imgH; label = text; prog = progress; invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (label.isNotEmpty()) c.drawText(label, 8f * d, 18f * d, txt)
        val l = lms ?: return
        val m = FillCenter.map(iw, ih, width.toFloat(), height.toFloat(), mirror) ?: return
        fun px(i: Int) = m.x(l[i].x * iw)
        fun py(i: Int) = m.y(l[i].y * ih)
        for ((a, b) in CONN) { c.drawLine(px(a), py(a), px(b), py(b), glow); c.drawLine(px(a), py(a), px(b), py(b), line) }
        for (i in l.indices) c.drawCircle(px(i), py(i), (if (i in TIPS) 5f else 3.2f) * d, if (i in TIPS) tip else dot)
        if (prog > 0f) {
            val r = 26f * d
            c.drawArc(RectF(px(0) - r, py(0) - r, px(0) + r, py(0) + r), -90f, 360f * prog, false, ring)
        }
    }

    companion object {
        val TIPS = setOf(4, 8, 12, 16, 20)
        val CONN = listOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 4, 0 to 5, 5 to 6, 6 to 7, 7 to 8, 5 to 9, 9 to 10, 10 to 11, 11 to 12,
            9 to 13, 13 to 14, 14 to 15, 15 to 16, 13 to 17, 17 to 18, 18 to 19, 19 to 20, 0 to 17,
        )
    }
}

private class OwnLifecycle : LifecycleOwner {
    private val reg = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = reg
    fun start() { reg.currentState = Lifecycle.State.STARTED }
    fun stop() { reg.currentState = Lifecycle.State.DESTROYED }
}

/**
 * 미래 터치용 손 카메라(CameraX + [HandTracker] + lbcore [HandRemote]). 활동(Activity)에 의존하지 않는 자체 생명주기를 쓰고,
 * [stop] 이 불리면(화면 떠남·잠금) 카메라를 풀고 잡고 있던 버튼을 놓는다. 영상은 저장하지 않는다.
 * 모델을 못 불러오면 [onModelFail] 을 부른다(호출 쪽이 간이 Camera2 모드로 바꾼다).
 */
class HandCamera(
    private val act: Activity,
    private val onOut: (List<HandOut>) -> Unit,
    private val onModelFail: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val d = act.resources.displayMetrics.density
    private val preview = PreviewView(act).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    private val overlay = HandOverlayView(act)
    private val box = FrameLayout(act).apply { visibility = View.GONE; setBackgroundColor(Color.BLACK); alpha = 0.92f }
    private var life: OwnLifecycle? = null
    private var provider: ProcessCameraProvider? = null
    private var tracker: HandTracker? = null
    private val remote = HandRemote()
    @Volatile private var gen = 0
    var running = false; private set
    @Volatile private var lastAnalyze = 0L

    /** 화면 오른쪽 아래에 작은 미리보기 칸을 붙인다(보이는 동안 항상 카메라가 켜진 것). */
    fun attach(root: FrameLayout) {
        box.addView(preview, FrameLayout.LayoutParams(-1, -1))
        box.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        root.addView(box, FrameLayout.LayoutParams((150 * d).toInt(), (200 * d).toInt(), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, (8 * d).toInt(), (56 * d).toInt()) })
    }

    fun start() {
        if (running) return
        running = true
        val my = ++gen
        val lo = OwnLifecycle().also { life = it }
        camBg.execute {
            val t = tracker ?: HandTracker(act).also { tracker = it }
            if (!t.ready) { main.post { if (my == gen) { running = false; onModelFail(t.error ?: "손 인식 모델을 쓸 수 없어요") } }; return@execute }
            main.post { if (my == gen) bind(lo, my) }
        }
    }

    private fun bind(lo: OwnLifecycle, my: Int) {
        val fut = ProcessCameraProvider.getInstance(act)
        fut.addListener({
            if (my != gen) return@addListener
            runCatching {
                val p = fut.get(); provider = p
                if (!p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) { running = false; onError("앞 카메라를 찾지 못했어요"); return@addListener }
                val prev = Preview.Builder().build().also { it.surfaceProvider = preview.surfaceProvider }
                val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                an.setAnalyzer(camBg) { img -> try { analyze(img, my) } finally { img.close() } }
                p.unbindAll()
                lo.start()
                p.bindToLifecycle(lo, CameraSelector.DEFAULT_FRONT_CAMERA, prev, an)
                box.visibility = View.VISIBLE
            }.onFailure { running = false; onError("카메라를 시작하지 못했어요(다른 앱이 쓰는 중일 수 있어요)") }
        }, ContextCompat.getMainExecutor(act))
    }

    private fun analyze(img: ImageProxy, my: Int) {
        if (my != gen) return
        val now = SystemClock.uptimeMillis()
        if (now - lastAnalyze < 45) return // 약 20fps 상한(배터리)
        lastAnalyze = now
        val t = tracker ?: return
        val bmp = img.uprightBitmap()
        val r = t.process(bmp)
        val outs = remote.feed(now, r?.landmarks)
        val shape = remote.shape; val prog = remote.progress; val paused = remote.paused
        val w = bmp.width; val h = bmp.height
        bmp.recycle()
        main.post {
            if (my != gen) return@post
            val label = (if (paused) "일시정지 · " else "") + (if (r == null) "손을 보여 주세요" else shape.label)
            overlay.set(r?.landmarks, w, h, label, if (shape == HandShape.OPEN_PALM || shape == HandShape.FIST || shape == HandShape.THUMBS_UP || shape == HandShape.VICTORY) prog else 0f)
            if (outs.isNotEmpty()) onOut(outs)
        }
    }

    /** 카메라를 끄고 잡고 있던 버튼을 놓는다. 몇 번 불러도 안전하다. */
    fun stop() {
        gen++
        val wasRunning = running
        running = false
        runCatching { provider?.unbindAll() }
        life?.stop(); life = null
        box.visibility = View.GONE
        overlay.set(null, 0, 0, "", 0f)
        val rel = remote.release()
        if (wasRunning && rel.isNotEmpty()) onOut(rel)
    }

    /** 모델과 네이티브 자원까지 놓는다(화면을 완전히 떠날 때). */
    fun release() { stop(); camBg.execute { tracker?.close(); tracker = null } }
}
