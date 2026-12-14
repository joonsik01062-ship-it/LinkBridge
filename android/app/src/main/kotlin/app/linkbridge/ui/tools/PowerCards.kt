package app.linkbridge.ui.tools

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.PowerRules
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.ToolsBHub
import app.linkbridge.link.ToolsBPrefs
import app.linkbridge.ui.minTouch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ㊸ 조건 예약: 노트북 배터리 %·충전선 연결 같은 측정 가능한 조건이 맞는 순간 폰에 알림(조건마다 한 번). */
@Composable
fun PowerCard() {
    val ctx = LocalContext.current
    ToolsBCard(
        "조건 예약",
        "예: '노트북 배터리가 80% 이상이 되면 알려 줘'. 노트북과 연결돼 있는 동안 노트북이 배터리 상태를 폰에 알려 주고, 조건이 맞는 순간 폰에 알림이 떠요. 앱을 켜 두는 설정(상시 연결)이 필요해요.",
        directTarget(), ToolsBMessages.F_POWER,
    ) { t ->
        t ?: return@ToolsBCard
        LaunchedEffect(t.id) { ToolsBHub.powerGet(t.id) }
        val p = ToolsBHub.power
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (p == null) "노트북 배터리 상태를 아직 못 받았어요."
                else (if (p.percent != null) "노트북 배터리 ${p.percent}%" else "배터리 없음") + " · " + (if (p.ac == true) "충전선 연결됨" else if (p.ac == false) "충전선 없음" else "전원 상태 모름"),
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { ToolsBHub.powerGet(t.id) }, modifier = Modifier.minTouch(), enabled = "power" !in ToolsBHub.busy) { Text("새로고침") }
        }
        StatusLine("power")
        val rules = ToolsBHub.rules
        if (rules.isEmpty()) Text("예약한 조건이 없어요. 아래에서 추가해 보세요.", style = MaterialTheme.typography.bodySmall)
        rules.forEach { r ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = r.enabled, onCheckedChange = { on -> ToolsBHub.saveRules(rules.map { if (it.id == r.id) it.copy(enabled = on) else it }) })
                Text(r.label() + " 알림", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { ToolsBHub.saveRules(rules.filterNot { it.id == r.id }) }, modifier = Modifier.minTouch()) { Text("삭제") }
            }
        }
        if (rules.size < PowerRules.MAX_RULES) {
            var kind by remember { mutableStateOf(PowerRules.Kind.PERCENT_AT_LEAST) }
            var value by remember { mutableStateOf(80f) }
            HorizontalDivider()
            Text("조건 추가", style = MaterialTheme.typography.titleSmall)
            val labels = listOf(
                PowerRules.Kind.PERCENT_AT_LEAST to "% 이상이 되면", PowerRules.Kind.PERCENT_AT_MOST to "% 이하가 되면",
                PowerRules.Kind.PLUGGED to "충전선을 꽂으면", PowerRules.Kind.UNPLUGGED to "충전선이 빠지면",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                labels.take(2).forEach { (k, l) -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(l) }) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                labels.drop(2).forEach { (k, l) -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(l) }) }
            }
            val pct = kind == PowerRules.Kind.PERCENT_AT_LEAST || kind == PowerRules.Kind.PERCENT_AT_MOST
            if (pct) {
                Text("배터리 ${value.toInt()}%", style = MaterialTheme.typography.bodyMedium)
                Slider(value = value, onValueChange = { value = (it / 5).toInt() * 5f }, valueRange = 5f..100f, steps = 18)
            }
            val newRule = PowerRules.Rule("r" + System.currentTimeMillis(), kind, if (pct) value.toInt().coerceIn(5, 100) else 0)
            Button(onClick = { ToolsBHub.saveRules(rules + newRule) }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("이 조건으로 예약: " + newRule.label()) }
        }
        var tested by remember { mutableStateOf<Boolean?>(null) }
        OutlinedButton(onClick = { tested = ToolsBHub.testNotification(ctx) }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("시험 알림 보내 보기") }
        if (tested == false) Text("알림을 띄울 수 없어요. 폰 설정에서 LinkBridge 알림을 허용해 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        Text("조건이 이미 맞는 상태에서 예약하면 알리지 않고, 한 번 내려갔다가 다시 맞는 순간에 알려요. 노트북 연결이 끊겨 있으면 조건을 확인하지 못해요.", style = MaterialTheme.typography.bodySmall)
        Text(PERMISSION_HINT, style = MaterialTheme.typography.bodySmall)
    }
}

