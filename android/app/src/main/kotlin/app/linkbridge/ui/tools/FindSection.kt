@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import app.linkbridge.core.BlobInfo
import app.linkbridge.core.FindMessages
import app.linkbridge.core.MsgType
import app.linkbridge.core.SavedQueries
import app.linkbridge.core.SnapMessages
import app.linkbridge.link.FindClient
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.minTouch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// "내 자료 찾기·질문"(FindCard)과 "화면 조준해서 가져오기"(SnapCard)는 도구 탭 허브(ToolsScreen)가 각각 부른다. 노트북 앱에서 각각의 스위치를 켜야 동작한다.
// 검색은 노트북이 고른 폴더만 대상으로 한다. 폰은 경로를 보내지 않고 결과 번호만 보낸다.

/** 받은 파일을 폰의 다운로드/LinkBridge, 사진은 사진/LinkBridge에 새 파일로 저장한다(MediaStore, 권한 불필요). 저장한 주소를 돌려준다. */
object FindSave {
    fun save(c: Context, name: String, bytes: ByteArray, picture: Boolean, mime: String): Uri? = runCatching {
        val col = if (picture) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, FindMessages.safeFileName(name))
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (picture) "Pictures/LinkBridge" else "Download/LinkBridge")
        }
        val uri = c.contentResolver.insert(col, v) ?: return@runCatching null
        c.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching null
        uri
    }.getOrNull()

    fun view(c: Context, uri: Uri, mime: String) {
        runCatching {
            c.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

private fun dateText(ms: Long): String =
    if (ms <= 0) "" else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA).format(Date(ms))

private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "pdf" -> "application/pdf"
    "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"
    "txt", "md", "csv", "log" -> "text/plain"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    else -> "application/octet-stream"
}

private val KINDS = listOf<Pair<String?, String>>(null to "모두", "text" to "글", "doc" to "문서", "sheet" to "표", "slide" to "발표", "image" to "사진", "code" to "코드")
private val DAYS = listOf(0 to "기간 제한 없음", 1 to "오늘·어제", 7 to "7일", 30 to "30일")

