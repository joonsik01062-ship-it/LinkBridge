package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.HoloModel
import app.linkbridge.core.LayoutMessages
import app.linkbridge.core.ScreenQuality
import app.linkbridge.core.WinBox
import app.linkbridge.link.LayoutClient
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ScreenViewer
import app.linkbridge.ui.future.HoloCardsView
import app.linkbridge.ui.future.HoloZoomView

/**
 * 홀로그램 창: 노트북에 열린 창을 폰 화면에 3D 카드로 펼친다(창 목록·창 동작은 화면 나누기와 같은 `layout` 기능, 새 메시지 없음).
 *  - 카드를 위로 휙 → 그 창을 노트북에서 앞으로, 아래로 휙 → 최소화
 *  - 두 손가락 벌리기 → 확대 스캔(그 창을 앞으로 가져온 뒤 화면 보기 영상에서 그 창 부분만 크게)
 *  - [겹쳐 보기] → 카드가 반투명 층으로 겹침(좌우로 넘겨 앞뒤를 바꾸고, 위로 던지면 그 층의 창이 앞으로)
 * 왜 마우스보다 나은가: Alt+Tab 은 창을 하나씩 돌려 보지만 여기서는 모든 창을 한눈에 보고 던져서 고른다. 확대 스캔은 작은 글씨 창을 손으로 당겨 읽는다.
 * 실기기에서 돌려 보지 못했다(docs/제작-미래-지휘봉홀로그램.md).
 */
