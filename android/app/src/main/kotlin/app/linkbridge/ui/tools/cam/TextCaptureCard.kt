package app.linkbridge.ui.tools.cam

import android.graphics.Bitmap
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbridge.core.FillCenter
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.TextSelect
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.tools.copyToPhoneClipboard
import app.linkbridge.ui.tools.rememberQuickTarget
import app.linkbridge.ui.tools.sendQuickText
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/**
 * 도구 탭 카드 "현실 복붙(글자 인식)": 카메라로 비춘 글자를 ML Kit(번들 모델, 폰 안에서만)로 읽고,
 * 손가락으로 훑어 단어를 골라 [보내기 전 수정]한 뒤 노트북에 입력하거나 클립보드로 보낸다. 사진·영상은 저장하지 않는다.
 */
@Composable
fun TextCaptureCard() {
    var open by remember { mutableStateOf(false) }
    val start = rememberCameraStarter()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("현실 복붙(글자 인식)", style = MaterialTheme.typography.titleMedium)
            Text("카메라로 책·간판·화면의 글자를 비추면 글자 상자가 겹쳐 보여요. 손가락으로 훑어 단어를 고르고, 고친 뒤 노트북에 입력하거나 클립보드로 보내요. 한국어·영어를 폰 안에서 읽고(인터넷 없이) 영상은 저장하지 않아요.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { start { open = true } }, modifier = Modifier.minTouch()) { Text("카메라로 글자 읽기") }
            CameraNotice()
        }
    }
    if (open) TextCaptureDialog { open = false }
}

