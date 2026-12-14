package app.linkbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.Cell
import app.linkbridge.core.LayoutBoard
import app.linkbridge.core.LayoutMessages
import app.linkbridge.core.SavedLayout
import app.linkbridge.core.SavedLayouts
import app.linkbridge.core.WindowPicker
import app.linkbridge.link.LayoutClient
import app.linkbridge.link.LinkRuntime
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 화면 나누기(규격 2.9): 폰 화면이 검어지고, 손가락으로 네모(칸)를 그리면 노트북에 열린 창들이 그 칸에 맞게 배치된다.
 * 그린 순서가 칸 번호. 흐름: 그리기 → 창 고르기 → 미리보기 → 적용 → 결과(되돌리기). 화면 공유 세션은 필요 없고(별도 메시지),
 * 노트북이 Windows일 때만 된다. 세로·가로 모두 쓸 수 있다.
 */
class LayoutActivity : Activity(), LayoutClient.Listener {
    private enum class Page { BOARD, PICK, PREVIEW, RESULT, BLOCKED }

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("layout", Context.MODE_PRIVATE) }
    private lateinit var device: String
    private val board = LayoutBoard()
    private var picker = WindowPicker(1)
    private var windows: List<LayoutMessages.Win> = emptyList()
    private var monitors: List<LayoutMessages.Monitor> = emptyList()
    private var monitor = 0
    private var listLoaded = false
    private var listInflight = false
    private var busy = false
    private var lastUndoId: String? = null
    private var page = Page.BOARD
    private var alive = true
    private var swapFrom = -1
    private var titlesAtApply: Map<String, String> = emptyMap()

    private lateinit var boardView: BoardView
    private lateinit var previewView: BoardView
    private lateinit var countText: TextView
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var stepText: TextView
    private lateinit var swapHint: TextView
    private lateinit var boardPage: FrameLayout
    private lateinit var pickPage: LinearLayout
    private lateinit var previewPage: LinearLayout
    private lateinit var resultPage: LinearLayout
    private lateinit var blockedPage: LinearLayout
    private lateinit var blockedText: TextView
    private lateinit var blockedRecheck: Button
    private lateinit var pickDesc: TextView
    private lateinit var pickList: ListView
    private lateinit var pickAdapter: PickAdapter
    private lateinit var btnUndoCell: Button
    private lateinit var btnClear: Button
    private lateinit var btnMonitor: Button
    private lateinit var btnSave: Button
    private lateinit var btnLoad: Button
    private lateinit var btnNext: Button
    private lateinit var btnPreview: Button
    private lateinit var btnApply: Button
    private lateinit var previewDesc: TextView
    private lateinit var previewWarn: TextView
    private lateinit var resultText: TextView
    private lateinit var btnResultUndo: Button
    private val splitButtons = HashMap<Int, Button>()

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dpi(v: Float) = dp(v).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        app.linkbridge.link.HandleOverlay.stop(this)
        val dev = intent.getStringExtra(EXTRA_DEVICE)
        if (dev == null) { finish(); return }
        device = dev
        buildUi()
        setContentView(root)
        hideBars()
        // 연결이 없거나 이 노트북이 화면 나누기를 못 하면 이유만 보여 준다(동작 안 하는 버튼을 두지 않는다).
        val features = LinkRuntime.peerFeatures(device)
        when {
            features == null -> block(getString(R.string.layout_blocked_none), recheck = false)
            LayoutMessages.FEATURE !in features -> block(getString(R.string.layout_err_unsupported), recheck = false)
            else -> {
                show(Page.BOARD)
                LayoutClient.listener = this
                requestList()
                main.postDelayed(tick, REFRESH_MS)
            }
        }
    }

    private lateinit var root: FrameLayout

    // ───────────────────────── 화면 만들기 ─────────────────────────

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; minimumHeight = dpi(48f); minimumWidth = dpi(48f)
        setOnClickListener { onClick() }
    }

    /** 줄 안에서 칸을 나눠 쓰는 작은 버튼(글자가 길면 두 줄). */
    private fun cell(label: String, onClick: () -> Unit) = btn(label, onClick).apply {
        textSize = 13f; maxLines = 2; minWidth = 0; minimumWidth = 0; setPadding(dpi(4f), 0, dpi(4f), 0)
    }

    /** 눈에 띄는 주 버튼(다음·미리보기·적용). */
    private fun primary(b: Button): Button = b.apply {
        setTextColor(Color.WHITE); setTypeface(typeface, android.graphics.Typeface.BOLD); textSize = 16f
        backgroundTintList = android.content.res.ColorStateList.valueOf(0xFF1565C0.toInt())
        minimumHeight = dpi(52f)
    }

    private fun row(vararg items: Pair<View, Float>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        for ((v, w) in items) addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply { setMargins(dpi(2f), 0, dpi(2f), 0) })
    }

    /** 나가기: 그린 칸이 있거나 되돌리지 않은 배치가 있으면 한 번 물어본다. */
    private fun tryExit() {
        val msg = when {
            page == Page.RESULT && lastUndoId != null -> R.string.layout_exit_result
            page == Page.BOARD && board.size > 0 -> R.string.layout_exit_board
            else -> null
        }
        if (msg == null) { finish(); return }
        AlertDialog.Builder(this).setMessage(msg)
            .setPositiveButton(R.string.layout_exit_yes) { _, _ -> finish() }
            .setNegativeButton(R.string.layout_exit_no, null).show()
    }

    private fun label(text: String, sp: Float = 15f, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = sp; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun page(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK)
        setPadding(dpi(16f), dpi(12f), dpi(16f), dpi(12f)); visibility = View.GONE
    }

    private fun buildUi() {
        // 1) 그리기 화면
        boardView = BoardView(this).apply {
            board = this@LayoutActivity.board
            topReserve = dp(64f); bottomReserve = dp(116f)
            onAdded = { r -> onDrawn(r) }
            onLongCell = { i -> onLongCell(i) }
        }
        countText = label("", 20f, bold = true).apply { gravity = Gravity.CENTER; text = getString(R.string.layout_loading) }
        statusText = label("", 13f, 0xFFFFB74D.toInt()).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        stepText = label(getString(R.string.layout_step_draw), 14f, 0xFF64B5F6.toInt(), bold = true).apply { gravity = Gravity.CENTER }
        swapHint = label(getString(R.string.layout_hint_swap), 12f, 0xCCFFFFFF.toInt()).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(stepText); addView(countText); addView(statusText); addView(swapHint)
        }
        hintText = label(getString(R.string.layout_hint_draw), 15f, 0x99FFFFFF.toInt()).apply { gravity = Gravity.CENTER; setPadding(dpi(40f), 0, dpi(40f), 0) }
        val close = btn(getString(R.string.layout_btn_close)) { tryExit() }.apply { alpha = 0.7f }
        btnUndoCell = cell(getString(R.string.layout_btn_undo_cell)) {
            if (board.removeLast()) boardChanged()
        }
        btnClear = cell(getString(R.string.layout_btn_clear)) { board.clear(); boardChanged() }
        for (n in 2..4) {
            splitButtons[n] = cell(getString(R.string.layout_btn_split, n)) { if (board.preset(n)) boardChanged() }
        }
        btnMonitor = cell("") {
            if (monitors.size >= 2) { monitor = (monitor + 1) % monitors.size; applyMonitor(); updateButtons() }
        }
        btnSave = cell(getString(R.string.layout_btn_save)) { askSave() }
        btnLoad = cell(getString(R.string.layout_btn_load)) { askLoad() }
        btnNext = primary(btn(getString(R.string.layout_btn_next)) { goPick() })
        // 아래 두 줄: 윗줄은 칸 만들기·지우기, 아랫줄은 저장·불러오기와 가장 넓은 [다음].
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xCC000000.toInt()); setPadding(dpi(6f), dpi(4f), dpi(6f), dpi(4f))
            addView(row(btnUndoCell to 1f, btnClear to 1f, splitButtons.getValue(2) to 1f, splitButtons.getValue(3) to 1f, splitButtons.getValue(4) to 1f))
            addView(row(btnSave to 1f, btnLoad to 1f, btnNext to 2f))
        }
        val scroller = bar
        boardPage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(boardView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hintText, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(head, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply { setMargins(dpi(96f), dpi(10f), dpi(96f), 0) })
            addView(btnMonitor, FrameLayout.LayoutParams(dpi(88f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dpi(6f), dpi(6f), 0, 0) })
            addView(close, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dpi(6f), dpi(6f), 0) })
            addView(scroller, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            boardView.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ -> v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, r - l, b - t)) }
        }

        // 2) 창 고르기 화면
        pickDesc = label("", 14f, 0xCCFFFFFF.toInt())
        pickAdapter = PickAdapter()
        pickList = ListView(this).apply {
            adapter = pickAdapter; divider = null; setBackgroundColor(Color.BLACK)
            setOnItemClickListener { _, _, pos, _ -> onPick(windows[pos]) }
        }
        btnPreview = primary(btn(getString(R.string.layout_btn_preview)) { goPreview() })
        val pickBtns = row(
            cell(getString(R.string.layout_btn_back_draw)) { show(Page.BOARD) } to 1f,
            cell(getString(R.string.layout_btn_auto)) { picker.autoFill(windows.map { it.id }); pickChanged() } to 1f,
            cell(getString(R.string.layout_btn_refresh)) { requestList(force = true) } to 1f,
        )
        pickPage = page().apply {
            addView(label(getString(R.string.layout_pick_title), 20f, bold = true))
            addView(pickDesc)
            addView(pickList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(pickBtns)
            addView(btnPreview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dpi(6f) })
        }

        // 3) 미리보기 화면
        previewView = BoardView(this).apply { interactive = false; board = this@LayoutActivity.board }
        previewDesc = label(getString(R.string.layout_preview_desc), 14f, 0xCCFFFFFF.toInt())
        previewWarn = label("", 14f, 0xFFFFB74D.toInt())
        btnApply = primary(btn(getString(R.string.layout_btn_apply)) { askApply() })
        val prevBtns = row(cell(getString(R.string.layout_btn_back_pick)) { show(Page.PICK) } to 1f, btnApply to 2f)
        previewPage = page().apply {
            addView(label(getString(R.string.layout_preview_title), 20f, bold = true))
            addView(previewDesc)
            addView(previewView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(previewWarn)
            addView(prevBtns)
        }

        // 4) 결과 화면
        resultText = label("", 16f)
        btnResultUndo = cell(getString(R.string.layout_btn_undo)) { doUndo() }
        val resBtns = row(
            btnResultUndo to 1f,
            cell(getString(R.string.layout_btn_again)) { picker = WindowPicker(max(1, board.size)); show(Page.BOARD); requestList(force = true) } to 1f,
            cell(getString(R.string.layout_btn_close_plain)) { tryExit() } to 1f,
        )
        resultPage = page().apply {
            addView(ScrollView(this@LayoutActivity).apply { addView(resultText) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(resBtns)
        }

        // 5) 막힘 화면(연결 없음·지원 안 함·허용 꺼짐)
        blockedText = label("", 17f).apply { gravity = Gravity.CENTER }
        blockedRecheck = btn(getString(R.string.layout_btn_recheck)) { requestList(force = true) }
        blockedPage = page().apply {
            gravity = Gravity.CENTER
            addView(blockedText); addView(blockedRecheck)
            addView(btn(getString(R.string.layout_btn_close_plain)) { finish() })
        }

        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            for (p in listOf(boardPage, pickPage, previewPage, resultPage, blockedPage)) {
                addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        updateButtons()
    }

    private fun hideBars() {
        if (android.os.Build.VERSION.SDK_INT >= 30) window.insetsController?.hide(WindowInsets.Type.systemBars())
        else @Suppress("DEPRECATION") run { window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBars() }

    private fun show(p: Page) {
        page = p
        boardPage.visibility = if (p == Page.BOARD) View.VISIBLE else View.GONE
        pickPage.visibility = if (p == Page.PICK) View.VISIBLE else View.GONE
        previewPage.visibility = if (p == Page.PREVIEW) View.VISIBLE else View.GONE
        resultPage.visibility = if (p == Page.RESULT) View.VISIBLE else View.GONE
        blockedPage.visibility = if (p == Page.BLOCKED) View.VISIBLE else View.GONE
        if (p == Page.BOARD) { swapFrom = -1; boardView.selected = -1; boardView.invalidate() }
    }

    private fun block(msg: String, recheck: Boolean) {
        blockedText.text = msg
        blockedRecheck.visibility = if (recheck) View.VISIBLE else View.GONE
        show(Page.BLOCKED)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        when (page) {
            Page.PICK -> show(Page.BOARD)
            Page.PREVIEW -> show(Page.PICK)
            Page.BOARD, Page.RESULT -> tryExit()
            else -> finish()
        }
    }

    // ───────────────────────── 그리기 ─────────────────────────

    private fun onDrawn(r: LayoutBoard.AddResult) {
        when (r) {
            is LayoutBoard.AddResult.Added -> {}
            LayoutBoard.AddResult.TooSmall -> toast(R.string.layout_too_small)
            LayoutBoard.AddResult.Covered -> toast(R.string.layout_covered)
            LayoutBoard.AddResult.Full -> toast(R.string.layout_full)
        }
        boardChanged()
    }

    /** 칸이 바뀌면 고른 창과 번호 교환 선택을 모두 비운다(번호가 달라지므로). */
    private fun boardChanged() {
        swapFrom = -1; boardView.selected = -1
        picker = WindowPicker(max(1, board.size))
        boardView.invalidate()
        updateButtons()
    }

    private fun onLongCell(i: Int) {
        if (swapFrom < 0) {
            swapFrom = i; boardView.selected = i
            toast(getString(R.string.layout_swap_first, i + 1))
        } else if (swapFrom == i) {
            swapFrom = -1; boardView.selected = -1; toast(R.string.layout_swap_cancel)
        } else {
            val a = swapFrom
            if (board.swap(a, i)) toast(getString(R.string.layout_swap_done, a + 1, i + 1))
            boardChanged()
        }
        boardView.invalidate()
    }

    private fun applyMonitor() {
        val m = monitors.getOrNull(monitor)
        val ratio = if (m != null && m.w > 0 && m.h > 0) m.w.toFloat() / m.h else 16f / 9f
        boardView.aspect = ratio; previewView.aspect = ratio
        boardView.invalidate(); previewView.invalidate()
    }

    private fun updateCount() {
        val minimized = windows.count { it.minimized }
        countText.text = when {
            !listLoaded -> getString(R.string.layout_loading)
            minimized > 0 -> getString(R.string.layout_open_count_min, windows.size, minimized)
            else -> getString(R.string.layout_open_count, windows.size)
        }
    }

    private fun updateButtons() {
        val has = board.size > 0
        fun en(b: Button, on: Boolean) { b.isEnabled = on; b.alpha = if (on) 1f else 0.4f }
        en(btnUndoCell, has); en(btnClear, has); en(btnSave, has); en(btnNext, has && listLoaded)
        en(btnLoad, true)
        val rec = LayoutBoard.recommended(windows.size)
        for ((n, b) in splitButtons) {
            b.text = getString(if (listLoaded && n == rec) R.string.layout_btn_split_rec else R.string.layout_btn_split, n)
        }
        btnMonitor.visibility = if (monitors.size >= 2) View.VISIBLE else View.GONE
        val mon = monitors.getOrNull(monitor)
        btnMonitor.text = getString(R.string.layout_btn_monitor, monitor + 1, max(1, monitors.size), if (mon?.primary == true) getString(R.string.layout_monitor_main) else "")
        hintText.visibility = if (has) View.GONE else View.VISIBLE
        swapHint.visibility = if (has) View.VISIBLE else View.GONE
    }

    // ───────────────────────── 저장·불러오기 ─────────────────────────

    private fun savedList(): List<SavedLayout> = SavedLayouts.decode(prefs.getString("saved", null))

    private fun askSave() {
        if (board.size == 0) return
        val input = EditText(this).apply {
            hint = getString(R.string.layout_save_hint); inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(android.text.InputFilter.LengthFilter(SavedLayouts.MAX_NAME))
        }
        AlertDialog.Builder(this).setTitle(R.string.layout_save_title).setView(input)
            .setPositiveButton(R.string.layout_ok) { _, _ ->
                val name = SavedLayouts.cleanName(input.text.toString())
                if (name == null) { toast(R.string.layout_save_empty); return@setPositiveButton }
                val next = SavedLayouts.put(savedList(), SavedLayout(name, board.cells))
                if (next == null) { toast(R.string.layout_save_full); return@setPositiveButton }
                prefs.edit().putString("saved", SavedLayouts.encode(next)).apply()
                toast(getString(R.string.layout_saved, name))
            }
            .setNegativeButton(R.string.layout_cancel, null).show()
    }

    private fun askLoad() {
        val list = savedList()
        if (list.isEmpty()) { toast(R.string.layout_load_empty); return }
        val names = list.map { "${it.name} (${it.cells.size})" }.toTypedArray()
        val dlg = AlertDialog.Builder(this).setTitle(R.string.layout_load_title)
            .setItems(names) { _, i ->
                if (board.load(list[i].cells)) { boardChanged(); toast(getString(R.string.layout_loaded, list[i].name)) } else toast(R.string.layout_load_bad)
            }
            .setNegativeButton(R.string.layout_cancel, null).create()
        dlg.listView.setOnItemLongClickListener { _, _, i, _ ->
            AlertDialog.Builder(this).setMessage(getString(R.string.layout_delete_ask, list[i].name))
                .setPositiveButton(R.string.layout_delete) { _, _ ->
                    prefs.edit().putString("saved", SavedLayouts.encode(SavedLayouts.remove(savedList(), list[i].name))).apply()
                    toast(R.string.layout_deleted); dlg.dismiss()
                }
                .setNegativeButton(R.string.layout_cancel, null).show()
            true
        }
        dlg.show()
    }

    // ───────────────────────── 창 고르기 ─────────────────────────

    private fun goPick() {
        if (board.size == 0 || !listLoaded) return
        picker = WindowPicker(board.size)
        pickChanged()
        show(Page.PICK)
    }

    private fun onPick(w: LayoutMessages.Win) {
        when (picker.toggle(w.id)) {
            WindowPicker.Toggle.Full -> toast(R.string.layout_pick_full)
            else -> {}
        }
        pickChanged()
    }

    private fun pickChanged() {
        val more = board.size > windows.size
        pickDesc.text = buildString {
            append(getString(R.string.layout_pick_desc, board.size, picker.count))
            if (windows.isEmpty()) append("\n").append(getString(R.string.layout_pick_none))
            if (more) append("\n").append(getString(R.string.layout_pick_more_cells, board.size, windows.size))
        }
        btnPreview.isEnabled = picker.count > 0; btnPreview.alpha = if (picker.count > 0) 1f else 0.4f
        if (picker.count == 0 && windows.isNotEmpty()) pickDesc.append("\n" + getString(R.string.layout_pick_need_one))
        pickAdapter.notifyDataSetChanged()
    }

    private inner class PickAdapter : BaseAdapter() {
        override fun getCount() = windows.size
        override fun getItem(position: Int) = windows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val w = windows[position]
            val n = picker.numberOf(w.id)
            val badge = TextView(this@LayoutActivity).apply {
                text = n?.toString() ?: ""; textSize = 22f; gravity = Gravity.CENTER; setTextColor(Color.BLACK)
                setBackgroundColor(if (n != null) 0xFF64B5F6.toInt() else 0xFF2A2A2A.toInt())
                minWidth = dpi(48f); minHeight = dpi(48f)
            }
            val t = TextView(this@LayoutActivity).apply {
                text = w.title; textSize = 16f; setTextColor(Color.WHITE); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }
            val sub = TextView(this@LayoutActivity).apply {
                text = listOf(w.exe, if (w.minimized) getString(R.string.layout_pick_minimized) else "").filter { it.isNotEmpty() }.joinToString(" ")
                textSize = 12f; setTextColor(0x88FFFFFF.toInt())
            }
            val col = LinearLayout(this@LayoutActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dpi(12f), 0, 0, 0); addView(t); addView(sub) }
            return LinearLayout(this@LayoutActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpi(6f), 0, dpi(6f)); minimumHeight = dpi(56f)
                setBackgroundColor(if (n != null) 0xFF1A2733.toInt() else Color.BLACK)
                addView(badge, LinearLayout.LayoutParams(dpi(48f), dpi(48f)))
                addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
    }

    // ───────────────────────── 미리보기·적용 ─────────────────────────

    private fun goPreview() {
        if (picker.count == 0) return
        val titles = windows.associate { it.id to it.title }
        previewView.labels = picker.assignments().map { id -> id?.let { titles[it] } ?: getString(R.string.layout_empty_cell) }
        previewView.invalidate()
        previewWarn.text = if (board.size > windows.size) getString(R.string.layout_pick_more_cells, board.size, windows.size) else ""
        previewWarn.visibility = if (previewWarn.text.isEmpty()) View.GONE else View.VISIBLE
        show(Page.PREVIEW)
    }

    private fun askApply() {
        if (busy || picker.count == 0) return
        val chosen = picker.assignments().filterNotNull().toSet()
        val rest = windows.count { it.id !in chosen && !it.minimized }
        if (rest == 0) { doApply(false); return }
        AlertDialog.Builder(this).setTitle(R.string.layout_rest_title).setMessage(getString(R.string.layout_rest_msg, rest))
            .setPositiveButton(R.string.layout_rest_yes) { _, _ -> doApply(true) }
            .setNeutralButton(R.string.layout_rest_no) { _, _ -> doApply(false) }
            .setNegativeButton(R.string.layout_cancel, null).show()
    }

    private fun doApply(minimizeRest: Boolean) {
        if (!connected()) { toast(R.string.layout_disconnected); return }
        busy = true
        titlesAtApply = windows.associate { it.id to it.title }
        btnApply.isEnabled = false; btnApply.text = getString(R.string.layout_applying)
        LayoutClient.apply(device, monitor, board.cells, picker.assignments(), minimizeRest)
    }

    private fun doUndo() {
        val id = lastUndoId ?: return
        if (busy) return
        if (!connected()) { toast(R.string.layout_disconnected); return }
        busy = true
        btnResultUndo.isEnabled = false; btnResultUndo.text = getString(R.string.layout_undoing)
        LayoutClient.undo(device, id)
    }

    private fun resetApplyButtons() {
        busy = false
        btnApply.isEnabled = true; btnApply.text = getString(R.string.layout_btn_apply)
        btnResultUndo.isEnabled = true; btnResultUndo.text = getString(R.string.layout_btn_undo)
    }

    // ───────────────────────── 노트북 응답 ─────────────────────────

    private fun connected() = LinkRuntime.reachable().any { it.deviceId.equals(device, ignoreCase = true) && !it.viaRelay }

    private fun requestList(force: Boolean = false) {
        if (!alive || (listInflight && !force)) return
        listInflight = true
        LayoutClient.requestList(device)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!alive) return
            val ok = connected()
            if (!ok) showStatus(getString(R.string.layout_disconnected))
            else if (statusText.text == getString(R.string.layout_disconnected)) showStatus(null)
            // 그리기·창 고르기 중에는 5초마다 목록을 새로 받아, 창이 닫히거나 새로 열리면 개수를 다시 센다.
            if (ok && (page == Page.BOARD || page == Page.PICK) && !busy) requestList()
            main.postDelayed(this, REFRESH_MS)
        }
    }

    private fun showStatus(msg: String?) {
        statusText.text = msg ?: ""
        statusText.visibility = if (msg.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun errorText(code: String?): String = getString(
        when (code) {
            "unsupported" -> R.string.layout_err_unsupported
            "disabled" -> R.string.layout_err_disabled
            "rate_limited" -> R.string.layout_err_rate_limited
            "too_many_slots" -> R.string.layout_err_too_many_slots
            "out_of_range", "invalid" -> R.string.layout_err_out_of_range
            "duplicate_window" -> R.string.layout_err_duplicate_window
            "overlap" -> R.string.layout_err_overlap
            "bad_monitor" -> R.string.layout_err_bad_monitor
            "list_first" -> R.string.layout_err_list_first
            "busy" -> R.string.layout_err_busy
            "no_undo" -> R.string.layout_err_no_undo
            else -> R.string.layout_err_other
        },
    )

    override fun onList(r: LayoutMessages.ListReply) {
        listInflight = false
        if (!alive) return
        if (!r.ok) {
            when (r.error) {
                "disabled" -> block(errorText(r.error), recheck = true)
                "unsupported" -> block(errorText(r.error), recheck = false)
                else -> showStatus(errorText(r.error))
            }
            return
        }
        val before = windows.size
        val wasLoaded = listLoaded
        windows = r.windows; monitors = r.monitors; listLoaded = true
        if (monitor >= monitors.size) monitor = 0
        showStatus(if (connected()) null else getString(R.string.layout_disconnected))
        applyMonitor(); updateCount(); updateButtons()
        val dropped = picker.retainOnly(windows.map { it.id }.toSet())
        if (page == Page.BLOCKED) show(Page.BOARD)
        if (page == Page.PICK || page == Page.PREVIEW) {
            if (dropped > 0) toast(getString(R.string.layout_pick_closed, dropped))
            else if (wasLoaded && before != windows.size) toast(getString(R.string.layout_list_changed, windows.size))
            pickChanged()
            if (page == Page.PREVIEW) { if (picker.count == 0) show(Page.PICK) else goPreview() }
        }
    }

    override fun onResult(r: LayoutMessages.ResultReply) {
        if (!alive) return
        resetApplyButtons()
        if (!r.ok) {
            toast(errorText(r.error))
            if (r.error == "list_first" || r.error == "bad_monitor") requestList(force = true)
            if (r.error == "disabled") block(errorText(r.error), recheck = true)
            return
        }
        if (r.kind == "undo") {
            lastUndoId = null
            val sb = StringBuilder(getString(R.string.layout_undo_done, r.restored))
            if (r.failed > 0) sb.append("\n").append(getString(R.string.layout_undo_partial, r.failed))
            resultText.text = sb
            btnResultUndo.visibility = View.GONE
            show(Page.RESULT)
            return
        }
        lastUndoId = r.undoId
        val sb = StringBuilder()
        sb.append(getString(if (r.placed > 0) R.string.layout_result_ok else R.string.layout_result_none, r.placed))
        if (r.adjusted.isNotEmpty()) sb.append("\n").append(getString(R.string.layout_result_adjusted, r.adjusted.joinToString(", ") { "${it + 1}번" }))
        if (r.minimized.isNotEmpty()) sb.append("\n").append(getString(R.string.layout_result_minimized, r.minimized.size))
        if (r.minimizeFailed > 0) sb.append("\n").append(getString(R.string.layout_result_min_failed, r.minimizeFailed))
        for (item in r.failedItems) {
            val why = getString(
                when (item.reason) {
                    "unknown_window" -> R.string.layout_reason_unknown_window
                    "closed" -> R.string.layout_reason_closed
                    "denied" -> R.string.layout_reason_denied
                    else -> R.string.layout_reason_other
                },
            )
            sb.append("\n").append(getString(R.string.layout_result_item_fail, item.slot + 1, titlesAtApply[item.windowId] ?: "", why))
        }
        if (r.undoId != null) sb.append("\n\n").append(getString(R.string.layout_result_note))
        resultText.text = sb
        btnResultUndo.visibility = if (r.undoId != null) View.VISIBLE else View.GONE
        show(Page.RESULT)
        requestList(force = true)
    }

    override fun onFailed(what: String, reason: String) {
        if (!alive) return
        if (what == "list") listInflight = false
        resetApplyButtons()
        val msg = when {
            what == "apply" && reason == "timeout" -> getString(R.string.layout_timeout_apply)
            reason == "timeout" -> getString(R.string.layout_fail_timeout)
            else -> getString(R.string.layout_fail_send)
        }
        if (what == "list") showStatus(msg) else toast(msg)
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        alive = false
        main.removeCallbacks(tick)
        LayoutClient.clear(this)
        app.linkbridge.link.HandleOverlay.sync(this)
        super.onDestroy()
    }

    // ───────────────────────── 그림판 ─────────────────────────

    /** 노트북 화면 모양의 사각형 위에 칸을 그리고 보여 주는 뷰. 좌표는 0~10000 정규화. */
    private class BoardView(ctx: Context) : View(ctx) {
        var board: LayoutBoard = LayoutBoard()
        var aspect = 16f / 9f
        var interactive = true
        var topReserve = 0f
        var bottomReserve = 0f
        var labels: List<String> = emptyList()
        var selected = -1
        var onAdded: ((LayoutBoard.AddResult) -> Unit)? = null
        var onLongCell: ((Int) -> Unit)? = null

        private val d = ctx.resources.displayMetrics.density
        private val scr = RectF()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d }
        private val num = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; isFakeBoldText = true }
        private val txt = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFCFD8DC.toInt(); textAlign = Paint.Align.CENTER }
        private val slop = max(10f, ViewConfiguration.get(ctx).scaledTouchSlop.toFloat())
        private var downX = 0f; private var downY = 0f; private var curX = 0f; private var curY = 0f
        private var drawing = false; private var longFired = false; private var down = false
        private val longPress = Runnable {
            if (down && !drawing) {
                val n = toNorm(downX, downY)
                board.hit(n.first, n.second)?.let { longFired = true; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); onLongCell?.invoke(it) }
            }
        }

        private fun layoutScreen() {
            val pad = 16f * d
            val aw = width - 2 * pad
            val ah = height - 2 * pad - topReserve - bottomReserve
            if (aw <= 0 || ah <= 0) { scr.setEmpty(); return }
            val w = min(aw, ah * aspect)
            val h = w / aspect
            val l = pad + (aw - w) / 2f
            val t = pad + topReserve + (ah - h) / 2f
            scr.set(l, t, l + w, t + h)
        }

        private fun toNorm(x: Float, y: Float): Pair<Int, Int> {
            if (scr.width() <= 0f) return Pair(0, 0)
            val nx = ((x - scr.left) / scr.width() * LayoutBoard.FULL).toInt().coerceIn(0, LayoutBoard.FULL)
            val ny = ((y - scr.top) / scr.height() * LayoutBoard.FULL).toInt().coerceIn(0, LayoutBoard.FULL)
            return Pair(nx, ny)
        }

        private fun px(c: Cell) = RectF(
            scr.left + scr.width() * c.x / LayoutBoard.FULL, scr.top + scr.height() * c.y / LayoutBoard.FULL,
            scr.left + scr.width() * c.r / LayoutBoard.FULL, scr.top + scr.height() * c.b / LayoutBoard.FULL,
        )

        override fun onDraw(c: Canvas) {
            layoutScreen()
            if (scr.isEmpty) return
            fill.color = 0xFF141414.toInt(); c.drawRect(scr, fill)
            stroke.color = 0xFF555555.toInt(); c.drawRect(scr, stroke)
            val cells = board.cells
            cells.forEachIndexed { i, cell ->
                val r = px(cell)
                r.inset(1.5f * d, 1.5f * d)
                fill.color = if (i == selected) 0xFF6D4C1F.toInt() else 0xFF1E3A5F.toInt(); c.drawRoundRect(r, 6f * d, 6f * d, fill)
                stroke.color = if (i == selected) 0xFFFFB74D.toInt() else 0xFF90CAF9.toInt(); c.drawRoundRect(r, 6f * d, 6f * d, stroke)
                val small = min(r.width(), r.height())
                num.textSize = (small * 0.42f).coerceIn(16f * d, 64f * d)
                val label = labels.getOrNull(i)
                val cy = if (label != null) r.centerY() - num.textSize * 0.1f else r.centerY() + num.textSize * 0.35f
                c.drawText((i + 1).toString(), r.centerX(), cy, num)
                if (label != null) {
                    txt.textSize = (small * 0.12f).coerceIn(11f * d, 16f * d)
                    val avail = max(8f, r.width() - 12f * d)
                    val s = TextUtils.ellipsize(label, txt, avail, TextUtils.TruncateAt.END).toString()
                    c.drawText(s, r.centerX(), cy + num.textSize * 0.55f + txt.textSize, txt)
                }
            }
            if (drawing) {
                val r = RectF(min(downX, curX), min(downY, curY), max(downX, curX), max(downY, curY))
                fill.color = 0x3366BB6A; c.drawRect(r, fill)
                stroke.color = 0xFF66BB6A.toInt(); c.drawRect(r, stroke)
            }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!interactive) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down = true; drawing = false; longFired = false
                    downX = e.x; downY = e.y; curX = e.x; curY = e.y
                    postDelayed(longPress, 550)
                }
                MotionEvent.ACTION_MOVE -> if (down) {
                    curX = e.x; curY = e.y
                    if (!drawing && hypot(curX - downX, curY - downY) > slop) { drawing = true; removeCallbacks(longPress) }
                    if (drawing) invalidate()
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(longPress)
                    if (drawing && !longFired) {
                        val a = toNorm(downX, downY); val b = toNorm(e.x, e.y)
                        onAdded?.invoke(board.add(a.first, a.second, b.first, b.second))
                    }
                    down = false; drawing = false; invalidate()
                }
                MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPress); down = false; drawing = false; invalidate() }
            }
            return true
        }
    }

    companion object {
        const val EXTRA_DEVICE = "device"
        private const val REFRESH_MS = 5_000L

        /** 화면 나누기를 연다. [deviceId]는 같은 Wi-Fi로 직접 연결된 노트북의 기기 번호. */
        @JvmStatic
        fun intent(c: Context, deviceId: String): Intent = Intent(c, LayoutActivity::class.java).putExtra(EXTRA_DEVICE, deviceId)
    }
}
