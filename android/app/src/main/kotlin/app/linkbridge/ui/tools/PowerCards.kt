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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.SchedMessages
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.ToolsBHub
import app.linkbridge.link.ToolsBPrefs
import app.linkbridge.ui.minTouch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ㊸ 조건 예약: 조건(배터리 %·충전선·CPU 사용률·시각)을 1~3개 AND/OR로 묶어 최대 8개 예약. 노트북이 재서 맞으면 폰에 알림(한 번만/매번). */
@Composable
fun PowerCard() {
    val ctx = LocalContext.current
    ToolsBCard(
        "조건 예약",
        "예: '배터리가 20% 이하이고 충전선이 빠지면 알려 줘', 'CPU가 90% 이상으로 5분 이어지면 알려 줘', '오늘 18:30이 되면 알려 줘'. 조건은 노트북이 직접 재므로 폰 연결이 끊겨 있는 동안 맞은 것도 연결되면 한 번에 알려 줘요(최대 ${SchedMessages.MISSED_MAX}개).",
        directTarget(ToolsBMessages.F_SCHED), ToolsBMessages.F_SCHED,
    ) { t ->
        t ?: return@ToolsBCard
        LaunchedEffect(t.id) {
            ToolsBHub.schedList(t.id)
            if (ToolsBMessages.F_POWER in t.features) ToolsBHub.powerGet(t.id)
        }
        val p = ToolsBHub.power
        if (ToolsBMessages.F_POWER in t.features) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (p == null) "노트북 배터리 상태를 아직 못 받았어요."
                    else (if (p.percent != null) "노트북 배터리 ${p.percent}%" else "배터리 없음") + " · " + (if (p.ac == true) "충전선 연결됨" else if (p.ac == false) "충전선 없음" else "전원 상태 모름"),
                    style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = { ToolsBHub.powerGet(t.id); ToolsBHub.schedList(t.id) }, modifier = Modifier.minTouch(), enabled = "power" !in ToolsBHub.busy) { Text("새로고침") }
            }
            StatusLine("power")
        }
        val st = ToolsBHub.sched
        StatusLine("sched")
        val rules = st?.rules.orEmpty()
        if (st == null) Text("예약 목록을 아직 못 받았어요. 노트북 앱의 '조건 예약' 허용이 켜져 있어야 해요.", style = MaterialTheme.typography.bodySmall)
        else if (rules.isEmpty()) Text("예약한 조건이 없어요. 아래에서 만들어 보세요.", style = MaterialTheme.typography.bodySmall)
        rules.forEach { r ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(r.label, style = MaterialTheme.typography.bodyMedium)
                    if (r.fired > 0) Text("지금까지 ${r.fired}번 알렸어요", style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = { ToolsBHub.schedRemove(t.id, r.id) }, modifier = Modifier.minTouch(), enabled = "sched" !in ToolsBHub.busy) { Text("삭제") }
            }
        }
        if (st != null && rules.size < st.max) SchedForm(t.id, st.caps)
        else if (st != null) Text("예약이 ${st.max}개로 가득 찼어요. 하나를 지우면 새로 만들 수 있어요.", style = MaterialTheme.typography.bodySmall)
        var tested by remember { mutableStateOf<Boolean?>(null) }
        OutlinedButton(onClick = { tested = ToolsBHub.testNotification(ctx) }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("시험 알림 보내 보기") }
        if (tested == false) Text("알림을 띄울 수 없어요. 폰 설정에서 LinkBridge 알림을 허용해 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        Text(
            "'한 번만'은 맞으면 알리고 예약이 지워져요. '매번'은 조건이 한 번 거짓이 됐다가 다시 맞을 때마다 알려요. 이미 맞는 상태에서 만들면 바로 알리지 않아요. 노트북 앱이 꺼져 있는 동안은 재지 못해요.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(PERMISSION_HINT, style = MaterialTheme.typography.bodySmall)
    }
}

private enum class CondKind(val label: String) {
    AT_LEAST("배터리 % 이상"), AT_MOST("배터리 % 이하"), PLUGGED("충전선 꽂음"), UNPLUGGED("충전선 빠짐"), CPU("CPU 사용률"), TIME("오늘 시각"),
}

