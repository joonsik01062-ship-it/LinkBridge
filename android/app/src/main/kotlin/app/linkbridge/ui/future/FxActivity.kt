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
import app.linkbridge.core.FxGlyph
import app.linkbridge.core.FxGlyphMap
import app.linkbridge.core.FxMode
import app.linkbridge.link.CmdClient
import app.linkbridge.ui.LB
import app.linkbridge.ui.LinkBridgeTheme
import app.linkbridge.ui.hasPermissions
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberPermissionRequester
import app.linkbridge.ui.tools.cam.CameraView
import app.linkbridge.ui.tools.cam.rememberCameraStarter
import app.linkbridge.ui.tools.cam.uprightBitmap

/**
 * 미래 도구 화면(센서·카메라·마이크로 조종하는 여섯 가지). 손가락으로 만지는 마우스는 [app.linkbridge.TouchpadActivity] 쪽이다.
 * 모든 기능은 켤 때마다 안내를 보여 주고, 화면을 떠나면 꺼지며, 열 때마다 꺼진 채 시작한다.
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

    fun turnOnHud() { ask = Ask("자비스 HUD 켜기", "노트북의 배터리·CPU·연결 상태를 5초마다 물어서 계기판으로 보여 줘요. 노트북 앱의 '배터리 확인'·'느린 노트북 진단' 허용이 켜져 있어야 값이 나오고, 꺼져 있으면 칸에 이유가 보여요. 켜 있는 동안 화면이 꺼지지 않아요. 아무것도 저장하지 않아요.") { c.setHud(true) } }
    fun turnOnAuto() { ask = Ask("상황 자동 전환 켜기", "폰 센서(가속도·근접·조도)로 책상에 놓음·세움·손에 듦·주머니를 알아봐요. 주머니로 판단되면 모든 전송이 멈추고 진동이 한 번 길게 와요. 센서 값은 저장하지 않고, 이 화면이 앞에 있을 때만 동작해요. 세우면 HUD, 들면 허공 그리기가 자동으로 켜져요.") { c.setAuto(true) } }
    fun turnOnFling() { ask = Ask("휙 보내기 켜기", "폰 윗면이 노트북을 향하게 들고 가만히 있다가 앞으로 휙 밀면 폰 클립보드의 글·주소를 노트북으로 보내요(3초 안에 [되돌리기]). 몸 쪽으로 휙 당기면 노트북 현재 탭 주소를 폰으로 가져와요. 노트북 앱에서 '폰이 보낸 명령 실행'(주소 열기)·'글·그림 받기'(클립보드)·'웹 조작'을 허용해 두어야 해요. 노트북에서 선택한 글은 가져올 수 없어요.") { c.setFling(true) } }
    fun turnOnPen() { ask = Ask("허공 그리기 켜기", "그리는 판을 누른 채 폰을 움직이면 자이로로 허공에 선이 그려져요. 체크(저장)·엑스(취소)·동그라미(새로고침)·곧은 선(앞으로/뒤로/음량)을 알아보고 그 단축키만 노트북으로 보내요(막힌 키 조합은 못 보내요). 키는 '조종 허용'이 필요하고 음량은 '명령 실행' 허용이 필요해요. 노트북 화면에 레이저로 그려 보이는 기능은 아직 없어요.") { c.setPen(true) } }
    fun turnOnClap() { ask = Ask("박수 트리거 켜기", "마이크로 소리의 '크기'만 재요. 녹음·저장·전송을 하지 않고, 이 화면이 앞에 있을 때만 들어요. 박수 두 번이 들리면 고른 동작(음소거 또는 노트북 잠금)을 노트북에 보내요. 시끄러운 곳에서는 오작동할 수 있어요. 노트북 앱의 '폰이 보낸 명령 실행' 허용이 필요해요.") {
        val go = { if (!c.setClap(true)) Unit }
        if (ctx.hasPermissions(listOf(Manifest.permission.RECORD_AUDIO))) go() else reqPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) go() else c.clapMsg = "마이크 권한이 없어요. 설정 > 앱 > LinkBridge > 권한에서 허용해 주세요." }
    } }
    fun turnOnPresence() { ask = Ask("자리 지킴이 켜기", "앞 카메라로 얼굴이 '있는지'만 봐요(누구인지 알아보지 않고, 영상은 저장·전송하지 않아요). 폰을 얼굴 쪽으로 세워 두세요. 앉아 있다가 20초 이상 얼굴이 안 보이면 '노트북 잠글까요?' 하고 물어요. 작은 카메라 화면이 보이는 동안만 켜져 있어요. 노트북 앱의 '폰이 보낸 명령 실행' 허용이 필요해요.") { cameraStart { c.setPresence(true) } } }

    LaunchedEffect(focus) {
        when (focus) { "hud" -> turnOnHud(); "auto" -> turnOnAuto(); "fling" -> turnOnFling(); "pen" -> turnOnPen(); "clap" -> turnOnClap(); "presence" -> turnOnPresence() }
    }

    if (landscape && c.hudOn) {
        Box(Modifier.fillMaxSize().systemBarsPadding()) {
            AndroidView(factory = { reuse(c.hudView) }, modifier = Modifier.fillMaxSize())
            TextButton(onClick = { c.setHud(false) }, modifier = Modifier.align(Alignment.TopEnd).minTouch()) { Text("HUD 끄기 ✕") }
            if (c.hudNote.isNotEmpty()) Text(c.hudNote, color = LB.Danger, modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp))
        }
    } else {
        Column(Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = LB.PagePad, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("← 돌아가기") }
            Text("미래 도구", style = MaterialTheme.typography.headlineMedium)
            Text("센서·카메라·마이크로 조종하는 도구예요. 손가락으로 만지는 마우스는 '핸드폰 마우스'에서 써요. 이 화면을 나가면 전부 꺼지고, 열 때마다 꺼진 채 시작해요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (device.isBlank()) Text("연결된 노트북이 없어요. 같은 Wi-Fi로 연결한 뒤 열어 주세요.", color = LB.Danger)
            c.usageLine?.let { Text(it, color = LB.Danger, style = MaterialTheme.typography.labelLarge) } // 마이크·카메라·센서 사용 중을 한 줄로
            c.problem?.let { Text(it, color = LB.Danger, style = MaterialTheme.typography.bodySmall) }
            if (c.locked) Text("🔒 주머니 잠금: 모든 전송이 멈춰 있어요. 꺼내서 앞이 보이면 풀려요.", color = LB.Danger)

            FxCard("자비스 HUD", "마우스는 화면을 직접 봐야 상태를 알지만, HUD 는 폰을 옆에 세워 두기만 하면 노트북 배터리·CPU·연결을 한눈에 보여 줘요(가로로 돌리면 전체 화면).", c.hudOn, true, "", { if (it) turnOnHud() else c.setHud(false) }) {
                if (!landscape) Box(Modifier.fillMaxWidth().height(420.dp).clip(MaterialTheme.shapes.medium)) { AndroidView(factory = { reuse(c.hudView) }, modifier = Modifier.fillMaxSize()) }
                if (c.hudNote.isNotEmpty()) Text(c.hudNote, color = LB.Danger)
                Text("못 보여 주는 것: 재생 중인 곡·일정·열린 창 수·노트북 알림 개수(노트북이 알려 주는 길이 아직 없어요).", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FxCard("상황 자동 전환", "마우스는 모드를 직접 눌러 바꿔야 하지만, 폰을 놓고·세우고·들고·주머니에 넣는 것만으로 알아서 바뀌어요(주머니면 전부 잠겨요).", c.autoOn, c.sensors.hasAccel, if (c.sensors.hasAccel) "" else "이 폰에는 가속도 센서가 없어요.", { if (it) turnOnAuto() else c.setAuto(false) }) {
                Text("지금: ${c.mode.label} — ${c.mode.suggest}", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Text(c.modeInfo, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("책상 위 → 터치패드 · 세워 둠 → HUD · 손에 듦 → 허공 그리기 · 주머니/엎어 둠 → 잠금", style = MaterialTheme.typography.bodySmall)
                var pad by remember { mutableStateOf(c.prefs.autoOpenPad) }
                Row(verticalAlignment = Alignment.CenterVertically) { Switch(pad, { pad = it; c.prefs.autoOpenPad = it }); Text("  책상에 두면 핸드폰 마우스를 자동으로 열기", style = MaterialTheme.typography.bodyMedium) }
                if (!c.sensors.hasProx) Text("근접 센서가 없어 주머니 판정을 못 해요.", style = MaterialTheme.typography.bodySmall, color = LB.Danger)
            }
            FxCard("휙 보내기 · 당기기", "마우스로는 복사 → 창 전환 → 붙여넣기를 여러 번 해야 하지만, 폰을 노트북 쪽으로 휙 밀면 끝이에요. 몸 쪽으로 당기면 노트북 현재 탭이 폰으로 와요.", c.flingOn, c.sensors.hasAccel, if (c.sensors.hasAccel) "" else "이 폰에는 가속도 센서가 없어요.", { if (it) turnOnFling() else c.setFling(false) }) {
                Text(c.flingMsg, style = MaterialTheme.typography.bodyMedium)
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
            FxCard("허공 그리기", "마우스는 메뉴를 찾아 눌러야 하지만, 허공에 ✓ ✗ ○ 와 선을 그으면 그 동작이 바로 실행돼요.", c.penOn, c.sensors.hasGyro, if (c.sensors.hasGyro) "" else "이 폰에는 자이로 센서가 없어요.", { if (it) turnOnPen() else c.setPen(false) }) {
                Box(Modifier.fillMaxWidth().height(260.dp).clip(MaterialTheme.shapes.large)) { AndroidView(factory = { reuse(c.penView) }, modifier = Modifier.fillMaxSize()) }
                Text(c.penMsg.ifBlank { "판을 누른 채 폰을 움직여 그리고, 손을 떼요. 엑스는 0.8초 안에 선 두 개를 이어서 그려요." }, style = MaterialTheme.typography.bodyMedium)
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
            FxCard("박수 두 번", "마우스는 손이 닿아야 하지만, 키보드에서 손이 떨어져 있어도 박수 두 번으로 노트북을 음소거하거나 잠가요.", c.clapOn, true, "", { if (it) turnOnClap() else c.setClap(false) }) {
                Text("● 마이크 크기만 재는 중(저장·전송 없음)", color = LB.Danger, style = MaterialTheme.typography.labelMedium)
                Text(c.clapMsg, style = MaterialTheme.typography.bodyMedium)
                androidx.compose.material3.LinearProgressIndicator(progress = { (c.clapLevel * 4f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    var act by remember { mutableStateOf(c.clapAction()) }
                    Text("박수 동작: ${act.label}", modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { c.cycleClapAction(); act = c.clapAction() }, modifier = Modifier.minTouch()) { Text("바꾸기") }
                }
            }
            FxCard("자리 지킴이", "마우스는 내가 직접 잠가야 하지만, 자리를 비우면 알아서 '잠글까요?' 하고 물어요.", c.presenceOn, hasFront, if (hasFront) "" else "이 폰에는 앞 카메라가 없어요.", { if (it) turnOnPresence() else c.setPresence(false) }) {
                Text("● 카메라 켜짐(얼굴 있음/없음만 봐요, 저장·전송 없음)", color = LB.Danger, style = MaterialTheme.typography.labelMedium)
                Box(Modifier.size(96.dp).clip(MaterialTheme.shapes.medium)) {
                    var last by remember { mutableStateOf(0L) }
                    CameraView(Modifier.fillMaxSize(), front = true, analyze = { img ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= 330) { last = now; val n = countFaces(img); (ctx as? android.app.Activity)?.runOnUiThread { if (n == null) c.onFacesUnknown() else c.onFaces(n) } }
                    }, onError = { c.cameraFailed(it) })
                }
                Text(c.presenceMsg, style = MaterialTheme.typography.bodyMedium)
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
            val run = CmdClient.run
            if (run != null) Text("노트북 응답: ${run.label} — ${run.message.ifBlank { run.phase.name }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
        val w = 240; val h = (up.height * w / up.width.toFloat()).toInt().coerceAtLeast(2) and 1.inv()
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
