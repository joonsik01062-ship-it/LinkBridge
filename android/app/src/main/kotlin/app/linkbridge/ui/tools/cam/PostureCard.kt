package app.linkbridge.ui.tools.cam

import android.os.VibrationEffect
import android.os.Vibrator
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbridge.core.FillCenter
import app.linkbridge.core.PostureBaseline
import app.linkbridge.core.PostureMath
import app.linkbridge.core.PostureMetrics
import app.linkbridge.core.PostureMonitor
import app.linkbridge.core.PosePt
import app.linkbridge.core.UpperBody
import app.linkbridge.ui.minTouch
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions

/**
 * 도구 탭 카드 "자세 지킴이": 앞 카메라 + ML Kit 자세 인식(번들 모델)으로 어깨 기울기·고개 숙임·화면과의 거리를 대략 재고,
 * 나쁜 자세가 이어지면 부드럽게 알려 준다. **의료 진단이 아니다.** 영상은 저장하지 않고, 화면이 앞에 있는 동안만 본다.
 */
@Composable
fun PostureCard() {
    var open by remember { mutableStateOf(false) }
    val start = rememberCameraStarter()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("자세 지킴이", style = MaterialTheme.typography.titleMedium)
            Text("폰을 책상에 세워 앞 카메라로 상체를 비추면 어깨 기울기, 고개가 앞으로 나온 정도, 화면과의 거리를 대략 재고, 나쁜 자세가 한참 이어지면 부드럽게 알려 줘요. 먼저 바른 자세로 [기준 자세 맞추기]를 해 두면 더 정확해요.", style = MaterialTheme.typography.bodyMedium)
            Text("의학적 진단이 아니에요. 카메라 각도·옷·체형에 따라 달라지는 어림값이고, 통증이 있으면 전문가와 상담하세요. 영상은 저장·전송하지 않고 폰 안에서만 처리해요.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { start { open = true } }, modifier = Modifier.minTouch()) { Text("자세 지킴이 켜기") }
            Text("화면을 켜 둔 채 이 앱이 앞에 있을 때만 봐요(앱이 뒤로 가면 카메라가 자동으로 꺼져요).", style = MaterialTheme.typography.bodySmall)
            CameraNotice()
        }
    }
    if (open) PostureDialog { open = false }
}

