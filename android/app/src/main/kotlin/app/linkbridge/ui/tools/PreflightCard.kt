@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.linkbridge.ui.minTouch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Preflight
import app.linkbridge.core.Preflight.Severity
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.QuickTransfer
import androidx.compose.material3.AlertDialog

private const val PREFS = "preflight"
private fun loadRules(ctx: Context): List<Preflight.Rules> =
    Preflight.decode(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("rules", "") ?: "").ifEmpty { listOf(Preflight.Rules()) }
private fun saveRules(ctx: Context, l: List<Preflight.Rules>) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("rules", Preflight.encode(l)).apply()

private class Picked(val name: String, val size: Long?, val bytes: ByteArray?, val uri: Uri? = null, val stamp: Long = 0L)

private fun readPicked(ctx: Context, uri: Uri): Picked? {
    var name: String? = null
    var size: Long? = null
    runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) { name = c.getString(0); if (!c.isNull(1)) size = c.getLong(1) }
        }
    }
    val limit = 20_000_000
    val bytes = if ((size ?: 0L) > limit) null else runCatching { ctx.contentResolver.openInputStream(uri)?.use { Preflight.readUpTo(it, limit + 1) }?.takeIf { it.size <= limit } }.getOrNull()
    val stamp = app.linkbridge.link.BigFiles.meta(ctx, uri)?.third ?: 0L
    return Picked(name ?: return null, size ?: bytes?.size?.toLong(), bytes, uri, stamp)
}

/**
 * 도구 탭 구역 C: 보내기 전 검사(㊵). 내가 정한 규칙(과목별 여러 벌)으로 파일 이름·크기·빈칸 표시·학번을 점검한다. 폰 안에서만 처리하고 어디로도 보내지 않는다.
 * 이름이 규칙과 다른지, 학번이 빠졌는지, "____"·"TODO" 같은 안 채운 표시가 남았는지 위치(줄 번호)와 함께 알려 준다. 고치는 일은 사용자가 정한다.
 */
