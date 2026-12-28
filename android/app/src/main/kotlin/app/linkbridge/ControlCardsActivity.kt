package app.linkbridge

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.FutureTouchGuideCard
import app.linkbridge.ui.LinkBridgeTheme
import app.linkbridge.ui.ScreenShareCard
import app.linkbridge.ui.SubScreen
import app.linkbridge.ui.tools.AudioCastCard
import app.linkbridge.ui.tools.UniInputCard

/**
 * 링의 [세부 설정] 항목이 여는 설정 화면: 소리(음량·지연·밤 제한), 폰 이동(통합 입력·내 폰 보여 주기), 미래(제스처·센서) 값.
 * 조종 탭에는 이 카드들이 없고 링에서만 들어온다(링에 넣기엔 큰 슬라이더·허용 목록이 있는 것들).
 */
class ControlCardsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 앱 바탕은 늘 어둡다: 폰이 밝은 모드여도 시계·배터리·아래 막대를 밝은 색으로.
        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT).let { enableEdgeToEdge(it, it) }
        LinkRuntime.init(this)
        val page = intent.getStringExtra(EXTRA_PAGE) ?: PAGE_AUDIO
        setContent {
            LinkBridgeTheme {
                Scaffold { pad ->
                    Box(androidx.compose.ui.Modifier.padding(pad)) {
                        when (page) {
                            PAGE_REMOTE -> SubScreen("노트북으로 폰 쓰기 · 내 폰 보여 주기", onBack = { finish() }, exitLabel = app.linkbridge.ui.ExitLabels.EXIT) { UniInputCard(); ScreenShareCard() }
                            PAGE_FUTURE -> SubScreen("미래 · 기울기·흔들기 설정", onBack = { finish() }, exitLabel = app.linkbridge.ui.ExitLabels.EXIT) { FutureTouchGuideCard() }
                            else -> SubScreen("소리 세부 설정", onBack = { finish() }, exitLabel = app.linkbridge.ui.ExitLabels.EXIT) { AudioCastCard() }
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_PAGE = "page"
        const val PAGE_AUDIO = "audio"
        const val PAGE_REMOTE = "remote"
        const val PAGE_FUTURE = "future"
        fun intent(c: Context, page: String) = Intent(c, ControlCardsActivity::class.java).putExtra(EXTRA_PAGE, page)
    }
}
