package app.linkbridge.ui.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Baton
import app.linkbridge.core.CapsuleMessages
import app.linkbridge.link.CapsuleClient
import app.linkbridge.ui.minTouch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val NEED = "노트북 앱 [도구 허용] 화면의 '폰이 창 제목·사이트 주소를 읽고 저장하도록 허용' 스위치를 켜야 해요(처음에는 꺼져 있어요). 창 제목·사이트 주소를 읽는 기능이라 제외할 앱도 거기서 정해요."

private fun batonPrefs(c: Context) = c.applicationContext.getSharedPreferences("baton", Context.MODE_PRIVATE)

/** 33 작업 바통: 지금 열린 창·사이트를 모아 한 줄 메모와 함께 폰에 저장하고, 인수인계 글로 복사한다. 제외 앱은 목록에 없다. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BatonCard() {
    val ctx = LocalContext.current
    val t = directTarget(CapsuleMessages.FEATURE)
    var saved by remember { mutableStateOf(Baton.decode(batonPrefs(ctx).getString("list", null))) }
    var memo by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    val fmt = remember { SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA) }
    ToolsBCard(
        "타임캡슐 · 할 일 목록", "자리를 뜨기 전에 [지금 상태 모으기]를 누르면 노트북에 열려 있는 창 제목과 사이트 주소(브라우저 확장이 연결된 경우)를 목록으로 보여 줘요. 한 줄 메모를 붙여 폰에 저장하고, 팀 과제용 인수인계 글로 복사할 수 있어요. AI가 요약하지 않고 목록과 메모만 보여 줘요.",
        t, CapsuleMessages.FEATURE,
    ) {
        BatonBody(t, saved, memo, next, { memo = it }, { next = it }, fmt) { saved = it; batonPrefs(ctx).edit().putString("list", Baton.encode(it)).apply() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatonBody(
    t: ToolsBTarget?, saved: List<Baton.Entry>, memo: String, next: String, setMemo: (String) -> Unit, setNext: (String) -> Unit,
    fmt: SimpleDateFormat, store: (List<Baton.Entry>) -> Unit,
) {
    val ctx = LocalContext.current
    if (t == null || CapsuleMessages.FEATURE !in t.features) return
    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(t.id, r, CapsuleMessages.baton(r)) }, enabled = !CapsuleClient.busy, modifier = Modifier.fillMaxWidth().minTouch()) { Text(if (CapsuleClient.busy) "모으는 중..." else "지금 상태 모으기") }
        val s = CapsuleClient.snap?.takeIf { it.cmd == "baton" }
        if (CapsuleClient.status.isNotEmpty()) Text(CapsuleClient.status, style = MaterialTheme.typography.bodySmall, color = if (CapsuleClient.statusOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        if (s != null) {
            Text("모은 목록(제외한 앱은 없어요)", style = MaterialTheme.typography.titleSmall)
            s.items.orEmpty().forEach { Text("- " + Baton.lineOf(it), style = MaterialTheme.typography.bodyMedium) }
            if (s.items.isNullOrEmpty()) Text("모인 것이 없어요.", style = MaterialTheme.typography.bodySmall)
            s.coverage.orEmpty().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(memo, { setMemo(it.take(Baton.MAX_LINE)) }, label = { Text("한 줄 메모(어디까지 했나요?)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(next, { setNext(it.take(Baton.MAX_LINE)) }, label = { Text("다음에 할 일") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { store(Baton.add(saved, Baton.make(System.currentTimeMillis(), memo, next, s.items.orEmpty()))); CapsuleClient.clearSnap() }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("메모와 함께 폰에 저장") }
        }
        if (saved.isNotEmpty()) {
            Text("저장한 바통(폰 안에만 있어요, 최대 ${Baton.MAX_SAVED}개)", style = MaterialTheme.typography.titleSmall)
            saved.forEachIndexed { i, e ->
                Text(fmt.format(Date(e.atMs)) + " · " + (e.memo.ifEmpty { "(메모 없음)" }) + " · 항목 ${e.lines.size}개", style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val text = Baton.handover(e, fmt.format(Date(e.atMs)))
                        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("인수인계", text))
                    }, modifier = Modifier.minTouch()) { Text("인수인계 글 복사") }
                    ConfirmButton("기록 지우기", "이 인수인계 기록을 지울까요?", "이 폰에 저장된 기록이 사라지고 되돌릴 수 없어요.") { store(saved.filterIndexed { j, _ -> j != i }) }
                }
            }
        }
        Text("창 제목에 개인 정보가 있을 수 있어요. 노트북 앱의 제외 앱 목록에 넣은 프로그램은 여기에 나오지 않아요. 같은 Wi-Fi 직접 연결로만 오가요. $NEED", style = MaterialTheme.typography.bodySmall)
    }
}

/** 작업 타임캡슐(+42 동작 녹화): 화면을 차려 두고 [지금 화면 찍기] -> 단계 고르기 -> 이름 붙여 노트북에 저장 -> 나중에 복원. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CapsuleCard() {
    val t = directTarget(CapsuleMessages.FEATURE)
    ToolsBCard(
        "타임캡슐",
        "열어 둔 사이트와 창 위치를 이름 붙여 노트북에 저장했다가 다음에 한 번에 복원해요. 동작 녹화는 같은 저장에 단계를 고치고(삭제·주소 추가·확인받기 추가) 반복 실행하는 용도예요. 마우스·키보드 조작은 기록하지 않아요. 복원은 사이트를 새 탭으로 열고, 이미 열려 있는 창의 위치를 맞춰요(프로그램을 새로 실행하지는 않아요). 화면이 다르면 멈추고 물어봐요.",
        t, CapsuleMessages.FEATURE,
    ) { tg ->
        val dev = tg?.id ?: return@ToolsBCard
        var name by remember { mutableStateOf("") }
        var macro by remember { mutableStateOf(false) }
        val drop = remember { mutableStateListOf<Int>() }
        var editId by remember { mutableStateOf<String?>(null) }
        var url by remember { mutableStateOf("") }
        var confirmText by remember { mutableStateOf("") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { drop.clear(); val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.snapshot(r)) }, enabled = !CapsuleClient.busy, modifier = Modifier.minTouch()) { Text("지금 화면 찍기") }
            OutlinedButton(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.list(r)) }, enabled = !CapsuleClient.busy, modifier = Modifier.minTouch()) { Text("저장 목록 새로고침") }
        }
        if (CapsuleClient.status.isNotEmpty()) Text(CapsuleClient.status, style = MaterialTheme.typography.bodySmall, color = if (CapsuleClient.statusOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        val s = CapsuleClient.snap?.takeIf { it.cmd == "snapshot" }
        if (s != null) {
            Text("찍은 단계(저장하고 싶지 않은 것은 체크를 풀어요)", style = MaterialTheme.typography.titleSmall)
            s.items.orEmpty().forEachIndexed { i, it ->
                androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = i !in drop, onCheckedChange = { c -> if (c) drop.remove(i) else drop.add(i) })
                    androidx.compose.foundation.layout.Column {
                        Text(Baton.lineOf(it), style = MaterialTheme.typography.bodyMedium)
                        if (it.restore.isNotEmpty()) Text("복원: " + it.restore, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            s.coverage.orEmpty().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = !macro, onClick = { macro = false }, label = { Text("타임캡슐") })
                FilterChip(selected = macro, onClick = { macro = true }, label = { Text("동작 녹화") })
            }
            OutlinedTextField(name, { name = it.take(CapsuleMessages.MAX_NAME) }, label = { Text("이름(예: 어제 과학 과제)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.save(r, s.draft.orEmpty(), name, macro, drop.toSet())) }, enabled = !CapsuleClient.busy && name.isNotBlank(), modifier = Modifier.fillMaxWidth().minTouch()) { Text("노트북에 저장") }
        }
        val run = CapsuleClient.run
        if (run != null && run.state in listOf("running", "asking")) {
            Text("복원 중: ${run.name} (${run.idx}/${run.total})", style = MaterialTheme.typography.titleSmall)
            Text(run.msg, style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (run.state == "asking") {
                    Button(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.answer(r, true)) }, modifier = Modifier.minTouch()) { Text("계속") }
                    OutlinedButton(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.answer(r, false)) }, modifier = Modifier.minTouch()) { Text("그만하기") }
                }
                OutlinedButton(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.stop(r)) }, modifier = Modifier.minTouch()) { Text("정지") }
            }
        } else if (run != null) {
            Text((if (run.state == "done") "복원 끝: " else "멈춤: ") + run.msg, style = MaterialTheme.typography.bodyMedium)
        }
        CapsuleClient.capsules.forEach { c ->
            Text((if (c.kind == "macro") "[동작 녹화] " else "[타임캡슐] ") + c.name + " · ${c.steps.size}단계", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.restore(r, c.id)) }, enabled = !CapsuleClient.busy && run?.state != "running" && run?.state != "asking", modifier = Modifier.minTouch()) { Text("복원") }
                OutlinedButton(onClick = { editId = if (editId == c.id) null else c.id }, modifier = Modifier.minTouch()) { Text(if (editId == c.id) "고치기 닫기" else "단계 고치기") }
                ConfirmButton("캡슐 지우기", "이 캡슐(${c.name})을 지울까요?", "노트북에 저장된 이 캡슐이 사라지고 되돌릴 수 없어요.") { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.delete(r, c.id)) }
            }
            if (editId == c.id) {
                c.steps.forEachIndexed { i, st ->
                    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("${i + 1}. $st", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        TextButton(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.edit(r, c.id, remove = setOf(i))) }, modifier = Modifier.minTouch()) { Text("삭제") }
                    }
                }
                OutlinedTextField(url, { url = it }, label = { Text("사이트 주소 추가(https://...)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.edit(r, c.id, addUrl = url)); url = "" }, enabled = url.isNotBlank(), modifier = Modifier.minTouch()) { Text("주소 단계 추가") }
                OutlinedTextField(confirmText, { confirmText = it.take(CapsuleMessages.MAX_TEXT) }, label = { Text("확인받기 단계(복원 중 이 말로 물어봐요)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { val r = CapsuleMessages.newReq(); CapsuleClient.send(dev, r, CapsuleMessages.edit(r, c.id, addConfirm = confirmText)); confirmText = "" }, enabled = confirmText.isNotBlank(), modifier = Modifier.minTouch()) { Text("확인받기 단계 추가") }
            }
        }
        Text("저장은 노트북 앱 데이터 폴더에 돼요(최대 20개, 한 묶음 40단계). 파일 위치·창 안의 작업 내용·로그인 상태는 저장하지 않아요. 브라우저 주소는 확장 프로그램이 연결돼 있어야 알 수 있고, ? 뒤 부분은 버려요. $NEED", style = MaterialTheme.typography.bodySmall)
    }
}
