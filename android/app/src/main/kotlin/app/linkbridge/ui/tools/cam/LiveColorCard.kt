package app.linkbridge.ui.tools.cam

import android.content.Context
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbridge.core.ColorPick
import app.linkbridge.core.FillCenter
import app.linkbridge.core.QuickMessages
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.tools.copyToPhoneClipboard
import app.linkbridge.ui.tools.rememberQuickTarget
import app.linkbridge.ui.tools.sendQuickText

private object PaletteStore {
    private fun p(c: Context) = c.applicationContext.getSharedPreferences("live_color", Context.MODE_PRIVATE)
    fun load(c: Context): List<String> = p(c).getString("palette", "").orEmpty().split(',').filter { Regex("#[0-9A-F]{6}").matches(it) }.take(12)
    fun save(c: Context, l: List<String>) { p(c).edit().putString("palette", l.take(12).joinToString(",")).apply() }
}

/** 도구 탭 카드 "현실 색 뽑기(실시간)": 카메라 미리보기 가운데(또는 누른 곳)의 작은 영역 평균색을 계속 보여 주고 노트북 클립보드로 보낸다. */
@Composable
fun LiveColorCard() {
    var open by remember { mutableStateOf(false) }
    val start = rememberCameraStarter()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("현실 색 뽑기(카메라)", style = MaterialTheme.typography.titleMedium)
            Text("카메라를 물건에 대면 가운데 십자 둘레의 평균 색을 #코드와 색 이름으로 실시간 보여 줘요. 누르면 그 자리의 색을 봐요. 조명에 따라 실제와 다르게 찍힐 수 있어요. 사진은 저장하지 않아요.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { start { open = true } }, modifier = Modifier.minTouch()) { Text("카메라로 색 뽑기") }
            CameraNotice()
        }
    }
    if (open) LiveColorDialog { open = false }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveColorDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val target = rememberQuickTarget()
    var view by remember { mutableStateOf(IntSize.Zero) }
    var point by remember { mutableStateOf(Offset(0.5f, 0.5f)) } // 미리보기 칸 안의 비율 좌표
    var color by remember { mutableStateOf<ColorPick.Rgb?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val palette = remember { mutableStateListOf<String>().also { it.addAll(PaletteStore.load(ctx)) } }
    val lastAt = remember { java.util.concurrent.atomic.AtomicLong(0L) }
    val smooth = remember { FloatArray(3) }
    val have = remember { booleanArrayOf(false) }

    fun analyze(img: ImageProxy) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAt.get() < 120 || view.width == 0) return
        lastAt.set(now)
        val bmp = img.uprightBitmap()
        try {
            val m = FillCenter.map(bmp.width, bmp.height, view.width.toFloat(), view.height.toFloat(), mirror = false) ?: return
            val cx = m.ix(point.x * view.width).toInt().coerceIn(0, bmp.width - 1)
            val cy = m.iy(point.y * view.height).toInt().coerceIn(0, bmp.height - 1)
            val r = maxOf(3, minOf(bmp.width, bmp.height) / 50)
            val x0 = (cx - r).coerceAtLeast(0); val y0 = (cy - r).coerceAtLeast(0)
            val x1 = (cx + r).coerceAtMost(bmp.width - 1); val y1 = (cy + r).coerceAtMost(bmp.height - 1)
            val w = x1 - x0 + 1; val h = y1 - y0 + 1
            val px = IntArray(w * h); bmp.getPixels(px, 0, w, x0, y0, w, h)
            val c = ColorPick.average(px, w, h, w / 2, h / 2, maxOf(w, h)) ?: return
            // 깜빡임을 줄이려고 이동 평균
            if (!have[0]) { smooth[0] = c.r.toFloat(); smooth[1] = c.g.toFloat(); smooth[2] = c.b.toFloat(); have[0] = true }
            else { smooth[0] += 0.4f * (c.r - smooth[0]); smooth[1] += 0.4f * (c.g - smooth[1]); smooth[2] += 0.4f * (c.b - smooth[2]) }
            color = ColorPick.Rgb(smooth[0].toInt().coerceIn(0, 255), smooth[1].toInt().coerceIn(0, 255), smooth[2].toInt().coerceIn(0, 255))
        } finally { bmp.recycle() }
    }

    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("색 뽑기", style = MaterialTheme.typography.titleMedium)
                CameraOnBadge("색 읽는 중") { onClose() }
                Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black).onSizeChanged { view = it }) {
                    CameraView(Modifier.fillMaxSize(), front = false, analyze = { analyze(it) }, onError = { err = it })
                    Canvas(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { o -> if (size.width > 0) { have[0] = false; point = Offset(o.x / size.width, o.y / size.height) } } }) {
                        val c = Offset(point.x * size.width, point.y * size.height)
                        val r = 26f
                        drawCircle(Color.White, r, c, style = Stroke(4f)); drawCircle(Color.Black, r + 3f, c, style = Stroke(2f))
                        drawLine(Color.White, Offset(c.x - r - 10f, c.y), Offset(c.x - 8f, c.y), 3f); drawLine(Color.White, Offset(c.x + 8f, c.y), Offset(c.x + r + 10f, c.y), 3f)
                        drawLine(Color.White, Offset(c.x, c.y - r - 10f), Offset(c.x, c.y - 8f), 3f); drawLine(Color.White, Offset(c.x, c.y + 8f), Offset(c.x, c.y + r + 10f), 3f)
                    }
                }
                val c = color
                if (c != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(56.dp).background(Color(c.r, c.g, c.b)).border(1.dp, Color.Gray))
                        Column {
                            Text("${c.hex()}  ·  ${c.rgbText()}", style = MaterialTheme.typography.titleSmall)
                            Text("가까운 색 이름: ${ColorPick.nearestName(c)}(대략)", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val t = target ?: return@Button; busy = true; msg = null
                            sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, c.hex()) { _, m -> busy = false; msg = m }
                        }, enabled = !busy && target?.clip == true, modifier = Modifier.minTouch()) { Text("노트북 클립보드로") }
                        OutlinedButton(onClick = { copyToPhoneClipboard(ctx, c.hex()); msg = "폰 클립보드에 ${c.hex()} 값을 넣었어요." }, modifier = Modifier.minTouch()) { Text("폰에 복사") }
                        OutlinedButton(onClick = {
                            palette.remove(c.hex()); palette.add(0, c.hex()); while (palette.size > 12) palette.removeAt(palette.size - 1)
                            PaletteStore.save(ctx, palette); msg = "팔레트에 담았어요."
                        }, modifier = Modifier.minTouch()) { Text("팔레트에 담기") }
                    }
                } else Text("색을 읽는 중이에요… 카메라를 물건에 가까이 대 보세요.", style = MaterialTheme.typography.bodySmall)
                if (palette.isNotEmpty()) {
                    Text("담아 둔 색(누르면 노트북 클립보드로 보내요)", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (h in palette) {
                            val v = android.graphics.Color.parseColor(h)
                            Column(Modifier.clickable(enabled = !busy && target?.clip == true) {
                                val t = target ?: return@clickable; busy = true; msg = null
                                sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, h) { _, m -> busy = false; msg = m }
                            }.padding(2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(40.dp).background(Color(v)).border(1.dp, Color.Gray))
                                Text(h, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    OutlinedButton(onClick = { palette.clear(); PaletteStore.save(ctx, palette) }, modifier = Modifier.minTouch()) { Text("팔레트 비우기") }
                }
                Text(
                    if (target == null) "노트북에 보내려면 같은 Wi-Fi로 연결돼 있어야 해요." else if (!target.clip) "연결된 노트북은 클립보드 받기를 지원하지 않아요(Windows 노트북만 가능)." else "버튼을 누르기 전에는 노트북에 아무것도 가지 않아요.",
                    style = MaterialTheme.typography.bodySmall,
                )
                err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
                OutlinedButton(onClick = onClose, enabled = !busy, modifier = Modifier.minTouch()) { Text("닫기(카메라 끄기)") }
            }
        }
    }
}
