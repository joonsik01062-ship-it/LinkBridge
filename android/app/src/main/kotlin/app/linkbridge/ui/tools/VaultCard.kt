@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import app.linkbridge.ui.minTouch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Preflight
import app.linkbridge.core.VaultMessages
import app.linkbridge.core.VaultStore
import app.linkbridge.link.VaultClient
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun fmtTime(ms: Long): String = SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA).format(Date(ms))
private fun fmtSize(n: Long): String = if (n < 1024) "${n}바이트" else "${n / 1024} KiB"

/**
 * 도구 탭 구역 C: 과제 안전 금고(⑳)와 실수 되돌리기 타임라인(㊴). 같은 보관소를 쓴다.
 * 노트북 앱에서 폴더를 고르고 허용 스위치를 켜야 새 버전이 들어온다. 복원은 노트북 지정 폴더의 '복원본'에 새 파일로만 쓰고 원본은 덮어쓰지 않는다.
 */
@Composable
fun VaultCard() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1500); tick++ } }
    var on by remember { mutableStateOf(VaultClient.enabled(ctx)) }
    val store = VaultClient.store(ctx)
    val capable = run { tick; VaultClient.capableDevices() }
    val st = run { tick; VaultClient.status }
    val all = run { tick; store.all() }
    var selected by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<Long?>(null) }
    var message by remember { mutableStateOf("") }
    var confirmRestore by remember { mutableStateOf<VaultStore.Version?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("과제 안전 금고 · 실수 되돌리기", style = MaterialTheme.typography.titleMedium)
            HubDesc(
                "노트북에서 내가 고른 폴더의 파일(20MB 이하: 글·코드·워드·한글 등)이 저장될 때마다 그 버전을 이 폰 안에 보관해요. 노트북 앱도 자기 앱 데이터 폴더에 버전을 따로 쌓아 두어서, 폰이 꺼져 있던 동안 생긴 중간 버전도 연결되면 모두 받아 와요. 아래 시간순 기록에서 골라 노트북의 '복원본' 폴더에 새 파일로 되살릴 수 있고, 원래 파일은 덮어쓰지 않아요. 같은 Wi-Fi로 직접 연결됐을 때만 돼요.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "20MB를 넘는 파일은 보관하지 않아요. 큰 파일이 전송 중 끊기면 이어받지 않고 처음부터 다시 받아요. 노트북 앱이 꺼져 있던 동안 바뀐 버전은 보관되지 않아요. 노트북 쪽 보관소는 암호화(AES-256-GCM)해 저장하고, 이 폰에 쌓는 보관본은 이 앱 전용 저장 공간에 있어요(별도 암호화는 하지 않아요). 노트북 앱에서 폴더를 고르고 스위치를 켜야 해요.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("이 폰에 버전 보관하기", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = { on = it; VaultClient.setEnabled(ctx, it) })
            }
            val state = when {
                !on -> "꺼져 있어요. 켜면 노트북이 알려 주는 새 버전을 보관해요."
                capable.isEmpty() -> "같은 Wi-Fi로 직접 연결된 노트북이 없거나, 노트북 앱이 안전 금고를 지원하지 않아요."
                st == null -> "노트북 상태를 확인하는 중이에요…"
                !st.enabled -> "노트북 앱 [${app.linkbridge.ui.LaptopLabels.TAB_TOOLS}] 탭의 [${app.linkbridge.ui.LaptopLabels.VAULT}] 스위치를 켜 주세요."
                !st.ready -> "노트북 앱에서 지킬 폴더를 먼저 골라 주세요."
                else -> "연결됨 · 노트북 폴더 '${st.folder}' · 지켜보는 파일 ${st.tracked}개 · 이번에 받은 버전 ${VaultClient.received}개" + if (st.store) " · 노트북에도 보관 중" else " · 노트북 보관소를 쓰지 않아요(최신 한 개만 받아요)"
            }
            Text(state, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { VaultClient.requestStatusAll(ctx, resync = true); message = "노트북에 다시 확인을 요청했어요." },
                    enabled = on && capable.isNotEmpty(), modifier = Modifier.defaultMinSize(minHeight = 48.dp),
                ) { Text("지금 다시 확인") }
                OutlinedButton(onClick = { confirmClear = true }, enabled = all.isNotEmpty(), modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("보관본 모두 지우기") }
            }
            if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodyMedium)

            Text("시간순 기록 (${all.size}개 · ${fmtSize(store.totalBytes())})", style = MaterialTheme.typography.titleSmall)
            if (all.isEmpty()) {
                Text("아직 보관된 버전이 없어요.", style = MaterialTheme.typography.bodyMedium)
            } else {
                val files = store.files()
                Text("파일 고르기", style = MaterialTheme.typography.bodySmall)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (f in files.take(if (showAll) 60 else 8)) {
                        val n = store.versionsOf(f).size
                        if (f == selected) Button(onClick = { selected = null; preview = null }, modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)) { Text("$f  ·  ${n}개 버전") }
                        else OutlinedButton(onClick = { selected = f; preview = null }, modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)) { Text("$f  ·  ${n}개 버전") }
                    }
                    if (files.size > 8) TextButton(modifier = Modifier.minTouch(), onClick = { showAll = !showAll }) { Text(if (showAll) "접기" else "파일 ${files.size}개 모두 보기") }
                }
                val sel = selected
                val versions = if (sel != null) store.versionsOf(sel) else all.take(15)
                Text(if (sel != null) "'$sel'의 버전 (최신순)" else "최근 저장 기록 (파일을 고르면 그 파일만 보여요)", style = MaterialTheme.typography.bodySmall)
                versions.forEachIndexed { i, v ->
                    VersionRow(
                        v, label = (if (sel == null) v.rel + "\n" else "") + fmtTime(if (v.mtimeMs > 0) v.mtimeMs else v.receivedMs) + " · " + fmtSize(v.size) + if (v.pinned) " · [고정]" else "",
                        prev = versions.getOrNull(i + 1)?.takeIf { it.rel == v.rel } ?: store.versionsOf(v.rel).let { l -> l.getOrNull(l.indexOfFirst { it.id == v.id } + 1) },
                        store = store, showPreview = preview == v.id,
                        onPreview = { preview = if (preview == v.id) null else v.id },
                        onRestore = { confirmRestore = v },
                        onPin = {
                            if (!store.setPinned(v.id, !v.pinned)) message = "고정은 ${VaultStore.MAX_PINNED}개까지예요."
                            else capable.firstOrNull()?.let { d -> store.all().firstOrNull { it.id == v.id }?.let { nv -> VaultClient.sendPin(d.deviceId, nv) } }
                            tick++
                        },
                        onDelete = { store.delete(v.id); if (preview == v.id) preview = null; tick++ },
                    )
                }
            }
            Text("한 파일에 최대 ${VaultStore.MAX_PER_FILE}개, 전체 ${VaultStore.MAX_VERSIONS}개·${VaultStore.MAX_BYTES / 1024 / 1024}MB까지 보관하고 오래된 것부터 지워요([고정]한 버전은 남겨요).", style = MaterialTheme.typography.bodySmall)
        }
    }

    confirmRestore?.let { v ->
        AlertDialog(
            onDismissRequest = { confirmRestore = null },
            title = { Text("이 버전으로 복원할까요?") },
            text = { Text("'${v.rel.substringAfterLast('/')}'의 ${fmtTime(if (v.mtimeMs > 0) v.mtimeMs else v.receivedMs)} 버전을 노트북 지정 폴더 안 '복원본' 폴더에 새 파일로 저장해요. 지금 쓰는 파일은 바뀌지 않아요.") },
            confirmButton = {
                TextButton(modifier = Modifier.minTouch(), onClick = {
                    confirmRestore = null
                    val dev = capable.firstOrNull()
                    if (dev == null) message = VaultMessages.restoreText(VaultMessages.RestoreResult("", "no_link", null, null))
                    else { message = "복원을 요청했어요…"; VaultClient.restore(ctx, dev.deviceId, v) { r -> message = VaultMessages.restoreText(r) } }
                }) { Text("복원") }
            },
            dismissButton = { TextButton(modifier = Modifier.minTouch(), onClick = { confirmRestore = null }) { Text("취소") } },
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("보관본을 모두 지울까요?") },
            text = { Text("이 폰에 보관한 모든 버전(고정한 것 포함)이 지워져요. 노트북의 파일은 그대로예요.") },
            confirmButton = { TextButton(modifier = Modifier.minTouch(), onClick = { store.clear(); selected = null; preview = null; confirmClear = false; tick++ }) { Text("모두 지우기") } },
            dismissButton = { TextButton(modifier = Modifier.minTouch(), onClick = { confirmClear = false }) { Text("취소") } },
        )
    }
}

