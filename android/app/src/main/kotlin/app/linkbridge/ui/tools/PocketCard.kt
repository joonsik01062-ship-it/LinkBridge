@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Pocket
import app.linkbridge.core.QuickMessages
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs
import app.linkbridge.ui.minTouch

/** 작업 주머니를 폰 안(앱 전용 저장소)에 둔다. 노트북·인터넷으로는 사용자가 [꺼내기]를 누른 항목만 나간다. */
object PocketStore {
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("pocket", Context.MODE_PRIVATE)

    /** 읽을 때 자동 삭제 기한이 지난 항목을 지운다. */
    @Synchronized
    fun load(c: Context): Pocket.State {
        val s = Pocket.decode(prefs(c).getString("state", null))
        val e = Pocket.expire(s, System.currentTimeMillis())
        if (e != s) save(c, e)
        return e
    }

    @Synchronized
    fun save(c: Context, s: Pocket.State) {
        prefs(c).edit().putString("state", Pocket.encode(s)).apply()
        // 목록에 없는 그림 파일은 지운다(항목 삭제·자동 삭제·잘못된 기록).
        val keep = Pocket.imageIds(s).map { Pocket.imageFileName(it) }.toSet()
        imageDir(c).listFiles()?.forEach { if (it.name !in keep) it.delete() }
    }

    private fun imageDir(c: Context) = java.io.File(c.applicationContext.filesDir, "pocket_img").also { it.mkdirs() }

    /** 그림 파일(앱 전용 폴더, 이름은 항목 번호로만 만든다). */
    fun imageFile(c: Context, id: Long) = java.io.File(imageDir(c), Pocket.imageFileName(id))

    class Prepared(val png: ByteArray, val width: Int, val height: Int)

    /**
     * 고른 그림을 폰 안 저장용으로 줄여 PNG로 만든다(가로세로 2048 이하, [Pocket.MAX_IMAGE_BYTES] 이하가 될 때까지 더 줄인다). 방향 정보(EXIF)는 반영하고 위치 같은 메타데이터는 남기지 않는다.
     * 오래 걸리니 메인 스레드에서 부르지 않는다. 읽지 못하면 null.
     */
    fun prepare(c: Context, uri: android.net.Uri): Prepared? = runCatching {
        var limit = 2048
        while (limit >= 256) {
            val bmp = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(c.contentResolver, uri)) { d, info, _ ->
                val m = maxOf(info.size.width, info.size.height)
                if (m > limit) d.setTargetSize(maxOf(1, info.size.width * limit / m), maxOf(1, info.size.height * limit / m))
                d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            }
            val out = java.io.ByteArrayOutputStream()
            val ok = bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            val w = bmp.width; val h = bmp.height
            bmp.recycle()
            if (ok && out.size() <= Pocket.MAX_IMAGE_BYTES) return@runCatching Prepared(out.toByteArray(), w, h)
            limit = limit * 7 / 10
        }
        null
    }.getOrNull()

    /** 준비한 그림을 주머니에 담는다(한도 검사 → 파일 저장 → 목록 저장). 거절이면 이유를 돌려준다. */
    @Synchronized
    fun addImage(c: Context, bag: String, p: Prepared): Pair<Pocket.State, Pocket.Reject?> {
        val s = load(c)
        return when (val r = Pocket.addImage(s, bag, p.width, p.height, p.png.size.toLong(), System.currentTimeMillis())) {
            is Pocket.Added.No -> s to r.why
            is Pocket.Added.Ok -> {
                imageFile(c, r.item.id).writeBytes(p.png)
                save(c, r.state)
                r.state to null
            }
        }
    }

    fun readImage(c: Context, id: Long): ByteArray? = runCatching { imageFile(c, id).readBytes() }.getOrNull()
}