private class FrameResult(val bmp: Bitmap, val boxes: List<TextSelect.Box>)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TextCaptureDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val target = rememberQuickTarget()
    var korean by remember { mutableStateOf(true) }
    val recognizer: TextRecognizer = remember(korean) {
        if (korean) TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) else TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    DisposableEffect(recognizer) { onDispose { runCatching { recognizer.close() } } }

    var live by remember { mutableStateOf<FrameResult?>(null) }       // 가장 최근 분석 결과(영상 속 글자)
    var frozen by remember { mutableStateOf<FrameResult?>(null) }     // 고정한 한 장
    val selected = remember { mutableStateListOf<Int>() }
    var text by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    val path = remember { ArrayList<Pair<Float, Float>>() }
    val inFlight = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val lastAt = remember { java.util.concurrent.atomic.AtomicLong(0L) }

    fun setSel(ids: Collection<Int>, boxes: List<TextSelect.Box>) {
        selected.clear(); selected.addAll(ids)
        text = TextSelect.join(boxes, ids.toSet())
    }

    fun analyze(img: ImageProxy) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAt.get() < 450 || !inFlight.compareAndSet(false, true)) return
        lastAt.set(now)
        val bmp = img.uprightBitmap()
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { r ->
                var id = 0; var line = 0
                val list = ArrayList<TextSelect.Box>()
                for (b in r.textBlocks) for (l in b.lines) {
                    for (e in l.elements) { val bb = e.boundingBox ?: continue; list += TextSelect.Box(id++, line, e.text, bb.left.toFloat(), bb.top.toFloat(), bb.right.toFloat(), bb.bottom.toFloat()) }
                    line++
                }
                live = FrameResult(bmp, list)
            }
            .addOnFailureListener { msg = "글자 인식에 실패했어요" }
            .addOnCompleteListener { inFlight.set(false) }
    }

    fun freeze() { val l = live ?: return; frozen = l; setSel(emptyList(), l.boxes); msg = "고정했어요. 손가락으로 글자 위를 훑어 고르세요." }
    fun unfreeze() { frozen = null; selected.clear(); text = ""; msg = null }

    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (frozen == null) "글자를 비추세요 (화면을 누르면 고정돼요)" else "글자를 손가락으로 훑어 고르세요", style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = korean, onClick = { korean = true; live = null }, label = { Text("한국어+영어") })
                    FilterChip(selected = !korean, onClick = { korean = false; live = null }, label = { Text("영어(라틴)만") })
                }
                if (frozen == null) CameraOnBadge("글자 인식 중") { onClose() }
                Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black).onSizeChanged { box = it }) {
                    val f = frozen
                    if (f == null) {
                        CameraView(Modifier.fillMaxSize(), front = false, analyze = { analyze(it) }, onError = { msg = it })
                        Canvas(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { freeze() } }.pointerInput(Unit) { detectDragGestures(onDragStart = { freeze() }, onDrag = { _, _ -> }) }) {
                            val l = live ?: return@Canvas
                            val m = FillCenter.map(l.bmp.width, l.bmp.height, size.width, size.height, mirror = false) ?: return@Canvas
                            for (b in l.boxes) drawRect(Color(0xFF00E5FF), Offset(m.x(b.l), m.y(b.t)), Size((b.r - b.l) * m.scale, (b.b - b.t) * m.scale), style = Stroke(2f))
                        }
                    } else {
                        Image(f.bmp.asImageBitmap(), "고정한 사진", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        Canvas(
                            Modifier.fillMaxSize()
                                .pointerInput(f) {
                                    detectDragGestures(
                                        onDragStart = { path.clear(); path.add(it.x to it.y) },
                                        onDrag = { ch, _ -> path.add(ch.position.x to ch.position.y) },
                                        onDragEnd = {
                                            val m = FillCenter.map(f.bmp.width, f.bmp.height, box.width.toFloat(), box.height.toFloat(), false, fit = true) ?: return@detectDragGestures
                                            val ip = path.map { m.ix(it.first) to m.iy(it.second) }
                                            val hit = TextSelect.hit(f.boxes, ip, pad = 6f / m.scale)
                                            setSel((selected + hit).distinct(), f.boxes)
                                        },
                                    )
                                }
                                .pointerInput(f) {
                                    detectTapGestures { o ->
                                        val m = FillCenter.map(f.bmp.width, f.bmp.height, box.width.toFloat(), box.height.toFloat(), false, fit = true) ?: return@detectTapGestures
                                        val hit = TextSelect.hit(f.boxes, listOf(m.ix(o.x) to m.iy(o.y)), pad = 8f / m.scale).firstOrNull() ?: return@detectTapGestures
                                        setSel(if (hit in selected) selected - hit else selected + hit, f.boxes)
                                    }
                                },
                        ) {
                            val m = FillCenter.map(f.bmp.width, f.bmp.height, size.width, size.height, false, fit = true) ?: return@Canvas
                            for (b in f.boxes) {
                                val on = b.id in selected
                                val tl = Offset(m.x(b.l), m.y(b.t)); val sz = Size((b.r - b.l) * m.scale, (b.b - b.t) * m.scale)
                                if (on) drawRect(Color(0x66FFEB3B), tl, sz)
                                drawRect(if (on) Color(0xFFFFEB3B) else Color(0xFF00E5FF), tl, sz, style = Stroke(if (on) 3f else 1.5f))
                            }
                            if (path.size > 1) for (i in 1 until path.size) drawLine(Color(0xAAFF5252), Offset(path[i - 1].first, path[i - 1].second), Offset(path[i].first, path[i].second), 6f)
                        }
                    }
                }
                val boxesNow = (frozen ?: live)?.boxes.orEmpty()
                if (frozen == null) {
                    Text(if (boxesNow.isEmpty()) "아직 글자가 안 보여요. 글자가 크게 보이도록 가까이, 밝게 비춰 주세요." else "글자 ${boxesNow.size}개 보임", style = MaterialTheme.typography.bodySmall)
                    Button(onClick = { freeze() }, enabled = live != null, modifier = Modifier.minTouch()) { Text("고정(프리즈)해서 고르기") }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { setSel(boxesNow.map { it.id }, boxesNow) }, modifier = Modifier.minTouch()) { Text("전체 선택") }
                        OutlinedButton(onClick = { setSel(TextSelect.expandToLines(boxesNow, selected.toSet()), boxesNow) }, enabled = selected.isNotEmpty(), modifier = Modifier.minTouch()) { Text("줄 전체로") }
                        OutlinedButton(onClick = { setSel(emptyList(), boxesNow) }, enabled = selected.isNotEmpty(), modifier = Modifier.minTouch()) { Text("선택 지우기") }
                        OutlinedButton(onClick = { unfreeze() }, modifier = Modifier.minTouch()) { Text("다시 비추기") }
                    }
                }
                OutlinedTextField(text, { text = it }, label = { Text("보내기 전 수정(틀린 글자는 직접 고치세요)") }, modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val t = target ?: return@Button; busy = true; msg = null
                        sendQuickText(t, QuickMessages.Kind.TYPE_TEXT, text) { _, m -> busy = false; msg = m }
                    }, enabled = !busy && text.isNotBlank() && target?.clip == true, modifier = Modifier.minTouch()) { Text(if (busy) "보내는 중..." else "노트북에 입력") }
                    OutlinedButton(onClick = {
                        val t = target ?: return@OutlinedButton; busy = true; msg = null
                        sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, text) { _, m -> busy = false; msg = m }
                    }, enabled = !busy && text.isNotBlank() && target?.clip == true, modifier = Modifier.minTouch()) { Text("노트북 클립보드로") }
                    OutlinedButton(onClick = { copyToPhoneClipboard(ctx, text); msg = "폰 클립보드에 넣었어요." }, enabled = text.isNotBlank(), modifier = Modifier.minTouch()) { Text("폰에 복사") }
                }
                Text(
                    if (target == null) "노트북에 보내려면 같은 Wi-Fi로 연결돼 있어야 해요."
                    else if (!target.clip) "연결된 노트북은 커서 입력·클립보드 받기를 지원하지 않아요(Windows 노트북 앱 필요)."
                    else "[노트북에 입력]·[클립보드로]를 누르기 전에는 노트북에 아무것도 가지 않아요. 노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두고, 입력할 곳을 먼저 눌러 두세요.",
                    style = MaterialTheme.typography.bodySmall,
                )
                msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
                OutlinedButton(onClick = onClose, enabled = !busy, modifier = Modifier.minTouch()) { Text("닫기(카메라 끄기)") }
            }
        }
    }
}
