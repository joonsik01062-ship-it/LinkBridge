package app.linkbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.AppRoot
import app.linkbridge.ui.LinkBridgeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        LinkRuntime.init(this)
        if (savedInstanceState == null) handleTab(intent) // 화면을 다시 만들 때는 보던 곳을 그대로 둔다
        // 앱 아이콘으로 새로 켰을 때만: 처음이면 긴 인트로, 그 뒤로는 짧은 로고 장면. 알림·바로가기로 열면 건너뛴다.
        val fresh = savedInstanceState == null && intent?.action == android.content.Intent.ACTION_MAIN && intent?.getStringExtra(EXTRA_TAB) == null
        var splash = false
        if (fresh && !IntroPrefs.seen(this)) IntroActivity.start(this) else if (fresh) splash = true
        setContent {
            LinkBridgeTheme {
                var showSplash by rememberSaveable { mutableStateOf(splash) }
                AppRoot()
                if (showSplash) app.linkbridge.ui.IntroSplash { showSplash = false } else app.linkbridge.ui.PermissionChecklistFirstRun()
            }
        }
    }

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