private fun why(r: Pocket.Reject) = when (r) {
    Pocket.Reject.EMPTY -> "빈 글은 담을 수 없어요."
    Pocket.Reject.TOO_LONG -> "너무 길어요(4000자까지)."
    Pocket.Reject.SECRET -> "비밀번호·인증번호·토큰처럼 보여서 담지 않았어요."
    Pocket.Reject.FULL -> "이 주머니가 가득 찼어요(50개). 하나를 지워 주세요."
    Pocket.Reject.NO_BAG -> "주머니를 찾지 못했어요."
    Pocket.Reject.CONTROL -> "담을 수 없는 글자가 들어 있어요."
    Pocket.Reject.IMAGE_TOO_BIG -> "그림이 너무 커요(줄여도 ${Pocket.MAX_IMAGE_BYTES / 1024 / 1024}MB를 넘어요)."
    Pocket.Reject.TOO_MANY_IMAGES -> "이 주머니에는 그림을 ${Pocket.MAX_IMAGES_PER_BAG}장까지 담아요. 하나를 지워 주세요."
    Pocket.Reject.IMAGE_TOTAL_FULL -> "그림이 너무 많이 쌓였어요(전체 ${Pocket.MAX_IMAGE_TOTAL / 1024 / 1024}MB). 하나를 지워 주세요."
}

private class TypeAsk(val text: String, val all: Boolean)

