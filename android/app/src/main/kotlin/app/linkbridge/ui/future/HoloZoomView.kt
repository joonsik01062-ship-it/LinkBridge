package app.linkbridge.ui.future

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import app.linkbridge.core.HoloModel
import app.linkbridge.core.WinBox

/**
 * 확대 스캔: 화면 보기 영상(노트북 화면 전체) 중 고른 창 부분만 잘라 크게 보여 준다. 두 손가락으로 배율, 한 손가락으로 초점 이동, 두 번 탭하면 창 전체로 돌아간다.
 * 영상을 새로 저장하지 않고 받은 최신 한 장만 들고 그린다(그리기 객체 재사용). 해상도는 화면 보기 화질에 달려 있어 아주 크게 키우면 흐려진다.
 */
class HoloZoomView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private var bmp: Bitmap? = null
    private var crop: IntArray? = null
    private var home: IntArray? = null
    private var screen: List<Int>? = null
    private var box: WinBox? = null
    private val src = Rect(); private val dst = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = 0xFF00E5FF.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true; color = Color.WHITE; textSize = 14f * d }

    /** 창 위치 기준이 갱신되면 부른다. 영상이 이미 와 있으면 자를 영역을 새로 잡는다. */
    fun setTarget(b: WinBox, screenRect: List<Int>) {
        box = b; screen = screenRect
        val f = bmp ?: return
        resetCrop(f)
    }

    fun setFrame(b: Bitmap) {
        val first = bmp == null
        bmp = b
        if (first || crop == null) resetCrop(b)
        invalidate()
    }

    fun hasView(): Boolean = bmp != null && crop != null

    private fun resetCrop(f: Bitmap) {
        val sc = screen; val bx = box ?: return
        if (sc == null || width == 0) return
        val c = HoloModel.zoomCrop(f.width, f.height, sc, bx, width.toFloat() / height)
        crop = c; home = c.copyOf()
    }

    fun clear() { bmp = null; crop = null; home = null; box = null; screen = null; invalidate() }

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            val f = bmp ?: return true; val c = crop ?: return true
            val fx = c[0] + det.focusX / width * (c[2] - c[0]); val fy = c[1] + det.focusY / height * (c[3] - c[1])
            crop = HoloModel.scaleCrop(c, f.width, f.height, det.scaleFactor, fx, fy)
            invalidate(); return true
        }
    })
    private val tapper = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean { home?.let { crop = it.copyOf(); invalidate() }; return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaler.isInProgress) return false
            val f = bmp ?: return true; val c = crop ?: return true
            val kx = (c[2] - c[0]).toFloat() / width; val ky = (c[3] - c[1]).toFloat() / height
            crop = HoloModel.panCrop(c, f.width, f.height, dx * kx, dy * ky)
            invalidate(); return true
        }
    })

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { bmp?.let { resetCrop(it) } }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e); tapper.onTouchEvent(e)
        return true
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val f = bmp; val cr = crop
        if (f == null || cr == null) {
            c.drawText("노트북 화면을 받는 중…", width / 2f, height / 2f, text); return
        }
        src.set(cr[0], cr[1], cr[2], cr[3]); dst.set(0f, 0f, width.toFloat(), height.toFloat())
        c.drawBitmap(f, src, dst, paint)
        // 모서리 괄호(네온) + 배율
        val m = 14f * d; val l = 26f * d
        for (sx in intArrayOf(0, 1)) for (sy in intArrayOf(0, 1)) {
            val x = if (sx == 0) m else width - m; val y = if (sy == 0) m else height - m
            val dx = if (sx == 0) l else -l; val dy = if (sy == 0) l else -l
            c.drawLine(x, y, x + dx, y, line); c.drawLine(x, y, x, y + dy, line)
        }
        val home = home
        if (home != null) {
            val z = (home[2] - home[0]).toFloat() / (cr[2] - cr[0])
            c.drawText("×" + "%.1f".format(z), width / 2f, height - 22f * d, text)
        }
    }
}
