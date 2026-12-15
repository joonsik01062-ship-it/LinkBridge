package app.linkbridge

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.linkbridge.ui.LinkBridgeTheme
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.tools.CmdCard

/** 글과 명령 화면(조종 화면의 [기능] 다이얼에서 연다). 도구 탭의 카드와 같은 카드를 쓴다. 노트북이 `cmd`를 알릴 때만 다이얼에 나타난다. */
class CmdActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            LinkBridgeTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        TextButton(onClick = { finish() }, modifier = Modifier.minTouch()) { Text("← 돌아가기") }
                        CmdCard()
                    }
                }
            }
        }
    }

    companion object {
        fun intent(c: Context, deviceId: String): Intent = Intent(c, CmdActivity::class.java).putExtra("device", deviceId)
    }
}
