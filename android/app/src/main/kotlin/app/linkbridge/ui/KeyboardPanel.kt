package app.linkbridge.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import app.linkbridge.R
import app.linkbridge.core.ScreenMessages
import app.linkbridge.core.TypingDiff
import app.linkbridge.link.ScreenViewer

/**
 * 노트북 화면 보기·핸드폰 마우스가 같이 쓰는 키보드 패널. 열면 폰 자판이 올라오고 치는 대로 노트북에 입력된다([TypingDiff]).
 * [모아서]로 바꾸면 다 친 뒤 [보내기]를 누른다. 특수키는 스크롤 없는 두 줄이고 지우기·방향키는 길게 누르면 반복한다.
 * 자판이 올라오면 패널이 그 위에 붙는다. [onSpace] 로 패널과 자판이 차지하는 높이를 알려 준다(화면 보기는 그만큼 노트북 화면을 줄여 보인다).
 */
object KeyboardPanel {
    fun build(ctx: Context, onSpace: (Int) -> Unit = {}): LinearLayout = Panel(ctx, onSpace)

    /** 패널을 열거나 닫는다. 열면 자판을 올리고 닫으면 내린다. 열렸으면 true. */
    fun toggle(panel: View): Boolean {
        val show = panel.visibility != View.VISIBLE
        (panel as Panel).show(show)
        return show
    }

    private class Panel(ctx: Context, private val onSpace: (Int) -> Unit) : LinearLayout(ctx) {
        private val d = resources.displayMetrics.density
        private fun dp(v: Int) = (v * d).toInt()
        /** 노트북에 이미 친 글(바로 보내기 모드). */
        private var sent = ""
        private var batch = false
        private var quiet = false
        private var ime = 0
        private val status = TextView(ctx).apply {
            setTextColor(0xFFFFB74D.toInt()); textSize = 13f; visibility = View.GONE; setPadding(dp(8), 0, dp(8), dp(2))
        }
        private val input = object : EditText(ctx) {
            override fun onCreateInputConnection(out: EditorInfo): InputConnection? {
                val base = super.onCreateInputConnection(out) ?: return null
                // 빈 칸에서 누른 ⌫ 는 글이 안 바뀌므로 여기서 잡아 노트북에 보낸다.
                return object : InputConnectionWrapper(base, true) {
                    override fun deleteSurroundingText(before: Int, after: Int): Boolean {
                        if (length() == 0 && before > 0) { key("Backspace"); return true }
                        return super.deleteSurroundingText(before, after)
                    }
                    override fun sendKeyEvent(e: KeyEvent): Boolean {
                        if (length() == 0 && e.keyCode == KeyEvent.KEYCODE_DEL) { if (e.action == KeyEvent.ACTION_DOWN) key("Backspace"); return true }
                        return super.sendKeyEvent(e)
                    }
                }
            }
        }
        private val send = keyButton("보내기", "모아 둔 글 보내기") { sendBatch() }.apply { visibility = View.GONE }
        private val mode: TextView = keyButton("바로\n입력", "치는 대로 보내기와 모아서 보내기 바꾸기") { toggleMode() }