/**
 * 도구 탭 카드 "작업 주머니": 글·링크를 주머니(과제별)에 담아 두고, 원하는 때 폰 클립보드·노트북 클립보드·노트북 커서 위치로 꺼낸다.
 * 폰 안에만 저장하고, 비밀번호처럼 보이는 글은 담지 않는다(완전하지 않다). 지운 항목은 복원되지 않는다.
 * 그림은 폰 갤러리에서 골라 줄여 PNG로 담고(한 장 4MB·주머니당 10장·전체 40MB까지, 자동 삭제 적용), 노트북 클립보드 PNG나 다운로드\LinkBridge 파일로 꺼낸다.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PocketCard() {
    val ctx = LocalContext.current
    var state by remember { mutableStateOf(PocketStore.load(ctx)) }
    var current by remember { mutableStateOf(state.bags.first().name) }
    var input by remember { mutableStateOf("") }
    var newBag by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var typeAsk by remember { mutableStateOf<TypeAsk?>(null) }
    var delBagAsk by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var xfer by remember { mutableStateOf<XferHandle?>(null) }
    val target = rememberQuickTarget()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            msg = "그림을 줄이는 중이에요…"
            val bagName = current
            Thread {
                val p = PocketStore.prepare(ctx, uri)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (p == null) msg = "그림을 읽지 못했어요."
                    else {
                        val (ns, rej) = PocketStore.addImage(ctx, bagName, p)
                        state = ns
                        msg = if (rej == null) "그림을 담았어요." else why(rej)
                    }
                }
            }.start()
        }
    }
    val handoffTarget = LinkRuntime.reachable().firstOrNull()
    val bag = state.bag(current) ?: state.bags.first().also { current = it.name }
    fun update(s: Pocket.State) { state = s; PocketStore.save(ctx, s) }

    typeAsk?.let { ask ->
        AlertDialog(
            onDismissRequest = { typeAsk = null },
            title = { Text("노트북에 입력할까요?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(ask.text.take(300) + if (ask.text.length > 300) "…" else "", style = MaterialTheme.typography.bodyMedium)
                    Text("노트북에서 지금 커서가 깜박이는 곳에 입력돼요. 먼저 노트북에서 넣을 곳을 눌러 두세요.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    typeAsk = null
                    val t = target ?: return@TextButton
                    busy = true
                    sendQuickText(t, QuickMessages.Kind.TYPE_TEXT, ask.text) { _, m -> busy = false; msg = m }
                }, modifier = Modifier.minTouch()) { Text("입력") }
            },
            dismissButton = { TextButton(onClick = { typeAsk = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }
    if (delBagAsk) {
        AlertDialog(
            onDismissRequest = { delBagAsk = false },
            title = { Text("'${bag.name}' 주머니를 지울까요?") },
            text = { Text("안의 ${bag.items.size}개 항목도 함께 지워지고 되돌릴 수 없어요.") },
            confirmButton = { TextButton(onClick = { delBagAsk = false; update(Pocket.removeBag(state, bag.name)); current = state.bags.first().name }, modifier = Modifier.minTouch()) { Text("지우기") } },
            dismissButton = { TextButton(onClick = { delBagAsk = false }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("작업 주머니", style = MaterialTheme.typography.titleMedium)
            HubDesc("글·링크·그림을 담아 두었다가 원하는 곳에 꺼내요. 폰 안에만 저장돼요. 그림은 줄여서 담아요(한 장 4MB·주머니당 10장·전체 40MB까지). 비밀번호·인증번호는 담지 마세요(비슷해 보이면 막지만 완전하지 않아요).", style = MaterialTheme.typography.bodyMedium)

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (b in state.bags) FilterChip(selected = b.name == bag.name, onClick = { current = b.name; msg = null }, label = { Text("${b.name} ${b.items.size}") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = newBag, onValueChange = { newBag = it.take(Pocket.MAX_NAME) }, label = { Text("새 주머니 이름(과제 등)") }, singleLine = true, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    val s = Pocket.addBag(state, newBag)
                    if (s == null) msg = "새 주머니를 만들 수 없어요(이름이 비었거나 겹치거나 10개를 넘었어요)." else { update(s); current = newBag.trim().take(Pocket.MAX_NAME); newBag = ""; msg = null }
                }, enabled = newBag.isNotBlank(), modifier = Modifier.minTouch()) { Text("만들기") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val label = when (bag.expireDays) { 0 -> "자동 삭제: 안 함"; 1 -> "자동 삭제: 하루 뒤"; 7 -> "자동 삭제: 7일 뒤"; else -> "자동 삭제: 30일 뒤" }
                OutlinedButton(onClick = {
                    val i = Pocket.EXPIRE_CHOICES.indexOf(bag.expireDays)
                    update(Pocket.setExpire(state, bag.name, Pocket.EXPIRE_CHOICES[(i + 1) % Pocket.EXPIRE_CHOICES.size]))
                }, modifier = Modifier.minTouch()) { Text(label) }
                TextButton(onClick = { delBagAsk = true }, modifier = Modifier.minTouch()) { Text(if (state.bags.size > 1) "이 주머니 지우기" else "이 주머니 비우기") }
            }

            OutlinedTextField(value = input, onValueChange = { input = it; msg = null }, label = { Text("담을 글이나 링크") }, modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5)
            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    when (val r = Pocket.add(state, bag.name, input, System.currentTimeMillis())) {
                        is Pocket.Added.Ok -> { update(r.state); input = ""; msg = "담았어요." }
                        is Pocket.Added.No -> msg = why(r.why)
                    }
                }, enabled = input.isNotBlank(), modifier = Modifier.minTouch()) { Text("담기") }
                OutlinedButton(onClick = { picker.launch("image/*") }, modifier = Modifier.minTouch()) { Text("그림 담기") }
                OutlinedButton(onClick = {
                    val t = clipboardText(ctx)
                    if (t.isNullOrBlank()) msg = "폰 클립보드가 비어 있어요." else input = t.take(QuickMessages.MAX_TEXT)
                }, modifier = Modifier.minTouch()) { Text("클립보드에서 가져오기") }
            }

            if (bag.items.isEmpty()) Text("이 주머니는 비어 있어요.", style = MaterialTheme.typography.bodyMedium)
            for (item in bag.items) {
                if (item.type == Pocket.Type.IMAGE) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text("${item.text} · ${item.size / 1024} KiB", style = MaterialTheme.typography.bodyMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            fun sendImage(dest: String) {
                                val t = target ?: return
                                val bytes = PocketStore.readImage(ctx, item.id)
                                if (bytes == null) { msg = "저장된 그림을 읽지 못했어요."; return }
                                busy = true; msg = null
                                xfer = sendQuickBytes(t, bytes, dest, null, { d, n -> progress = "$d/$n 조각 보냄" }) { _, m -> busy = false; progress = null; xfer = null; msg = m }
                            }
                            OutlinedButton(onClick = { sendImage("clip") }, enabled = target?.clip == true && target.image && !busy, modifier = Modifier.minTouch()) { Text("노트북 클립보드(그림)") }
                            OutlinedButton(onClick = { sendImage("file") }, enabled = target?.file == true && target.image && !busy, modifier = Modifier.minTouch()) { Text("노트북에 파일로 저장") }
                            TextButton(onClick = { update(Pocket.remove(state, bag.name, item.id)) }, enabled = !busy, modifier = Modifier.minTouch()) { Text("지우기") }
                        }
                    }
                    continue
                }
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text((if (item.type == Pocket.Type.LINK) "링크  " else "글  ") + item.text, style = MaterialTheme.typography.bodyMedium, maxLines = 3)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(onClick = { copyToPhoneClipboard(ctx, item.text); msg = "폰 클립보드에 복사했어요." }, modifier = Modifier.minTouch()) { Text("폰에 복사") }
                        OutlinedButton(onClick = {
                            val t = target ?: return@OutlinedButton
                            busy = true
                            sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, item.text) { _, m -> busy = false; msg = m }
                        }, enabled = target?.clip == true && !busy, modifier = Modifier.minTouch()) { Text("노트북 클립보드") }
                        OutlinedButton(onClick = { typeAsk = TypeAsk(item.text, false) }, enabled = target?.clip == true && !busy, modifier = Modifier.minTouch()) { Text("노트북에 입력") }
                        if (item.type == Pocket.Type.LINK) OutlinedButton(onClick = {
                            val h = handoffTarget ?: return@OutlinedButton
                            LinkRuntime.sendPageHandoffAsync(h.deviceId, item.text) { r -> android.os.Handler(android.os.Looper.getMainLooper()).post { msg = HandoffMessages.text(ctx, r) } }
                        }, enabled = handoffTarget != null && PageHandoffPrefs.enabled(ctx), modifier = Modifier.minTouch()) { Text("노트북에서 열기") }
                        TextButton(onClick = { update(Pocket.remove(state, bag.name, item.id)) }, modifier = Modifier.minTouch()) { Text("지우기") }
                    }
                }
            }
            if (busy) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(progress ?: "보내는 중…", style = MaterialTheme.typography.bodyMedium)
                    if (xfer != null) TextButton(onClick = { xfer?.cancel() }, modifier = Modifier.minTouch()) { Text("보내기 취소") }
                }
            }
            if (bag.items.size > 1) {
                val joined = Pocket.joinAll(bag)
                OutlinedButton(
                    onClick = { joined?.let { typeAsk = TypeAsk(it, true) } },
                    enabled = target?.clip == true && !busy && joined != null, modifier = Modifier.minTouch(),
                ) { Text("전체를 순서대로 노트북에 입력") }
                if (joined == null) Text("전체 글자가 4000자를 넘어 한꺼번에는 입력할 수 없어요. 항목별로 꺼내 주세요.", style = MaterialTheme.typography.bodySmall)
            }
            if (target == null) Text("노트북에 꺼내려면 같은 Wi-Fi로 연결돼 있어야 해요.", style = MaterialTheme.typography.bodySmall)
            else if (!target.clip) Text("연결된 노트북은 클립보드·입력 받기를 지원하지 않아요(Windows 노트북 앱의 '폰이 보낸 글·그림 받기'가 필요해요).", style = MaterialTheme.typography.bodySmall)
            else Text("노트북에 꺼내려면 노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요(기본은 꺼짐). 그림은 노트북이 큰 그림 받기를 지원할 때만 꺼낼 수 있어요.", style = MaterialTheme.typography.bodySmall)
            msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        }
    }
}
