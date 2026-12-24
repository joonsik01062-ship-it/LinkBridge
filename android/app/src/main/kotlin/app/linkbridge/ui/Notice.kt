package app.linkbridge.ui

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 조종 화면의 긴 안내 띠. 안드로이드 12 이상의 토스트는 두 줄까지만 보여 설명이 잘리므로, 화면 위에 전부 줄바꿈해 보인다.
 * 글 길이에 따라 3~12초 뒤 사라지고, 누르면 바로 닫힌다.
 */
object Notice {
    private const val TAG = "lb_notice"

    fun show(ctx: Context, msg: CharSequence) {
        val act = ctx as? Activity
        val root = act?.takeIf { !it.isFinishing && !it.isDestroyed }?.findViewById<ViewGroup>(android.R.id.content)
        if (root == null) { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show(); return }
        fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()
        root.findViewWithTag<View>(TAG)?.let { root.removeView(it) }
        val tv = TextView(ctx).apply {
            tag = TAG; text = msg; textSize = 15f; gravity = Gravity.CENTER; setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f)); elevation = dp(8f).toFloat()
            background = GradientDrawable().apply { setColor(0xF2102030.toInt()); cornerRadius = dp(14f).toFloat(); setStroke(dp(1f), 0x88FFFFFF.toInt()) }
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener { root.removeView(this) }
        }
        root.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(12f), dp(64f), dp(12f), 0) })
        tv.postDelayed({ root.removeView(tv) }, (msg.length * 100L).coerceIn(3000L, 12_000L))
    }
}
