@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.linkbridge.core.CmdMessages
import app.linkbridge.link.CmdClient
import app.linkbridge.ui.minTouch

/**
 * 글과 명령 실행 카드(규격 2.21). 노트북이 `cmd`를 알릴 때만 쓸 수 있다.
 * 자유 명령 방식: 한 줄 입력 -> [실행] -> 노트북(또는 폰 지문)에서 승인 -> 결과. 안전형: 노트북에 등록된 동작과 내장 동작(주소 열기·잠금·소리)만.
 */
@Composable
fun CmdCard() {
    ToolsBCard(
        "글과 명령",
        "폰에서 친 명령을 같은 Wi-Fi의 노트북이 대신 실행해요. 노트북 앱에서 '폰이 보낸 명령 실행'을 켜야 하고(처음에는 꺼져 있어요), 자유 명령은 매번 노트북 확인 창이나 폰 지문으로 승인해야 해요.",
        directTarget(CmdMessages.FEATURE), CmdMessages.FEATURE,
    ) { t ->
        t ?: return@ToolsBCard
        var text by rememberSaveable { mutableStateOf("") }
        var url by rememberSaveable { mutableStateOf("") }
        LaunchedEffect(t.id) { CmdClient.refreshList(t.id) }
        val info = CmdClient.info
        val run = CmdClient.run
        val busy = CmdClient.busy
        val safeOnly = info?.mode == "safe"

        if (info == null) {
            Text(CmdClient.listError ?: "노트북의 설정을 확인하는 중…", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = { CmdClient.refreshList(t.id) }, modifier = Modifier.minTouch()) { Text("다시 확인") }
        } else {
            Text(
                if (safeOnly) "노트북 방식: 안전형(등록한 동작과 내장 동작만)" else "노트북 방식: 자유 명령 + 승인",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        if (!safeOnly) {
            OutlinedTextField(
                value = text, onValueChange = { text = it.replace("\n", " ").take(CmdMessages.MAX_CHARS) },
                label = { Text("명령 한 줄") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, keyboardType = KeyboardType.Text, imeAction = ImeAction.Send, autoCorrectEnabled = false),
                supportingText = { Text("${text.length}/${CmdMessages.MAX_CHARS}") },
            )
            Button(
                onClick = { CmdClient.runCommand(t.id, text) },
                enabled = !busy && text.isNotBlank(),
                modifier = Modifier.fillMaxWidth().minTouch(),
            ) { Text("노트북에서 실행") }
        }

        // 진행·결과
        if (run != null) {
            val head = when (run.phase) {
                CmdClient.Phase.SENDING -> "보내는 중…"
                CmdClient.Phase.WAITING -> "승인을 기다리는 중… " + run.message
                CmdClient.Phase.RUNNING -> run.message
                CmdClient.Phase.DONE -> CmdMessages.resultHead(run.exit, run.timedOut, run.launched)
                CmdClient.Phase.ERROR -> run.message
            }
            Text(run.label.take(120), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            Text(head, style = MaterialTheme.typography.bodyMedium, color = if (run.phase == CmdClient.Phase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            // 왜 실패했는지(종료 코드·시간 초과·찾지 못함 등)를 쉬운 말로.
            if (run.phase == CmdClient.Phase.DONE && !run.hint.isNullOrBlank()) {
                val bad = !run.launched && run.exit != 0
                Text(run.hint, style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            }
            if (run.phase == CmdClient.Phase.DONE) {
                SelectionContainer {
                    Text(
                        run.out.ifEmpty { "(출력 없음)" } + if (run.truncated) "\n… 앞부분 8 KiB만 보여요" else "",
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                    )
                }
            }
            if (busy) OutlinedButton(onClick = { CmdClient.cancel() }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("취소·멈추기") }
            else TextButton(onClick = { CmdClient.dismiss() }, modifier = Modifier.minTouch()) { Text("결과 닫기") }
        }

        // 빠른 실행: 노트북이 정해 둔 고정 동작(프로그램 열기·사이트·IP 보기). 쳐서 보낼 필요 없이 눌러서 쓴다. 승인은 묻지 않는다.
        val quick = info?.quick.orEmpty()
        if (quick.isNotEmpty()) {
            Text("빠른 실행 (눌러서 바로)", style = MaterialTheme.typography.titleSmall)
            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                quick.forEach { q ->
                    OutlinedButton(onClick = { CmdClient.safeAction(t.id, "quick", q.id, q.name) }, enabled = !busy, modifier = Modifier.minTouch()) { Text(q.name) }
                }
            }
        }

        // 안전한 동작(두 방식 모두)
        Text("빠른 동작", style = MaterialTheme.typography.titleSmall)
        FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { CmdClient.safeAction(t.id, "lock", "", "노트북 잠그기") }, enabled = !busy, modifier = Modifier.minTouch()) { Text("잠금") }
            OutlinedButton(onClick = { CmdClient.safeAction(t.id, "volume_down", "", "소리 줄이기") }, enabled = !busy, modifier = Modifier.minTouch()) { Text("소리 -") }
            OutlinedButton(onClick = { CmdClient.safeAction(t.id, "volume_up", "", "소리 키우기") }, enabled = !busy, modifier = Modifier.minTouch()) { Text("소리 +") }
            OutlinedButton(onClick = { CmdClient.safeAction(t.id, "volume_mute", "", "음소거 바꾸기") }, enabled = !busy, modifier = Modifier.minTouch()) { Text("음소거") }
        }
        OutlinedTextField(
            value = url, onValueChange = { url = it.trim().take(CmdMessages.MAX_CHARS) }, label = { Text("노트북에서 열 주소(https://…)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
        )
        OutlinedButton(
            onClick = { CmdClient.safeAction(t.id, "open_url", url, "주소 열기: " + url.take(60)) },
            enabled = !busy && url.startsWith("http", ignoreCase = true), modifier = Modifier.fillMaxWidth().minTouch(),
        ) { Text("노트북에서 주소 열기") }

        // 등록한 동작
        val regs = info?.registered.orEmpty()
        Text("노트북에 등록된 동작", style = MaterialTheme.typography.titleSmall)
        if (regs.isEmpty()) Text("등록된 동작이 없어요. 노트북 앱에서 등록하면 여기에 나타나요.", style = MaterialTheme.typography.bodySmall)
        regs.forEach { r ->
            Button(onClick = { CmdClient.safeAction(t.id, "registered", r.id, r.name) }, enabled = !busy, modifier = Modifier.fillMaxWidth().minTouch()) { Text(r.name) }
        }

        // 기록
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Switch(checked = CmdClient.historyOff, onCheckedChange = { CmdClient.changeHistoryOff(it) })
            Spacer(Modifier.width(8.dp))
            Text("기록 안 남기기 (켜면 최근 명령을 이 폰에 저장하지 않아요. 꺼 두면 명령 글만 최대 20개 저장하고, 출력은 저장하지 않아요)", style = MaterialTheme.typography.bodySmall)
        }
        if (CmdClient.history.isNotEmpty()) {
            Text("최근 명령 (이 폰에만 저장, 최대 20개)", style = MaterialTheme.typography.titleSmall)
            CmdClient.history.forEach { h ->
                TextButton(onClick = { if (!safeOnly) text = h.text }, modifier = Modifier.fillMaxWidth().padding(0.dp)) {
                    Text("${h.text.take(60)}  →  ${h.result}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
            OutlinedButton(onClick = { CmdClient.clearHistory() }, modifier = Modifier.minTouch()) { Text("기록 지우기") }
        }
        Text("노트북이 이 기능을 끄면 요청이 거절돼요. 인터넷 중계로는 보내지 않아요. 출력은 앞 8 KiB만 오고 폰에 저장하지 않아요.", style = MaterialTheme.typography.bodySmall)
    }
}
