package app.linkbridge.ui.tools.cam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import app.linkbridge.core.FillCenter
import app.linkbridge.core.HandPt
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker

/**
 * MediaPipe Hand Landmarker(assets/models/hand_landmarker.task, 출처·라이선스는 같은 폴더의 README)로 한 손의 관절 21개를 읽는다.
 * 전부 기기 안에서 돌고 영상은 저장·전송하지 않는다. 모양 판정은 lbcore 가 한다(시험 가능).
 * 모델을 못 불러오면 [error] 에 이유가 남고 [process] 는 null 만 준다. 분석 스레드 하나에서만 부른다.
 */
class HandTracker(ctx: Context, private val confidence: Float = 0.6f, tryGpu: Boolean = false) : AutoCloseable {
    class Result(val landmarks: List<HandPt>, val world: List<HandPt>?, val score: Float)

    private val app = ctx.applicationContext
    // GPU 는 기기에 따라 앱째 죽을 수 있어, 시도 중 표시를 남기고 첫 인식이 끝나면 지운다. 남아 있으면 다음부터 CPU.
    private val guard = app.getSharedPreferences("hand_gpu", Context.MODE_PRIVATE)
    private var rec: HandLandmarker? = null
    var gpu = false; private set
    var error: String? = null; private set
    private var lastTs = 0L

    init {
        if (tryGpu && !guard.getBoolean("trying", false) && !guard.getBoolean("bad", false)) {
            guard.edit().putBoolean("trying", true).commit()
            rec = runCatching { create(Delegate.GPU) }.getOrNull()
            gpu = rec != null
            if (!gpu) guard.edit().putBoolean("trying", false).putBoolean("bad", true).apply()
        }
        if (rec == null) createCpu()
    }

    private fun create(delegate: Delegate): HandLandmarker = HandLandmarker.createFromOptions(
        app,
        HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).setDelegate(delegate).build())
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(1)
            .setMinHandDetectionConfidence(confidence).setMinHandPresenceConfidence(confidence).setMinTrackingConfidence(confidence)
            .build(),
    )

    private fun createCpu() {
        try { rec = create(Delegate.CPU) } catch (t: Throwable) { error = "손 인식 모델을 불러오지 못했어요(${t.javaClass.simpleName})" }
    }

    val ready: Boolean get() = rec != null

    /** 똑바로 선 비트맵 한 장 → 손이 있으면 랜드마크. */
    fun process(bmp: Bitmap): Result? {
        val r = rec ?: return null
        val ts = maxOf(SystemClock.uptimeMillis(), lastTs + 1).also { lastTs = it }
        return try {
            val res = r.detectForVideo(BitmapImageBuilder(bmp).build(), ts)
            if (gpu && guard.getBoolean("trying", false)) guard.edit().putBoolean("trying", false).apply()
            val lm = res.landmarks().firstOrNull() ?: return null
            Result(
                lm.map { HandPt(it.x(), it.y(), it.z()) },
                res.worldLandmarks().firstOrNull()?.map { HandPt(it.x(), it.y(), it.z()) },
                res.handedness().firstOrNull()?.firstOrNull()?.score() ?: 0f,
            )
        } catch (t: Throwable) {
            if (gpu) { // GPU 에서 실패하면 같은 스레드에서 CPU 로 다시 만든다.
                gpu = false; guard.edit().putBoolean("trying", false).putBoolean("bad", true).apply()
                runCatching { r.close() }; rec = null; createCpu()
            }
            null
        }
    }

    override fun close() {
        if (gpu && guard.getBoolean("trying", false)) guard.edit().putBoolean("trying", false).apply()
        runCatching { rec?.close() }; rec = null
    }

    companion object { const val MODEL = "models/hand_landmarker.task" }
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
