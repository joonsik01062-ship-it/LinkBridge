package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.minTouch

/** ⑲ 끝나면 불러 주기: 고른 프로그램이 끝나거나 다운로드 폴더에 새 파일이 완성되면 폰에 알림. */
@Composable
fun WatchCard() {
    ToolsBCard(
        "끝나면 불러 주기",
        "오래 걸리는 프로그램(빌드·변환 등)이 끝나거나, 다운로드 폴더에 새 파일이 다 받아지면 폰에 알려 드려요. 걸린 시간은 지정한 때부터 잰 시간이고, 오류로 끝났는지는 알 수 없어요.",
        directTarget(ToolsBMessages.F_WATCH), ToolsBMessages.F_WATCH,
    ) { t ->
        t ?: return@ToolsBCard
        LaunchedEffect(t.id) { ToolsBHub.watchRequest(t.id) { ToolsBMessages.watchStatus(it) } }
        val w = ToolsBHub.watch
        val watches = w?.watches.orEmpty()
        if (watches.isNotEmpty()) {
            Text("지켜보는 중", style = MaterialTheme.typography.titleSmall)
            watches.forEach { item ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        (if (item.kind == "downloads") "다운로드 폴더 새 파일" else item.name) + " · ${ToolsBHub.durText(item.secs)} 전부터",
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = { ToolsBHub.watchRequest(t.id) { ToolsBMessages.watchRemove(it, item.id) } }, modifier = Modifier.minTouch()) { Text("그만") }
                }
            }
        }
        val hasDl = watches.any { it.kind == "downloads" }
        Button(
            onClick = { ToolsBHub.watchRequest(t.id) { ToolsBMessages.watchAddDownloads(it) } },
            enabled = !hasDl && "watch" !in ToolsBHub.busy,
            modifier = Modifier.fillMaxWidth().minTouch(),
        ) { Text(if (hasDl) "다운로드 폴더를 지켜보는 중" else "다운로드 폴더에 새 파일이 완성되면 알리기") }
        OutlinedButton(
            onClick = { ToolsBHub.watchRequest(t.id) { ToolsBMessages.watchList(it) } },
            enabled = "watch" !in ToolsBHub.busy,
            modifier = Modifier.fillMaxWidth().minTouch(),
        ) { Text("실행 중인 프로그램 불러오기 (끝나면 알리기)") }
        val procs = ToolsBHub.watchProcs
        if (procs != null) {
            if (procs.isEmpty()) Text("지정할 수 있는 프로그램이 없어요.", style = MaterialTheme.typography.bodySmall)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                procs.forEach { p ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(
                            p.name + (if (p.count > 1) " ×${p.count}" else "") + " · 메모리 ${p.memMb}MB",
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = { ToolsBHub.watchRequest(t.id) { ToolsBMessages.watchAddProc(it, p.name) } },
                            enabled = watches.none { it.name.equals(p.name, ignoreCase = true) },
                            modifier = Modifier.minTouch(),
                        ) { Text("끝나면 알려 줘") }
                    }
                }
            }
        }
        StatusLine("watch")
        Text(PERMISSION_HINT + " (프로그램 감시는 Windows만, 다운로드 감시는 어디서나 돼요.)", style = MaterialTheme.typography.bodySmall)
    }
}
