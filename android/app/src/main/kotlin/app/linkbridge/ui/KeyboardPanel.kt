package app.linkbridge.ui

import android.content.Context
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import app.linkbridge.R
import app.linkbridge.core.Json
import app.linkbridge.core.ScreenMessages
import app.linkbridge.link.ScreenViewer

/** 노트북 화면 보기·핸드폰 마우스가 같이 쓰는 키보드 패널(글자 입력창 + 자주 쓰는 키 줄). 다이얼의 [키보드] 항목이 연다. */
object KeyboardPanel {
    fun build(ctx: Context): LinearLayout {
        val dp = ctx.resources.displayMetrics.density
        fun b(label: String, ev: () -> Json.Obj) = Button(ctx).apply {
            text = label; isAllCaps = false; minimumWidth = 0; minWidth = 0; minimumHeight = (48 * dp).toInt()
            setOnClickListener { ScreenViewer.sendInput(listOf(ev())) }
        }
        // 노트북이 받지 않는 조합(Alt+Tab·Win·Ctrl+Alt 등)은 두지 않는다: 눌러도 아무 일이 없다.
        val keys = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(b("Esc") { ScreenMessages.key("Escape") }); addView(b("Tab") { ScreenMessages.key("Tab") })
            addView(b("Enter") { ScreenMessages.key("Enter") }); addView(b("⌫") { ScreenMessages.key("Backspace") })
            addView(b("Del") { ScreenMessages.key("Delete") })
            addView(b("←") { ScreenMessages.key("ArrowLeft") }); addView(b("↑") { ScreenMessages.key("ArrowUp") })
            addView(b("↓") { ScreenMessages.key("ArrowDown") }); addView(b("→") { ScreenMessages.key("ArrowRight") })
            addView(b("Ctrl+C") { ScreenMessages.key("c", listOf("ctrl")) }); addView(b("Ctrl+V") { ScreenMessages.key("v", listOf("ctrl")) })
            addView(b("Ctrl+A") { ScreenMessages.key("a", listOf("ctrl")) }); addView(b("Ctrl+Z") { ScreenMessages.key("z", listOf("ctrl")) })
        }
        val input = EditText(ctx).apply {
            hint = ctx.getString(R.string.screen_type_hint); setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); maxLines = 1; isSingleLine = true
            minimumHeight = (48 * dp).toInt()
        }
        val send = Button(ctx).apply {
            text = ctx.getString(R.string.screen_type_send); minimumHeight = (48 * dp).toInt()
            setOnClickListener { val t = input.text.toString(); if (t.isNotEmpty()) { ScreenViewer.sendInput(listOf(ScreenMessages.text(t))); input.setText("") } }
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)); addView(send)
        }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xDD202020.toInt()); visibility = View.GONE
            addView(HorizontalScrollView(ctx).apply { addView(keys) }); addView(row)
        }
    }

    /** 패널을 열거나 닫는다. 닫을 때는 소프트 키보드도 내린다. 열렸으면 true. */
    fun toggle(panel: View): Boolean {
        val show = panel.visibility != View.VISIBLE
        panel.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) {
            panel.clearFocus()
            panel.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(panel.windowToken, 0)
        }
        return show
    }
}

/** 다른 기능 화면으로 이동: 세션이 하나뿐이라 지금 세션을 끝낸 뒤에 새 화면을 시작한다. */
object DialNav {
    /** 세션을 또 여는 화면(마우스·화면 보기·홀로그램)으로 갈 때만 노트북이 앞 세션을 닫을 틈을 둔다. */
    private const val SESSION_SWAP_MS = 250L

    /**
     * 세션을 끝낸 뒤 새 화면을 시작하기까지의 지연. 세션을 안 쓰는 화면(돌아오는 화면들)은 바로 연다:
     * 종료 알림이 먼저 메인 큐에 쌓이므로 지연 0이어도 이 화면이 먼저 닫힌다.
     */
    fun leaveDelayMs(opensSession: Boolean): Long = if (opensSession) SESSION_SWAP_MS else 0L

    /**
     * 이미 만든 [intent] 화면으로 간다(순서는 [go] 와 같다: 세션 종료 → 시작).
     * [comeBack] 이 true 면 그 화면에서 뒤로 나왔을 때 지금 화면(핸드폰 마우스·노트북 화면)을 같은 노트북으로 다시 연다([DialReturn]).
     */
    fun goIntent(activity: android.app.Activity, main: android.os.Handler, intent: android.content.Intent, beforeStop: () -> Unit = {}, comeBack: Boolean = true, device: String? = null) {
        beforeStop()
        if (comeBack) DialReturn.mark(intent, activity.javaClass.name, device)
        val app = activity.applicationContext
        ScreenViewer.stop()
        main.postDelayed({
            runCatching { app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { android.widget.Toast.makeText(app, R.string.dial_open_failed, android.widget.Toast.LENGTH_LONG).show() }
        }, leaveDelayMs(opensSession = !comeBack))
    }

    /**
     * [className] 화면으로 간다. [beforeStop] 은 세션을 끝내기 전에 할 정리(앱 고정 해제 등).
     * 순서: 이동할 화면의 Intent 를 먼저 만들어 보고(없으면 토스트) → 세션 종료(`stop()`; 종료 알림은 메인 큐로 오므로 이 화면이 먼저 닫힌다)
     * → 새 화면 시작([leaveDelayMs]). 새 화면은 그 시점에 `ScreenViewer.active` 가 false 라 이중 시작 방지에 걸리지 않는다.
     */
    fun go(activity: android.app.Activity, main: android.os.Handler, className: String, device: String?, beforeStop: () -> Unit = {}) {
        val dev = device
        val intent = if (dev == null) null else DialMenuView.build(activity, className, dev)
        if (intent == null) {
            android.widget.Toast.makeText(activity, R.string.dial_open_failed, android.widget.Toast.LENGTH_LONG).show(); return
        }
        beforeStop()
        // 화면 보기 세션을 쓰는 화면(핸드폰 마우스·노트북 화면·홀로그램)으로 가는 것은 되돌아오지 않는다(서로 끝없이 오가는 것을 막는다).
        if (DialReturn.comeBackAfter(className)) DialReturn.mark(intent, activity.javaClass.name, dev)
        val app = activity.applicationContext
        ScreenViewer.stop()
        main.postDelayed({
            runCatching { app.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { android.widget.Toast.makeText(app, R.string.dial_open_failed, android.widget.Toast.LENGTH_LONG).show() }
        }, leaveDelayMs(opensSession = !DialReturn.comeBackAfter(className)))
    }
}
