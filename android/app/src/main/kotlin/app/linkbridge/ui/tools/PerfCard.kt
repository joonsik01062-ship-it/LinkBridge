package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ProcExplain
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.minTouch

/** ㊳ 느린 노트북 진단: CPU·메모리를 많이 쓰는 프로그램을 보여 주고, 폰에서 확인한 뒤 닫는다(시스템 핵심 프로그램은 종료 불가). */
@Composable
fun PerfCard() {
    ToolsBCard(
        "느린 노트북 진단",
        "노트북이 느릴 때 CPU·메모리를 많이 쓰는 프로그램을 찾아 보여 드려요(약 1초 걸려요). 닫기·종료는 폰에서 한 번 더 확인한 뒤에만 해요. 이 목록은 프로그램 이름과 사용량만 보내요.",
        directTarget(ToolsBMessages.F_PERF), ToolsBMessages.F_PERF,
    ) { t ->
        t ?: return@ToolsBCard
        var ask by remember { mutableStateOf<Pair<ToolsBMessages.PerfProc, Boolean>?>(null) }
        var saved by remember { mutableStateOf(false) }
        Button(
            onClick = { ToolsBHub.perfList(t.id) },
            enabled = "perf" !in ToolsBHub.busy,
            modifier = Modifier.fillMaxWidth().minTouch(),
        ) { Text(if (ToolsBHub.perf == null) "진단 시작" else "다시 진단") }
        StatusLine("perf")
        val p = ToolsBHub.perf
        if (p != null) {
            val prev = ToolsBHub.perfPrevLoad
            Text(
                "지금 컴퓨터 부하 ${p.load}%" + (if (p.memTotalMb > 0) " · 프로그램이 쓰는 메모리 합 ${p.memTotalMb}MB" else "") +
                    (if (prev != null) " · 지난번 진단 ${prev}%" else ""),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(ProcExplain.advice(p.load, p.procs.firstOrNull { !it.protected }), style = MaterialTheme.typography.bodyMedium)
            // 종료 허용(킬 스위치) 상태는 켜져 있든 꺼져 있든 항상 보여 준다.
            Text(
                if (p.canKill) "프로그램 닫기·종료: 허용됨 (노트북 앱 [도구 허용]에서 언제든 끌 수 있어요)"
                else "프로그램 닫기·종료: 꺼짐 — 목록만 볼 수 있어요. 닫으려면 노트북 앱 [도구 허용]의 '진단 목록에서 폰이 프로그램 닫기·종료 허용'을 켜세요.",
                style = MaterialTheme.typography.bodySmall,
                color = if (p.canKill) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            p.procs.forEach { pr ->
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(pr.name + (if (pr.count > 1) " (${pr.count}개)" else ""), style = MaterialTheme.typography.titleSmall)
                    Text("CPU ${pr.cpu}% · 메모리 ${pr.memMb}MB", style = MaterialTheme.typography.bodyMedium)
                    Text(ProcExplain.explain(pr.name) ?: "이 프로그램이 컴퓨터 자원을 쓰고 있어요.", style = MaterialTheme.typography.bodySmall)
                    if (pr.protected) {
                        Text("시스템·LinkBridge 핵심이라 종료할 수 없어요.", style = MaterialTheme.typography.bodySmall)
                    } else if (p.canKill) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                            OutlinedButton(onClick = { saved = false; ask = pr to false }, modifier = Modifier.minTouch()) { Text("닫기 요청") }
                            OutlinedButton(onClick = { saved = false; ask = pr to true }, modifier = Modifier.minTouch()) { Text("강제 종료") }
                        }
                    }
                }
            }
            val offer = ToolsBHub.killOffer
            if (offer != null) {
                val pr = p.procs.firstOrNull { it.name.equals(offer, ignoreCase = true) }
                if (pr != null) Button(onClick = { saved = false; ask = pr to true }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("'$offer' 강제 종료하기") }
            }
        }
        Text(PERMISSION_HINT, style = MaterialTheme.typography.bodySmall)

        ask?.let { (pr, force) ->
            AlertDialog(
                onDismissRequest = { ask = null },
                title = { Text(if (force) "'${pr.name}' 강제 종료" else "'${pr.name}' 닫기") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            (if (force) "같은 이름의 프로그램 ${pr.count}개를 강제로 끝내요. 저장하지 않은 작업은 사라져요." else "같은 이름의 프로그램 ${pr.count}개의 창에 닫기를 요청해요. 저장 창이 뜨면 노트북에서 저장하세요.") +
                                "\n이 요청은 노트북 화면에도 표시돼요.",
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = saved, onCheckedChange = { saved = it })
                            Text("노트북에서 저장할 것을 모두 저장했어요")
                        }
                    }
                },
                confirmButton = {
                    TextButton(modifier = Modifier.minTouch(), enabled = saved, onClick = { ask = null; ToolsBHub.perfKill(t.id, pr.name, force) }) { Text(if (force) "강제 종료" else "닫기 요청") }
                },
                dismissButton = { TextButton(modifier = Modifier.minTouch(), onClick = { ask = null }) { Text("취소") } },
            )
        }
    }
}
