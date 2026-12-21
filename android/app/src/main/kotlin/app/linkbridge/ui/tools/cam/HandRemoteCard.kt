package app.linkbridge.ui.tools.cam

import android.view.ViewGroup
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbridge.core.HandOut
import app.linkbridge.core.HandRemote
import app.linkbridge.core.HandRemoteMap
import app.linkbridge.core.HandShape
import app.linkbridge.ui.minTouch

/**
 * 도구 탭 카드 "손짓 리모컨": 앞 카메라로 손 랜드마크 21개를 읽는 MediaPipe 인식을 **시험**해 보는 화면(노트북에는 아무것도 보내지 않음)과
 * 실제 사용 방법 안내. 실제 조작은 핸드폰 마우스 → 미래 터치 → [카메라 손짓]에서 같은 인식·같은 규칙으로 한다.
 */
@Composable
fun HandRemoteCard() {
    var open by remember { mutableStateOf(false) }
    val start = rememberCameraStarter()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("손짓 리모컨", style = MaterialTheme.typography.titleMedium)
            Text("앞 카메라로 손가락 관절 21곳을 읽어(MediaPipe, 폰 안에서만) 손짓으로 노트북을 조작해요.", style = MaterialTheme.typography.bodyMedium)
            for (s in listOf(HandShape.POINT, HandShape.PINCH, HandShape.OPEN_PALM, HandShape.FIST, HandShape.THUMBS_UP, HandShape.VICTORY)) {
                Text("• ${s.label}: ${HandRemoteMap.label(s)}", style = MaterialTheme.typography.bodySmall)
            }
            Text("• 손바닥을 편 채 좌우로 휘두르기: 뒤로 / 앞으로(브라우저 Alt+←/→)", style = MaterialTheme.typography.bodySmall)
            Text("멈춤·Esc·스페이스·F11 같은 한 번짜리 동작은 같은 손 모양을 약 1초 유지해야 실행돼요. 노트북이 막는 키(Win, Ctrl+Alt, Alt+F4 등)는 쓰지 않아요.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { start { open = true } }, modifier = Modifier.minTouch()) { Text("손 인식 시험(아무것도 보내지 않음)") }
            Text("실제 조작: 핸드폰 마우스 화면 → 링 > 미래 > 제스처 > [미래 터치] 켜기 → 잠금 풀기 → 링 > 미래 > 허공·음성 > [카메라 손짓]. 켜면 안내와 화면 오른쪽 아래 미리보기, 빨간 표시가 항상 보이고 화면을 떠나면 꺼져요.", style = MaterialTheme.typography.bodySmall)
            CameraNotice()
        }
    }
    if (open) HandTestDialog { open = false }
}

@Composable
private fun HandTestDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var err by remember { mutableStateOf<String?>(null) }
    var last by remember { mutableStateOf("(아직 없음)") }
    var shapeText by remember { mutableStateOf("손을 보여 주세요") }
    var modelErr by remember { mutableStateOf<String?>(null) }
    val overlay = remember { HandOverlayView(ctx) }
    val tracker = remember { arrayOfNulls<HandTracker>(1) }
    val remote = remember { HandRemote() }
    val lastAt = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    DisposableEffect(Unit) { onDispose { camBg.execute { tracker[0]?.close(); tracker[0] = null } } }

    fun analyze(img: ImageProxy) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAt.get() < 45) return
        lastAt.set(now)
        val t = tracker[0] ?: HandTracker(ctx).also { tracker[0] = it }
        if (!t.ready) { main.post { modelErr = t.error }; return }
        val bmp = img.uprightBitmap()
        val r = t.process(bmp)
        val outs = remote.feed(now, r?.landmarks)
        val w = bmp.width; val h = bmp.height; bmp.recycle()
        val shape = remote.shape; val prog = remote.progress; val paused = remote.paused
        main.post {
            val label = (if (paused) "일시정지 · " else "") + (if (r == null) "손을 보여 주세요" else shape.label) + (r?.cannedName?.let { " (MediaPipe: $it)" } ?: "")
            shapeText = label
            overlay.set(r?.landmarks, w, h, "", if (shape == HandShape.OPEN_PALM || shape == HandShape.FIST || shape == HandShape.THUMBS_UP || shape == HandShape.VICTORY) prog else 0f)
            for (o in outs) last = when (o) {
                is HandOut.Click -> "클릭"
                is HandOut.Down -> "잡기 시작"
                is HandOut.Up -> "놓기"
                is HandOut.Key -> "키: " + o.label
                is HandOut.Swipe -> "휘두르기: " + o.dir.name
                is HandOut.Pause -> if (o.paused) "일시정지" else "다시 시작"
                is HandOut.Move -> last
            }
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("손 인식 시험", style = MaterialTheme.typography.titleMedium)
                CameraOnBadge("손 인식 시험 중") { onClose() }
                Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black)) {
                    CameraView(Modifier.fillMaxSize(), front = true, analyze = { analyze(it) }, onError = { err = it })
                    AndroidView(factory = { (overlay.parent as? ViewGroup)?.removeView(overlay); overlay }, modifier = Modifier.fillMaxSize())
                }
                Text(shapeText, style = MaterialTheme.typography.titleSmall)
                Text("마지막으로 알아본 동작: $last (시험이라 노트북에는 아무것도 보내지 않아요)", style = MaterialTheme.typography.bodySmall)
                modelErr?.let { Text("$it — 이 폰에서는 손가락 인식을 쓸 수 없어요. 미래 터치의 카메라 손짓은 간이 움직임 방향 모드로만 동작해요.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                CameraNotice()
                OutlinedButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("닫기(카메라 끄기)") }
            }
        }
    }
}
