package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.linkbridge.core.MacroSafe
import app.linkbridge.core.MsgType
import app.linkbridge.link.FinClient
import app.linkbridge.link.LinkRuntime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

private val macroIo = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-macro-ui").apply { isDaemon = true } }
private val macroMain = android.os.Handler(android.os.Looper.getMainLooper())
private val macroSeq = AtomicLong(System.currentTimeMillis() % 100_000)
private fun mreq() = "mc" + macroSeq.incrementAndGet()

/**
 * 안전한 동작 묶음(규격 2.33, 6번). 같은 Wi-Fi로 직접 연결된 노트북에서만 되고, 노트북 앱의 스위치(기본 꺼짐)와 등록 프로그램이 필요하다.
 * 단계는 정해진 종류만 고를 수 있어요: 사이트·등록 프로그램·허용 단축키·기다리기(창 위치 단계는 노트북에 있으면 보이고 그대로 실행되지만 폰에서 새로 만들 수는 없어요).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MacroSafeCard() {
    val peer = LinkRuntime.directPeer(MacroSafe.FEATURE)?.takeIf { FinClient.supports(it.deviceId, MacroSafe.FEATURE) }
    var listing by remember { mutableStateOf<MacroSafe.Listing?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var askEach by remember { mutableStateOf(true) }
    var progress by remember { mutableStateOf<MacroSafe.Progress?>(null) }
    var runReq by remember { mutableStateOf<String?>(null) }
    var editId by remember { mutableStateOf<String?>(null) }
    var editName by remember { mutableStateOf("") }
    val steps = remember { mutableStateListOf<MacroSafe.Step>() }
    var urlText by remember { mutableStateOf("https://") }

    fun call(body: ByteArray?, req: String, after: (MacroSafe.Reply?, ByteArray?) -> Unit) {
        val p = peer ?: return
        if (body == null) { msg = "보낼 수 없는 묶음이에요."; return }
        busy = true
        macroIo.execute {
            val b = FinClient.callBlocking(p.deviceId, MsgType.MACRO_CMD, req, body, 12_000L)
            macroMain.post { busy = false; after(b?.let { MacroSafe.parseReply(it) }, b) }
        }
    }
    fun refresh() {
        val r = mreq()
        call(MacroSafe.list(r), r) { rep, b ->
            val l = b?.let { MacroSafe.parseListing(it) }
            if (l != null) { listing = l; msg = if (!l.supported) "이 노트북은 동작 묶음을 지원하지 않아요(Windows만)." else null }
            else msg = if (rep == null) "노트북이 답하지 않아요." else MacroSafe.easy(rep.status)
        }
    }
    fun simple(body: ByteArray, r: String) {
        call(body, r) { rep, _ -> if (rep == null) msg = "노트북이 답하지 않아요." else if (!rep.ok) msg = rep.message ?: MacroSafe.easy(rep.status) }
    }
    /** 지우기의 답은 새 목록이다: 목록을 받았을 때만 화면에서 지운다. */
    fun remove(id: String) {
        val r = mreq()
        call(MacroSafe.delete(r, id), r) { rep, b ->
            val nl = b?.let { MacroSafe.parseListing(it) }
            if (nl != null) { listing = nl; msg = "지웠어요." }
            else msg = if (rep == null) "노트북이 답하지 않아 지우지 못했어요." else rep.message ?: MacroSafe.easy(rep.status)
        }
    }

    DisposableEffect(peer?.deviceId) {
        FinClient.stateListener = { t, b ->
            if (t == MsgType.MACRO_STATE) MacroSafe.parseProgress(b)?.let { pr -> macroMain.post { progress = pr; if (pr.final) runReq = null } }
        }
        if (peer != null) refresh()
        onDispose { FinClient.stateListener = null }
    }

    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("동작 묶음 (안전한 단계만)", style = MaterialTheme.typography.titleMedium)
            Text("사이트 열기·노트북에 등록한 프로그램 실행·허용된 단축키·기다리기를 순서대로 실행해요. 키 입력을 기록하지 않아요. 노트북 앱에서 '폰이 동작 묶음을 실행하도록 허용'을 켜야 해요(기본 꺼짐).", style = MaterialTheme.typography.bodySmall)
            if (peer == null) { Text("같은 Wi-Fi로 연결된 노트북(새 버전)이 필요해요.", style = MaterialTheme.typography.bodyMedium); return@Column }
            val l = listing
            val running = runReq != null || l?.running != null
            if (running) {
                progress?.let { p -> Text(p.message.ifEmpty { "실행 중…" }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (progress?.state == "asking") {
                        Button(onClick = { mreq().let { simple(MacroSafe.answer(it, true), it) } }) { Text("실행") }
                        OutlinedButton(onClick = { mreq().let { simple(MacroSafe.answer(it, false), it) } }) { Text("건너뛰기") }
                    }
                    Button(onClick = { mreq().let { simple(MacroSafe.stop(it), it) } }) { Text("비상 정지") }
                }
            } else progress?.takeIf { it.final }?.let { Text(it.message, style = MaterialTheme.typography.bodyMedium) }
            if (editId != null) {
                OutlinedTextField(value = editName, onValueChange = { editName = it.take(MacroSafe.MAX_NAME) }, label = { Text("묶음 이름") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                steps.forEachIndexed { i, st ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${i + 1}. ${MacroSafe.label(st)}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = { if (i > 0) { val x = steps.removeAt(i); steps.add(i - 1, x) } }, enabled = i > 0) { Text("↑") }
                        OutlinedButton(onClick = { steps.removeAt(i) }) { Text("지우기") }
                    }
                }
                OutlinedTextField(value = urlText, onValueChange = { urlText = it.take(500) }, label = { Text("사이트 주소(https://…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { steps.add(MacroSafe.Step.Url(urlText.trim())); urlText = "https://" }, enabled = steps.size < MacroSafe.MAX_STEPS) { Text("사이트 열기 단계 추가") }
                Text("등록된 프로그램 실행(노트북 앱에서 등록한 것만):", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (l?.programs.isNullOrEmpty()) Text("등록된 프로그램이 없어요(노트북 앱에서 등록).", style = MaterialTheme.typography.bodySmall)
                    l?.programs?.forEach { n -> OutlinedButton(onClick = { steps.add(MacroSafe.Step.Program(n)) }, enabled = steps.size < MacroSafe.MAX_STEPS) { Text(n) } }
                }
                Text("단축키(허용된 것만):", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MacroSafe.HOTKEYS.forEach { k -> OutlinedButton(onClick = { steps.add(MacroSafe.Step.Hotkey(k)) }, enabled = steps.size < MacroSafe.MAX_STEPS) { Text(k) } }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 3, 5, 10).forEach { s -> OutlinedButton(onClick = { steps.add(MacroSafe.Step.Wait(s)) }, enabled = steps.size < MacroSafe.MAX_STEPS) { Text("${s}초 기다리기") } }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val m = MacroSafe.Macro(editId!!, editName.trim(), steps.toList())
                        val pr = MacroSafe.problem(m)
                        if (pr != null) { msg = pr } else {
                            val r = mreq()
                            call(MacroSafe.put(r, m), r) { rep, b ->
                                val nl = b?.let { MacroSafe.parseListing(it) }
                                if (nl != null) { listing = nl; editId = null; msg = "저장했어요." } else msg = rep?.message ?: MacroSafe.easy(rep?.status)
                            }
                        }
                    }, enabled = !busy) { Text("저장") }
                    OutlinedButton(onClick = { editId = null; msg = null }) { Text("취소") }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Checkbox(checked = askEach, onCheckedChange = { askEach = it })
                    Text("단계마다 폰에서 확인한 뒤 실행", style = MaterialTheme.typography.bodyMedium)
                }
                l?.macros?.forEach { m ->
                    Column(Modifier.fillMaxWidth()) {
                        Text("${m.name} (${m.steps.size}단계)", style = MaterialTheme.typography.titleSmall)
                        Text(m.steps.joinToString(" → ") { MacroSafe.label(it) }.take(200), style = MaterialTheme.typography.bodySmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(onClick = {
                                val r = mreq(); runReq = r; progress = null
                                call(MacroSafe.run(r, m.id, askEach), r) { rep, _ -> if (rep == null || !rep.ok) { runReq = null; msg = if (rep == null) "노트북이 답하지 않아요." else MacroSafe.easy(rep.status) } }
                            }, enabled = !busy && !running && l.enabled) { Text("실행") }
                            OutlinedButton(onClick = { editId = m.id; editName = m.name; steps.clear(); steps.addAll(m.steps) }, enabled = !running) { Text("고치기") }
                            ConfirmButton("동작 묶음 지우기", "'${m.name}' 동작 묶음을 지울까요?", "노트북에 저장된 이 묶음이 사라지고 되돌릴 수 없어요.", enabled = !running, outlined = true) { remove(m.id) }
                        }
                    }
                }
                if (l != null && !l.enabled) Text("노트북 앱에서 아직 꺼져 있어요. 켜면 실행할 수 있어요.", style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { editId = MacroSafe.newId(macroSeq.incrementAndGet()); editName = ""; steps.clear() }, enabled = !running && (l?.macros?.size ?: 0) < 20) { Text("새 묶음") }
                    OutlinedButton(onClick = { refresh() }, enabled = !busy) { Text("새로 고침") }
                }
            }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
        }
    }
}