private class PoseView(val body: UpperBody)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PostureDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val view = LocalView.current
    var badSec by remember { mutableIntStateOf(20) }
    var coolMin by remember { mutableIntStateOf(10) }
    var baseline by remember { mutableStateOf<PostureBaseline?>(null) }
    val monitor = remember(badSec, coolMin) { PostureMonitor(badMs = badSec * 1000L, cooldownMs = coolMin * 60_000L).also { m -> baseline?.let { m.startWatching(it) } } }
    var phase by remember { mutableStateOf(PostureMonitor.Phase.IDLE) }
    var calibPct by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("사람을 찾는 중이에요. 어깨까지 보이게 앉아 주세요.") }
    var detail by remember { mutableStateOf("") }
    var banner by remember { mutableStateOf<String?>(null) }
    var pose by remember { mutableStateOf<PoseView?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    val detector: PoseDetector = remember { PoseDetection.getClient(PoseDetectorOptions.Builder().setDetectorMode(PoseDetectorOptions.STREAM_MODE).build()) }
    val inFlight = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val lastAt = remember { java.util.concurrent.atomic.AtomicLong(0L) }

    DisposableEffect(Unit) {
        view.keepScreenOn = true // 보는 동안 화면이 꺼지지 않게(카메라는 화면이 꺼지면 멈춘다)
        onDispose { view.keepScreenOn = false; runCatching { detector.close() } }
    }

    fun point(p: PoseLandmark?) = p?.let { PosePt(it.position.x, it.position.y, it.inFrameLikelihood) }

    fun analyze(img: ImageProxy) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAt.get() < 200 || !inFlight.compareAndSet(false, true)) return
        lastAt.set(now)
        val bmp = img.uprightBitmap()
        val w = bmp.width; val h = bmp.height
        detector.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { p ->
                val ls = point(p.getPoseLandmark(PoseLandmark.LEFT_SHOULDER)); val rs = point(p.getPoseLandmark(PoseLandmark.RIGHT_SHOULDER))
                val body = if (ls != null && rs != null) UpperBody(ls, rs, point(p.getPoseLandmark(PoseLandmark.LEFT_EAR)), point(p.getPoseLandmark(PoseLandmark.RIGHT_EAR)), point(p.getPoseLandmark(PoseLandmark.NOSE)), w, h) else null
                val m: PostureMetrics? = body?.let { PostureMath.metrics(it) }
                pose = body?.let { PoseView(it) }
                val rem = monitor.feed(now, m)
                phase = monitor.phase; calibPct = (monitor.calibProgress * 100).toInt()
                if (monitor.phase == PostureMonitor.Phase.WATCHING && baseline == null) baseline = monitor.baseline
                if (monitor.baseline != null && baseline == null) baseline = monitor.baseline
                status = when {
                    m == null -> "어깨가 잘 안 보여요. 상체가 화면에 들어오게 해 주세요."
                    monitor.phase == PostureMonitor.Phase.CALIBRATING -> "기준 자세 재는 중… 바르게 앉아 가만히 계세요 ($calibPct%)"
                    monitor.phase == PostureMonitor.Phase.IDLE -> "보고 있어요(감시 시작 전)"
                    monitor.current.isEmpty() -> "좋은 자세예요"
                    else -> monitor.current.joinToString(" · ") { it.label }
                }
                detail = m?.let {
                    "어깨 기울기 ${"%.1f".format(it.shoulderTiltDeg)}° · 목 비율 ${"%.2f".format(it.neckRatio)} · 화면 거리 약 ${PostureMath.distanceCm(it.widthFrac)?.toInt() ?: "?"}cm(대략)"
                } ?: ""
                if (rem != null) {
                    banner = rem.issues.joinToString("\n") { it.label + " — " + it.tip }
                    runCatching { ctx.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(250, VibrationEffect.DEFAULT_AMPLITUDE)) }
                }
            }
            .addOnFailureListener { err = "자세 인식에 실패했어요" }
            .addOnCompleteListener { inFlight.set(false); bmp.recycle() }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("자세 지킴이", style = MaterialTheme.typography.titleMedium)
                CameraOnBadge("자세 인식 중") { onClose() }
                Box(Modifier.width(200.dp).aspectRatio(3f / 4f).background(Color.Black).align(Alignment.CenterHorizontally)) {
                    CameraView(Modifier.fillMaxSize(), front = true, analyze = { analyze(it) }, onError = { err = it })
                    Canvas(Modifier.fillMaxSize()) {
                        val b = pose?.body ?: return@Canvas
                        val m = FillCenter.map(b.imgW, b.imgH, size.width, size.height, mirror = true) ?: return@Canvas
                        fun o(p: PosePt) = Offset(m.x(p.x), m.y(p.y))
                        drawLine(Color(0xFF00E5FF), o(b.lShoulder), o(b.rShoulder), 5f)
                        for (p in listOfNotNull(b.lShoulder, b.rShoulder, b.lEar, b.rEar, b.nose)) drawCircle(Color(0xFFFFC107), 8f, o(p))
                    }
                }
                Text(status, style = MaterialTheme.typography.titleSmall)
                if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall)
                banner?.let {
                    Column(Modifier.fillMaxWidth().background(Color(0xFFFFF3E0)).padding(10.dp)) {
                        Text("잠깐 자세를 확인해 보세요", style = MaterialTheme.typography.titleSmall, color = Color(0xFF5D4037))
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = Color(0xFF5D4037))
                        OutlinedButton(onClick = { banner = null }, modifier = Modifier.minTouch()) { Text("알겠어요") }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { baseline = null; monitor.startCalibration(); banner = null }, modifier = Modifier.minTouch()) { Text(if (baseline == null) "기준 자세 맞추기" else "기준 다시 맞추기") }
                    OutlinedButton(onClick = { monitor.startWatching(null); baseline = null; phase = monitor.phase; banner = null }, enabled = phase != PostureMonitor.Phase.WATCHING || baseline != null, modifier = Modifier.minTouch()) { Text("기준 없이 대략 보기") }
                    OutlinedButton(onClick = { monitor.stop(); phase = monitor.phase; status = "감시를 멈췄어요" }, enabled = phase != PostureMonitor.Phase.IDLE, modifier = Modifier.minTouch()) { Text("감시 멈추기") }
                }
                Text("알리기 전 기다리는 시간", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (s in listOf(20, 60, 180)) FilterChip(selected = badSec == s, onClick = { badSec = s }, label = { Text(if (s < 60) "${s}초" else "${s / 60}분") }) }
                Text("한 번 알린 뒤 쉬는 시간", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (s in listOf(5, 10, 30)) FilterChip(selected = coolMin == s, onClick = { coolMin = s }, label = { Text("${s}분") }) }
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Text("의학적 진단이 아니에요. 어깨·귀 위치의 비율로 어림하는 것이라 틀릴 수 있어요. 영상·사진은 저장하지 않고 노트북에도 보내지 않아요.", style = MaterialTheme.typography.bodySmall)
                CameraNotice()
                OutlinedButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("닫기(카메라 끄기)") }
            }
        }
    }
}
