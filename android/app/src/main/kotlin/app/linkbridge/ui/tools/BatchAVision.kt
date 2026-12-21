@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.linkbridge.core.ColorPick
import app.linkbridge.core.Cutout
import app.linkbridge.core.ObjectShortcut
import app.linkbridge.core.QuickMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.minTouch
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.io.ByteArrayOutputStream

/** 고른 사진을 긴 변 [max] 이하로 줄여 읽는다(메모리에만 두고 저장하지 않는다). 못 읽으면 null. 메인 스레드에서 부르지 않는다. */
private fun loadSmall(c: Context, uri: Uri, max: Int): Bitmap? = runCatching {
    android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
        val (w, h) = Cutout.fitSize(info.size.width, info.size.height, max)
        d.setTargetSize(w, h)
        d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
    }
}.getOrNull()

private val bg = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "lb-batch-a").apply { isDaemon = true } }
private val main = android.os.Handler(android.os.Looper.getMainLooper())

/** 사진 가져오기 버튼 두 개: 사진 고르기(시스템 선택 화면)와 카메라로 한 장 찍기(시스템 카메라 앱, 작은 미리보기 사진, 아무것도 저장 안 됨). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PhotoSourceButtons(enabled: Boolean, max: Int, onBitmap: (Bitmap?) -> Unit) {
    val ctx = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) bg.execute { val b = loadSmall(ctx, uri, max); main.post { onBitmap(b) } }
    }
    val shoot = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { b -> if (b != null) onBitmap(b) }
    var camOpen by remember { mutableStateOf(false) }
    val camStart = app.linkbridge.ui.tools.cam.rememberCameraStarter()
    if (camOpen) app.linkbridge.ui.tools.cam.CameraCaptureDialog(max, onBitmap = { onBitmap(it) }, onClose = { camOpen = false })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { pick.launch("image/*") }, enabled = enabled, modifier = Modifier.minTouch()) { Text("사진 고르기") }
        Button(onClick = { camStart { camOpen = true } }, enabled = enabled, modifier = Modifier.minTouch()) { Text("카메라로 찍기(미리보기)") }
        OutlinedButton(onClick = { shoot.launch(null) }, enabled = enabled, modifier = Modifier.minTouch()) { Text("시스템 카메라(작은 사진)") }
    }
}

private fun Bitmap.pixels(): IntArray { val a = IntArray(width * height); getPixels(a, 0, width, 0, 0, width, height); return a }

// ───────────────────────── 15. 현실 오려 붙이기 ─────────────────────────

/** 도구 탭 카드 "현실 오려 붙이기": 사진에서 손가락으로 윤곽을 그려 오리고(자동 배경 제거 아님) 투명 PNG를 노트북 클립보드·파일로 보낸다. */
@Composable
fun CutoutCard() {
    var open by remember { mutableStateOf(false) }
    val target = rememberQuickTarget()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("현실 오려 붙이기", style = MaterialTheme.typography.titleMedium)
            Text("사진 속 물건을 자동으로 찾아 배경을 투명하게 만들어 노트북에 보내요(폰 안의 AI 모델, 인터넷 없음). 잘 안 맞으면 손가락으로 윤곽을 그려 직접 오리거나, 윤곽 안에서만 자동으로 다듬을 수 있어요. 사진은 저장하지 않아요.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { open = true }, modifier = Modifier.minTouch()) { Text("오리기 시작") }
            Text(
                if (target == null) "노트북이 연결되지 않아도 오릴 수 있지만, 보내려면 같은 Wi-Fi 연결이 필요해요."
                else if (!target.image) "연결된 노트북 앱이 그림 전송(quick_image)을 지원하지 않아 보내기는 막혀 있어요(새 버전 필요)."
                else "노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요(기본은 꺼짐).",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (open) CutoutDialog(target) { open = false }
}

@Composable
private fun CutoutDialog(target: QuickTarget?, onClose: () -> Unit) {
    var src by remember { mutableStateOf<Bitmap?>(null) }
    val outline = remember { mutableStateListOf<Offset>() }
    var box by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var cut by remember { mutableStateOf<Pair<Bitmap, ByteArray>?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var xfer by remember { mutableStateOf<XferHandle?>(null) }

    fun makeCut() {
        val s = src ?: return
        val pts = outline.mapNotNull { Cutout.toImage(it.x, it.y, box.width.toFloat(), box.height.toFloat(), s.width, s.height) }
        val step = maxOf(1, pts.size / 150)
        val simple = pts.filterIndexed { i, _ -> i % step == 0 }
        busy = true; msg = "오리는 중…"
        bg.execute {
            val r = Cutout.cut(s.pixels(), s.width, s.height, simple)
            val out = r?.let {
                val bmp = Bitmap.createBitmap(it.argb, it.width, it.height, Bitmap.Config.ARGB_8888)
                val o = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
                bmp to o.toByteArray()
            }
            main.post {
                busy = false
                cut = out
                msg = if (out == null) "윤곽이 너무 작거나 닫히지 않았어요. 물건을 한 바퀴 크게 돌려 그려 주세요." else null
            }
        }
    }

    val ctx = LocalContext.current
    var autoModel by remember { mutableStateOf(app.linkbridge.ui.tools.cam.SubjectSegmenter.Model.DEEPLAB) }
    /** 자동 오리기. 윤곽을 이미 그려 뒀으면 그 안쪽에서만 자동으로 다듬는다(손 보정). */
    fun makeAuto() {
        val s = src ?: return
        val pts = outline.mapNotNull { Cutout.toImage(it.x, it.y, box.width.toFloat(), box.height.toFloat(), s.width, s.height) }
        val limit = if (pts.size >= Cutout.MIN_POINTS) pts else null
        busy = true; msg = "AI가 물건을 찾는 중…"
        bg.execute {
            val r = app.linkbridge.ui.tools.cam.SubjectSegmenter.cut(ctx, s, autoModel, limit)
            val out = r.getOrNull()?.let {
                val bmp = Bitmap.createBitmap(it.cut.argb, it.cut.width, it.cut.height, Bitmap.Config.ARGB_8888)
                val o = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.PNG, 100, o)
                bmp to o.toByteArray()
            }
            main.post {
                busy = false; cut = out
                msg = if (out == null) (r.exceptionOrNull()?.message ?: "자동으로 오리지 못했어요") + " 윤곽을 직접 그려 [오리기]를 눌러 보세요." else null
            }
        }
    }

    fun send(dest: String) {
        val t = target; val c = cut ?: return
        if (t == null) { msg = "연결된 노트북이 없어요."; return }
        busy = true; msg = null
        xfer = sendQuickBytes(t, c.second, dest, null, { d, n -> progress = "$d/$n 조각 보냄" }) { _, m -> busy = false; progress = null; xfer = null; msg = m }
    }

    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (cut != null) "오린 모양 — 이대로 보낼까요?" else "물건 둘레를 손가락으로 빙 둘러 그리세요", style = MaterialTheme.typography.titleMedium)
                val c = cut
                if (c != null) {
                    Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xFFBDBDBD))) {
                        Image(c.first.asImageBitmap(), "오린 결과(회색은 투명한 부분)", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    }
                    Text("${c.first.width}×${c.first.height}, ${c.second.size / 1024} KB. 회색 배경이 보이는 곳이 투명이에요.", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { send("clip") }, enabled = !busy && target?.clip == true && target.image, modifier = Modifier.minTouch()) { Text("노트북 클립보드로") }
                        OutlinedButton(onClick = { send("file") }, enabled = !busy && target?.file == true && target.image, modifier = Modifier.minTouch()) { Text("노트북에 파일로") }
                    }
                    OutlinedButton(onClick = { cut = null; msg = null }, enabled = !busy, modifier = Modifier.minTouch()) { Text("다시 그리기") }
                } else if (src == null) {
                    PhotoSourceButtons(enabled = !busy, max = 1000) { b -> if (b == null) msg = "사진을 읽지 못했어요." else { src = b; outline.clear(); msg = null } }
                    Box(Modifier.weight(1f))
                } else {
                    val s = src!!
                    Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black).onSizeChanged { box = it }) {
                        Image(s.asImageBitmap(), "고른 사진", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        Canvas(
                            Modifier.fillMaxSize().pointerInput(Unit) {
                                detectDragGestures(
                                    onDragStart = { outline.clear(); outline.add(it) },
                                    onDrag = { ch, _ -> outline.add(ch.position) },
                                )
                            },
                        ) {
                            if (outline.size > 1) {
                                val p = androidx.compose.ui.graphics.Path().apply { moveTo(outline[0].x, outline[0].y); for (i in 1 until outline.size) lineTo(outline[i].x, outline[i].y); close() }
                                drawPath(p, Color(0x55FFEB3B))
                                drawPath(p, Color(0xFFFFEB3B), style = Stroke(width = 4f, cap = StrokeCap.Round))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (m in app.linkbridge.ui.tools.cam.SubjectSegmenter.Model.entries) androidx.compose.material3.FilterChip(selected = autoModel == m, onClick = { autoModel = m }, label = { Text(m.label, style = MaterialTheme.typography.labelSmall) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { makeAuto() }, enabled = !busy, modifier = Modifier.minTouch()) { Text(if (outline.size >= Cutout.MIN_POINTS) "윤곽 안에서 자동 오리기" else "자동으로 오리기") }
                        OutlinedButton(onClick = { makeCut() }, enabled = !busy && outline.size >= Cutout.MIN_POINTS, modifier = Modifier.minTouch()) { Text("그린 윤곽대로 오리기") }
                        OutlinedButton(onClick = { outline.clear() }, enabled = !busy && outline.isNotEmpty(), modifier = Modifier.minTouch()) { Text("지우고 다시") }
                        OutlinedButton(onClick = { src = null; outline.clear() }, enabled = !busy, modifier = Modifier.minTouch()) { Text("다른 사진") }
                    }
                }
                progress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                if (busy && xfer != null) OutlinedButton(onClick = { xfer?.cancel() }, modifier = Modifier.minTouch()) { Text("보내기 취소") }
                OutlinedButton(onClick = { xfer?.cancel(); onClose() }, enabled = !busy || xfer != null, modifier = Modifier.minTouch()) { Text("닫기") }
            }
        }
    }
}

