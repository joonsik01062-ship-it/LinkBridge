package app.linkbridge.ui.future

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.FaceDetector
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.linkbridge.core.CmdMessages
import app.linkbridge.core.FxSendText
import app.linkbridge.core.FxGlyph
import app.linkbridge.core.FxGlyphMap
import app.linkbridge.core.FxMode
import app.linkbridge.link.CmdClient
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.openAppSettings
import app.linkbridge.ui.LB
import app.linkbridge.ui.LaptopLabels
import app.linkbridge.ui.LinkBridgeTheme
import app.linkbridge.ui.hasPermissions
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberPermissionRequester
import app.linkbridge.ui.tools.cam.CameraView
import app.linkbridge.ui.tools.cam.rememberCameraStarter
import app.linkbridge.ui.tools.cam.uprightBitmap

/**
 * 미래 도구 화면(센서·카메라·마이크로 조종하는 여섯 가지). 손가락으로 만지는 마우스는 [app.linkbridge.TouchpadActivity] 쪽이다.
 * 기능은 처음 켤 때 안내를 보이고, 화면을 떠나면 멈추며, 다시 들어오면 켜 둔 것을 되살린다.
 */
class FxActivity : ComponentActivity() {
    private lateinit var c: FxController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val device = intent.getStringExtra("device").orEmpty()
        val focus = intent.getStringExtra("page") ?: "hub"
        c = FxController(this, device, FxPrefs(this))
        c.penView.onStart = { c.penStart() }
        c.penView.onStroke = { c.penStroke(it) }
        c.penView.allowed = { c.penOn && c.canSend() }
        setContent {
            LinkBridgeTheme {
                Surface(Modifier.fillMaxSize(), color = LB.Bg) { FxScreen(c, focus, device, onClose = { finish() }) }
            }
        }
    }

    override fun onResume() { super.onResume(); c.start() }
    override fun onPause() { c.stop(); c.releaseWindow(); super.onPause() }

    companion object {
        fun intent(c: Context, deviceId: String): Intent = intent(c, deviceId, "hub")
        fun intent(c: Context, deviceId: String, page: String): Intent = Intent(c, FxActivity::class.java).putExtra("device", deviceId).putExtra("page", page)
    }
}

private class Ask(val title: String, val body: String, val yes: () -> Unit)

