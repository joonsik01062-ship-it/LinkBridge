@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.MsgType
import app.linkbridge.core.VaultAdmin
import app.linkbridge.core.VaultMessages
import app.linkbridge.link.FinClient
import app.linkbridge.link.VaultClient
import java.util.concurrent.Executors

private val adminIo = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-vault-admin").apply { isDaemon = true } }
private val adminMain = Handler(Looper.getMainLooper())

private fun adminCall(dev: String, body: (String) -> ByteArray?, timeout: Long = 15_000L, done: (ByteArray?) -> Unit) {
    val req = VaultMessages.newReq()
    val b = body(req)
    if (b == null) { adminMain.post { done(null) }; return }
    adminIo.execute { val r = FinClient.callBlocking(dev, MsgType.VAULT_ADMIN, req, b, timeout); adminMain.post { done(r) } }
}

/**
 * 안전 금고 관리: 노트북에 보관된 버전의 현황(암호화 여부·보관 한도 숫자·catch-up 표시), 버전 하나/파일/폴더 지우기(폰의 보관본도 같이 지워 맞춰요),
 * 무결성 검사, 노트북에서 복원. 노트북 앱의 안전 금고가 켜져 있어야 하고 삭제는 노트북 승인 설정을 따라요.
 */
@Composable
fun VaultAdminCard() {
    val ctx = LocalContext.current
    val dev = VaultClient.capableDevices().firstOrNull { FinClient.supports(it.deviceId, VaultAdmin.FEATURE) }
    var ov by remember { mutableStateOf<VaultAdmin.Overview?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    var vers by remember { mutableStateOf<List<VaultAdmin.VersionRow>>(emptyList()) }
    var confirm by remember { mutableStateOf<Pair<String, (() -> Unit)?>?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        val d = dev ?: return
        busy = true
        adminCall(d.deviceId, { VaultAdmin.list(it) }) { r ->
            busy = false
            val parsed = r?.let(VaultAdmin::parseOverview)
            if (parsed != null) { ov = parsed } else msg = r?.let { VaultAdmin.parseResult(it) }?.let(VaultAdmin::easy) ?: "노트북이 답하지 않아요."
        }
    }
    fun openFile(rel: String) {
        val d = dev ?: return
        open = rel
        vers = emptyList()
        adminCall(d.deviceId, { VaultAdmin.versions(it, rel) }) { r ->
            val rows = r?.let(VaultAdmin::parseVersions)
            vers = rows ?: emptyList()
            if (rows == null) msg = r?.let(VaultAdmin::parseResult)?.let(VaultAdmin::easy) ?: "노트북이 답하지 않아 버전 목록을 못 받았어요."
        }
    }
    /** 노트북에서 지운 뒤 폰의 같은 버전도 지운다. */
    fun localDelete(rel: String?, sha: String?, folder: Boolean) {
        val st = VaultClient.store(ctx)
        st.all().filter { v -> if (sha != null) v.rel == rel && v.sha == sha else if (folder) v.rel.startsWith(rel + "/") else v.rel == rel }.filter { !it.pinned }.forEach { st.delete(it.id) }
    }
    fun del(body: (String) -> ByteArray?, after: () -> Unit) {
        val d = dev ?: return
        busy = true; msg = "노트북에 지우기를 요청했어요(승인이 필요할 수 있어요)…"
        adminCall(d.deviceId, body, 45_000L) { r ->
            busy = false
            val res = r?.let(VaultAdmin::parseResult)
            msg = res?.let(VaultAdmin::easy) ?: "노트북이 답하지 않아요."
            if (res?.status == "ok") { after(); refresh(); open?.let { openFile(it) } }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("금고 관리(노트북 보관본)", style = MaterialTheme.typography.titleMedium)
            Text("노트북에는 앱이 켜져 있는 동안 본 모든 저장본이 암호화돼 남아요. 앱이 꺼져 있던 동안의 중간 저장본은 만들 수 없어요(그 순간 아무도 파일을 보고 있지 않았으니까요). 대신 앱을 켜면 꺼진 사이에 바뀐 파일을 수정 시각으로 알아채 '꺼진 동안 바뀐 것'으로 표시해 한 번 보관해요.", style = MaterialTheme.typography.bodyMedium)
            if (dev == null) Text("노트북 앱이 금고 관리를 지원하는지(같은 Wi-Fi 직접 연결)가 확인되지 않았어요.", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = ::refresh, enabled = dev != null && !busy) { Text("보관 현황 보기") }
                OutlinedButton(onClick = {
                    val d = dev ?: return@OutlinedButton
                    busy = true; msg = "검사 중이에요(큰 파일이 있으면 오래 걸려요)…"
                    adminCall(d.deviceId, { VaultAdmin.verify(it) }, 600_000L) { r -> busy = false; msg = r?.let(VaultAdmin::parseResult)?.let(VaultAdmin::easy) ?: "노트북이 답하지 않아요." }
                }, enabled = dev != null && !busy) { Text("무결성 검사") }
            }
            ov?.let { o ->
                for (l in VaultAdmin.retentionLines(o)) Text("· $l", style = MaterialTheme.typography.bodyMedium)
                if (o.catchup > 0) Text("꺼진 동안 바뀐 것으로 표시된 버전: ${o.catchup}개", style = MaterialTheme.typography.bodyMedium)
                for (f in o.files.take(40)) {
                    Text("${f.rel} — ${f.versions}개" + (if (f.pinned > 0) " (고정 ${f.pinned})" else "") + (if (f.catchup > 0) " · 꺼진 동안 바뀜 ${f.catchup}" else ""), style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { if (open == f.rel) open = null else openFile(f.rel) }) { Text(if (open == f.rel) "접기" else "버전 보기") }
                        TextButton(onClick = { confirm = "'${f.rel}'의 보관된 버전을 모두 지울까요? (고정한 버전은 남아요)" to { del({ VaultAdmin.deleteRel(it, f.rel, false) }) { localDelete(f.rel, null, false) } } }) { Text("파일 지우기") }
                        if (f.rel.contains('/')) {
                            val dir = f.rel.substringBeforeLast('/')
                            TextButton(onClick = { confirm = "'$dir' 폴더 안 모든 파일의 보관본을 지울까요? (고정한 버전은 남아요)" to { del({ VaultAdmin.deleteRel(it, dir, true) }) { localDelete(dir, null, true) } } }) { Text("폴더 지우기") }
                        }
                    }
                    if (open == f.rel) for (v in vers) {
                        Text("  ${v.size / 1024} KB · ${VaultAdmin.originText(v.origin)}" + (if (v.pinned) " · 고정" else ""), style = MaterialTheme.typography.bodySmall)
                        Row {
                            TextButton(onClick = { confirm = "이 버전 하나를 지울까요?" to { del({ VaultAdmin.deleteVersion(it, f.rel, v.sha, v.mtimeMs) }) { localDelete(f.rel, v.sha, false) } } }, enabled = !v.pinned) { Text("지우기") }
                            TextButton(onClick = { val d = dev ?: return@TextButton; VaultClient.restoreFromLaptop(d.deviceId, f.rel, v.sha, v.mtimeMs) { r -> msg = VaultMessages.restoreText(r) } }) { Text("노트북에서 복원") }
                        }
                    }
                }
            }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        }
    }
    confirm?.let { (text, act) ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("지울까요?") }, text = { Text(text + "\n지운 버전은 되돌릴 수 없어요.") },
            confirmButton = { TextButton(onClick = { confirm = null; act?.invoke() }) { Text("지우기") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("취소") } })
    }
}