// ───────────────────────── 21. 현실 색 뽑기 ─────────────────────────

/** 도구 탭 카드 "현실 색 뽑기": 사진에서 누른 곳 둘레 작은 영역의 평균 색을 색 코드로 만들어 노트북으로 보낸다. */
@Composable
fun ColorPickCard() {
    val ctx = LocalContext.current
    val target = rememberQuickTarget()
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    var px by remember { mutableStateOf<IntArray?>(null) }
    var box by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    var mark by remember { mutableStateOf<Offset?>(null) }
    var color by remember { mutableStateOf<ColorPick.Rgb?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("현실 색 뽑기(사진에서)", style = MaterialTheme.typography.titleMedium)
            Text("사진을 찍거나 고르고 색을 알고 싶은 곳을 누르면 그 둘레 작은 영역의 평균 색을 색 코드로 알려 줘요. 조명에 따라 실제 색과 다르게 찍힐 수 있어요. 사진은 저장하지 않아요.", style = MaterialTheme.typography.bodyMedium)
            PhotoSourceButtons(enabled = !busy, max = 800) { b ->
                if (b == null) { msg = "사진을 읽지 못했어요." } else { bmp = b; px = b.pixels(); mark = null; color = null; msg = null }
            }
            val b = bmp
            if (b != null) {
                Box(Modifier.fillMaxWidth().height(260.dp).background(Color.Black).onSizeChanged { box = it }) {
                    Image(b.asImageBitmap(), "색을 뽑을 사진", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    Canvas(
                        Modifier.fillMaxSize().pointerInput(b) {
                            detectTapGestures { o ->
                                val p = Cutout.toImage(o.x, o.y, box.width.toFloat(), box.height.toFloat(), b.width, b.height)
                                if (p == null) { msg = "사진 위를 눌러 주세요." } else {
                                    mark = o; msg = null
                                    color = px?.let { ColorPick.average(it, b.width, b.height, p.x.toInt(), p.y.toInt(), maxOf(2, minOf(b.width, b.height) / 60)) }
                                }
                            }
                        },
                    ) { mark?.let { drawCircle(Color.White, 14f, it, style = Stroke(4f)); drawCircle(Color.Black, 18f, it, style = Stroke(2f)) } }
                }
            }
            val c = color
            if (c != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(56.dp).background(Color(c.r, c.g, c.b)))
                    Column {
                        Text("${c.hex()}  ·  ${c.rgbText()}", style = MaterialTheme.typography.titleSmall)
                        Text("가까운 색 이름: ${ColorPick.nearestName(c)}(대략)", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val t = target ?: run { msg = "연결된 노트북이 없어요."; return@Button }
                        busy = true; msg = null
                        sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, c.hex()) { _, m -> busy = false; msg = m }
                    }, enabled = !busy && target?.clip == true, modifier = Modifier.minTouch()) { Text("노트북 클립보드로") }
                    OutlinedButton(onClick = { copyToPhoneClipboard(ctx, c.hex()); msg = "폰 클립보드에 ${c.hex()} 값을 넣었어요." }, modifier = Modifier.minTouch()) { Text("폰에 복사") }
                }
                if (target == null) Text("노트북에 보내려면 같은 Wi-Fi로 연결돼 있어야 해요.", style = MaterialTheme.typography.bodySmall)
                else if (!target.clip) Text("연결된 노트북은 클립보드 받기(quick_clip)를 지원하지 않아요(Windows 노트북만 가능).", style = MaterialTheme.typography.bodySmall)
            }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

