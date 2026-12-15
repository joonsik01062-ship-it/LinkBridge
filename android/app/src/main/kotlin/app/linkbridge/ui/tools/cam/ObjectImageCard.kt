package app.linkbridge.ui.tools.cam

import android.content.Context
import android.graphics.Bitmap
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import app.linkbridge.core.EmbedMatch
import app.linkbridge.core.Json
import app.linkbridge.core.ObjectShortcut
import app.linkbridge.core.QuickMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.tools.rememberQuickTarget
import app.linkbridge.ui.tools.sendQuickText
import org.json.JSONArray
import org.json.JSONObject

/** 사진으로 등록한 물건. [photos] 는 임베딩(벡터) 뿐이고 사진 자체는 저장하지 않는다. */
private class ImgItem(val id: String, val label: String, val act: ObjectShortcut.Act, val value: String, val photos: List<FloatArray>)

private object ImgStore {
    private fun p(c: Context) = c.applicationContext.getSharedPreferences("object_image", Context.MODE_PRIVATE)
    fun load(c: Context): List<ImgItem> = runCatching {
        val a = JSONArray(p(c).getString("items", "[]"))
        (0 until a.length()).mapNotNull { i ->
            val o = a.getJSONObject(i)
            val act = ObjectShortcut.Act.entries.firstOrNull { it.wire == o.getString("a") } ?: return@mapNotNull null
            val ph = o.getJSONArray("p"); val l = (0 until ph.length()).mapNotNull { EmbedMatch.decode(ph.getString(it)) }
            if (l.isEmpty() || ObjectShortcut.check("img", o.getString("l"), act, o.getString("v")) != null) null else ImgItem(o.getString("id"), o.getString("l"), act, o.getString("v"), l)
        }.take(ObjectShortcut.MAX_ITEMS)
    }.getOrDefault(emptyList())

    fun save(c: Context, l: List<ImgItem>) {
        val a = JSONArray()
        for (it in l) a.put(JSONObject().put("id", it.id).put("l", it.label).put("a", it.act.wire).put("v", it.value).put("p", JSONArray(it.photos.map { v -> EmbedMatch.encode(v) })))
        p(c).edit().putString("items", a.toString()).apply()
    }
}

