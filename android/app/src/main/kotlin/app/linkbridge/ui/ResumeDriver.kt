package app.linkbridge.ui

import android.app.Activity
import android.app.KeyguardManager
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import app.linkbridge.R
import app.linkbridge.core.Resume
import app.linkbridge.core.ResumePolicy
import app.linkbridge.core.link.LinkState
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ScreenViewer

/**
 * 조종 화면의 '다시 연결 중…' 띠와 자동 재개(판단은 [Resume]). 새 세션은 [start] 로 처음과 똑같이 청하므로 노트북의 수락·거절을 그대로 거친다.
 * [close] 는 더 이을 수 없을 때(다른 화면이 세션을 잡음) 화면을 닫는다. 주 스레드 전용.
 */
class ResumeDriver(private val act: Activity, private val device: String, private val start: () -> Boolean, private val close: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val policy = Resume()
    private var visible = false
    /** 기다림이 끝나 시도할 차례(화면이 안 보이면 보일 때까지 미룬다). */
    private var due = false
    private var inFlight = false
    private var deadline = 0L

    private val text = TextView(act).apply { setTextColor(android.graphics.Color.WHITE); textSize = 16f; gravity = Gravity.CENTER }
    private val retry = Button(act).apply {
        setText(R.string.session_retry); isAllCaps = false; textSize = 16f
        setOnClickListener { policy.retryByUser(); visibility = View.GONE; show(act.getString(R.string.session_reconnecting, 1, ResumePolicy.DELAYS_MS.size)); due = true; attempt() }
    }
    /** 화면 위쪽에 얹는 띠. 터치는 [다시 시도] 단추만 받는다. */
    val view: LinearLayout = LinearLayout(act).apply {
        val d = resources.displayMetrics.density
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE
        setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        background = GradientDrawable().apply { cornerRadius = 16 * d; setColor(0xF2E65100.toInt()) }
        addView(text); addView(retry)
    }

    /** 끊긴 상태(다시 잇는 중이거나 [다시 시도]를 기다림). */
    val down: Boolean get() = policy.down
    /** 지금의 [ScreenViewer] 세션이 이 화면 것인가. 끊겨 기다리는 동안 생긴 세션은 남의 것이라 건드리지 않는다. */
    val ownsSession: Boolean get() = !policy.down || inFlight

    private fun show(s: String?) {
        if (s == null) { view.visibility = View.GONE; return }
        text.text = s; view.visibility = View.VISIBLE; view.announceForAccessibility(s)
    }

    /** 영상 멈춤 띠. 끊긴 동안에는 끊김 안내가 우선한다. */
    fun stalled(on: Boolean) {
        if (policy.down) return
        retry.visibility = View.GONE
        if (on != (view.visibility == View.VISIBLE)) show(if (on) act.getString(R.string.session_stalled) else null)
    }

    /** 세션이 쓸 수 있게 됐다. 다시 이어진 것이면 true. */
    fun live(): Boolean {
        clear(); show(null)
        return policy.live()
    }

    /** 세션이 끝났다. true 면 화면을 둔다. */
    fun lost(reason: String): Boolean {
        clear()
        return when (val s = policy.ended(reason)) {
            Resume.Step.Close -> { show(null); false }
            is Resume.Step.Wait -> {
                retry.visibility = View.GONE
                show(act.getString(R.string.session_reconnecting, s.attempt, s.of))
                main.postDelayed(fire, s.delayMs)
                true
            }
            is Resume.Step.GiveUp -> {
                val why = if (s.reason == "wifi_lost") R.string.session_why_silent else R.string.session_why_link
                retry.visibility = View.VISIBLE
                show(act.getString(R.string.session_gave_up, act.getString(why)))
                true
            }
        }
    }

    /** onStart 에서 true, onStop 에서 false. */
    fun setVisible(on: Boolean) {
        visible = on
        if (!on) main.removeCallbacks(poll) else if (due) attempt()
    }

    /** 사용자가 나갔다: 예약한 시도를 모두 버린다. */
    fun cancel() { policy.cancel(); clear(); show(null) }

    private fun clear() {
        due = false; inFlight = false
        main.removeCallbacks(fire); main.removeCallbacks(poll)
    }

    private val fire = Runnable { due = true; attempt() }

    private fun attempt() {
        if (!due || !visible) return
        LinkRuntime.retryNow(device)
        deadline = SystemClock.elapsedRealtime() + ResumePolicy.LINK_WAIT_MS
        main.removeCallbacks(poll); main.post(poll)
    }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (!due) return
            val power = act.getSystemService(PowerManager::class.java)
            val guard = act.getSystemService(KeyguardManager::class.java)
            val may = ResumePolicy.mayAttempt(visible, power?.isInteractive != false, guard?.isKeyguardLocked == true)
            val linked = LinkRuntime.snapshot.peers.any { it.deviceId.equals(device, ignoreCase = true) && it.state == LinkState.CONNECTED }
            if (!may || (!linked && SystemClock.elapsedRealtime() < deadline)) { main.postDelayed(this, 500); return }
            due = false
            if (ScreenViewer.active) { close(); return }
            inFlight = true
            if (!start()) close()
        }
    }
}