// ───────────────────────── 26. 실물 바로가기 ─────────────────────────

private object ShortcutStore {
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("object_shortcut", Context.MODE_PRIVATE)
    fun load(c: Context): List<ObjectShortcut.Item> = ObjectShortcut.decode(prefs(c).getString("items", null))
    fun save(c: Context, l: List<ObjectShortcut.Item>) { prefs(c).edit().putString("items", ObjectShortcut.encode(l)).apply() }
}

/** QR을 Google 스캐너(카메라 권한 불필요)로 읽는다. 읽은 글은 [ok]에, 실패(Play 서비스 없음 등)는 [fail]에 준다. 사용자가 닫으면 아무것도 부르지 않는다. */
private fun scanQr(ctx: Context, ok: (String?) -> Unit, fail: () -> Unit) {
    val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    GmsBarcodeScanning.getClient(ctx, opts).startScan()
        .addOnSuccessListener { ok(it.rawValue) }
        .addOnCanceledListener { }
        .addOnFailureListener { fail() }
}

/**
 * 도구 탭 카드 "실물 바로가기": 물건에 붙인 QR을 등록해 두면 그 QR을 비출 때 정해 둔 동작(노트북에서 주소 열기 / 글 넣기)을 한다.
 * 등록된 것과 정확히 같은 QR만 반응한다. 인식 실패·낯선 QR은 아무것도 하지 않고 이유만 알려 준다. 실행 전에 항상 확인을 받는다.
 */