@Composable
fun PreflightCard() {
    val ctx = LocalContext.current
    var rules by remember { mutableStateOf(loadRules(ctx)) }
    var cur by remember { mutableStateOf(0) }
    val r = rules[cur.coerceIn(0, rules.size - 1)]
    var editing by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<Picked?>(null) }
    var pasted by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<List<Preflight.Finding>?>(null) }
    var checkedWhat by remember { mutableStateOf("") }
    var sendMsg by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<String?>(null) }
    var xfer by remember { mutableStateOf<XferHandle?>(null) }
    var forceAsk by remember { mutableStateOf(false) }
    val target = rememberQuickTarget()

    fun doSend() {
        val t = target ?: return
        val p = picked
        sending = true; sendMsg = null
        if (p != null) {
            if (p.bytes == null && p.uri != null && p.size != null) {
                // 20 MB를 넘는 큰 파일: 이어받기 청크 전송(quick_big). 진행·취소·이어 보내기는 BigFiles가 맡는다.
                app.linkbridge.link.BigFiles.startUpload(ctx, t.deviceId, p.uri, p.name, p.size, p.stamp)
                sending = false
                sendMsg = "큰 파일 보내기를 시작했어요. 진행 상황은 아래에 나와요."
                return
            }
            val bytes = p.bytes ?: run { sending = false; sendMsg = "파일을 읽지 못했어요."; return }
            xfer = sendQuickBytes(t, bytes, null, p.name, { d, n -> progress = "$d/$n 조각 보냄" }) { _, m -> sending = false; progress = null; xfer = null; sendMsg = m }
        } else {
            sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, pasted) { _, m -> sending = false; sendMsg = m }
        }
    }

    fun update(n: Preflight.Rules) { rules = rules.toMutableList().also { it[cur] = n }; saveRules(ctx, rules); result = null }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { picked = readPicked(ctx, uri); result = null }
    }

    fun run() {
        sendMsg = null
        val p = picked
        if (p != null) {
            val rd = when {
                p.bytes != null -> Preflight.readText(p.name, p.bytes)
                p.uri != null -> Preflight.readTextStream(p.name, p.size ?: 0L) { ctx.contentResolver.openInputStream(p.uri)!! } // 큰 파일도 스트림으로 본다
                else -> Preflight.Readable.Unreadable("파일을 읽지 못했어요.")
            }
            result = Preflight.check(r, p.name, p.size, (rd as? Preflight.Readable.Text)?.text, (rd as? Preflight.Readable.Unreadable)?.reason)
            checkedWhat = p.name
        } else {
            result = Preflight.check(r, null, null, pasted)
            checkedWhat = "붙여넣은 글"
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("보내기 전 검사", style = MaterialTheme.typography.titleMedium)
            HubDesc(
                "과제를 보내기 전에, 내가 정한 규칙으로 파일 이름·크기·안 채운 곳(____, TODO 등)·학번을 점검해요. 폰 안에서만 처리하고 어디로도 보내지 않아요. 글 파일(txt·md·코드), docx, hwpx는 내용까지 보고, pdf·hwp·pptx 같은 형식은 이름·크기만 보고 '직접 확인' 목록으로 알려 줘요. 고치는 건 직접 하세요.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text("검사 규칙(과목별)", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                rules.forEachIndexed { i, x ->
                    if (i == cur) Button(onClick = {}, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text(x.name) }
                    else OutlinedButton(onClick = { cur = i; result = null }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text(x.name) }
                }
            }
            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { editing = !editing }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text(if (editing) "규칙 접기" else "규칙 고치기") }
                OutlinedButton(onClick = { if (rules.size < 20) { rules = rules + Preflight.Rules(name = "규칙 ${rules.size + 1}"); cur = rules.size - 1; saveRules(ctx, rules); editing = true } }, enabled = rules.size < 20, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("규칙 추가") }
                OutlinedButton(onClick = { if (rules.size > 1) { rules = rules.toMutableList().also { it.removeAt(cur) }; cur = 0; saveRules(ctx, rules); result = null } }, enabled = rules.size > 1, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("이 규칙 지우기") }
            }
            if (editing) RuleEditor(r, ::update)

            Text("검사할 것", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("파일 고르기") }
                if (picked != null) TextButton(modifier = Modifier.minTouch(), onClick = { picked = null; result = null }) { Text("선택 해제") }
            }
            picked?.let { Text("고른 파일: ${it.name} (${(it.size ?: 0) / 1024} KiB)", style = MaterialTheme.typography.bodyMedium) }
            if (picked == null) OutlinedTextField(value = pasted, onValueChange = { pasted = it.take(200_000); result = null }, label = { Text("또는 글을 붙여넣기") }, minLines = 3, modifier = Modifier.fillMaxWidth())
            Button(onClick = ::run, enabled = picked != null || pasted.isNotBlank(), modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text(if (result == null) "검사하기" else "다시 검사") }

            result?.let { fs ->
                val fails = fs.count { it.severity == Severity.FAIL }
                val manual = fs.count { it.severity == Severity.MANUAL }
                Text(
                    if (fs.isEmpty()) "'$checkedWhat': 문제를 찾지 못했어요. (규칙에 있는 것만 본 거예요)"
                    else "'$checkedWhat': 고칠 곳 ${fails}개" + (if (manual > 0) ", 직접 확인 ${manual}개" else "") + "를 찾았어요.",
                    style = MaterialTheme.typography.titleSmall,
                )
                for (f in fs) {
                    val tag = when (f.severity) { Severity.FAIL -> "[고쳐야 해요]"; Severity.WARN -> "[알림]"; Severity.MANUAL -> "[직접 확인]" }
                    Text("$tag ${f.line?.let { "${it}번째 줄: " } ?: ""}${f.message}", style = MaterialTheme.typography.bodyMedium)
                }

                // 검사를 마친 것을 노트북으로 보낸다. 글은 노트북 클립보드, 파일은 노트북 다운로드\LinkBridge 폴더에 새 파일로 저장된다.
                val gate = Preflight.sendGate(fs)
                val p = picked
                val problem: String? = when {
                    target == null -> "같은 Wi-Fi로 직접 연결된 노트북이 없어서 보낼 수 없어요."
                    p != null -> when {
                        !target.image || !target.file -> "연결된 노트북 앱이 파일 받기를 지원하지 않아요(새 버전이 필요해요)."
                        p.bytes == null && p.uri != null && p.size != null ->
                            if (!app.linkbridge.link.FinClient.supports(target.deviceId, app.linkbridge.core.BigTransfer.FEATURE)) "20 MB가 넘는 파일은 노트북 앱을 최신으로 바꿔야 보낼 수 있어요."
                            else app.linkbridge.core.BigTransfer.problem(p.name, p.size)
                        p.bytes == null -> "파일을 읽지 못했어요."
                        else -> QuickTransfer.fileProblem(p.name, p.bytes.size.toLong())
                    }
                    !target.clip -> "연결된 노트북은 글을 클립보드로 받지 못해요(Windows 노트북 앱이 필요해요)."
                    !QuickMessages.validText(pasted) -> "이 글은 보낼 수 없어요(4000자 이하, 특수 제어문자 없음)."
                    else -> null
                }
                if (gate.blocked) {
                    Text("검사에 걸려서 보내기를 막았어요:", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    for (r in gate.reasons) Text("· $r", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = ::doSend, enabled = !gate.blocked && problem == null && !sending, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("노트북으로 보내기") }
                    if (gate.blocked) OutlinedButton(onClick = { forceAsk = true }, enabled = problem == null && !sending, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("그래도 보내기") }
                    if (sending && xfer != null) TextButton(modifier = Modifier.minTouch(), onClick = { xfer?.cancel() }) { Text("보내기 취소") }
                }
                if (problem != null) Text(problem, style = MaterialTheme.typography.bodySmall)
                else Text("노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요(기본은 꺼짐). 글은 노트북 클립보드에 들어가고, 파일은 노트북 다운로드\\LinkBridge 폴더에 새 파일로 저장돼요.", style = MaterialTheme.typography.bodySmall)
                if (sending) Text(progress ?: "보내는 중…", style = MaterialTheme.typography.bodyMedium)
                app.linkbridge.link.BigFiles.up?.let { u ->
                    Text("${u.title}: ${u.done / 1024 / 1024} / ${u.total / 1024 / 1024} MB" + (u.message?.let { " — $it" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                    if (u.running) TextButton(modifier = Modifier.minTouch(), onClick = { app.linkbridge.link.BigFiles.cancelUpload() }) { Text("큰 파일 보내기 취소") }
                    if (u.resumable && !u.running) TextButton(modifier = Modifier.minTouch(), onClick = { app.linkbridge.link.BigFiles.resumeUpload(ctx) }) { Text("이어 보내기") }
                }
                sendMsg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
                if (forceAsk) {
                    AlertDialog(
                        onDismissRequest = { forceAsk = false },
                        title = { Text("검사에 걸린 채로 보낼까요?") },
                        text = { Text("고쳐야 할 곳이 ${fails}개 있어요. 그래도 '$checkedWhat'을(를) 노트북으로 보냅니다. 제출 전에 꼭 다시 확인하세요.") },
                        confirmButton = { TextButton(modifier = Modifier.minTouch(), onClick = { forceAsk = false; doSend() }) { Text("그래도 보내기") } },
                        dismissButton = { TextButton(modifier = Modifier.minTouch(), onClick = { forceAsk = false }) { Text("취소") } },
                    )
                }
            }
        }
    }
}

@Composable
private fun RuleEditor(r: Preflight.Rules, upd: (Preflight.Rules) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(value = r.name, onValueChange = { upd(r.copy(name = it.take(30))) }, label = { Text("규칙 이름(과목)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = r.studentId, onValueChange = { upd(r.copy(studentId = it.take(30))) }, label = { Text("내 학번") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        SwitchRow("파일 이름에 학번이 있어야 해요", r.idInName) { upd(r.copy(idInName = it)) }
        SwitchRow("본문에 학번이 있어야 해요", r.idInText) { upd(r.copy(idInText = it)) }
        SwitchRow("파일 이름에 띄어쓰기 금지", r.noSpacesInName) { upd(r.copy(noSpacesInName = it)) }
        OutlinedTextField(value = r.namePattern, onValueChange = { upd(r.copy(namePattern = it.take(200))) }, label = { Text("파일 이름 규칙(정규식, 비우면 안 봄)") }, supportingText = { Text("예: 20241234_[가-힣]{2,4}\\.(docx|hwpx)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = r.extensions.joinToString(", "), onValueChange = { upd(r.copy(extensions = it.split(',').map { e -> e.trim().trimStart('.').lowercase() }.filter { e -> e.isNotEmpty() }.take(20))) }, label = { Text("허용 형식(쉼표, 비우면 모두) 예: docx, pdf") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = if (r.maxKiB > 0) r.maxKiB.toString() else "", onValueChange = { upd(r.copy(maxKiB = it.filter { c -> c.isDigit() }.take(7).toIntOrNull() ?: 0)) }, label = { Text("최대 크기(KiB, 비우면 안 봄)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = if (r.minChars > 0) r.minChars.toString() else "", onValueChange = { upd(r.copy(minChars = it.filter { c -> c.isDigit() }.take(7).toIntOrNull() ?: 0)) }, label = { Text("최소 글자 수(비우면 안 봄)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = r.extraBlankMarkers.joinToString(", "), onValueChange = { upd(r.copy(extraBlankMarkers = it.split(',').map { m -> m.trim() }.filter { m -> m.isNotEmpty() }.take(30))) }, label = { Text("안 채운 표시 더하기(쉼표) 예: 작성 예정") }, supportingText = { Text("기본 표시: ${Preflight.DEFAULT_BLANK_MARKERS.joinToString(" ")}") }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun SwitchRow(label: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = change)
    }
}
