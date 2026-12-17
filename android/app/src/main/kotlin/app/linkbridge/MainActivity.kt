package app.linkbridge

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.AppRoot
import app.linkbridge.ui.LinkBridgeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        LinkRuntime.init(this)
        handleTab(intent)
        setContent { LinkBridgeTheme { AppRoot(); app.linkbridge.ui.PermissionChecklistFirstRun() } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTab(intent)
    }

    private fun handleTab(i: android.content.Intent?) {
        if (i?.getStringExtra(EXTRA_TAB) == TAB_TOOLS) app.linkbridge.ui.AppNav.requestTools = true
    }

    /** 앱이 보일 때마다: 상시 연결이 켜져 있고 등록된 기기가 있으면 서비스가 돌고 있게 한다(이미 돌면 아무 일도 없다). */
    override fun onStart() {
        super.onStart()
        LinkRuntime.ensureStarted(this)
    }

    companion object {
        const val EXTRA_TAB = "tab"
        const val TAB_TOOLS = "tools"
    }
}