/**
 * 도구 탭 카드 "실물 바로가기(사진 인식)": 물건 사진을 등록해 두면(MediaPipe 이미지 임베딩, 폰 안에서만) 카메라에 비춘 물건과 닮은 정도를 비교해 동작을 제안한다.
 * 절대 자동 실행하지 않는다: [이 물건 찾기]를 눌러야 한 장만 비교하고, 문턱 미달이거나 비슷한 물건이 둘이면 아무것도 하지 않으며, 맞아도 실행 전에 확인창을 거친다.
 * 사진은 저장하지 않고 숫자 벡터만 폰에 남긴다. 닮은 물건은 헷갈릴 수 있으므로 중요한 동작에는 QR(아래 카드)을 권한다.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ObjectImageCard() {
    val ctx = LocalContext.current
    val target = rememberQuickTarget()
    val reach = LinkRuntime.reachable().firstOrNull()
    var items by remember { mutableStateOf(ImgStore.load(ctx)) }
    var mode by remember { mutableStateOf<String?>(null) }   // "reg" 새 등록, "add:<id>" 사진 추가, "find" 찾기
    var pending by remember { mutableStateOf<FloatArray?>(null) } // 새 등록 중인 첫 사진의 벡터
    var label by remember { mutableStateOf("") }
    var act by remember { mutableStateOf(ObjectShortcut.Act.OPEN_URL) }
    var value by remember { mutableStateOf("") }
    var formErr by remember { mutableStateOf<String?>(null) }
    var run by remember { mutableStateOf<ImgItem?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val start = rememberCameraStarter()

    pending?.let { vec ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("물건 등록") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(label, { label = it; formErr = null }, label = { Text("이름(예: 책상 위 컵)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (a in ObjectShortcut.Act.entries) FilterChip(selected = act == a, onClick = { act = a; formErr = null }, label = { Text(a.label) }) }
                    OutlinedTextField(value, { value = it; formErr = null }, label = { Text(if (act == ObjectShortcut.Act.OPEN_URL) "열 주소(https://…)" else "넣을 글") }, modifier = Modifier.fillMaxWidth())
                    formErr?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val v = if (act == ObjectShortcut.Act.OPEN_URL) value.trim() else value
                    val why = ObjectShortcut.check("img", label.trim(), act, v)
                    if (why != null) { formErr = why; return@TextButton }
                    if (items.size >= ObjectShortcut.MAX_ITEMS) { formErr = "등록은 ${ObjectShortcut.MAX_ITEMS}개까지예요."; return@TextButton }
                    items = listOf(ImgItem(java.util.UUID.randomUUID().toString(), label.trim(), act, v, listOf(vec))) + items
                    ImgStore.save(ctx, items); pending = null; msg = "등록했어요. 다른 각도로 [사진 추가]를 해 두면 더 잘 알아봐요."
                }, modifier = Modifier.minTouch()) { Text("저장") }
            },
            dismissButton = { TextButton(onClick = { pending = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }

    run?.let { it0 ->
        AlertDialog(
            onDismissRequest = { run = null },
            title = { Text("「${it0.label}」 같아 보여요. 실행할까요?") },
            text = { Text((if (it0.act == ObjectShortcut.Act.OPEN_URL) "노트북에서 이 주소를 열어요.\n" else "노트북 클립보드에 이 글을 넣어요.\n") + it0.value.take(200) + "\n\n사진 인식은 틀릴 수 있어요. 맞는 물건일 때만 실행하세요.") },
            confirmButton = {
                TextButton(onClick = {
                    run = null; msg = null
                    when (it0.act) {
                        ObjectShortcut.Act.OPEN_URL -> {
                            val t = reach ?: run { msg = "연결된 노트북이 없어요."; return@TextButton }
                            busy = true
                            LinkRuntime.sendPageHandoffAsync(t.deviceId, it0.value, onUpdate = { }) { r -> android.os.Handler(android.os.Looper.getMainLooper()).post { busy = false; msg = app.linkbridge.link.HandoffMessages.text(ctx, r) } }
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
            Text("실물 바로가기(사진으로 알아보기)", style = MaterialTheme.typography.titleMedium)
            Text("물건을 카메라 가운데 틀에 맞춰 찍어 등록해 두면, 나중에 그 물건을 비추고 [이 물건 찾기]를 눌렀을 때 닮은 정도로 알아봐요(폰 안의 AI, 인터넷 없음). 자동으로 실행하지 않아요: 확실히 닮았을 때만 제안하고, 애매하거나 모르는 물건이면 아무것도 하지 않아요. 실행 전에 항상 확인을 받아요.", style = MaterialTheme.typography.bodyMedium)
            Text("사진은 저장하지 않고 숫자 특징만 폰에 남겨요. 닮은 물건끼리는 헷갈릴 수 있어요. 중요한 동작에는 아래 QR 방식을 쓰세요.", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { msg = null; start { mode = "reg" } }, enabled = !busy, modifier = Modifier.minTouch()) { Text("물건 사진 등록") }
                OutlinedButton(onClick = { msg = null; start { mode = "find" } }, enabled = !busy && items.isNotEmpty(), modifier = Modifier.minTouch()) { Text("물건 찾기(비추기)") }
            }
            if (items.isEmpty()) Text("아직 사진으로 등록한 물건이 없어요.", style = MaterialTheme.typography.bodySmall)
            for (it in items) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("${it.label} (사진 ${it.photos.size}장)", style = MaterialTheme.typography.titleSmall)
                        Text("${it.act.label}: ${it.value.take(60)}", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { msg = null; start { mode = "add:" + it.id } }, enabled = !busy && it.photos.size < 4, modifier = Modifier.minTouch()) { Text("사진 추가") }
                    TextButton(onClick = { run = it }, enabled = !busy, modifier = Modifier.minTouch()) { Text("실행") }
                    TextButton(onClick = { items = items.filter { x -> x.id != it.id }; ImgStore.save(ctx, items) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("지우기") }
                }
            }
            if (reach == null) Text("노트북이 연결돼 있어야 실행할 수 있어요.", style = MaterialTheme.typography.bodySmall)
            CameraNotice()
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }

    mode?.let { md ->
        ObjectCameraDialog(md == "find", onClose = { mode = null }) { vec ->
            // vec 가 null 이면 특징을 뽑지 못한 것
            if (vec == null) { msg = "사진에서 특징을 뽑지 못했어요. 다시 찍어 주세요."; return@ObjectCameraDialog "특징을 뽑지 못했어요" }
            when {
                md == "reg" -> { label = ""; value = ""; act = ObjectShortcut.Act.OPEN_URL; formErr = null; pending = vec; mode = null; "등록 정보를 입력하세요" }
                md.startsWith("add:") -> {
                    val id = md.removePrefix("add:")
                    items = items.map { x -> if (x.id == id && x.photos.size < 4) ImgItem(x.id, x.label, x.act, x.value, x.photos + vec) else x }
                    ImgStore.save(ctx, items); msg = "사진을 더했어요."; mode = null; "더했어요"
                }
                else -> {
                    val r = EmbedMatch.match(vec, items.associate { x -> x.id to x.photos })
                    when (r) {
                        is EmbedMatch.Result.Match -> { run = items.firstOrNull { x -> x.id == r.key }; mode = null; "찾았어요 (닮은 정도 ${(r.score * 100).toInt()}%)" }
                        is EmbedMatch.Result.Ambiguous -> "비슷한 물건이 둘 있어 헷갈려요(${(r.scoreA * 100).toInt()}%·${(r.scoreB * 100).toInt()}%). 아무것도 하지 않았어요. 가까이서 다시 비춰 보세요."
                        is EmbedMatch.Result.None -> "등록된 물건이 아니에요(가장 닮은 정도 ${(r.best * 100).toInt()}%). 아무것도 하지 않았어요."
                    }
                }
            }
        }
    }
}

/** 카메라 미리보기 + 가운데 틀. [찍기]를 누를 때 한 장만 가운데 정사각형으로 잘라 특징 벡터를 뽑아 [onVec] 에 준다(문구를 돌려주면 화면에 보인다). */
@Composable
private fun ObjectCameraDialog(find: Boolean, onClose: () -> Unit, onVec: (FloatArray?) -> String) {
    val ctx = LocalContext.current
    var handle by remember { mutableStateOf<CameraHandle?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (find) "물건을 가운데 틀에 맞추고 [이 물건 찾기]" else "물건을 가운데 틀에 크게 맞추고 [찍어서 등록]", style = MaterialTheme.typography.titleMedium)
                CameraOnBadge("미리보기") { onClose() }
                Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black)) {
                    CameraView(Modifier.fillMaxSize(), front = false, withCapture = true, onBound = { handle = it }, onError = { err = it })
                    Canvas(Modifier.fillMaxSize()) {
                        val s = minOf(size.width, size.height) * 0.6f
                        drawRect(Color.White, Offset((size.width - s) / 2, (size.height - s) / 2), Size(s, s), style = Stroke(4f))
                    }
                }
                Button(onClick = {
                    val cap: ImageCapture = handle?.imageCapture ?: return@Button
                    busy = true; status = "알아보는 중…"
                    cap.takePicture(ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            val b: Bitmap? = runCatching { image.uprightBitmap() }.getOrNull(); image.close()
                            if (b == null) { busy = false; status = "사진을 읽지 못했어요"; return }
                            camBg.execute {
                                val crop = ObjectEmbedder.centerCrop(b)
                                val v = ObjectEmbedder.embed(ctx, crop).getOrNull()
                                b.recycle(); crop.recycle()
                                android.os.Handler(android.os.Looper.getMainLooper()).post { busy = false; status = onVec(v) }
                            }
                        }
                        override fun onError(e: ImageCaptureException) { busy = false; status = "사진을 찍지 못했어요" }
                    })
                }, enabled = handle?.imageCapture != null && !busy, modifier = Modifier.minTouch()) { Text(if (find) "이 물건 찾기" else "찍어서 등록") }
                status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
                err?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                CameraNotice()
                OutlinedButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("닫기(카메라 끄기)") }
            }
        }
    }
}
