package app.linkbridge.ui.future

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.view.PreviewView
import app.linkbridge.core.AirMode
import app.linkbridge.core.HandPt
import app.linkbridge.ui.tools.cam.HandOverlayView

/**
 * 카메라 손짓 창: 큰 상태 글 + 까닭 한 줄 + 앞 카메라 미리보기(거울) 위의 관절 21점. 왜 안 움직이는지 사용자가 바로 볼 수 있게 한다.
 * 터치를 받지 않아 아래 터치패드는 그대로 쓸 수 있고, 링(기능 다이얼)은 이 창 위에 그려진다. 메인 스레드에서만 만진다.
 */
class HandPanel(ctx: Context) {
    private val d = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    val preview = PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    private val skeleton = HandOverlayView(ctx)
    private val state = TextView(ctx).apply { textSize = 26f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = android.graphics.Typeface.DEFAULT_BOLD }
    private val hint = TextView(ctx).apply { textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(dp(8), 0, dp(8), dp(4)); minLines = 2; maxLines = 2 }
    private val head = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; addView(state, -1, -2); addView(hint, -1, -2) }
    private val diag = TextView(ctx).apply { textSize = 12f; setTextColor(0xFFB3E5FC.toInt()); gravity = Gravity.CENTER; setPadding(dp(6), dp(3), dp(6), dp(3)) }
    private val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; visibility = View.GONE; gravity = Gravity.CENTER_HORIZONTAL; setBackgroundColor(Color.BLACK)
        addView(head, -1, -2)
        addView(FrameLayout(ctx).apply { addView(preview, -1, -1); addView(skeleton, -1, -1) }, LinearLayout.LayoutParams(dp(VIEW_W), dp(VIEW_W * 4 / 3)))
        addView(diag, -1, -2)
    }
    private var shown: AirMode? = null

    fun attach(root: FrameLayout) {
        root.addView(box, FrameLayout.LayoutParams(dp(VIEW_W + 40), -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(60) })
    }

    fun show() { apply(AirMode.NO_HAND); diag.text = ""; box.visibility = View.VISIBLE }

    /** 인식 상태 줄([app.linkbridge.core.AirDiag]). */
    fun stats(s: String) { if (diag.text.toString() != s) diag.text = s }

    fun hide() { box.visibility = View.GONE; skeleton.set(null, 0, 0, "", 0f) }

    fun set(hand: List<HandPt>?, imgW: Int, imgH: Int, mode: AirMode) {
        skeleton.set(hand, imgW, imgH, "", 0f)
        apply(mode)
    }

    private fun apply(mode: AirMode) {
        if (mode == shown) return
        shown = mode
        state.text = mode.label; hint.text = mode.hint
        head.setBackgroundColor(
            when (mode) {
                AirMode.POINT, AirMode.SCROLL -> 0xFF1B5E20.toInt()
                AirMode.PINCH, AirMode.DRAG, AirMode.LATCH, AirMode.RCLICK -> 0xFF0D47A1.toInt()
                else -> if (mode.handSeen) 0xFF7A4F01.toInt() else 0xFF8E0000.toInt()
            },
        )
    }

    private companion object { const val VIEW_W = 180 }
}
