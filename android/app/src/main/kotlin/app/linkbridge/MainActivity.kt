package app.linkbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.AppRoot
import app.linkbridge.ui.LinkBridgeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 앱 바탕은 늘 어둡다: 폰이 밝은 모드여도 시계·배터리·아래 막대를 밝은 색으로.
        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT).let { enableEdgeToEdge(it, it) }
        LinkRuntime.init(this)
        if (savedInstanceState == null) handleTab(intent) // 화면을 다시 만들 때는 보던 곳을 그대로 둔다
        // 앱 아이콘으로 새로 켰을 때마다 인트로(누르면 건너뜀). 알림·바로가기로 열면 틀지 않는다.
        val fresh = savedInstanceState == null && intent?.action == android.content.Intent.ACTION_MAIN && intent?.getStringExtra(EXTRA_TAB) == null
        if (fresh && IntroPrefs.autoPlay(this)) IntroActivity.start(this)
        setContent {
            LinkBridgeTheme {
                AppRoot()
                app.linkbridge.ui.PermissionChecklistFirstRun()
            }
        }
    }

    /** 대답하는 중에 화면 아무 데나 만지면 말을 그치고 듣는다. */
    override fun onUserInteraction() { super.onUserInteraction(); app.linkbridge.ui.voice.VoiceControl.tapped() }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTab(intent)
    }

    private fun handleTab(i: android.content.Intent?) {
        if (i?.getStringExtra(EXTRA_TAB) == TAB_TOOLS) app.linkbridge.ui.AppNav.openTools(i.getStringExtra(EXTRA_TOOL).orEmpty())
    }

    /** 앱이 보일 때마다: 상시 연결이 켜져 있고 등록된 기기가 있으면 서비스가 돌고 있게 한다(이미 돌면 아무 일도 없다). */
    override fun onStart() {
        super.onStart()
        LinkRuntime.ensureStarted(this)
    }

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_TOOLS = "tools"
        /** 도구 탭에서 바로 펼칠 기능 아이디(없으면 덱 첫 화면). */
        const val EXTRA_TOOL = "tool"
    }
}
