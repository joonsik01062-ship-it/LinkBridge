package app.linkbridge.ui.tools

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
    fun save(c: Context, s: Pocket.State) { prefs(c).edit().putString("state", Pocket.encode(s)).apply() }
}

private fun why(r: Pocket.Reject) = when (r) {
    Pocket.Reject.EMPTY -> "빈 글은 담을 수 없어요."
    Pocket.Reject.TOO_LONG -> "너무 길어요(4000자까지)."
    Pocket.Reject.SECRET -> "비밀번호·인증번호·토큰처럼 보여서 담지 않았어요."
    Pocket.Reject.FULL -> "이 주머니가 가득 찼어요(50개). 하나를 지워 주세요."
    Pocket.Reject.NO_BAG -> "주머니를 찾지 못했어요."
    Pocket.Reject.CONTROL -> "담을 수 없는 글자가 들어 있어요."
}

private class TypeAsk(val text: String, val all: Boolean)

/**
 * 도구 탭 카드 "작업 주머니": 글·링크를 주머니(과제별)에 담아 두고, 원하는 때 폰 클립보드·노트북 클립보드·노트북 커서 위치로 꺼낸다.
 * 폰 안에만 저장하고, 비밀번호처럼 보이는 글은 담지 않는다(완전하지 않다). 지운 항목은 복원되지 않는다. 이미지는 담지 않는다.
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
    val target = rememberQuickTarget()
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
            Text("작업 주머니", style = MaterialTheme.typography.titleMedium)
            Text("글·링크를 담아 두었다가 원하는 곳에 꺼내요. 폰 안에만 저장돼요. 비밀번호·인증번호는 담지 마세요(비슷해 보이면 막지만 완전하지 않아요).", style = MaterialTheme.typography.bodyMedium)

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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    when (val r = Pocket.add(state, bag.name, input, System.currentTimeMillis())) {
                        is Pocket.Added.Ok -> { update(r.state); input = ""; msg = "담았어요." }
                        is Pocket.Added.No -> msg = why(r.why)
                    }
                }, enabled = input.isNotBlank(), modifier = Modifier.minTouch()) { Text("담기") }
                OutlinedButton(onClick = {
                    val t = clipboardText(ctx)
                    if (t.isNullOrBlank()) msg = "폰 클립보드가 비어 있어요." else input = t.take(QuickMessages.MAX_TEXT)
                }, modifier = Modifier.minTouch()) { Text("클립보드에서 가져오기") }
            }

            if (bag.items.isEmpty()) Text("이 주머니는 비어 있어요.", style = MaterialTheme.typography.bodyMedium)
            for (item in bag.items) {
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
            else Text("노트북에 꺼내려면 노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요(기본은 꺼짐).", style = MaterialTheme.typography.bodySmall)
            msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        }
    }
}
