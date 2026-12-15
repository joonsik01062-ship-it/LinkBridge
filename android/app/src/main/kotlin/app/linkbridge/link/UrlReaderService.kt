package app.linkbridge.link

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.linkbridge.core.BrowserUrl
import app.linkbridge.core.UniEdit

/**
 * 접근성 서비스: **요청이 있을 때만** 지금 앞에 있는 브라우저의 주소창 글 한 줄을 읽는다.
 * 화면 내용을 저장·전송·기록하지 않고 이벤트 내용도 읽지 않는다. 알려진 브라우저([BrowserUrl.ADDRESS_BAR_IDS])의 주소창만 본다.
 */
class UrlReaderService : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() { dragAbort() }
    override fun onUnbind(intent: android.content.Intent?): Boolean { dragAbort(); if (instance === this) instance = null; overlay?.destroy(); overlay = null; return super.onUnbind(intent) }
    override fun onDestroy() { dragAbort(); if (instance === this) instance = null; overlay?.destroy(); overlay = null; super.onDestroy() }

    /** 통합 입력: 가상 커서·테두리 오버레이(주 스레드에서만 만지고 지운다). */
    private var overlay: CursorOverlay? = null
    private fun ov(): CursorOverlay = overlay ?: CursorOverlay(this).also { overlay = it }

    private fun readUrl(): String? {
        val root = rootInActiveWindow ?: run { lastPackage = "(창 없음)"; return null }
        try {
            val pkg = root.packageName?.toString()
            lastPackage = pkg
            val ids = BrowserUrl.ADDRESS_BAR_IDS[pkg] ?: return null
            for (id in ids) {
                val nodes = root.findAccessibilityNodeInfosByViewId(id)
                try {
                    val url = nodes.firstNotNullOfOrNull { BrowserUrl.fromAddressBarText(it.text?.toString()) }
                    if (url != null) return url
                } finally { nodes.forEach { it.recycleCompat() } }
            }
            // 브라우저가 주소창 이름을 바꿨을 때를 위한 대비: 알려진 브라우저 안에서 이름에 url/location이 든 칸의 글만 본다.
            return scanForUrl(root, 0, intArrayOf(0))
        } finally { root.recycleCompat() }
    }

    private fun scanForUrl(n: AccessibilityNodeInfo, depth: Int, count: IntArray): String? {
        if (depth > 14 || count[0]++ > 600) return null
        val name = n.viewIdResourceName?.lowercase()
        if (name != null && ("url" in name || "location" in name) && n.childCount == 0) {
            BrowserUrl.fromAddressBarText(n.text?.toString())?.let { return it }
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            try { scanForUrl(c, depth + 1, count)?.let { return it } } finally { c.recycleCompat() }
        }
        return null
    }

    private fun barNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val ids = BrowserUrl.ADDRESS_BAR_IDS[root.packageName?.toString()] ?: return null
        for (id in ids) root.findAccessibilityNodeInfosByViewId(id).firstOrNull()?.let { return it }
        return null
    }

    private fun hasPath(url: String): Boolean {
        val rest = url.substringAfter("://")
        return rest.substringAfter('/', "").isNotEmpty() || '?' in rest
    }

    /**
     * 크롬 등은 평소 주소창에 도메인만 보여 줘서(예: m.youtube.com) 동영상·글 주소를 못 얻는다.
     * 도메인만 읽혔으면 주소창을 한 번 눌러 전체 주소가 나오게 한 뒤 다시 읽고, 포커스를 풀어 원래대로 돌린다.
     */
    private fun readFull(cb: (String?) -> Unit) {
        val first = readUrl()
        if (first == null || hasPath(first)) { cb(first); return }
        val root = rootInActiveWindow
        val node = root?.let { barNode(it) }
        if (node == null) { cb(first); return }
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        mainHandler.postDelayed({
            val full = readUrl()
            rootInActiveWindow?.let { r -> barNode(r)?.performAction(AccessibilityNodeInfo.ACTION_CLEAR_FOCUS) }
            cb(if (full != null && hasPath(full)) full else first)
        }, 450)
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 손가락 하나의 움직임을 한 번에 재생한다(탭이면 점 하나). 주 스레드에서 부른다. */
    private fun stroke(points: List<Pair<Float, Float>>, durationMs: Long) {
        val path = Path()
        points.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        if (points.size == 1) path.lineTo(points[0].first + 0.1f, points[0].second)
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(20, 3_000))).build()
        runCatching { dispatchGesture(g, null, null) }
    }

    // ── 실시간 끌기: 손가락이 아직 떨어지지 않은 선(continueStroke)을 조금씩 이어 보낸다 ──
    private var dragCur: GestureDescription.StrokeDescription? = null
    private var dragLast: Pair<Float, Float>? = null
    private var dragPending: Pair<Float, Float>? = null
    private var dragEnd = false
    private var dragBusy = false
    private var dragDownAt = 0L

    /** 길게 누른 뒤 끌기: 첫 이동에서 제자리에 [HOLD_STROKE_MS]만큼 손가락을 대고 있다가 움직인다. */
    private var dragHold = false

    private fun dragBegin(p: Pair<Float, Float>) {
        dragCur = null; dragLast = p; dragPending = null; dragEnd = false; dragBusy = false; dragHold = false
        dragDownAt = android.os.SystemClock.uptimeMillis()
    }

    /** 서비스가 꺼지거나 끊길 때: 진행 중인 끌기를 버린다(손가락을 대고 있던 제스처는 시스템이 취소한다). */
    private fun dragAbort() {
        val last = dragLast
        if (last != null && dragCur != null) {
            dragPending = last; dragEnd = true; dragHold = false
            // 제스처가 진행 중이면 상태를 지우지 않는다: 끝났다는 콜백이 dragEnd를 보고 손가락을 마저 떼게 한다.
            if (dragBusy) return
            dragPump()
        }
        dragCur = null; dragLast = null; dragPending = null; dragEnd = false; dragBusy = false; dragHold = false
    }

    private fun dragTo(p: Pair<Float, Float>, end: Boolean, hold: Boolean = false) {
        if (dragLast == null) return
        if (hold && dragCur == null && !dragBusy) dragHold = true
        dragPending = p
        dragEnd = dragEnd || end
        dragPump()
    }

    private fun dragPump() {
        if (dragBusy) return
        val from = dragLast ?: return
        if (dragHold && dragCur == null) {
            dragHold = false
            val hp = Path().apply { moveTo(from.first, from.second); lineTo(from.first + 0.1f, from.second) }
            val hsd = try { GestureDescription.StrokeDescription(hp, 0, HOLD_STROKE_MS, true) } catch (e: Exception) { dragLast = null; dragCur = null; return }
            dragCur = hsd
            dragBusy = true
            val hdone = object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { dragBusy = false; dragPump() }
                override fun onCancelled(g: GestureDescription?) { dragBusy = false; dragCur = null; if (dragEnd) { dragLast = null; dragEnd = false } }
            }
            if (!runCatching { dispatchGesture(GestureDescription.Builder().addStroke(hsd).build(), hdone, null) }.getOrDefault(false)) {
                dragBusy = false; dragCur = null
            }
            return
        }
        val to = dragPending ?: return
        dragPending = null
        val end = dragEnd
        val path = Path().apply {
            moveTo(from.first, from.second)
            if (from == to) lineTo(to.first + 0.1f, to.second) else lineTo(to.first, to.second)
        }
        // 한 번도 못 움직이고 놓았으면(누르고 있던 시간만큼) 탭·길게 누르기로 보낸다.
        val dur = if (end && dragCur == null) (android.os.SystemClock.uptimeMillis() - dragDownAt).coerceIn(20, 3_000) else 24L
        val cur = dragCur
        val sd = try {
            if (cur == null) GestureDescription.StrokeDescription(path, 0, dur, !end) else cur.continueStroke(path, 0, dur, !end)
        } catch (e: Exception) { dragLast = null; dragCur = null; return }
        dragCur = if (end) null else sd
        dragBusy = true
        val done = object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) {
                dragBusy = false; dragLast = to
                if (end) { dragLast = null; dragEnd = false } else dragPump()
            }
            override fun onCancelled(g: GestureDescription?) { dragBusy = false; dragCur = null; if (end) { dragLast = null; dragEnd = false } else { dragLast = to; if (dragEnd) { dragLast = null; dragEnd = false } } }
        }
        if (!runCatching { dispatchGesture(GestureDescription.Builder().addStroke(sd).build(), done, null) }.getOrDefault(false)) {
            dragBusy = false; dragCur = null
        }
    }

    /** 입력 칸(포커스)에 글자를 붙이거나(`text`) 마지막 글자를 지운다(`backspace`). */
    private fun editFocused(text: String?, backspace: Boolean): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            val cur = n.text?.toString().orEmpty()
            val next = if (backspace) cur.dropLast(1) else cur + (text ?: "")
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } finally { n.recycleCompat() }
    }

    // ── 통합 입력: 입력칸 편집(비밀번호 칸은 건드리지 않는다) ──
    /** 포커스된 입력칸이 비밀번호 칸인가. */
    private fun focusedIsPassword(): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try { return n.isPassword } finally { n.recycleCompat() }
    }

    /** 커서 위치에서 [replace]를 지우고 [insert]를 붙인다([backspace]면 선택 영역 또는 커서 앞 한 글자 삭제). 비밀번호 칸이면 아무것도 안 한다. */
    private fun editReplace(replace: String, insert: String, backspace: Boolean): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (n.isPassword) return false
            val hint = android.os.Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
            val shown = if (hint) "" else n.text?.toString().orEmpty()
            val r = if (hint) UniEdit.replaceAt("", -1, -1, replace, insert, backspace) else UniEdit.replaceAt(shown, n.textSelectionStart, n.textSelectionEnd, replace, insert, backspace)
            return setTextAndCaret(n, r)
        } finally { n.recycleCompat() }
    }

    private fun setTextAndCaret(n: AccessibilityNodeInfo, r: UniEdit.Result): Boolean {
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, r.text) }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        // 글자를 바꾸면 많은 앱이 커서를 끝으로 보낸다: 계산한 위치로 되돌린다(앱이 거절하면 그대로 둔다).
        if (r.caret < r.text.length) {
            n.refresh()
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, r.caret)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, r.caret)
            }
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        }
        return true
    }

    /** Delete 키: 커서 뒤 글자(또는 선택 영역)를 지운다. 비밀번호 칸이면 아무것도 안 한다. */
    private fun editDelete(): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (n.isPassword) return false
            val hint = android.os.Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
            if (hint) return false
            val shown = n.text?.toString().orEmpty()
            return setTextAndCaret(n, UniEdit.delete(shown, n.textSelectionStart, n.textSelectionEnd))
        } finally { n.recycleCompat() }
    }

    /** 입력칸이면 커서를 옮긴다(ArrowLeft·ArrowRight·Home·End). 입력칸이 아니거나 비밀번호 칸이면 false. */
    private fun caretMove(key: String): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (n.isPassword || !n.isEditable) return false
            val shown = n.text?.toString().orEmpty()
            val pos = UniEdit.caret(shown, n.textSelectionStart, n.textSelectionEnd, key) ?: return false
            val sel = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
            }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel)
        } finally { n.recycleCompat() }
    }

    /** 포커스를 [dir](`up`·`down`·`left`·`right`·`forward`·`backward`) 쪽 다음 칸으로 옮긴다. 옮길 곳이 없으면 false. */
    private fun focusMove(dir: String): Boolean {
        val d = when (dir) {
            "up" -> android.view.View.FOCUS_UP
            "down" -> android.view.View.FOCUS_DOWN
            "left" -> android.view.View.FOCUS_LEFT
            "right" -> android.view.View.FOCUS_RIGHT
            "backward" -> android.view.View.FOCUS_BACKWARD
            else -> android.view.View.FOCUS_FORWARD
        }
        val start = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) ?: rootInActiveWindow ?: return false
        var target: AccessibilityNodeInfo? = null
        try {
            target = start.focusSearch(d) ?: return false
            return target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) || target.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        } finally { target?.recycleCompat(); start.recycleCompat() }
    }

    /** 포커스된 입력칸에 복사·잘라내기·붙여넣기·전체 선택(앱이 지원하는 경우만 동작). 비밀번호 칸은 제외. */
    private fun editAction(kind: String): Boolean {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        try {
            if (n.isPassword) return false
            return when (kind) {
                "copy" -> n.performAction(AccessibilityNodeInfo.ACTION_COPY)
                "cut" -> n.performAction(AccessibilityNodeInfo.ACTION_CUT)
                "paste" -> n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                "all" -> {
                    val len = n.text?.length ?: 0
                    val a = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    }
                    n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, a)
                }
                "enter" -> if (android.os.Build.VERSION.SDK_INT >= 30) n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) else editFocused("\n", false)
                else -> false
            }
        } finally { n.recycleCompat() }
    }

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.recycleCompat() { if (android.os.Build.VERSION.SDK_INT < 33) recycle() }

    companion object {
        @Volatile private var instance: UrlReaderService? = null
        /** 마지막으로 읽으려 한 앞 앱 이름(주소를 못 읽었을 때 안내용). */
        @Volatile var lastPackage: String? = null

        /** 서비스가 켜져 있고 연결됐는가. */
        fun isRunning(): Boolean = instance != null

        /** 시스템 설정에서 이 서비스를 켰는가(연결 전에도 알 수 있다). */
        fun isEnabled(c: Context): Boolean {
            val me = "${c.packageName}/${UrlReaderService::class.java.name}"
            val list = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { it.equals(me, true) || it.equals("${c.packageName}/.link.UrlReaderService", true) }
        }

        /** 지금 앞 브라우저의 주소. 서비스가 꺼져 있거나 알려진 브라우저가 아니면 null. */
        fun currentUrl(): String? = instance?.readUrl()

        /** [currentUrl]에 더해, 도메인만 보이는 브라우저는 주소창을 눌러 전체 주소를 읽는다(0.5초쯤). 결과는 주 스레드로 온다. */
        fun currentUrlFull(cb: (String?) -> Unit) { val i = instance; if (i == null) cb(null) else i.readFull(cb) }

        /** 조작(제스처)을 넣을 수 있는가: 서비스가 켜져 있어야 한다. */
        fun canControl(): Boolean = instance != null

        fun dragBegin(p: Pair<Float, Float>) { instance?.let { i -> i.mainHandler.post { i.dragBegin(p) } } }
        fun dragTo(p: Pair<Float, Float>, end: Boolean, hold: Boolean = false) { instance?.let { i -> i.mainHandler.post { i.dragTo(p, end, hold) } } }
        fun performStroke(points: List<Pair<Float, Float>>, durationMs: Long) { instance?.stroke(points, durationMs) }
        fun global(action: Int): Boolean = instance?.performGlobalAction(action) == true

        /** 폰 화면 맨 아래 내비게이션 줄의 높이(px). 3버튼 방식이면 실제 높이, 제스처 방식이면 바닥 얇은 띠(화면 높이 2%). 못 구하면 0. */
        fun navZonePx(screenH: Int): Int {
            val i = instance ?: return 0
            return try {
                val mode = android.provider.Settings.Secure.getInt(i.contentResolver, "navigation_mode", 0)
                if (mode == 2) (screenH * 0.02f).toInt()
                else {
                    val id = i.resources.getIdentifier("navigation_bar_height", "dimen", "android")
                    if (id > 0) i.resources.getDimensionPixelSize(id) else (screenH * 0.05f).toInt()
                }
            } catch (e: Exception) { 0 }
        }
        fun editText(text: String?, backspace: Boolean): Boolean = instance?.editFocused(text, backspace) == true

        // ── 통합 입력(UniInput)이 쓰는 입구. 모두 주 스레드에서 부른다. ──
        fun cursorShow(x: Float, y: Float) { instance?.ov()?.showCursor(x, y) }
        fun cursorMove(x: Float, y: Float) { instance?.ov()?.moveCursor(x, y) }
        fun cursorHide() { instance?.overlay?.hideCursor() }
        fun borderShow() { instance?.ov()?.showBorder() }
        fun borderHide() { instance?.overlay?.hideBorder() }
        fun focusedIsPassword(): Boolean = instance?.focusedIsPassword() == true
        fun editReplace(replace: String, insert: String, backspace: Boolean): Boolean = instance?.editReplace(replace, insert, backspace) == true
        fun editAction(kind: String): Boolean = instance?.editAction(kind) == true
        fun editDelete(): Boolean = instance?.editDelete() == true
        fun caretMove(key: String): Boolean = instance?.caretMove(key) == true
        fun focusMove(dir: String): Boolean = instance?.focusMove(dir) == true
        private const val HOLD_STROKE_MS = 550L
    }
}