@Composable
private fun SchedForm(device: String, caps: SchedMessages.Caps) {
    val kinds = CondKind.entries.filter {
        when (it) {
            CondKind.CPU -> caps.cpu
            CondKind.TIME -> caps.time
            else -> caps.power
        }
    }
    if (kinds.isEmpty()) {
        Text("이 노트북에서는 잴 수 있는 조건이 없어요.", style = MaterialTheme.typography.bodySmall)
        return
    }
    val draft = remember { mutableStateListOf<SchedMessages.Cond>() }
    var kind by remember { mutableStateOf(kinds.first()) }
    var pct by remember { mutableStateOf(80f) }
    var cpuPct by remember { mutableStateOf(90f) }
    var mins by remember { mutableStateOf(5) }
    var hour by remember { mutableStateOf(18f) }
    var minute by remember { mutableStateOf(0f) }
    var join by remember { mutableStateOf(SchedMessages.Join.AND) }
    var repeat by remember { mutableStateOf(SchedMessages.Repeat.ONCE) }
    HorizontalDivider()
    Text("예약 만들기 (조건 1~${SchedMessages.MAX_CONDS}개)", style = MaterialTheme.typography.titleSmall)
    draft.forEachIndexed { i, c ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${i + 1}. ${c.phrase()}", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { draft.remove(c) }, modifier = Modifier.minTouch()) { Text("빼기") }
        }
    }
    if (draft.size < SchedMessages.MAX_CONDS) {
        kinds.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(k.label) }) }
            }
        }
        when (kind) {
            CondKind.AT_LEAST, CondKind.AT_MOST -> {
                Text("배터리 ${pct.toInt()}%", style = MaterialTheme.typography.bodyMedium)
                Slider(value = pct, onValueChange = { pct = (it / 5).toInt() * 5f }, valueRange = 5f..100f, steps = 18)
            }
            CondKind.CPU -> {
                Text("CPU ${cpuPct.toInt()}% 이상이 ${mins}분 이어지면", style = MaterialTheme.typography.bodyMedium)
                Slider(value = cpuPct, onValueChange = { cpuPct = (it / 5).toInt() * 5f }, valueRange = 50f..100f, steps = 9)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1, 3, 5, 10, 30).forEach { m -> FilterChip(selected = mins == m, onClick = { mins = m }, label = { Text("${m}분") }) }
                }
            }
            CondKind.TIME -> {
                Text("오늘 %02d:%02d 이후".format(hour.toInt(), minute.toInt()), style = MaterialTheme.typography.bodyMedium)
                Slider(value = hour, onValueChange = { hour = it.toInt().toFloat() }, valueRange = 0f..23f, steps = 22)
                Slider(value = minute, onValueChange = { minute = (it / 5).toInt() * 5f }, valueRange = 0f..55f, steps = 10)
            }
            else -> {}
        }
        val next: SchedMessages.Cond = when (kind) {
            CondKind.AT_LEAST -> SchedMessages.Cond.PercentAtLeast(pct.toInt())
            CondKind.AT_MOST -> SchedMessages.Cond.PercentAtMost(pct.toInt())
            CondKind.PLUGGED -> SchedMessages.Cond.Plugged
            CondKind.UNPLUGGED -> SchedMessages.Cond.Unplugged
            CondKind.CPU -> SchedMessages.Cond.Cpu(cpuPct.toInt(), mins)
            CondKind.TIME -> SchedMessages.Cond.Time(hour.toInt(), minute.toInt())
        }
        OutlinedButton(
            onClick = { draft.add(next) }, enabled = next !in draft && next.valid(), modifier = Modifier.fillMaxWidth().minTouch(),
        ) { Text("조건 넣기: " + next.phrase()) }
    }
    if (draft.size >= 2) {
        Text("조건을 어떻게 묶을까요?", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = join == SchedMessages.Join.AND, onClick = { join = SchedMessages.Join.AND }, label = { Text("모두 맞을 때(그리고)") })
            FilterChip(selected = join == SchedMessages.Join.OR, onClick = { join = SchedMessages.Join.OR }, label = { Text("하나라도 맞을 때(또는)") })
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = repeat == SchedMessages.Repeat.ONCE, onClick = { repeat = SchedMessages.Repeat.ONCE }, label = { Text("한 번만") })
        FilterChip(selected = repeat == SchedMessages.Repeat.EVERY, onClick = { repeat = SchedMessages.Repeat.EVERY }, label = { Text("매번") })
    }
    val d = SchedMessages.Draft(draft.toList(), join, repeat)
    // 노트북이 받았다고 답한 뒤에만 입력을 비운다(실패하면 고른 조건이 그대로 남아 다시 누를 수 있다).
    var waiting by remember { mutableStateOf(false) }
    val sending = "sched" in ToolsBHub.busy
    LaunchedEffect(waiting, sending) {
        if (waiting && !sending) {
            if (ToolsBHub.status["sched"].isNullOrEmpty()) draft.clear()
            waiting = false
        }
    }
    Button(
        onClick = { ToolsBHub.schedAdd(device, d); waiting = true },
        enabled = draft.isNotEmpty() && d.valid() && !sending,
        modifier = Modifier.fillMaxWidth().minTouch(),
    ) { Text(if (draft.isEmpty()) "조건을 먼저 넣어 주세요" else "예약하기: " + d.label()) }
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
                !ToolsBHub.status["power"].isNullOrEmpty() -> Text("신청하지 못했어요. ${ToolsBHub.status["power"]}\n노트북 [도구 허용]에서 '배터리 상태 알려 주기 (조건 예약)'와 '배터리 구조대' 두 스위치를 켜 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                ToolsBHub.power == null -> Text("노트북의 답을 기다리는 중이에요.", style = MaterialTheme.typography.bodySmall)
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
                confirmButton = { TextButton(modifier = Modifier.minTouch(), onClick = { open = null }) { Text("닫기") } },
                dismissButton = { TextButton(modifier = Modifier.minTouch(), onClick = { ToolsBPrefs.deleteRescue(ctx, r.id); ToolsBHub.rescueChanged(); open = null }) { Text("지우기") } },
            )
        }
    }
}