@Composable
fun FindCard() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.applicationContext.getSharedPreferences("find_saved", Context.MODE_PRIVATE) }
    var mode by rememberSaveable { mutableStateOf("find") }
    var query by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf<String?>(null) }
    var days by rememberSaveable { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var items by remember { mutableStateOf<List<FindMessages.Found>>(emptyList()) }
    var passages by remember { mutableStateOf<List<FindMessages.Passage>>(emptyList()) }
    var note by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(SavedQueries.decode(prefs.getString("q", null))) }
    var progress by remember { mutableStateOf<String?>(null) }
    var cancel by remember { mutableStateOf(false) }

    val peer = LinkRuntime.directPeer(FindMessages.FEATURE_FIND)
    val supported = peer != null && FindClient.supports(peer.deviceId, if (mode == "find") FindMessages.FEATURE_FIND else FindMessages.FEATURE_ASK)

    fun run() {
        val p = peer ?: return
        val req = FindMessages.newReq()
        val tz = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000
        val body = if (mode == "find") FindMessages.search(req, query, kind, days, tz) else FindMessages.ask(req, query)
        if (body == null) { msg = if (mode == "find") "검색어나 종류·기간을 정해 주세요." else "질문을 적어 주세요."; return }
        busy = true; msg = null; note = null; items = emptyList(); passages = emptyList()
        FindClient.send(p.deviceId, MsgType.FIND_REQ, req, body) { r ->
            busy = false
            if (!r.ok) { msg = FindMessages.explain(r); return@send }
            items = r.items; passages = r.passages
            note = listOfNotNull(r.whenLabel, r.note).joinToString(" · ").ifBlank { null }
            msg = when {
                mode == "ask" && r.answer == "unknown" -> r.message ?: "찾지 못했어요. 모르는 내용이에요."
                r.message.isNullOrBlank() -> null
                else -> r.message
            }
            if (mode == "find" && r.items.isNotEmpty()) { saved = SavedQueries.add(saved, query).also { prefs.edit().putString("q", SavedQueries.encode(it)).apply() }.takeIf { query.isNotBlank() } ?: saved }
        }
    }

    fun fileAction(id: Long, op: String, name: String) {
        val p = peer ?: return
        val req = FindMessages.newReq()
        busy = true; msg = null; cancel = false
        val body = if (op == "open") FindMessages.open(req, id) else FindMessages.stage(req, id)
        FindClient.send(p.deviceId, MsgType.FIND_REQ, req, body) { r ->
            if (!r.ok) { busy = false; msg = FindMessages.explain(r); return@send }
            val blob: BlobInfo? = r.blob
            if (op == "open" || blob == null) { busy = false; msg = if (op == "open") "노트북에서 열었어요." else "받을 파일 정보를 읽지 못했어요."; return@send }
            progress = "받는 중… 0 / ${FindMessages.sizeText(blob.size.toLong())}"
            FindClient.download(p.deviceId, blob, { cancel }, { got -> progress = "받는 중… ${FindMessages.sizeText(got.toLong())} / ${FindMessages.sizeText(blob.size.toLong())}" }) { bytes, err ->
                busy = false; progress = null
                if (bytes == null) { msg = err ?: "받지 못했어요."; return@download }
                val mime = mimeOf(blob.name)
                val uri = FindSave.save(ctx, blob.name, bytes, false, mime)
                msg = if (uri != null) "폰의 다운로드/LinkBridge에 저장했어요: ${blob.name}" else "폰에 저장하지 못했어요."
                if (uri != null) FindSave.view(ctx, uri, mime)
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("내 자료 찾기·질문", style = MaterialTheme.typography.titleMedium)
            HubDesc("노트북에서 고른 폴더만 찾아요. 먼저 노트북 앱 [${app.linkbridge.ui.LaptopLabels.TAB_TOOLS}] 탭의 [${app.linkbridge.ui.LaptopLabels.FIND}] 스위치를 켜 주세요. 같은 Wi-Fi로 직접 연결됐을 때만 돼요. AI가 아니라 글자가 같은 것을 찾는 방식이라, 뜻이 같아도 다른 낱말이면 못 찾아요.", style = MaterialTheme.typography.bodyMedium)
            if (peer == null) Text("같은 Wi-Fi로 직접 연결된 노트북이 없어요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            else if (!supported) Text("이 노트북 앱은 이 기능을 아직 지원하지 않아요. 노트북 앱을 최신으로 바꿔 주세요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = mode == "find", onClick = { mode = "find"; items = emptyList(); passages = emptyList(); msg = null }, label = { Text("파일 찾기") })
                FilterChip(selected = mode == "ask", onClick = { mode = "ask"; items = emptyList(); passages = emptyList(); msg = null }, label = { Text("자료에게 질문") })
            }
            OutlinedTextField(
                value = query, onValueChange = { query = it; msg = null },
                label = { Text(if (mode == "find") "예: 어제 고친 과학 자료" else "예: 광합성이 뭐야?") },
                singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), modifier = Modifier.fillMaxWidth(),
            )
            if (mode == "find") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((k, l) in KINDS.take(4)) FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(l) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((k, l) in KINDS.drop(4)) FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(l) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((d, l) in DAYS) FilterChip(selected = days == d, onClick = { days = d }, label = { Text(l) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { run() }, enabled = supported && !busy, modifier = Modifier.minTouch()) { Text(if (mode == "find") "찾기" else "질문하기") }
                if (busy && progress != null) OutlinedButton(onClick = { cancel = true }, modifier = Modifier.minTouch()) { Text("받기 취소") }
            }
            progress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
            note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

            for (f in items) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(f.name, style = MaterialTheme.typography.titleSmall)
                        Text("${f.rel} · ${FindMessages.kindLabel(f.kind)} · ${FindMessages.sizeText(f.size)} · ${dateText(f.mtimeMs)}", style = MaterialTheme.typography.bodySmall)
                        if (f.reason.isNotBlank()) Text("찾은 이유: ${f.reason}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { fileAction(f.id, "open", f.name) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("노트북에서 열기") }
                            OutlinedButton(onClick = { fileAction(f.id, "stage", f.name) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("폰으로 받기") }
                        }
                    }
                }
            }
            for (p in passages) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(p.text, style = MaterialTheme.typography.bodyMedium)
                        Text("출처: ${p.rel}${if (p.line > 0) " (${p.line}번째 줄 근처)" else ""}", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { fileAction(p.id, "open", p.name) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("원문 열기(노트북)") }
                            OutlinedButton(onClick = { fileAction(p.id, "stage", p.name) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("폰으로 받기") }
                        }
                    }
                }
            }
            if (mode == "find" && saved.isNotEmpty()) {
                Text("자주 찾는 검색", style = MaterialTheme.typography.titleSmall)
                for (q in saved) Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { query = q; run() }, enabled = supported && !busy, modifier = Modifier.minTouch()) { Text(q) }
                    TextButton(onClick = { saved = SavedQueries.remove(saved, q).also { prefs.edit().putString("q", SavedQueries.encode(it)).apply() } }, modifier = Modifier.minTouch()) { Text("지우기") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnapCard() {
    val ctx = LocalContext.current
    val peer = LinkRuntime.directPeer(FindMessages.FEATURE_SNAP)
    val supported = peer != null && FindClient.supports(peer.deviceId, FindMessages.FEATURE_SNAP)
    var windows by remember { mutableStateOf<List<FindMessages.SnapWindow>>(emptyList()) }
    var target by remember { mutableStateOf<Long?>(null) } // null = 전체 화면
    var xr by remember { mutableStateOf(0f..100f) }
    var yr by remember { mutableStateOf(0f..100f) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    val saved = remember { mutableStateListOf<String>() }
    var preview by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var lastUri by remember { mutableStateOf<Uri?>(null) }
    var cancel by remember { mutableStateOf(false) }
    val region = SnapMessages.Region.fromFractions(xr.start / 100.0, yr.start / 100.0, xr.endInclusive / 100.0, yr.endInclusive / 100.0)

    fun list() {
        val p = peer ?: return
        val req = FindMessages.newReq(); busy = true; msg = null
        FindClient.send(p.deviceId, MsgType.SNAP_REQ, req, SnapMessages.list(req)) { r ->
            busy = false
            if (!r.ok) { msg = FindMessages.explain(r); return@send }
            windows = r.windows; if (target != null && r.windows.none { it.id == target }) target = null
            msg = if (r.windows.isEmpty()) "열린 창이 없어요(최소화된 창은 안 보여요)." else null
        }
    }

    fun shoot() {
        val p = peer ?: return
        val rg = region ?: run { msg = "영역이 너무 작아요."; return }
        val req = FindMessages.newReq(); busy = true; msg = null; cancel = false
        FindClient.send(p.deviceId, MsgType.SNAP_REQ, req, SnapMessages.shot(req, target, rg), 20_000L) { r ->
            val blob = r.blob
            if (!r.ok || blob == null) { busy = false; msg = FindMessages.explain(r); return@send }
            FindClient.download(p.deviceId, blob, { cancel }, { got -> progress = "받는 중… ${FindMessages.sizeText(got.toLong())} / ${FindMessages.sizeText(blob.size.toLong())}" }) { bytes, err ->
                busy = false; progress = null
                if (bytes == null) { msg = err ?: "받지 못했어요."; return@download }
                val name = "screen-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.KOREA).format(Date())}.png"
                val uri = FindSave.save(ctx, name, bytes, true, "image/png")
                if (uri == null) { msg = "폰에 저장하지 못했어요."; return@download }
                lastUri = uri; saved.add(name)
                preview = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
                msg = "폰의 사진/LinkBridge에 저장했어요(원본 픽셀 그대로, ${FindMessages.sizeText(bytes.size.toLong())}). 이번에 ${saved.size}장째예요."
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("화면 조준해서 가져오기", style = MaterialTheme.typography.titleMedium)
            HubDesc("노트북의 창 하나(또는 전체 화면)와 그 안의 영역을 골라 원본 사진(PNG)으로 가져와요. 창을 고르면 그 창만 담겨요. 전체 화면·영역은 보이는 그대로라 겹친 다른 창도 같이 찍혀요. Windows 노트북만 되고, 노트북 앱의 [폰이 창·화면 사진을 가져가도록 허용]을 켜야 해요.", style = MaterialTheme.typography.bodyMedium)
            if (peer == null) Text("같은 Wi-Fi로 직접 연결된 노트북이 없어요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            else if (!supported) Text("이 노트북은 화면 가져오기를 지원하지 않아요(Windows 노트북 앱에서만 돼요).", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { list() }, enabled = supported && !busy, modifier = Modifier.minTouch()) { Text("창 목록 받기") }
            FilterChip(selected = target == null, onClick = { target = null }, label = { Text("전체 화면") })
            for (w in windows) FilterChip(selected = target == w.id, onClick = { target = w.id }, label = { Text("${w.title.take(28)} (${w.exe})") })
            Text("가로 ${xr.start.toInt()}%~${xr.endInclusive.toInt()}%", style = MaterialTheme.typography.bodySmall)
            RangeSlider(value = xr, onValueChange = { xr = it }, valueRange = 0f..100f)
            Text("세로 ${yr.start.toInt()}%~${yr.endInclusive.toInt()}%", style = MaterialTheme.typography.bodySmall)
            RangeSlider(value = yr, onValueChange = { yr = it }, valueRange = 0f..100f)
            val primary = MaterialTheme.colorScheme.primary
            Canvas(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
                drawRect(Color(0x22000000), size = size)
                drawRect(Color.Gray, size = size, style = Stroke(2f))
                drawRect(primary.copy(alpha = 0.25f), topLeft = Offset(size.width * xr.start / 100f, size.height * yr.start / 100f), size = Size(size.width * (xr.endInclusive - xr.start) / 100f, size.height * (yr.endInclusive - yr.start) / 100f))
            }
            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { shoot() }, enabled = supported && !busy && region != null, modifier = Modifier.minTouch()) { Text("가져오기") }
                OutlinedButton(onClick = { xr = 0f..100f; yr = 0f..100f }, modifier = Modifier.minTouch()) { Text("영역 전체로") }
                if (busy && progress != null) OutlinedButton(onClick = { cancel = true }, modifier = Modifier.minTouch()) { Text("취소") }
            }
            progress?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
            preview?.let { Image(it, contentDescription = "가져온 사진 미리보기", Modifier.fillMaxWidth(), contentScale = ContentScale.FillWidth) }
            lastUri?.let { u -> TextButton(onClick = { FindSave.view(ctx, u, "image/png") }, modifier = Modifier.minTouch()) { Text("갤러리에서 열기") } }
        }
    }
}
