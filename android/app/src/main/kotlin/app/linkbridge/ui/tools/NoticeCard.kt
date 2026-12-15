package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.CalendarContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.NoticeParser
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 도구 탭 구역 C: 공지 자동 일정(㉜). 붙여넣은 글에서 날짜·시간·준비물을 규칙(정규식)으로 뽑아 일정 초안을 보여 준다(AI 아님).
 * 초안은 고칠 수 있고, [달력에 넣기]를 눌러야 안드로이드 달력의 새 일정 화면이 열린다. 거기서 저장을 눌러야 등록된다(이 앱은 달력 권한이 없고 직접 저장하지 않는다).
 */
@Composable
fun NoticeCard() {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    var drafts by remember { mutableStateOf<List<NoticeParser.Draft>?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("공지 자동 일정", style = MaterialTheme.typography.titleMedium)
            HubDesc(
                "학교 공지나 단체방 글을 붙여 넣으면 날짜·시간·준비물을 찾아 일정 초안으로 보여 줘요. 정해진 규칙으로 찾는 것이라 틀릴 수 있으니 꼭 확인하고 고치세요. 확인하고 [달력에 넣기]를 눌러야 달력 앱이 열리고, 달력에서 저장을 눌러야 등록돼요.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(value = text, onValueChange = { text = it.take(5000); drafts = null }, label = { Text("공지 글 붙여넣기") }, minLines = 4, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { drafts = NoticeParser.parse(text, LocalDate.now()) }, enabled = text.isNotBlank(), modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("일정 찾기") }
                OutlinedButton(onClick = { text = ""; drafts = null }, enabled = text.isNotEmpty(), modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("지우기") }
            }
            val ds = drafts
            if (ds != null && ds.isEmpty()) Text("날짜를 찾지 못했어요. '12월 24일 오후 3시'나 '다음 주 금요일'처럼 날짜가 들어 있는지 확인하거나, 달력 앱에서 직접 등록해 주세요.", style = MaterialTheme.typography.bodyMedium)
            ds?.forEachIndexed { i, d -> DraftEditor(i + 1, d) }
        }
    }
}

@Composable
private fun DraftEditor(n: Int, d: NoticeParser.Draft) {
    val ctx = LocalContext.current
    var title by remember(d) { mutableStateOf(d.title) }
    var date by remember(d) { mutableStateOf(d.date.toString()) }
    var start by remember(d) { mutableStateOf(d.start?.toString().orEmpty()) }
    var end by remember(d) { mutableStateOf(d.end?.toString().orEmpty()) }
    var items by remember(d) { mutableStateOf(d.items.joinToString(", ")) }
    var msg by remember(d) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("초안 $n" + if (d.certain) "" else "  (확인이 필요해요)", style = MaterialTheme.typography.titleSmall)
        Text("읽은 줄: ${d.sourceLine}", style = MaterialTheme.typography.bodySmall)
        for (note in d.notes) Text("· $note", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        OutlinedTextField(value = title, onValueChange = { title = it.take(100) }, label = { Text("제목") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(value = date, onValueChange = { date = it.take(10) }, label = { Text("날짜(2026-12-24)") }, modifier = Modifier.weight(1.4f), singleLine = true)
            OutlinedTextField(value = start, onValueChange = { start = it.take(5) }, label = { Text("시작(15:30)") }, modifier = Modifier.weight(1f), singleLine = true)
            OutlinedTextField(value = end, onValueChange = { end = it.take(5) }, label = { Text("끝") }, modifier = Modifier.weight(1f), singleLine = true)
        }
        OutlinedTextField(value = items, onValueChange = { items = it.take(500) }, label = { Text("준비물(쉼표로 구분)") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            val ld = runCatching { LocalDate.parse(date.trim()) }.getOrNull()
            val st = start.trim().takeIf { it.isNotEmpty() }?.let { runCatching { LocalTime.parse(it) }.getOrNull() ?: run { msg = "시작 시간은 15:30처럼 써 주세요."; return@Button } }
            val en = end.trim().takeIf { it.isNotEmpty() }?.let { runCatching { LocalTime.parse(it) }.getOrNull() ?: run { msg = "끝 시간은 16:30처럼 써 주세요."; return@Button } }
            if (ld == null) { msg = "날짜는 2026-12-24처럼 써 주세요."; return@Button }
            if (title.isBlank()) { msg = "제목을 써 주세요."; return@Button }
            val intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title.trim())
                .putExtra(CalendarContract.Events.DESCRIPTION, (if (items.isNotBlank()) "준비물: ${items.trim()}\n\n" else "") + "원문: ${d.sourceLine}")
            if (st == null) {
                val ms = ld.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                intent.putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true).putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, ms).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, ms + 86_400_000L)
            } else {
                val zone = ZoneId.systemDefault()
                val b = ld.atTime(st).atZone(zone).toInstant().toEpochMilli()
                val e = (if (en != null && en.isAfter(st)) ld.atTime(en).atZone(zone).toInstant().toEpochMilli() else b + 3_600_000L)
                intent.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, b).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, e)
            }
            msg = try { ctx.startActivity(intent); "달력 앱이 열렸어요. 내용을 확인하고 달력에서 저장을 눌러야 등록돼요." } catch (_: ActivityNotFoundException) { "일정을 등록할 달력 앱을 찾지 못했어요." }
        }, modifier = Modifier.defaultMinSize(minHeight = 48.dp)) { Text("달력에 넣기") }
        if (msg.isNotEmpty()) Text(msg, style = MaterialTheme.typography.bodySmall)
    }
}
