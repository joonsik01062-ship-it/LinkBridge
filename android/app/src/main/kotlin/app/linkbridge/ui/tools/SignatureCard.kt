package app.linkbridge.ui.tools

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Image
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.Signature
import app.linkbridge.ui.minTouch
import java.io.ByteArrayOutputStream

/** 서명 선들을 투명 배경 검은 선 PNG로 만든다. 한도([QuickMessages.MAX_PNG_BYTES])를 넘으면 더 작은 크기로 다시 만든다. 못 만들면 null. */
internal fun renderSignaturePng(strokes: List<List<Signature.Pt>>, baseLine: Float): Pair<ByteArray, Bitmap>? {
    for (side in Signature.SIDES) {
        val fit = Signature.fit(strokes, side, baseLine) ?: return null
        val bmp = Bitmap.createBitmap(fit.width, fit.height, Bitmap.Config.ARGB_8888) // 처음에는 완전 투명
        val c = AndroidCanvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.BLACK; style = Paint.Style.STROKE; strokeWidth = fit.lineWidth
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.BLACK; style = Paint.Style.FILL }
        for (s in fit.strokes) {
            if (s.size == 1) { c.drawCircle(s[0].x, s[0].y, fit.lineWidth / 2f, dot); continue }
            val p = Path(); p.moveTo(s[0].x, s[0].y)
            for (i in 1 until s.size) p.lineTo(s[i].x, s[i].y)
            c.drawPath(p, paint)
        }
        val out = ByteArrayOutputStream()
        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
        val bytes = out.toByteArray()
        if (QuickMessages.validPng(bytes)) return bytes to bmp
    }
    return null
}

/**
 * 도구 탭 카드 "손 서명 배달": 폰 화면에 서명을 쓰고, 미리보기를 확인한 뒤 투명 PNG를 노트북 클립보드나 파일로 보낸다.
 * 서명은 폰에 저장하지 않는다(창을 닫으면 사라진다). 보내기 버튼을 누르기 전에는 노트북에 아무것도 가지 않는다.
 * 노트북 문서의 정해진 위치에 자동으로 끼워 넣지는 않는다: 클립보드로 받아 문서에서 직접 붙여 넣는다.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SignatureCard() {
    var open by remember { mutableStateOf(false) }
    val target = rememberQuickTarget()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("손 서명 배달", style = MaterialTheme.typography.titleMedium)
            Text("폰 화면에 서명을 쓰면 배경이 투명한 그림으로 만들어 노트북 클립보드에 넣거나 파일로 저장해요. 서명은 폰에 저장하지 않아요.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { open = true }, enabled = target != null && (target.file || target.clip), modifier = Modifier.minTouch()) { Text("서명 쓰기") }
            if (target == null) Text("같은 Wi-Fi로 연결된 노트북이 있어야 해요.", style = MaterialTheme.typography.bodySmall)
            else if (!target.file && !target.clip) Text("연결된 노트북 앱이 아직 이 기능을 지원하지 않아요(새 버전으로 바꿔 주세요).", style = MaterialTheme.typography.bodySmall)
            else Text("노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요(기본은 꺼짐).", style = MaterialTheme.typography.bodySmall)
        }
    }
    if (open && target != null) SignatureDialog(target) { open = false }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SignatureDialog(target: QuickTarget, onClose: () -> Unit) {
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var live by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var rendered by remember { mutableStateOf<Pair<ByteArray, Bitmap>?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf(false) }
    val lineWidth = 7f

    Dialog(onDismissRequest = { if (!sending) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (preview) "미리보기 — 이대로 보낼까요?" else "아래 칸에 서명을 쓰세요", style = MaterialTheme.typography.titleMedium)
                if (!preview) {
                    Box(Modifier.fillMaxWidth().weight(1f).background(Color.White).border(1.dp, Color.Gray)) {
                        Canvas(
                            Modifier.fillMaxSize().pointerInput(Unit) {
                                detectDragGestures(
                                    onDragStart = { o -> live = listOf(o) },
                                    onDrag = { change, _ -> change.consume(); live = live + change.position },
                                    onDragEnd = { if (live.isNotEmpty()) strokes.add(live); live = emptyList() },
                                    onDragCancel = { live = emptyList() },
                                )
                            },
                        ) {
                            for (s in strokes + listOf(live)) {
                                if (s.size == 1) drawCircle(Color.Black, lineWidth / 2f, s[0])
                                else if (s.size > 1) {
                                    val p = ComposePath().apply { moveTo(s[0].x, s[0].y); for (i in 1 until s.size) lineTo(s[i].x, s[i].y) }
                                    drawPath(p, Color.Black, style = Stroke(lineWidth, cap = StrokeCap.Round, join = StrokeJoin.Round))
                                }
                            }
                        }
                        Text("한 손가락으로 쓰세요", Modifier.padding(8.dp), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { strokes.clear(); live = emptyList(); msg = null }, modifier = Modifier.minTouch()) { Text("지우기") }
                        OutlinedButton(onClick = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex) }, enabled = strokes.isNotEmpty(), modifier = Modifier.minTouch()) { Text("한 획 지우기") }
                        Button(onClick = {
                            val pts = strokes.map { s -> s.map { Signature.Pt(it.x, it.y) } }
                            val r = renderSignaturePng(pts, lineWidth)
                            if (r == null) msg = "서명이 너무 짧아요. 다시 써 주세요." else { rendered = r; preview = true; msg = null }
                        }, enabled = strokes.isNotEmpty(), modifier = Modifier.minTouch()) { Text("다음: 미리보기") }
                        OutlinedButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("닫기") }
                    }
                } else {
                    val r = rendered
                    Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xFFE0E0E0)).padding(16.dp)) {
                        if (r != null) Image(r.second.asImageBitmap(), contentDescription = "서명 미리보기", Modifier.fillMaxWidth().height(200.dp))
                    }
                    Text("배경은 투명해요(회색은 미리보기 배경). 크기 ${r?.second?.width}×${r?.second?.height}", style = MaterialTheme.typography.bodySmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val png = r?.first ?: return@Button
                            sending = true
                            sendQuickImage(target, QuickMessages.Kind.IMAGE_CLIP, png) { _, m -> sending = false; msg = m }
                        }, enabled = target.clip && !sending, modifier = Modifier.minTouch()) { Text("노트북 클립보드로") }
                        Button(onClick = {
                            val png = r?.first ?: return@Button
                            sending = true
                            sendQuickImage(target, QuickMessages.Kind.IMAGE_FILE, png) { _, m -> sending = false; msg = m }
                        }, enabled = target.file && !sending, modifier = Modifier.minTouch()) { Text("노트북에 파일로 저장") }
                        OutlinedButton(onClick = { preview = false; msg = null }, enabled = !sending, modifier = Modifier.minTouch()) { Text("다시 쓰기") }
                        OutlinedButton(onClick = onClose, enabled = !sending, modifier = Modifier.minTouch()) { Text("닫기(버리기)") }
                    }
                    if (!target.clip) Text("이 노트북은 클립보드로 받지 못해요. 파일로 저장해 주세요.", style = MaterialTheme.typography.bodySmall)
                }
                msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
            }
        }
    }
}