        init {
            orientation = VERTICAL; visibility = View.GONE; setBackgroundColor(0xE6181818.toInt()); isClickable = true
            input.apply {
                hint = "여기에 치면 노트북에 써져요"; setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); textSize = 16f
                isSingleLine = true; minimumHeight = dp(48)
                inputType = InputType.TYPE_CLASS_TEXT
                // 가로 화면에서 자판이 화면을 통째로 덮지 않게 NO_EXTRACT_UI.
                imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
                setOnEditorActionListener { _, _, e -> if (e == null || e.action == KeyEvent.ACTION_DOWN) enter(); true }
                setOnKeyListener { _, code, e ->
                    if (code == KeyEvent.KEYCODE_DEL && length() == 0) { if (e.action == KeyEvent.ACTION_DOWN) key("Backspace"); true } else false
                }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun afterTextChanged(s: Editable) { if (!quiet && !batch) follow(s.toString()) }
                })
            }
            val top = row()
            val close = ExitViews.button(context, ExitLabels.CLOSE) { show(false) }
            top.addView(close, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
            top.addView(input, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            top.addView(mode, LayoutParams(dp(60), dp(48)))
            top.addView(send, LayoutParams(dp(64), dp(48)))
            addView(top); addView(status)
            addView(keys(
                keyButton("취소", "Esc 키") { key("Escape") },
                keyButton("탭", "Tab 키") { key("Tab") },
                keyButton("복사", "복사 (Ctrl+C)") { key("c", "ctrl") },
                keyButton("붙여\n넣기", "붙여넣기 (Ctrl+V)") { key("v", "ctrl") },
                keyButton("전체\n선택", "전체 선택 (Ctrl+A)") { key("a", "ctrl") },
                keyButton("되돌\n리기", "되돌리기 (Ctrl+Z)") { key("z", "ctrl") },
            ))
            addView(keys(
                repeating("앞글자\n지우기", "Backspace 키") { backspace() },
                repeating("지우기", "Delete 키: 커서 뒤 글자 지우기") { key("Delete") },
                repeating("←", "왼쪽 방향키") { key("ArrowLeft") },
                repeating("↑", "위 방향키") { key("ArrowUp") },
                repeating("↓", "아래 방향키") { key("ArrowDown") },
                repeating("→", "오른쪽 방향키") { key("ArrowRight") },
                keyButton("엔터", "Enter 키") { enter() },
            ))
            addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) report() }
        }

        private fun row() = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

        private fun keys(vararg b: View) = row().apply { for (v in b) addView(v, LayoutParams(0, dp(48), 1f).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) }) }

        private fun keyButton(label: String, desc: String, act: () -> Unit) = TextView(context).apply {
            text = label; textSize = 13f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; maxLines = 2; contentDescription = desc
            background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(0xFF37474F.toInt()) }
            isClickable = true; isFocusable = false
            setOnClickListener { act() }
        }

        /** 누르면 한 번, 계속 누르고 있으면 반복. */
        private fun repeating(label: String, desc: String, act: () -> Unit): TextView {
            var repeated = false
            val b = keyButton(label, desc) {}
            val again = object : Runnable { override fun run() { repeated = true; act(); b.postDelayed(this, 70) } }
            b.setOnClickListener { if (!repeated) act(); repeated = false }
            b.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { repeated = false; b.postDelayed(again, 400) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> b.removeCallbacks(again)
                }
                false
            }
            return b
        }

        private fun deliver(ops: List<TypingDiff.Op>) {
            if (ops.isEmpty()) return
            status.visibility = View.GONE
            ScreenViewer.sendChecked(TypingDiff.batches(ops)) {
                status.text = "연결이 끊겼거나 보기 전용이라 못 보냈어요. 노트북 글을 확인하고 다시 쳐 주세요."
                status.visibility = View.VISIBLE
                if (!batch) clearInput()
            }
        }

        private fun follow(now: String) {
            val ops = TypingDiff.diff(sent, now)
            sent = now
            deliver(ops)
        }

        /** 글 칸만 비운다(노트북에는 아무것도 보내지 않는다). */
        private fun clearInput() {
            quiet = true; input.setText(""); quiet = false
            sent = ""
        }

        /** 특수키를 누르면 노트북 커서가 옮겨갔을 수 있으니 바로 입력 칸을 새로 시작한다. */
        private fun key(name: String, vararg mods: String) {
            status.visibility = View.GONE
            ScreenViewer.sendChecked(listOf(listOf(ScreenMessages.key(name, mods.toList())))) {
                status.text = "연결이 끊겼거나 보기 전용이라 못 보냈어요."; status.visibility = View.VISIBLE
            }
            if (!batch && input.length() > 0) clearInput()
        }

        private fun backspace() {
            val t = input.text
            if (t.isEmpty()) key("Backspace") else t.delete(Character.offsetByCodePoints(t, t.length, -1), t.length)
        }

        private fun sendBatch() {
            val t = input.text.toString()
            if (t.isEmpty()) return
            // 못 보내면 글이 칸에 남아 다시 누를 수 있게, 보낼 수 있을 때만 비운다.
            if (ScreenViewer.controlGranted) clearInput()
            deliver(TypingDiff.type(t))
        }

        private fun enter() {
            if (batch) sendBatch()
            key("Enter")
        }

        private fun toggleMode() {
            batch = !batch
            mode.text = if (batch) "모아서\n보냄" else "바로\n입력"
            send.visibility = if (batch) View.VISIBLE else View.GONE
            input.hint = if (batch) "다 친 뒤 보내기" else "여기에 치면 노트북에 써져요"
            // 바로 → 모아서: 이미 보낸 글은 칸에서 지운다. 모아서 → 바로: 칸에 남은 글을 보낸다.
            if (batch) clearInput() else follow(input.text.toString())
        }

        fun show(on: Boolean) {
            visibility = if (on) View.VISIBLE else View.GONE
            val imm = context.getSystemService(InputMethodManager::class.java)
            if (on) {
                status.visibility = View.GONE
                clearInput()
                input.requestFocus()
                input.postDelayed({ if (visibility == View.VISIBLE) imm?.showSoftInput(input, 0) }, 100)
                requestApplyInsets()
            } else {
                input.clearFocus()
                imm?.hideSoftInputFromWindow(windowToken, 0)
                ime = 0; translationY = 0f
            }
            report()
        }

        override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
            ime = if (android.os.Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            else 0 // 그 아래 버전은 창 크기 조절(adjustResize)에 맡긴다
            translationY = -ime.toFloat()
            report()
            return super.onApplyWindowInsets(insets)
        }

        /** 배치 중에 다시 배치를 요청하지 않게 다음 순서에 알린다. */
        private fun report() { post { onSpace(if (visibility == View.VISIBLE) height + ime else 0) } }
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
