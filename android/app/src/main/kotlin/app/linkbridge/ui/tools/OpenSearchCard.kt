package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.linkbridge.core.QuickOpen
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs
import app.linkbridge.ui.minTouch

/** 보낸 주소 기록과 검색 엔진 선택을 폰 안(SharedPreferences)에 둔다. 비공개로 보낸 주소는 기록하지 않는다. */
object QuickOpenStore {
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("quick_open", Context.MODE_PRIVATE)

    fun history(c: Context): List<QuickOpen.Entry> = QuickOpen.decode(prefs(c).getString("history", null))
    private fun save(c: Context, h: List<QuickOpen.Entry>) { prefs(c).edit().putString("history", QuickOpen.encode(h)).apply() }

    fun remove(c: Context, url: String): List<QuickOpen.Entry> = QuickOpen.remove(history(c), url).also { save(c, it) }
    fun clear(c: Context) { save(c, emptyList()) }

    /** 노트북이 받았거나 확인 단계까지 간 경우에만 기록한다(보내지 못한 주소는 기록하지 않는다). */
    @Synchronized
    fun recordIfSent(c: Context, url: String, outcome: HandoffOutcome, private: Boolean) {
        if (outcome != HandoffOutcome.OPENED && outcome != HandoffOutcome.CONFIRM_PENDING && outcome != HandoffOutcome.SENT_NO_ACK) return
        save(c, QuickOpen.record(history(c), url, System.currentTimeMillis(), private))
    }

    fun engine(c: Context): QuickOpen.Engine = runCatching { QuickOpen.Engine.valueOf(prefs(c).getString("engine", "") ?: "") }.getOrDefault(QuickOpen.Engine.GOOGLE)
    fun setEngine(c: Context, e: QuickOpen.Engine) { prefs(c).edit().putString("engine", e.name).apply() }
}

/**
 * 도구 탭 카드 "노트북에서 열기·검색". 주소나 검색어를 쓰면 노트북 브라우저에 새 탭으로 열린다(기존 PAGE_HANDOFF 경로: 같은 Wi-Fi 또는 인터넷 중계).
 * 보내기 전에 열 주소 **전체**를 보여 주고 확인받는다. 비공개로 보내면 이 카드의 기록에 남기지 않는다. 같은 주소를 연타해도 노트북이 한 번으로 합친다.
 */
@Composable
fun OpenSearchCard() {
    val ctx = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    var engine by remember { mutableStateOf(QuickOpenStore.engine(ctx)) }
    var private by rememberSaveable { mutableStateOf(false) }
    var history by remember { mutableStateOf(QuickOpenStore.history(ctx)) }
    var confirmUrl by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var showAll by remember { mutableStateOf(false) }
    val reach = LinkRuntime.reachable()
    val target = reach.firstOrNull()
    val enabled = PageHandoffPrefs.enabled(ctx)
    val main = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun ask(url: String) { error = null; result = null; confirmUrl = url }

    confirmUrl?.let { url ->
        AlertDialog(
            onDismissRequest = { confirmUrl = null },
            title = { Text("이 주소를 노트북에서 열까요?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectionContainer { Text(url, style = MaterialTheme.typography.bodyMedium) }
                    Text("주소 전체예요. 낯선 주소라면 열지 마세요.", style = MaterialTheme.typography.bodySmall)
                    if (private) Text("비공개: 이 카드의 기록에 남기지 않아요.", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmUrl = null
                    val t = target
                    if (t == null) { error = "연결된 노트북이 없어요."; return@TextButton }
                    sending = true
                    val priv = private
                    LinkRuntime.sendPageHandoffAsync(
                        t.deviceId, url,
                        onUpdate = { r -> main.post { result = HandoffMessages.text(ctx, r) } },
                    ) { r ->
                        main.post {
                            sending = false; result = HandoffMessages.text(ctx, r)
                            QuickOpenStore.recordIfSent(ctx, url, r.outcome, priv)
                            history = QuickOpenStore.history(ctx)
                        }
                    }
                }, modifier = Modifier.minTouch()) { Text("열기") }
            },
            dismissButton = { TextButton(onClick = { confirmUrl = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("노트북에서 열기·검색", style = MaterialTheme.typography.titleMedium)
            HubDesc("주소나 검색어를 쓰면 노트북 브라우저에 새 탭으로 열려요. 다른 앱에서는 [공유 → LinkBridge]로도 보낼 수 있어요.", style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = input, onValueChange = { input = it; error = null; result = null },
                label = { Text("주소 또는 검색어") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, capitalization = KeyboardCapitalization.None, imeAction = ImeAction.Go),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("검색:", style = MaterialTheme.typography.bodyMedium)
                for (e in QuickOpen.Engine.entries) {
                    FilterChip(selected = engine == e, onClick = { engine = e; QuickOpenStore.setEngine(ctx, e) }, label = { Text(e.label) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Checkbox(checked = private, onCheckedChange = { private = it })
                Text("비공개로 보내기(이 카드의 기록에 안 남김)", style = MaterialTheme.typography.bodyMedium)
            }
            Button(
                onClick = {
                    val url = QuickOpen.toUrl(input, engine)
                    if (url == null) error = "열 수 없는 주소나 검색어예요(http·https 주소만, 검색어는 300자까지)." else ask(url)
                },
                enabled = enabled && !sending && input.isNotBlank() && target != null,
                modifier = Modifier.minTouch(),
            ) { Text(if (sending) "보내는 중..." else "노트북에서 열기") }
            when {
                !enabled -> Text("설정에서 '페이지 넘기기'가 꺼져 있어요. 켜면 쓸 수 있어요.", style = MaterialTheme.typography.bodyMedium)
                target == null -> Text("연결된 노트북이 없어요. 노트북 앱을 켜고 연결을 확인해 주세요.", style = MaterialTheme.typography.bodyMedium)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            result?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyLarge) }

            if (history.isNotEmpty()) {
                Text("보낸 기록(다시 열기)", style = MaterialTheme.typography.titleSmall)
                for (e in if (showAll) history else history.take(5)) {
                    Column(Modifier.fillMaxWidth()) {
                        Text(e.url, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { ask(e.url) }, enabled = enabled && !sending && target != null, modifier = Modifier.minTouch()) { Text("다시 열기") }
                            TextButton(onClick = { history = QuickOpenStore.remove(ctx, e.url) }, modifier = Modifier.minTouch()) { Text("지우기") }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (history.size > 5) TextButton(onClick = { showAll = !showAll }, modifier = Modifier.minTouch()) { Text(if (showAll) "접기" else "더 보기(${history.size}개)") }
                    TextButton(onClick = { QuickOpenStore.clear(ctx); history = emptyList() }, modifier = Modifier.minTouch()) { Text("기록 모두 지우기") }
                }
            }
            Text(
                "같은 주소를 거듭 보내면 노트북이 한 번으로 합쳐요(몇 초 안). 이미 열려 있는 탭을 찾아 앞으로 가져오지는 않아요. 비공개로 보내도 노트북 앱의 '최근 받은 주소'와 설정의 보낸 기록(사이트 이름만)에는 남을 수 있어요.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
