package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.linkbridge.core.LayoutMessages
import app.linkbridge.link.LayoutClient
import app.linkbridge.link.LinkRuntime

/**
 * 창 목록(링 > 창 정리 > 창 목록): 노트북에 열린 창을 폰에서 보고, 고른 창을 [앞으로] 가져오거나 [최소화]한다.
 * Win·Alt+Tab 키는 노트북이 받지 않으므로(안전 차단) 그 대신 쓰는 길이다. 메시지는 화면 나누기와 같은 `layout` 기능(0x0603 목록, 0x0605 동작)이고,
 * 노트북 쪽 허용은 [조종 허용] 탭의 [폰이 화면 보기·조작 허용] 스위치를 따른다. 화면 보기 세션은 필요 없다.
 */
class WindowsActivity : Activity(), LayoutClient.Listener {
    private lateinit var device: String
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private var alive = true

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dev = intent.getStringExtra(EXTRA_DEVICE)
        if (dev == null) { finish(); return }
        device = dev
        status = TextView(this).apply { setTextColor(0xFFFFB74D.toInt()); textSize = 14f; setPadding(0, dp(8f), 0, dp(8f)) }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(app.linkbridge.ui.ExitViews.button(this@WindowsActivity) { finish() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10f) })
            addView(TextView(this@WindowsActivity).apply { text = "창 목록"; setTextColor(Color.WHITE); textSize = 20f; setTypeface(typeface, android.graphics.Typeface.BOLD) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btn("새로고침") { requestList() })
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(12f), dp(16f), dp(12f))
            addView(head); addView(status)
            addView(ScrollView(this@WindowsActivity).apply { addView(list) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        // targetSdk 35 는 화면 끝까지 그린다: 윗줄이 상태 표시줄 밑에 깔리지 않게.
        col.setOnApplyWindowInsetsListener { v, i ->
            @Suppress("DEPRECATION") v.setPadding(dp(16f) + i.systemWindowInsetLeft, dp(12f) + i.systemWindowInsetTop, dp(16f) + i.systemWindowInsetRight, dp(12f) + i.systemWindowInsetBottom)
            i
        }
        setContentView(col.apply { setBackgroundColor(Color.BLACK) })
        requestList()
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; minimumHeight = dp(48f); minimumWidth = dp(64f); maxLines = 1
        setOnClickListener { onClick() }
    }

    /** 누를 때마다 연결을 다시 본다(처음에 못 붙으면 새로고침이 영원히 '가져오는 중'이었다). */
    private fun requestList() {
        val features = LinkRuntime.peerFeatures(device)
        when {
            features == null -> status.text = "노트북과 같은 Wi-Fi로 직접 연결돼야 해요."
            LayoutMessages.FEATURE !in features -> status.text = "이 노트북은 창 목록을 지원하지 않거나(Windows만) 노트북 앱 [조종 허용]의 '폰이 화면 보기·조작 허용'이 꺼져 있어요."
            else -> { LayoutClient.listener = this; status.text = "창 목록을 가져오는 중…"; LayoutClient.requestList(device) }
        }
    }

    override fun onList(r: LayoutMessages.ListReply) {
        if (!alive) return
        if (!r.ok) { status.text = "창 목록을 가져오지 못했어요. " + LayoutMessages.easyError(r.error); return }
        status.text = if (r.windows.isEmpty()) "열린 창이 없어요." else "창 ${r.windows.size}개" + if (r.truncated) " (일부만 보여요)" else ""
        list.removeAllViews()
        for (w in r.windows) {
            val title = TextView(this).apply {
                text = (if (w.minimized) "(최소화) " else "") + w.title.ifBlank { w.exe }
                setTextColor(Color.WHITE); textSize = 15f; maxLines = 2
            }
            val sub = TextView(this).apply { text = w.exe; setTextColor(0x99FFFFFF.toInt()); textSize = 12f; maxLines = 1 }
            val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(sub) }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4f), 0, dp(4f))
                addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(btn("앞으로") { LayoutClient.windowAction(device, w.id, LayoutMessages.ACTION_FOCUS) })
                addView(btn("최소화") { LayoutClient.windowAction(device, w.id, LayoutMessages.ACTION_MINIMIZE) })
            }
            list.addView(row)
        }
    }

    override fun onResult(r: LayoutMessages.ResultReply) {
        if (!alive) return
        if (!r.ok) {
            toast(LayoutMessages.easyError(r.error))
            if (r.error == "list_first") requestList()
            return
        }
        toast(if (r.placed > 0) "했어요." else "못 했어요. 윈도가 다른 프로그램을 앞으로 가져오는 것을 막았거나 창이 닫혔을 수 있어요.")
        requestList()
    }

    override fun onFailed(what: String, reason: String) {
        if (alive) toast(if (reason == "timeout") "노트북이 답하지 않아요." else "보내지 못했어요. 연결을 확인해 주세요.")
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        alive = false
        if (LayoutClient.listener === this) LayoutClient.listener = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DEVICE = "device"
        fun intent(c: Context, deviceId: String) = Intent(c, WindowsActivity::class.java).putExtra(EXTRA_DEVICE, deviceId)
    }
}
