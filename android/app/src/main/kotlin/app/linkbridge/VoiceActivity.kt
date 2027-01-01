package app.linkbridge

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.LB
import app.linkbridge.ui.LinkBridgeTheme
import app.linkbridge.ui.tools.HoldMicWhile
import app.linkbridge.ui.voice.PhoneEar
import app.linkbridge.ui.voice.VoiceBrain
import app.linkbridge.ui.voice.VoiceControl
import app.linkbridge.ui.voice.VoiceScreen
import kotlinx.coroutines.delay

/**
 * 말로 조작의 큰 화면: 폰을 책상에 내려놓고 멀리서 보며 말한다. 열면 바로 듣기 시작하고, 나가도 앱 안에서는 계속 듣는다.
 * 폰이 누워 있거나 앞이 가려져도 잠기지 않는다(센서를 보지 않는다). 듣는 동안 화면은 꺼지지 않고, 조용하면 어두워진다.
 */
class VoiceActivity : ComponentActivity() {
    /** 말하거나 만질 때마다 바뀐다(어두워진 화면을 다시 밝힌다). */
    private var touched by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 앱 바탕은 늘 어둡다: 폰이 밝은 모드여도 시계·배터리·아래 막대를 밝은 색으로.
        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT).let { enableEdgeToEdge(it, it) }
        LinkRuntime.init(this)
        VoiceControl.loadSpeak()
        val demo = intent.getBooleanExtra(EXTRA_STAY_OFF, false)
        start = savedInstanceState == null && !demo
        setContent {
            LinkBridgeTheme {
                Surface(Modifier.fillMaxSize(), color = LB.Bg) {
                    val ui = VoiceControl.ui
                    var dialog by remember { mutableStateOf(false) }
                    HoldMicWhile(dialog) // 음성 입력 창이 떠 있는 동안 우리 귀는 쉰다
                    val speak = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                        dialog = false
                        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.let { VoiceControl.said(it, spoken = true) }
                    }
                    LaunchedEffect(ui.on, ui.partial, ui.news, ui.choices, touched) {
                        bright(true)
                        if (ui.on && ui.choices.isEmpty()) { delay(DIM_AFTER_MS); bright(false) }
                    }
                    VoiceScreen(
                        ui,
                        onToggle = { VoiceControl.toggle(this) },
                        onChoose = { VoiceControl.choose(it) },
                        onSay = { VoiceControl.said(listOf(it)) },
                        onDialog = {
                            dialog = true
                            runCatching { speak.launch(PhoneEar.intent().putExtra(RecognizerIntent.EXTRA_PROMPT, "시킬 말을 하세요")) }.onFailure { dialog = false }
                        },
                        onExit = { finish() },
                        onMicSettings = { VoiceControl.openMicSettings() },
                        onSpeak = { VoiceControl.speak(it) },
                        onAlarm = { VoiceControl.lateAlarm() },
                        onForget = { VoiceControl.forget(it) },
                        onClearLost = { VoiceControl.clearLost() },
                        onPractice = { VoiceControl.practice(it) },
                        onDrill = { VoiceControl.drill(it) },
                        onClearToday = { VoiceControl.clearToday() },
                        onAddStudy = { VoiceControl.addStudy(it) },
                        onRemoveStudy = { VoiceControl.removeStudy(it) },
                        onCloseToday = { VoiceControl.closeToday() },
                    )
                }
            }
        }
    }

    /** 열자마자 켠다. 마이크를 처음 물을 때 답을 놓치지 않게 화면이 다 뜬 뒤에 켠다. */
    private var start = false
    override fun onResume() { super.onResume(); if (start) { start = false; VoiceControl.turnOn(this) } }

    /** 이미 열려 있는데 타일 등으로 다시 열었다: 꺼져 있으면 다시 켠다. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!intent.getBooleanExtra(EXTRA_STAY_OFF, false)) start = true
    }

    /** 이 화면이 보이는 동안에는 넘긴 말과 부르는 법을 화면에 보인다. */
    override fun onStart() { super.onStart(); VoiceBrain.screenUp = true }
    override fun onStop() {
        VoiceBrain.screenUp = false
        // 화면을 벗어나면 연습을 닫는다: 열어 둔 채로는 말이 모두 점수로만 간다(화면 돌리기는 아니다).
        if (!isChangingConfigurations) VoiceControl.drill(app.linkbridge.ui.voice.PracticeTap.STOP)
        super.onStop()
    }

    override fun onUserInteraction() { super.onUserInteraction(); touched++; VoiceControl.tapped() }

    private fun bright(on: Boolean) {
        val lp = window.attributes
        val want = if (on) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else DIM
        if (lp.screenBrightness != want) { lp.screenBrightness = want; window.attributes = lp }
    }

    companion object {
        /** 켜지 않고 화면만 연다(화면 둘러보기 시험용). */
        const val EXTRA_STAY_OFF = "stay_off"
        private const val DIM_AFTER_MS = 45_000L
        /** 어두워도 1m 앞에서 글자가 읽히게 너무 낮추지 않는다. */
        private const val DIM = 0.3f
        fun intent(c: Context): Intent = Intent(c, VoiceActivity::class.java)
        /** 링·도구 줄이 여는 꼴([app.linkbridge.ui.DialMenuView.build]). 노트북은 연결된 것을 스스로 찾는다. */
        fun intent(c: Context, @Suppress("UNUSED_PARAMETER") deviceId: String): Intent = intent(c)
    }
}