private fun copyText(ctx: Context, text: String) {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("노트북에서 구한 글", text)
    if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    cm.setPrimaryClip(clip)
}

/** ⑨ 배터리 구조대: 노트북 배터리가 5% 아래면 클립보드 글과 열린 브라우저 주소를 이 폰에만 저장한다(중계 안 씀). */
@Composable
fun RescueCard() {
    val ctx = LocalContext.current
    val t = directTarget()
    ToolsBCard(
        "배터리 구조대",
        "노트북 배터리가 5% 아래로 떨어지면 노트북에 복사해 둔 글과 열린 브라우저 주소를 이 폰에 저장해요. 폰에만 저장하고 인터넷 중계로는 보내지 않아요. 복사한 비밀번호가 들어 있을 수 있으니 필요 없으면 지우세요.",
        t, null,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = ToolsBHub.rescueOn, onCheckedChange = { ToolsBHub.saveRescueOn(it) })
            Text(if (ToolsBHub.rescueOn) "켜짐" else "꺼짐", style = MaterialTheme.typography.bodyMedium)
        }
        val feats = t?.features.orEmpty()
        if (ToolsBHub.rescueOn) {
            when {
                t == null -> Text("지금은 연결된 노트북이 없어요. 연결되면 자동으로 신청해요.", style = MaterialTheme.typography.bodySmall)
                ToolsBMessages.F_POWER !in feats -> Text("연결된 노트북 앱이 이 기능을 지원하지 않아요(Windows 노트북만 돼요).", style = MaterialTheme.typography.bodySmall)
                ToolsBHub.power?.rescueAllowed == false -> Text("노트북에서 '배터리 구조대' 허용이 꺼져 있어요. $PERMISSION_HINT", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                ToolsBHub.power?.battery == false -> Text("이 노트북에는 배터리가 없는 것 같아요.", style = MaterialTheme.typography.bodySmall)
                else -> Text("노트북에 신청했어요. 배터리 5% 아래에서 한 번 저장돼요.", style = MaterialTheme.typography.bodySmall)
            }
        }
        val list = remember(ToolsBHub.rescueVersion) { ToolsBPrefs.rescueList(ctx) }
        var open by remember { mutableStateOf<ToolsBMessages.Rescue?>(null) }
        Text("저장된 것 ${list.size}개 (최근 ${ToolsBPrefs.MAX_RESCUE}개까지)", style = MaterialTheme.typography.titleSmall)
        list.forEach { r ->
            val whenText = SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date(r.atMs))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text("$whenText · 배터리 ${r.percent ?: "?"}% · 글 ${if (r.clipboard.isNullOrBlank()) "없음" else "있음"} · 주소 ${r.tabs.size}개", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { open = r }, modifier = Modifier.minTouch()) { Text("보기") }
            }
        }
        open?.let { r ->
            AlertDialog(
                onDismissRequest = { open = null },
                title = { Text("저장된 내용") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("복사해 둔 글", style = MaterialTheme.typography.titleSmall)
                                Text(r.clipboard?.takeIf { it.isNotBlank() } ?: "(없음)", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (!r.clipboard.isNullOrBlank()) OutlinedButton(onClick = { copyText(ctx, r.clipboard!!) }, modifier = Modifier.minTouch()) { Text("글 복사") }
                        Text("열려 있던 탭", style = MaterialTheme.typography.titleSmall)
                        if (r.tabs.isEmpty()) Text(if (r.windows.isEmpty()) "(없음 · 브라우저 확장이 연결돼 있지 않으면 주소를 못 가져와요)" else "주소를 못 가져왔어요. 브라우저 창 제목만 있어요.", style = MaterialTheme.typography.bodySmall)
                        r.tabs.forEach { (title, url) ->
                            Column {
                                Text(title.ifBlank { url }, style = MaterialTheme.typography.bodyMedium)
                                Text(url, style = MaterialTheme.typography.bodySmall)
                                TextButton(
                                    onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$url")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                                    modifier = Modifier.minTouch(),
                                ) { Text("폰에서 열기") }
                            }
                        }
                        if (r.windows.isNotEmpty()) {
                            Text("열려 있던 브라우저 창 제목", style = MaterialTheme.typography.titleSmall)
                            r.windows.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { open = null }) { Text("닫기") } },
                dismissButton = { TextButton(onClick = { ToolsBPrefs.deleteRescue(ctx, r.id); ToolsBHub.rescueChanged(); open = null }) { Text("지우기") } },
            )
        }
    }
}
