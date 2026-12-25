package app.linkbridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ScreenViewer
import app.linkbridge.ui.busyNow

/**
 * 바로가기·타일이 여는 창(화면 없음): 직접 연결된 노트북을 찾아(최대 15초) 핸드폰 마우스나 노트북 화면을 연다.
 * 기다리는 동안 사용자가 다른 곳으로 가면 그만둔다(나중에 갑자기 화면이 뜨지 않게).
 */
class QuickLaunchActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var deadline = 0L
    private var toldWaiting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkRuntime.init(this)
        LinkRuntime.ensureStarted(this)
        deadline = SystemClock.elapsedRealtime() + 15_000L
    }

    override fun onStart() {
        super.onStart()
        main.post(::attempt)
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacksAndMessages(null)
        finish()
    }

    private fun attempt() {
        if (isFinishing) return
        val screen = intent?.action == ACTION_SCREEN
        // 이미 열려 있으면 그 화면으로 돌아간다.
        if (ScreenViewer.active) { open(ScreenViewerActivity.resumeIntent(this).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)); return }
        if (busyNow()) { done(getString(R.string.screenview_busy)); return }
        val direct = LinkRuntime.reachable().filter { !it.viaRelay }
        val viewer = direct.firstOrNull { LinkRuntime.screenSupport(it.deviceId).first }.takeIf { screen }
        val pad = direct.firstOrNull { LinkRuntime.screenSupport(it.deviceId).second }
        val next: Intent? = when {
            viewer != null -> ScreenViewerActivity.intent(this, viewer.deviceId, true)
            // 화면 보기를 못 하는 노트북이면 조종 탭의 [화면 열기]처럼 핸드폰 마우스로 연다.
            pad != null -> TouchpadActivity.intent(this, pad.deviceId)
            else -> null
        }
        when {
            next != null -> open(next)
            !LinkPrefs.hasPeers(this) -> done("먼저 [연결] 탭에서 노트북을 등록해 주세요.")
            direct.isNotEmpty() -> done("노트북 앱에서 '화면 보기·조작' 허용을 켜 주세요.")
            SystemClock.elapsedRealtime() >= deadline -> done("같은 Wi-Fi의 노트북에 연결하지 못했어요. 노트북의 LinkBridge가 켜져 있는지 확인해 주세요.")
            else -> {
                if (!toldWaiting) { toldWaiting = true; Toast.makeText(this, "노트북에 연결하는 중…", Toast.LENGTH_SHORT).show() }
                main.postDelayed(::attempt, 500L)
            }
        }
    }

    private fun done(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        open(Intent(this, MainActivity::class.java))
    }

    /** 이 창의 임시 작업이 아니라 앱 본래 작업에 연다(이미 열린 화면이 있으면 그 위에). */
    private fun open(i: Intent) {
        startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    companion object {
        const val ACTION_PAD = "app.linkbridge.action.PAD"
        const val ACTION_SCREEN = "app.linkbridge.action.SCREEN"
    }
}