@Composable
private fun FxScreen(c: FxController, focus: String, device: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var ask by remember { mutableStateOf<Ask?>(null) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val reqPerm = rememberPermissionRequester()
    val cameraStart = rememberCameraStarter(denied = { c.cameraFailed("카메라 권한이 없어요. 설정 > 앱 > LinkBridge > 권한에서 허용해 주세요.") })
    val hasFront = remember { ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT) }

    // 켜기: 처음 한 번만 안내를 보이고, 그 뒤로는 바로 켠다. 마이크·카메라는 권한이 없으면 여기서 묻는다.
    fun enable(page: String) {
        if (c.isOn(page)) return
        when (page) {
            "clap" -> if (ctx.hasPermissions(listOf(Manifest.permission.RECORD_AUDIO))) c.userSet(page, true)
                else reqPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) c.userSet(page, true) else c.problem = "마이크 권한이 없어 박수를 못 들어요." }
            "presence" -> cameraStart { c.userSet(page, true) }
            else -> c.userSet(page, true)
        }
    }
    fun turnOn(page: String) {
        val info = FX_INFO[page] ?: return
        if (page in c.prefs.seen) enable(page)
        else ask = Ask(info.first + " 켜기", info.second + "\n\n켠 상태는 기억해 두고, 이 화면에 다시 들어오면 되살려요. 화면을 떠나면 멈춰요.") { c.prefs.seen = c.prefs.seen + page; enable(page) }
    }
    fun toggle(page: String, on: Boolean) { if (on) turnOn(page) else c.userSet(page, false) }

    LaunchedEffect(focus) { if (focus != "hub") turnOn(focus) }
    if (landscape && c.hudOn && !c.presenceOn) { // 자리 지킴이가 켜져 있으면 카메라 칸이 빠지지 않게 목록 화면을 둔다
        Box(Modifier.fillMaxSize().systemBarsPadding()) {
            AndroidView(factory = { reuse(c.hudView) }, modifier = Modifier.fillMaxSize())
            TextButton(onClick = { c.userSet("hud", false) }, modifier = Modifier.align(Alignment.TopEnd).minTouch()) { Text("상태판 끄기 ✕") }
            if (c.hudNote.isNotEmpty()) Text(c.hudNote, color = LB.Danger, modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp))
        }
    } else {
        Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = LB.PagePad, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("← 돌아가기") }
            Text("미래 도구", style = MaterialTheme.typography.headlineMedium)
            Text("폰의 센서·마이크·카메라로 노트북에 명령해요. 켠 것은 기억해 두고, 이 화면에 있을 때만 동작해요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (device.isBlank()) Text("연결된 노트북이 없어요. 같은 Wi-Fi로 연결한 뒤 열어 주세요.", color = LB.Danger)
            c.usageLine?.let { Text(it, color = LB.Danger, style = MaterialTheme.typography.labelLarge) } // 마이크·카메라·센서 사용 중을 한 줄로
            c.problem?.let {
                Text(it, color = LB.Danger, style = MaterialTheme.typography.bodySmall)
                if ("권한" in it) OutlinedButton(onClick = { ctx.openAppSettings() }, modifier = Modifier.minTouch()) { Text("허용하러 가기") }
            }
            val feats = LinkRuntime.peerFeatures(device)
            if (device.isNotBlank() && feats == null) Text("노트북과 직접 연결돼 있지 않아요. 같은 Wi-Fi인지 확인해 주세요. 지금은 아무것도 보낼 수 없어요.", color = LB.Danger)
            CmdClient.listError?.let { Text("음소거·잠금·음량·주소 열기가 안 돼요: $it (노트북 앱 [조종 허용] > 글과 명령)", color = LB.Danger, style = MaterialTheme.typography.bodySmall) }
            if (CmdClient.listError == null && CmdClient.info != null) Text(FxSendText.DIRECT_HINT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            if (c.locked) Text("🔒 주머니 잠금: 모든 전송이 멈춰 있어요. 꺼내서 앞이 보이면 풀려요.", color = LB.Danger)

            FxCard("노트북 상태판", "켜면 → 노트북 배터리·CPU·연결 상태가 바로 아래에 계기판으로 떠요(가로로 돌리면 전체 화면).", c.hudOn, true, "", { toggle("hud", it) }) {
                if (!landscape) Box(Modifier.fillMaxWidth().height(420.dp).clip(MaterialTheme.shapes.medium)) { AndroidView(factory = { reuse(c.hudView) }, modifier = Modifier.fillMaxSize()) }
                if (c.hudNote.isNotEmpty()) Text(c.hudNote, color = LB.Danger)
                Text("못 보여 주는 것: 재생 중인 곡·일정·열린 창 수·노트북 알림 개수(노트북이 알려 주는 길이 아직 없어요).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FxCard("던져서 보내기", "폰을 노트북 쪽으로 휙 밀면 → 복사해 둔 글·주소가 노트북으로, 몸 쪽으로 당기면 → 노트북의 지금 탭 주소가 폰으로 와요.", c.flingOn, c.sensors.hasAccel, if (c.sensors.hasAccel) "" else "이 폰에는 가속도 센서가 없어요.", { toggle("fling", it) }) {
                Need("글은 [도구 허용] '" + LaptopLabels.QUICK + "', 주소 열기는 [조종 허용] '" + LaptopLabels.CMD + "', 가져오기는 '" + LaptopLabels.WEB + "'")
                Text(c.flingMsg, style = MaterialTheme.typography.bodyMedium)
                CmdResult(FxController.TAG_FLING)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { c.flingNow(true) }, modifier = Modifier.minTouch()) { Text("지금 보내기") }
                    OutlinedButton(onClick = { c.flingNow(false) }, modifier = Modifier.minTouch()) { Text("지금 가져오기") }
                }
                c.flingCountdown?.let { n -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { Text("${n}초 뒤 보내요", color = MaterialTheme.colorScheme.primary); OutlinedButton(onClick = { c.undoSend() }, modifier = Modifier.minTouch()) { Text("되돌리기") } } }
                c.pulled?.let { p ->
                    Text("가져온 탭: ${p.title.ifBlank { p.url }}", style = MaterialTheme.typography.titleSmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { c.openPulled() }, modifier = Modifier.minTouch()) { Text("폰에서 열기") }
                        if (c.pullUndo) OutlinedButton(onClick = { c.undoPull() }, modifier = Modifier.minTouch()) { Text("되돌리기") }
                    }
                }
                var sens by remember { mutableStateOf(c.prefs.flingSens) }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("민감도: " + listOf("둔함", "보통", "예민")[sens - 1])
                    OutlinedButton(onClick = { sens = sens % 3 + 1; c.prefs.flingSens = sens; c.setFling(true) }, modifier = Modifier.minTouch()) { Text("바꾸기") }
                }
            }
            FxCard("허공에 그려 명령", "판을 누른 채 폰으로 ✓ ✗ ○ 나 곧은 선을 그리면 → 노트북에서 저장·취소·새로고침·뒤로/앞으로·음량이 실행돼요.", c.penOn, c.sensors.hasGyro, if (c.sensors.hasGyro) "" else "이 폰에는 자이로 센서가 없어요.", { toggle("pen", it) }) {
                Need("[조종 허용] '" + LaptopLabels.SCREEN + "', 음량은 '" + LaptopLabels.CMD + "'")
                Box(Modifier.fillMaxWidth().height(260.dp).clip(MaterialTheme.shapes.large)) { AndroidView(factory = { reuse(c.penView) }, modifier = Modifier.fillMaxSize()) }
                Text(c.penMsg.ifBlank { "판을 누른 채 폰을 움직여 그리고, 손을 떼요. 엑스는 0.8초 안에 선 두 개를 이어서 그려요." }, style = MaterialTheme.typography.bodyMedium)
                CmdResult(FxController.TAG_PEN)
                OutlinedButton(onClick = { c.testPen() }, modifier = Modifier.minTouch()) { Text("시험: 음량 한 칸 올리기") }
                Text("모양별 동작 (눌러서 끄고 켜기)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                var off by remember { mutableStateOf(c.prefs.penOff) }
                for (g in FxGlyph.values()) {
                    val a = FxGlyphMap.TABLE[g]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(g !in off, { c.toggleGlyph(g); off = c.prefs.penOff })
                        Text("  ${g.label} → ${a?.label}", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            // 실기기에서 잘 되는지 확신할 수 없는 것은 접어 둔다(켜져 있으면 펼쳐 보인다).
            var showExp by remember { mutableStateOf(false) }
            val expOpen = showExp || c.autoOn || c.clapOn || c.presenceOn || focus in setOf("auto", "clap", "presence")
            TextButton(onClick = { showExp = !expOpen }, modifier = Modifier.minTouch()) { Text((if (expOpen) "▼" else "▶") + " 실험 (폰·주변에 따라 잘 안 될 수 있어요): 자세로 자동 켜기 · 박수 명령 · 자리 비우면 잠금") }
            if (expOpen) {
            FxCard("눕히면 마우스", "폰을 눕히면 → 핸드폰 마우스 화면, 다시 세우면 → 이 화면으로 돌아와요. 주머니에 넣으면 전송이 멈춰요. 끄는 곳은 이 스위치와 마우스 화면 위쪽 줄이에요.", c.autoOn, c.sensors.hasAccel, if (c.sensors.hasAccel) "" else "이 폰에는 가속도 센서가 없어요.", { toggle("auto", it) }) {
                Text("지금: ${c.mode.label} — ${c.mode.suggest}", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Text("눕힌 채로 켰다면 한 번 세웠다가 눕혀 주세요. " + c.modeInfo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!c.sensors.hasProx) Text("근접 센서가 없어 주머니 판정을 못 해요.", style = MaterialTheme.typography.bodySmall, color = LB.Danger)
            }
            FxCard("박수 명령", "박수를 두 번 치면 → 노트북이 음소거(또는 잠금)돼요.", c.clapOn, true, "", { toggle("clap", it) }) {
                Need("[조종 허용] '" + LaptopLabels.CMD + "'")
                OutlinedButton(onClick = { c.testClap() }, modifier = Modifier.minTouch()) { Text("시험: 지금 보내 보기") }
                Text("● 마이크 크기만 재는 중(저장·전송 없음)", color = LB.Danger, style = MaterialTheme.typography.labelMedium)
                Text(c.clapMsg, style = MaterialTheme.typography.bodyMedium)
                CmdResult(FxController.TAG_CLAP)
                androidx.compose.material3.LinearProgressIndicator(progress = { (c.clapLevel * 4f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    var act by remember { mutableStateOf(c.clapAction()) }
                    Text("박수 동작: ${act.label}", modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { c.cycleClapAction(); act = c.clapAction() }, modifier = Modifier.minTouch()) { Text("바꾸기") }
                }
            }
            FxCard("자리 비우면 잠금", "폰을 얼굴 쪽에 세워 두고 자리를 비우면 → 20초 뒤 '노트북 잠글까요?' 하고 물어요.", c.presenceOn, hasFront, if (hasFront) "" else "이 폰에는 앞 카메라가 없어요.", { toggle("presence", it) }) {
                Need("[조종 허용] '" + LaptopLabels.CMD + "'")
                OutlinedButton(onClick = { c.lockLaptop() }, modifier = Modifier.minTouch()) { Text("시험: 지금 잠금 보내 보기") }
                Text("● 카메라 켜짐(얼굴 있음/없음만 봐요, 저장·전송 없음)", color = LB.Danger, style = MaterialTheme.typography.labelMedium)
                Box(Modifier.size(96.dp).clip(MaterialTheme.shapes.medium)) {
                    var last by remember { mutableStateOf(0L) }
                    CameraView(Modifier.fillMaxSize(), front = true, analyze = { img ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= 330) { last = now; val n = countFaces(img); (ctx as? android.app.Activity)?.runOnUiThread { if (n == null) c.onFacesUnknown() else c.onFaces(n) } }
                    }, onError = { c.cameraFailed(it) })
                }
                Text(c.presenceMsg, style = MaterialTheme.typography.bodyMedium)
                CmdResult(FxController.TAG_PRESENCE)
                c.presenceAsk?.let { n ->
                    Text("노트북을 잠글까요? (${n}초 뒤 사라져요)", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { c.lockLaptop() }, modifier = Modifier.minTouch()) { Text("잠그기") }
                        OutlinedButton(onClick = { c.dismissAsk() }, modifier = Modifier.minTouch()) { Text("괜찮아요") }
                    }
                }
                var auto by remember { mutableStateOf(c.prefs.presenceAutoLock) }
                Row(verticalAlignment = Alignment.CenterVertically) { Switch(auto, { auto = it; c.prefs.presenceAutoLock = it }); Text("  묻지 않고 바로 잠그기(10초 뒤)", style = MaterialTheme.typography.bodyMedium) }
            }
            }
            Box(Modifier.height(24.dp))
        }
    }

    ask?.let { a ->
        AlertDialog(
            onDismissRequest = { ask = null },
            title = { Text(a.title) },
            text = { Text(a.body) },
            confirmButton = { TextButton(onClick = { ask = null; a.yes() }, modifier = Modifier.minTouch()) { Text("켜기") } },
            dismissButton = { TextButton(onClick = { ask = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }
}

/** 이 기능이 되려면 노트북에서 켜 둬야 하는 것(노트북 앱의 글자 그대로). */
@Composable
private fun Need(what: String) = Text("노트북에서 켤 것: $what", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** 이 기능이 마지막으로 보낸 명령이 실제로 어떻게 됐는지(승인 대기·꺼짐·실패)를 그 카드 안에 보인다. */
@Composable
private fun CmdResult(tag: String) {
    val run = CmdClient.run?.takeIf { it.label.startsWith(tag) } ?: return
    val phase = FxSendText.Phase.valueOf(run.phase.name)
    Text(FxSendText.line(phase, run.message), style = MaterialTheme.typography.bodyMedium, color = if (phase == FxSendText.Phase.DONE) MaterialTheme.colorScheme.primary else LB.Danger)
}

/** 기능 → (이름, 처음 켤 때 안내). */
private val FX_INFO: Map<String, Pair<String, String>> = mapOf(
    "hud" to ("노트북 상태판" to "노트북의 배터리·CPU·연결 상태를 5초마다 물어 계기판으로 보여 줘요. 노트북 앱 [도구 허용]의 배터리·진단이 꺼져 있으면 칸에 이유가 보여요. 켜 있는 동안 화면이 꺼지지 않아요."),
    "auto" to ("눕히면 마우스" to "폰을 책상에 눕히면 핸드폰 마우스 화면으로, 다시 세우면 미래 도구 화면으로 바뀌어요. 주머니에 넣으면 모든 전송이 멈춰요. 마우스 화면 위쪽 줄을 누르면 바로 꺼져요."),
    "fling" to ("던져서 보내기" to "앞으로 휙 밀면 폰에 복사해 둔 글·주소를 노트북으로 보내요(3초 안에 [되돌리기]). 당기면 노트북 현재 탭 주소를 가져와요. 노트북 앱에서 글·명령(주소), 글·그림 받기(글), 웹 조작(가져오기)을 켜야 해요."),
    "pen" to ("허공에 그려 명령" to "판을 누른 채 폰을 움직여 그리면 정해진 단축키만 노트북으로 보내요. 노트북 앱 [조종 허용]의 화면 보기·조작 허용이 필요하고, 음량은 글과 명령 허용이 필요해요."),
    "clap" to ("박수 명령" to "마이크로 소리의 크기만 재요(녹음·저장·전송 없음). 박수 두 번이면 음소거 또는 잠금을 보내요. 노트북 앱의 글과 명령 허용이 필요해요. 시끄러운 곳에서는 잘못 들을 수 있어요."),
    "presence" to ("자리 비우면 잠금" to "앞 카메라로 얼굴이 있는지만 봐요(영상 저장·전송 없음). 앉아 있다가 20초 이상 안 보이면 잠글지 물어요. 노트북 앱의 글과 명령 허용이 필요해요."),
)

@Composable
private fun FxCard(title: String, benefit: String, on: Boolean, available: Boolean, whyNot: String, onToggle: (Boolean) -> Unit, content: @Composable () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), border = BorderStroke(1.dp, if (on) LB.Accent else LB.Line)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(on, { onToggle(it) }, enabled = available)
            }
            Text(benefit, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!available && whyNot.isNotEmpty()) Text(whyNot, style = MaterialTheme.typography.bodySmall, color = LB.Danger)
            if (on) content()
        }
    }
}

/** 한 프레임의 얼굴 수(영상은 이 함수 안에서만 쓰고 버린다). 분석 스레드에서 부른다. 실패하면 null('모름' — 얼굴 없음 0 과 다르다). */
private fun countFaces(img: ImageProxy): Int? {
    return try {
        val up = img.uprightBitmap()
        val w = 480; val h = (up.height * w / up.width.toFloat()).toInt().coerceAtLeast(2) and 1.inv()
        val scaled = Bitmap.createScaledBitmap(up, w, h, true)
        val rgb = scaled.copy(Bitmap.Config.RGB_565, false)
        if (scaled !== up) scaled.recycle(); up.recycle()
        val faces = arrayOfNulls<FaceDetector.Face>(4)
        val n = FaceDetector(w, h, 4).findFaces(rgb, faces)
        rgb.recycle()
        (0 until n).count { (faces[it]?.confidence() ?: 0f) >= 0.4f }
    } catch (_: Throwable) { null }
}

/** 같은 뷰를 다른 자리(세로·가로 화면 전환)에 다시 붙일 때 앞 부모에서 먼저 뗀다. */
private fun reuse(v: android.view.View): android.view.View { (v.parent as? android.view.ViewGroup)?.removeView(v); return v }
