package app.linkbridge.ui.tools

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.ToolsBHub
import app.linkbridge.link.ToolsBPrefs
import app.linkbridge.ui.minTouch
import kotlinx.coroutines.delay

/** ⑪ 노트북 지킴이: 켜 두면 노트북의 마우스 움직임·충전선 빠짐을 감지해 폰에 경보를 보내고 잠근다. 해제는 폰에서. */
@Composable
fun GuardCard() {
    val ctx = LocalContext.current
    ToolsBCard(
        "노트북 지킴이",
        "자리를 비울 때 켜 두세요. 노트북의 마우스가 움직이거나 충전선이 빠지면 폰에 경보가 오고, 3초 안에 [잠금 취소]를 누르지 않으면 노트북이 잠겨요. 도난 자체를 막지는 못해요.",
        directTarget(ToolsBMessages.F_GUARD), ToolsBMessages.F_GUARD,
    ) { t ->
        t ?: return@ToolsBCard
        var opts by remember { mutableStateOf(ToolsBPrefs.guardOpts(ctx)) }
        val g = ToolsBHub.guard
        LaunchedEffect(t.id) { ToolsBHub.guardCmd(t.id, "status") }
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(g?.alarm) { while (g?.alarm != null) { now = SystemClock.elapsedRealtime(); delay(200) } }
        val armed = g?.armed == true
        if (!armed) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = opts.mouse, onCheckedChange = { opts = opts.copy(mouse = it) })
                Text("마우스가 움직이면 알리기", style = MaterialTheme.typography.bodyMedium)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = opts.power, onCheckedChange = { opts = opts.copy(power = it) })
                Text("충전선이 빠지면 알리기 (켤 때 충전 중이어야 해요)", style = MaterialTheme.typography.bodyMedium)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = opts.lock, onCheckedChange = { opts = opts.copy(lock = it) })
                Text("3초 뒤 노트북 잠그기", style = MaterialTheme.typography.bodyMedium)
            }
            if (opts.mouse) {
                Text("마우스 민감도", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "둔하게", 2 to "보통", 3 to "예민하게").forEach { (v, label) ->
                        FilterChip(selected = opts.sens == v, onClick = { opts = opts.copy(sens = v) }, label = { Text(label) })
                    }
                }
            }
            Text("켠 뒤 2초 동안은 노트북에서 손을 떼 주세요. 폰으로 노트북 마우스를 쓰는 중에는 켜지 마세요(경보가 울려요).", style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = { ToolsBHub.guardArm(t.id, opts) },
                enabled = (opts.mouse || opts.power) && "guard" !in ToolsBHub.busy,
                modifier = Modifier.fillMaxWidth().minTouch(),
            ) { Text("노트북 지킴이 켜기") }
        } else {
            Text("노트북 지킴이가 켜져 있어요. 켠 뒤 지금까지 경보 ${g?.alarms ?: 0}번.", style = MaterialTheme.typography.bodyMedium)
            if (g?.power == true && g.powerWatch.not()) Text("충전선이 꽂혀 있지 않은 채로 켜서 충전선 감지는 꺼져 있어요.", style = MaterialTheme.typography.bodySmall)
            val al = g?.alarm
            if (al != null) {
                Text(ToolsBMessages.alarmText(al.kind), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
                val left = al.lockInMs?.let { (it - (now - ToolsBHub.guardAt)).coerceAtLeast(0) }
                when {
                    al.locked -> Text("노트북을 잠갔어요.", style = MaterialTheme.typography.bodyMedium)
                    left != null && left > 0 -> {
                        Text("${(left + 999) / 1000}초 뒤 잠겨요.", style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = { ToolsBHub.guardCmd(t.id, "cancel") }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("잠금 취소") }
                    }
                    left == null -> Text("잠금은 꺼 두었어요(경보만 와요).", style = MaterialTheme.typography.bodyMedium)
                    else -> {}
                }
            }
            OutlinedButton(onClick = { ToolsBHub.guardCmd(t.id, "disarm") }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp).minTouch()) { Text("노트북 지킴이 끄기") }
        }
        StatusLine("guard")
        Text(PERMISSION_HINT, style = MaterialTheme.typography.bodySmall)
    }
}