@Composable
private fun VersionRow(
    v: VaultStore.Version, label: String, prev: VaultStore.Version?, store: VaultStore, showPreview: Boolean,
    onPreview: () -> Unit, onRestore: () -> Unit, onPin: () -> Unit, onDelete: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onPreview, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text(if (showPreview) "접기" else "미리보기") }
            TextButton(onClick = onRestore, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("복원") }
            TextButton(onClick = onPin, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text(if (v.pinned) "고정 해제" else "고정") }
            TextButton(onClick = onDelete, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("삭제") }
        }
        if (showPreview) {
            val bytes = store.read(v.sha)
            val text = bytes?.let { (Preflight.readText(v.rel, it) as? Preflight.Readable.Text)?.text }
            val body = when {
                bytes == null -> "보관된 내용을 읽지 못했어요(손상됐을 수 있어요)."
                text == null -> "글로 볼 수 없는 형식이에요(${fmtSize(v.size)}). 복원하면 새 파일로 받을 수 있어요."
                else -> {
                    val diff = prev?.let { p -> store.read(p.sha)?.let { pb -> (Preflight.readText(p.rel, pb) as? Preflight.Readable.Text)?.text } }
                        ?.let { VaultStore.diffSummary(it, text) }
                    (if (diff != null) "바로 이전 버전과 비교: ${diff.first}줄 추가, ${diff.second}줄 삭제\n\n" else "") + text.lines().take(25).joinToString("\n") + if (text.lines().size > 25) "\n…" else ""
                }
            }
            Text(body, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(8.dp))
        }
    }
}