@Composable
fun ObjectShortcutCard() {
    val ctx = LocalContext.current
    val target = rememberQuickTarget()
    val reach = LinkRuntime.reachable().firstOrNull()
    var items by remember { mutableStateOf(ShortcutStore.load(ctx)) }
    var newCode by remember { mutableStateOf<String?>(null) }
    var label by remember { mutableStateOf("") }
    var act by remember { mutableStateOf(ObjectShortcut.Act.OPEN_URL) }
    var value by remember { mutableStateOf("") }
    var formErr by remember { mutableStateOf<String?>(null) }
    var run by remember { mutableStateOf<ObjectShortcut.Item?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun scanFail() { msg = "QR 스캐너를 열지 못했어요(Google Play 서비스가 필요해요)." }

    newCode?.let { code ->
        AlertDialog(
            onDismissRequest = { newCode = null },
            title = { Text("물건 등록") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("QR 내용: ${if (code.length > 80) code.take(80) + "…" else code}", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(label, { label = it; formErr = null }, label = { Text("이름(예: 책상 위 메모)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (a in ObjectShortcut.Act.entries) FilterChip(selected = act == a, onClick = { act = a; formErr = null }, label = { Text(a.label) })
                    }
                    OutlinedTextField(value, { value = it; formErr = null }, label = { Text(if (act == ObjectShortcut.Act.OPEN_URL) "열 주소(https://…)" else "넣을 글") }, modifier = Modifier.fillMaxWidth())
                    formErr?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val why = ObjectShortcut.check(code, label.trim(), act, value.trim().let { if (act == ObjectShortcut.Act.COPY_TEXT) value else it })
                    if (why != null) { formErr = why; return@TextButton }
                    if (items.none { it.code == code } && items.size >= ObjectShortcut.MAX_ITEMS) { formErr = "등록은 ${ObjectShortcut.MAX_ITEMS}개까지예요. 하나를 지우고 다시 해 주세요."; return@TextButton }
                    items = ObjectShortcut.add(items, ObjectShortcut.Item(code, label.trim(), act, if (act == ObjectShortcut.Act.OPEN_URL) value.trim() else value))
                    ShortcutStore.save(ctx, items); newCode = null; msg = "등록했어요."
                }, modifier = Modifier.minTouch()) { Text("저장") }
            },
            dismissButton = { TextButton(onClick = { newCode = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }

    run?.let { it0 ->
        AlertDialog(
            onDismissRequest = { run = null },
            title = { Text("「${it0.label}」 실행할까요?") },
            text = { Text(if (it0.act == ObjectShortcut.Act.OPEN_URL) "노트북에서 이 주소를 열어요.\n${it0.value}" else "노트북 클립보드에 이 글을 넣어요.\n${it0.value.take(200)}") },
            confirmButton = {
                TextButton(onClick = {
                    run = null; msg = null
                    when (it0.act) {
                        ObjectShortcut.Act.OPEN_URL -> {
                            val t = reach ?: run { msg = "연결된 노트북이 없어요."; return@TextButton }
                            busy = true
                            LinkRuntime.sendPageHandoffAsync(t.deviceId, it0.value, onUpdate = { }) { r -> main.post { busy = false; msg = app.linkbridge.link.HandoffMessages.text(ctx, r) } }
                        }
                        ObjectShortcut.Act.COPY_TEXT -> {
                            val t = target ?: run { msg = "연결된 노트북이 없어요."; return@TextButton }
                            busy = true
                            sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, it0.value) { _, m -> busy = false; msg = m }
                        }
                    }
                }, modifier = Modifier.minTouch()) { Text("실행") }
            },
            dismissButton = { TextButton(onClick = { run = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("실물 바로가기", style = MaterialTheme.typography.titleMedium)
            Text("물건에 붙인 QR(스티커·인쇄)을 등록해 두고, 그 QR을 비추면 노트북에서 주소를 열거나 글을 넣어요. 등록한 QR과 똑같을 때만 움직이고, 못 읽거나 모르는 QR이면 아무것도 하지 않아요. 스캔은 Google 스캐너가 열어 주며 카메라 권한이 필요 없고 사진은 저장하지 않아요.", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    msg = null
                    scanQr(ctx, ok = { code ->
                        if (code.isNullOrBlank()) { msg = "QR 내용을 읽지 못했어요." } else {
                            label = ""; formErr = null; act = ObjectShortcut.Act.OPEN_URL
                            value = if (app.linkbridge.core.PageHandoff.validateUrl(code.trim()).ok) code.trim() else ""
                            newCode = code
                        }
                    }, fail = ::scanFail)
                }, enabled = !busy, modifier = Modifier.minTouch()) { Text("물건 등록(QR 스캔)") }
                OutlinedButton(onClick = {
                    msg = null
                    scanQr(ctx, ok = { code ->
                        val m = ObjectShortcut.match(items, code)
                        if (m == null) msg = "등록된 물건이 아니에요. 아무것도 열지 않았어요." else run = m
                    }, fail = ::scanFail)
                }, enabled = !busy && items.isNotEmpty(), modifier = Modifier.minTouch()) { Text("물건 비추기") }
            }
            if (items.isEmpty()) Text("아직 등록한 물건이 없어요.", style = MaterialTheme.typography.bodySmall)
            for (it in items) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(it.label, style = MaterialTheme.typography.titleSmall)
                        Text("${it.act.label}: ${it.value.take(60)}", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { run = it }, enabled = !busy, modifier = Modifier.minTouch()) { Text("실행") }
                    TextButton(onClick = { items = ObjectShortcut.remove(items, it.code); ShortcutStore.save(ctx, items) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("지우기") }
                }
            }
            if (reach == null) Text("노트북이 연결돼 있어야 실행할 수 있어요.", style = MaterialTheme.typography.bodySmall)
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}
