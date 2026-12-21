package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.linkbridge.core.CapsuleMessages
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.QuickOpen
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.CapsuleClient
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs
import app.linkbridge.link.ToolsBFocus
import app.linkbridge.link.ToolsBHub
import app.linkbridge.link.ToolsBPrefs

/** 도구 줄에서 바로 하는 일이 있는 도구의 아이디. 이 도구들은 줄 안에서 입력·실행하고, 옵션·결과는 [열기]로 연 전체 화면 카드에서 본다. */
val QUICK_IDS = setOf("pagesend", "opensearch", "clipsend", "guard", "perf", "rescue", "focus", "watch", "baton")

private val BTN = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp)

/**
 * 도구 줄 안에서 바로 하는 일(한 번 입력·한 번 누르기). 하는 일은 각 카드와 같은 함수를 부른다(보내기·켜기·진단 등).
 * 결과 문구는 줄 아래에 나오고, 자세한 설정·목록은 [open]으로 카드 화면을 연다.
 */
@Composable
fun ToolQuick(id: String, open: () -> Unit) {
    when (id) {
        "pagesend" -> QSendUrl(open = false)
        "opensearch" -> QSendUrl(open = true)
        "clipsend" -> QClip()
        "guard" -> QGuard()
        "perf" -> QPerf(open)
        "rescue" -> QSwitch("배터리 구조대", ToolsBHub.rescueOn) { ToolsBHub.saveRescueOn(it) }
        "focus" -> {
            val ctx = LocalContext.current
            QSwitch("뒤집기 집중 모드", ToolsBFocus.armed, enabled = !ToolsBFocus.sensorMissing) { ToolsBFocus.setArmed(ctx, it) }
        }
        "watch" -> QWatch()
        "baton" -> QBaton(open)
    }
}

@Composable
private fun QSwitch(label: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Switch(checked = on, onCheckedChange = onChange, enabled = enabled)
        Text(if (on) "$label 켜짐" else "$label 꺼짐", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** 주소 보내기(open=false: 페이지 주소) / 열기·검색(open=true: 주소나 검색어를 새 탭으로). 결과는 카드와 같은 문구. */
@Composable
private fun QSendUrl(open: Boolean) {
    val ctx = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val enabled = PageHandoffPrefs.enabled(ctx)
    val target = LinkRuntime.reachable().firstOrNull()
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun send(url: String) {
        val t = target
        if (t == null) { err = "연결된 노트북이 없어요."; return }
        sending = true; result = null; err = null
        LinkRuntime.sendPageHandoffAsync(t.deviceId, url, onUpdate = { r -> main.post { result = HandoffMessages.text(ctx, r) } }) { r ->
            main.post { sending = false; result = HandoffMessages.text(ctx, r); if (open) QuickOpenStore.recordIfSent(ctx, url, r.outcome, false) }
        }
    }
    confirm?.let { url ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("이 주소를 노트북에서 열까요?") },
            text = { Text(url, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { confirm = null; send(url) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("열기") } },
            dismissButton = { TextButton(onClick = { confirm = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("취소") } },
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input, onValueChange = { input = it; result = null; err = null }, singleLine = true, modifier = Modifier.weight(1f),
                label = { Text(if (open) "주소·검색어" else "주소", maxLines = 1) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, capitalization = KeyboardCapitalization.None),
            )
            Button(
                onClick = {
                    if (open) {
                        val url = QuickOpen.toUrl(input, QuickOpenStore.engine(ctx))
                        if (url == null) err = "열 수 없는 주소나 검색어예요." else confirm = url
                    } else send(PageHandoff.extractFirstUrl(input) ?: input.trim())
                },
                enabled = enabled && !sending && input.isNotBlank(), modifier = BTN,
            ) { Text(if (open) "열기" else "보내기", maxLines = 1, softWrap = false) }
        }
        val msg = when {
            !enabled -> "페이지 받기 허용이 꺼져 있어요(설정 탭)."
            sending -> "보내는 중…"
            err != null -> err
            else -> result
        }
        if (msg != null) Text(msg, style = MaterialTheme.typography.bodySmall, color = if (err != null || !enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    }
}

/** 폰 클립보드의 글을 노트북 클립보드로 보낸다(누를 때만 클립보드를 읽는다). */
@Composable
private fun QClip() {
    val ctx = LocalContext.current
    val t = rememberQuickTarget()
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(
            onClick = {
                val text = clipboardText(ctx)?.takeIf { it.isNotBlank() }
                if (text == null) { msg = "폰에 복사해 둔 글이 없어요."; return@Button }
                busy = true; msg = null
                sendQuickText(t!!, QuickMessages.Kind.CLIP_TEXT, text) { _, m -> busy = false; msg = m }
            },
            enabled = t != null && t.clip && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (busy) "보내는 중…" else "복사한 글 보내기", maxLines = 1) }
        if (msg != null) Text(msg!!, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun QGuard() {
    val ctx = LocalContext.current
    val t = directTarget(ToolsBMessages.F_GUARD)
    val ok = t != null && ToolsBMessages.F_GUARD in t.features
    val armed = ToolsBHub.guard?.armed == true
    LaunchedEffect(t?.id) { if (ok) ToolsBHub.guardCmd(t!!.id, "status") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(
            onClick = { if (armed) ToolsBHub.guardCmd(t!!.id, "disarm") else ToolsBHub.guardArm(t!!.id, ToolsBPrefs.guardOpts(ctx)) },
            enabled = ok && "guard" !in ToolsBHub.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (armed) "노트북 지킴이 끄기" else "노트북 지킴이 켜기", maxLines = 1) }
        if (!armed) Text("켠 뒤 2초는 노트북에서 손을 떼 주세요. 감지 방식은 [자세히]에서 바꿔요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        StatusLine("guard")
    }
}

@Composable
private fun QPerf(open: () -> Unit) {
    val t = directTarget(ToolsBMessages.F_PERF)
    val ok = t != null && ToolsBMessages.F_PERF in t.features
    Button(
        onClick = { ToolsBHub.perfList(t!!.id); open() },
        enabled = ok && "perf" !in ToolsBHub.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) { Text("진단 시작", maxLines = 1) }
}

@Composable
private fun QWatch() {
    val t = directTarget(ToolsBMessages.F_WATCH)
    val ok = t != null && ToolsBMessages.F_WATCH in t.features
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(
            onClick = { ToolsBHub.watchRequest(t!!.id) { ToolsBMessages.watchAddDownloads(it) } },
            enabled = ok, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("다운로드 끝나면 알리기", maxLines = 1) }
        StatusLine("watch")
    }
}

@Composable
private fun QBaton(open: () -> Unit) {
    val t = directTarget(CapsuleMessages.FEATURE)
    val ok = t != null && CapsuleMessages.FEATURE in t.features
    Button(
        onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(t!!.id, r, CapsuleMessages.baton(r)); open() },
        enabled = ok && !CapsuleClient.busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) { Text(if (CapsuleClient.busy) "모으는 중…" else "지금 상태 모으기", maxLines = 1) }
}

/** [열기]로 연 화면의 설명(실행은 줄의 버튼과 같다). */
@Composable
fun QuickClipDetail() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("폰에서 복사한 글을 [복사한 글 보내기]로 노트북 클립보드에 넣어요. 노트북에서는 붙여넣기(Ctrl+V)만 하면 돼요. 누를 때만 폰 클립보드를 읽고, 4000자까지 보내요.", style = MaterialTheme.typography.bodyMedium)
        QClip()
        Text("글자 입력 위치로 바로 쳐 넣거나 그림·파일을 보내려면 [작업 주머니]를 쓰세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
