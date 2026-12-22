package app.linkbridge.ui.future

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import app.linkbridge.core.FxContextEngine
import app.linkbridge.core.FxFlip
import app.linkbridge.core.FxMode

/**
 * '눕히면 마우스'의 돌아오는 쪽: 핸드폰 마우스 화면이 앞에 있는 동안만 가속도 센서를 보고, 다시 세우면 [goBack] 을 부른다.
 * 위쪽 줄을 누르면 기능이 바로 꺼진다(저장값도 끔).
 */
class FlipBack(private val act: Activity, private val goBack: () -> Unit) {
    private val prefs = FxPrefs(act)
    private val sensors = FxSensors(act)
    private val engine = FxContextEngine()
    private var wasFlat = false
    private var done = false
    private var chip: TextView? = null

    fun attach(root: FrameLayout) {
        val d = act.resources.displayMetrics.density
        chip = TextView(act).apply {
            text = "눕히면 마우스 켜짐 · 세우면 돌아가요 · 눌러서 끄기"; textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt()); setBackgroundColor(0xDD1A3A5C.toInt())
            setOnClickListener { prefs.remember("auto", false); stop(); visibility = View.GONE }
        }
        root.addView(chip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (120 * d).toInt() })
    }

    fun start() {
        if (done || "auto" !in prefs.enabled) return
        engine.reset()
        sensors.onAccel = { t, x, y, z ->
            val m = engine.feed(t, x, y, z, 0f, null, null)
            if (m == FxMode.FLAT) wasFlat = true
            if (m != null && !done && FxFlip.back(wasFlat, m)) { done = true; stop(); buzz(act, 30); goBack() }
        }
        sensors.start(needAccel = true)
    }

    fun stop() { sensors.stop(); sensors.onAccel = null }
}