class HoloActivity : Activity(), LayoutClient.Listener, HoloCardsView.Callback, ScreenViewer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var device: String
    private lateinit var cards: HoloCardsView
    private lateinit var zoom: HoloZoomView
    private lateinit var zoomLayer: FrameLayout
    private lateinit var zoomLabel: TextView
    private lateinit var status: TextView
    private lateinit var stackBtn: Button
    private var alive = true
    private var reply: LayoutMessages.ListReply? = null
    private var boxes: List<WinBox> = emptyList()
    private var zoomBox: WinBox? = null
    private var zoomWanted: String? = null
    private var ownSession = false
    private var haveFrame = false

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dev = intent.getStringExtra(EXTRA_DEVICE)
        if (dev == null) { finish(); return }
        device = dev
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        cards = HoloCardsView(this).apply { callback = this@HoloActivity }
        status = TextView(this).apply { setTextColor(0xFFFFB74D.toInt()); textSize = 14f; gravity = Gravity.CENTER; setPadding(dp(12f), dp(4f), dp(12f), dp(4f)) }
        stackBtn = Button(this).apply { text = "겹쳐 보기"; isAllCaps = false; minimumHeight = dp(44f); setOnClickListener { toggleStack() } }
        fun btn(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; minimumHeight = dp(44f); setOnClickListener { f() } }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12f), dp(8f), dp(12f), 0)
            addView(TextView(this@HoloActivity).apply { text = "홀로그램 창"; setTextColor(0xFF80DEEA.toInt()); textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btn("새로고침") { requestList() }); addView(stackBtn); addView(btn("닫기") { finish() })
        }
        val hint = TextView(this).apply {
            setTextColor(0xCCB2EBF2.toInt()); textSize = 13f; gravity = Gravity.CENTER; setPadding(dp(16f), dp(8f), dp(16f), dp(14f))
            text = "좌우로 넘겨 고르고 · 위로 휙 = 앞으로 · 아래로 휙 = 최소화 · 두 손가락 벌리기 = 확대 스캔"
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(bar); addView(status) }
        zoom = HoloZoomView(this)
        zoomLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; setBackgroundColor(0x99000000.toInt()); setPadding(dp(12f), dp(8f), dp(12f), dp(8f)) }
        val back = Button(this).apply { text = "‹ 카드로"; isAllCaps = false; minimumHeight = dp(44f); setOnClickListener { leaveZoom() } }
        zoomLayer = FrameLayout(this).apply {
            visibility = View.GONE; setBackgroundColor(Color.BLACK)
            addView(zoom, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(zoomLabel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(dp(8f), dp(8f), 0, 0) })
            addView(back, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8f), dp(8f), 0) })
            addView(TextView(this@HoloActivity).apply { text = "두 손가락 = 확대·축소 · 한 손가락 = 초점 이동 · 두 번 탭 = 처음 모습"; setTextColor(0xCCFFFFFF.toInt()); textSize = 12f; setBackgroundColor(0x77000000) ; gravity = Gravity.CENTER; setPadding(dp(8f), dp(6f), dp(8f), dp(6f)) },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(cards, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(top, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(zoomLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(root)
        zoomWanted = intent.getStringExtra(EXTRA_ZOOM_ID)
        val features = LinkRuntime.peerFeatures(device)
        when {
            features == null -> status.text = "노트북과 같은 Wi-Fi로 직접 연결돼야 해요."
            LayoutMessages.FEATURE !in features -> status.text = "이 노트북은 창 목록을 지원하지 않거나(Windows만) 노트북 앱 [조종 허용]의 '폰이 화면 보기·조작 허용'이 꺼져 있어요."
            else -> { LayoutClient.listener = this; requestList() }
        }
    }

    private fun requestList() { status.text = "창 목록을 가져오는 중…"; LayoutClient.requestList(device) }

    private fun toggleStack() {
        cards.stack = !cards.stack
        stackBtn.text = if (cards.stack) "펼쳐 보기" else "겹쳐 보기"
        status.text = if (cards.stack) "겹쳐 보기: 좌우로 넘겨 앞뒤 층을 바꾸고, 위로 던지면 그 창이 앞으로 와요" else ""
    }

    // ── 창 목록 ──
    override fun onList(r: LayoutMessages.ListReply) {
        if (!alive) return
        if (!r.ok) { status.text = "창 목록을 가져오지 못했어요. " + LayoutMessages.easyError(r.error); return }
        reply = r; boxes = HoloModel.boxes(r)
        cards.setCards(r.windows.map { HoloCardsView.Card(it.id, it.title, it.exe, it.minimized) })
        status.text = (if (r.windows.isEmpty()) "열린 창이 없어요." else "창 ${r.windows.size}개" + if (r.truncated) " (일부만 보여요)" else "") +
            if (!HoloModel.hasRects(r) && r.windows.isNotEmpty()) " · 이 노트북 앱은 창 위치를 안 알려 줘서 확대 스캔은 못 써요(앱 업데이트 필요)" else ""
        zoomBox?.let { z -> boxes.firstOrNull { it.id == z.id }?.let { nb -> zoomBox = nb; r.screen?.let { zoom.setTarget(nb, it) } } }
        zoomWanted?.let { id -> zoomWanted = null; r.windows.firstOrNull { it.id == id }?.let { w -> startZoom(w.id) } }
    }

    override fun onResult(r: LayoutMessages.ResultReply) {
        if (!alive) return
        if (!r.ok) { toast(LayoutMessages.easyError(r.error)); if (r.error == "list_first") requestList(); return }
        toast(if (r.placed > 0) "했어요." else "못 했어요. 윈도가 다른 프로그램을 앞으로 가져오는 것을 막았거나 창이 닫혔을 수 있어요.")
        if (!zoomVisible()) requestList()
    }

    override fun onFailed(what: String, reason: String) {
        if (alive) toast(if (reason == "timeout") "노트북이 답하지 않아요." else "보내지 못했어요. 연결을 확인해 주세요.")
    }

    // ── 카드 동작 ──
    override fun onThrow(card: HoloCardsView.Card, up: Boolean) {
        cards.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        status.text = (if (up) "앞으로: " else "최소화: ") + card.title.take(24)
        LayoutClient.windowAction(device, card.id, if (up) LayoutMessages.ACTION_FOCUS else LayoutMessages.ACTION_MINIMIZE)
    }

    override fun onPinchOut(card: HoloCardsView.Card) = startZoom(card.id)

    override fun onSelected(card: HoloCardsView.Card?) {}

    // ── 확대 스캔 ──
    private fun zoomVisible() = zoomLayer.visibility == View.VISIBLE

    private fun startZoom(id: String) {
        val r = reply
        val b = boxes.firstOrNull { it.id == id }
        val screen = r?.screen
        if (r == null || b == null || screen == null) { toast("이 노트북 앱은 창 위치를 알려 주지 않아 확대 스캔을 못 해요. 노트북 앱을 업데이트해 주세요."); return }
        if (b.minimized) { toast("최소화된 창이에요. 먼저 위로 던져 앞으로 가져온 뒤 해 주세요."); return }
        val f = LinkRuntime.peerFeatures(device)
        if (f == null || "screen_view" !in f) { toast("노트북이 화면 보기를 허용하지 않아요. 노트북 앱 [조종 허용]에서 '폰이 화면 보기·조작 허용'을 켜 주세요."); return }
        if (ScreenViewer.active && !ownSession) { toast("화면 열기가 이미 켜져 있어요. 끝낸 뒤 확대 스캔을 해 주세요."); return }
        zoomBox = b; haveFrame = false
        zoom.clear(); zoom.setTarget(b, screen)
        zoomLabel.text = "확대 스캔 · " + b.name.take(26)
        zoomLayer.visibility = View.VISIBLE
        // 그 창이 다른 창에 가려 있으면 안 보이므로 먼저 앞으로 가져온다(노트북 화면이 바뀐다)
        LayoutClient.windowAction(device, b.id, LayoutMessages.ACTION_FOCUS)
        if (!ownSession) {
            if (!ScreenViewer.start(device, false, this, video = true, quality = ScreenQuality.SHARP)) { toast("화면 보기를 시작하지 못했어요."); leaveZoom(); return }
            ownSession = true
        }
    }

    private fun leaveZoom() {
        zoomLayer.visibility = View.GONE; zoom.clear(); zoomBox = null
        if (ownSession) { ownSession = false; ScreenViewer.detach(this); ScreenViewer.stop() }
        requestList()
    }

    override fun onAccepted(width: Int, height: Int, controlGranted: Boolean) {
        // 세션이 시작된 뒤 커서가 있는 모니터 기준으로 창 위치를 다시 읽는다(영상이 비추는 모니터와 같은 기준이 되도록)
        main.postDelayed({ if (alive && ownSession) LayoutClient.requestList(device) }, 500)
    }

    override fun onFrame(bmp: Bitmap) {
        if (!alive || !zoomVisible()) return
        haveFrame = true
        zoom.setFrame(bmp)
    }

    override fun onEnded(reason: String) {
        if (!ownSession) return
        ownSession = false
        if (!alive) return
        zoomLayer.visibility = View.GONE; zoom.clear(); zoomBox = null
        toast(when (reason) { "user" -> "확대 스캔을 마쳤어요."; "busy" -> "노트북이 다른 화면 보기를 하고 있어요."; "disabled" -> "노트북 앱 [조종 허용]에서 화면 보기를 허용해 주세요."; else -> "화면 보기가 끝났어요." })
        requestList()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onStop() {
        super.onStop()
        // 앱을 떠나면 영상 받기를 끝낸다(배터리·개인정보).
        if (ownSession) { ownSession = false; ScreenViewer.detach(this); ScreenViewer.stop(); zoomLayer.visibility = View.GONE; zoom.clear() }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() { if (zoomVisible()) leaveZoom() else super.onBackPressed() }

    override fun onDestroy() {
        alive = false
        main.removeCallbacksAndMessages(null)
        if (ownSession) { ownSession = false; ScreenViewer.detach(this); ScreenViewer.stop() }
        if (LayoutClient.listener === this) LayoutClient.clear(this)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEVICE = "device"
        const val EXTRA_ZOOM_ID = "zoom_id"
        fun intent(c: Context, deviceId: String) = Intent(c, HoloActivity::class.java).putExtra(EXTRA_DEVICE, deviceId)
        fun zoomIntent(c: Context, deviceId: String, windowId: String) = intent(c, deviceId).putExtra(EXTRA_ZOOM_ID, windowId)
    }
}
