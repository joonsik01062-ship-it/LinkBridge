package app.linkbridge

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.linkbridge.core.WebMessages
import app.linkbridge.link.WebControlClient
import app.linkbridge.ui.LinkBridgeTheme
import kotlinx.coroutines.delay

/**
 * 웹 조작 화면(규격 2.9): 노트북 브라우저의 탭을 고르고, 스크롤·새로고침·뒤로·앞으로·주소 열기·새 탭·탭 닫기·앞으로 가져오기를 하고,
 * 페이지의 버튼을 눌러 보거나 입력칸에 글자를 보낸다. **화면 좌표를 쓰지 않는다**(노트북의 브라우저 확장이 페이지 요소를 직접 찾아 조작).
 * 세션·검은 화면이 없다. 모든 명령의 결과(성공·이유)를 아래 상태 줄과 토스트로 바로 보여 주고, 실패하면 [다시 시도]를 보인다.
 */
class WebControlActivity : ComponentActivity() {
    private var resumed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val device = intent.getStringExtra(EXTRA_DEVICE)
        if (device == null) { finish(); return }
        setContent { LinkBridgeTheme { Surface(Modifier.fillMaxSize()) { WebScreen(device, resumed) { finish() } } } }
    }

    override fun onResume() { super.onResume(); resumed = true }
    override fun onPause() { resumed = false; super.onPause() }

    companion object {
        private const val EXTRA_DEVICE = "device"

        /** 이 화면을 여는 인텐트. [deviceId]는 같은 Wi-Fi로 직접 연결된 노트북. */
        fun intent(c: Context, deviceId: String): Intent = Intent(c, WebControlActivity::class.java).putExtra(EXTRA_DEVICE, deviceId)
    }
}

private enum class Mode { TABS, ELEMENTS }

/** 마지막 명령의 결과 한 줄과 다시 시도 동작. */
private class Outcome(val text: String, val ok: Boolean, val retry: (() -> Unit)?)

@Composable
private fun WebScreen(device: String, resumed: Boolean, onExit: () -> Unit) {
    val ctx = LocalContext.current
    var reply by remember { mutableStateOf<WebMessages.TabsReply?>(null) }
    var selected by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<Outcome?>(null) }
    var mode by remember { mutableStateOf(Mode.TABS) }
    var snap by remember { mutableStateOf<WebMessages.Snapshot?>(null) }
    var query by remember { mutableStateOf("") }
    var typeFor by remember { mutableStateOf<WebMessages.Element?>(null) }
    var urlDialog by remember { mutableStateOf(false) }
    var dedicatedDialog by remember { mutableStateOf<String?>(null) }
    var trusted by remember { mutableStateOf(false) }
    var closeDialog by remember { mutableStateOf(false) }
    var shot by remember { mutableStateOf<WebMessages.Shot?>(null) }
    val notSupported = remember(resumed) { WebControlClient.direct(device) && !WebControlClient.supported(device) }

    fun toast(t: String) = Toast.makeText(ctx, t, Toast.LENGTH_SHORT).show()

    fun refreshTabs(quiet: Boolean = false) {
        if (busy) return
        busy = true
        if (!quiet) outcome = Outcome(ctx.getString(R.string.web_status_working), true, null)
        WebControlClient.requestTabs(device) { r ->
            busy = false
            reply = r
            val tabs = r.tabs
            if (r.status == "ok") {
                if (selected == null || tabs.none { it.id == selected }) selected = (tabs.firstOrNull { it.active && !it.minimized } ?: tabs.firstOrNull { it.active } ?: tabs.firstOrNull())?.id
                if (!quiet) outcome = null
            } else {
                // 탭 응답 실패의 이유는 아래 오류 카드 한 곳에만 보인다(위·카드·아래·토스트에 같은 문장이 겹치지 않게). 연결 끊김 계열만 아래 상태 줄.
                if (WebMessages.errorShownInCard(r.status)) outcome = null
                else {
                    val txt = WebMessages.statusText(r.status, r.message, r.why, r.whyDetail)
                    outcome = Outcome(txt, false) { refreshTabs() }
                    if (!quiet) toast(txt)
                }
            }
        }
    }

    /** 명령 하나를 보내고 결과를 상태 줄·토스트로 알린다. [after]는 성공했을 때만. */
    fun run(label: String, body: (String) -> ByteArray?, cmd: String, after: (WebMessages.Result) -> Unit = {}) {
        if (busy) return
        busy = true
        val changing = setOf("click", "type", "new_tab", "close_tab", "navigate", "open_dedicated")
        outcome = Outcome("$label: ${ctx.getString(R.string.web_status_working)}", true, null)
        val req = WebMessages.newReq()
        WebControlClient.command(device, req, cmd, body(req)) { r ->
            busy = false
            val txt = WebMessages.statusText(r.status, r.message, r.why, r.whyDetail)
            val extra = if (r.ok && r.message != null && cmd == "scroll") " ${r.message}" else ""
            val shown = "$label: $txt$extra" + if (!r.ok && WebMessages.maybeExecuted(r.status) && cmd in changing) " 이미 실행됐을 수 있어요. 목록을 새로 불러와 확인해 주세요." else ""
            outcome = Outcome(shown, r.ok, if (!r.ok && WebMessages.retryable(r.status) && !(WebMessages.maybeExecuted(r.status) && cmd in changing)) ({ run(label, body, cmd, after) }) else null)
            toast(shown)
            if (r.ok) after(r)
            if (r.status == "tab_not_found") { busy = false; refreshTabs(quiet = true) }
            if (r.status == "stale" && mode == Mode.ELEMENTS) snap = null
        }
    }

    val tab = reply?.tabs?.firstOrNull { it.id == selected }

    fun loadElements() {
        val t = selected ?: return
        run(ctx.getString(R.string.web_elements_load), { WebMessages.snapshot(it, t) }, "snapshot") { r -> snap = r.snapshot }
    }

    LaunchedEffect(Unit) { refreshTabs() }
    // 노트북이 전용 창을 자동으로 여는 중이면 몇 초 뒤 조용히 다시 확인한다(사용자가 다시 누르지 않아도 된다).
    LaunchedEffect(reply) {
        if (reply?.why == "cdp_starting" && resumed) { delay(2_500); if (!busy) refreshTabs(quiet = true) }
    }
    // 화면이 보이는 동안 8초마다 탭 목록·연결 상태를 조용히 새로 고친다(명령이 없을 때만).
    LaunchedEffect(resumed, mode) {
        while (resumed && mode == Mode.TABS) {
            delay(8_000)
            if (!busy && resumed) refreshTabs(quiet = true)
        }
    }
    BackHandler(enabled = mode == Mode.ELEMENTS) { mode = Mode.TABS }

    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            // 왼쪽 위는 다른 화면과 같은 나가기 자리. 요소 보기에서는 시스템 뒤로와 같이 탭 목록으로 돌아간다.
            val inElements = mode == Mode.ELEMENTS
            app.linkbridge.ui.ExitButton(
                onClick = { if (inElements) mode = Mode.TABS else onExit() },
                modifier = Modifier.padding(end = 10.dp),
                label = if (inElements) app.linkbridge.ui.ExitLabels.BACK else app.linkbridge.ui.ExitLabels.EXIT,
            )
            Text(stringResource(R.string.web_title), style = MaterialTheme.typography.headlineSmall, maxLines = 2, modifier = Modifier.weight(1f))
        }
        val linked = !notSupported && WebControlClient.direct(device)
        val okReply = reply?.takeIf { it.status != "no_link" && it.status != "no_answer" && it.status != "send_failed" }
        val connected = linked && okReply != null && okReply.enabled && (okReply.extension || okReply.dedicated)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                when {
                    notSupported -> stringResource(R.string.web_not_supported)
                    !WebControlClient.direct(device) -> stringResource(R.string.web_noway)
                    else -> WebMessages.headline(okReply)
                },
                style = MaterialTheme.typography.bodyLarge,
                color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            if (!connected && linked && !busy) OutlinedButton(onClick = { refreshTabs() }, modifier = Modifier.height(48.dp)) { Text(stringResource(R.string.web_recheck)) }
        }
        Spacer(Modifier.height(4.dp))
        Column(Modifier.weight(1f)) {
            if (mode == Mode.TABS) {
                TabsPane(reply, selected, tab, busy, { selected = it }, ::refreshTabs, device, run = ::run, onUrl = { urlDialog = true }, onClose = { closeDialog = true },
                    onDedicated = { dedicatedDialog = it },
                    onElements = { mode = Mode.ELEMENTS; snap = null; query = ""; loadElements() }, onShot = { sh -> shot = sh })
            } else {
                ElementsPane(snap, query, busy, tab, { query = it }, ::loadElements, { mode = Mode.TABS }, trusted, { trusted = it }, { e ->
                    if (WebMessages.isTextField(e)) typeFor = e
                    else {
                        val s = snap ?: return@ElementsPane
                        val t = selected ?: return@ElementsPane
                        run("${WebMessages.roleText(e.role)} ‘${e.label.ifEmpty { ctx.getString(R.string.web_no_name) }}’ 누르기", { WebMessages.click(it, t, s.snap, e.n, trusted && tab?.backend != "cdp") }, "click")
                    }
                })
            }
        }
        StatusBar(outcome, busy)
    }

    typeFor?.let { el ->
        TypeDialog(el, onDismiss = { typeFor = null }) { text, enter, append ->
            val s = snap; val t = selected
            typeFor = null
            if (s != null && t != null) run("글자 입력", { WebMessages.type(it, t, s.snap, el.n, text, enter, append) }, "type")
        }
    }
    if (urlDialog) {
        UrlDialog(onDismiss = { urlDialog = false }) { text, inNew ->
            urlDialog = false
            val t = selected
            if (inNew) run(ctx.getString(R.string.web_new_tab), { WebMessages.newTab(it, text, tab?.windowId) }, "new_tab") { refreshTabs(quiet = true) }
            else if (t != null) run(ctx.getString(R.string.web_open_url), { WebMessages.navigate(it, t, text) }, "navigate")
        }
    }
    dedicatedDialog?.let { initial ->
        DedicatedDialog(initial, onDismiss = { dedicatedDialog = null }) { text ->
            dedicatedDialog = null
            run(ctx.getString(R.string.web_open_dedicated), { WebMessages.openDedicated(it, text) }, "open_dedicated") { r -> refreshTabs(quiet = true); r.newTabId?.let { id -> selected = id } }
        }
    }
    if (closeDialog) {
        AlertDialog(
            onDismissRequest = { closeDialog = false },
            title = { Text(stringResource(R.string.web_close_confirm_title)) },
            text = { Text(tab?.title?.ifEmpty { tab.host } ?: "") },
            confirmButton = {
                TextButton(onClick = {
                    closeDialog = false
                    val t = selected ?: return@TextButton
                    run(ctx.getString(R.string.web_close_tab), { WebMessages.closeTab(it, t) }, "close_tab") { selected = null; refreshTabs(quiet = true) }
                }) { Text(stringResource(R.string.web_close_confirm_yes)) }
            },
            dismissButton = { TextButton(onClick = { closeDialog = false }) { Text(stringResource(R.string.web_cancel)) } },
        )
    }
    shot?.let { sh ->
        val bmp = remember(sh) { runCatching { BitmapFactory.decodeByteArray(sh.jpeg, 0, sh.jpeg.size) }.getOrNull() }
        AlertDialog(
            onDismissRequest = { shot = null },
            title = { Text(stringResource(R.string.web_shot_title)) },
            text = { if (bmp != null) Image(bmp.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxWidth()) else Text(stringResource(R.string.web_shot_failed)) },
            confirmButton = { TextButton(onClick = { shot = null }) { Text(stringResource(R.string.web_shot_close)) } },
        )
    }
}

@Composable
private fun TabsPane(
    reply: WebMessages.TabsReply?, selected: Long?, tab: WebMessages.Tab?, busy: Boolean, onPick: (Long) -> Unit, onRefresh: (Boolean) -> Unit, device: String,
    run: (String, (String) -> ByteArray?, String, (WebMessages.Result) -> Unit) -> Unit, onUrl: () -> Unit, onClose: () -> Unit, onDedicated: (String) -> Unit, onElements: () -> Unit,
    onShot: (WebMessages.Shot) -> Unit,
) {
    val ctx = LocalContext.current
    fun s(id: Int) = ctx.getString(id)
    val noop: (WebMessages.Result) -> Unit = {}
    val t = selected
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(s(R.string.web_tabs_heading), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { onRefresh(false) }, enabled = !busy, modifier = Modifier.height(48.dp)) { Text(s(R.string.web_refresh_tabs)) }
            }
        }
        val tabs = reply?.takeIf { it.status == "ok" }?.tabs.orEmpty()
        val bad = reply?.takeIf { it.status != "ok" && it.status != "no_link" && it.status != "no_answer" && it.status != "send_failed" }
        if (bad != null) item(key = "err") {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(WebMessages.statusText(bad.status, bad.message, bad.why, bad.whyDetail), style = MaterialTheme.typography.bodyMedium)
                    // 노트북이 이미 전용 창을 여는 중이면 [전용 창에서 열기]는 숨긴다(자동으로 이어진다). 진짜로 못 여는 이유(브라우저 없음)에도 숨긴다.
                    val canDedicated = bad.enabled && WebMessages.canOpenDedicated(bad) && bad.why !in setOf("cdp_starting", "cdp_no_browser")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (WebMessages.retryable(bad.status) || bad.status == "disabled" || bad.status == "cdp_off") Button(onClick = { onRefresh(false) }, enabled = !busy, modifier = Modifier.height(48.dp)) { Text(s(R.string.web_retry)) }
                        if (canDedicated) OutlinedButton(onClick = { onDedicated("") }, enabled = !busy, modifier = Modifier.height(48.dp)) { Text(s(R.string.web_open_dedicated)) }
                    }
                    if (canDedicated) Text(s(R.string.web_dedicated_hint), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (reply?.status == "ok" && tabs.isEmpty()) item { Text(s(R.string.web_tabs_empty)) }
        for (g in WebMessages.groupTabs(tabs)) {
            item(key = "h:${g.key}") {
                Text(g.label + " · " + s(if (g.backend == "cdp") R.string.web_backend_dedicated else R.string.web_backend_ext) + " (${g.tabs.size})", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            }
            items(g.tabs, key = { it.id }) { tb ->
                val sel = tb.id == selected
                Card(
                    Modifier.fillMaxWidth().clickable { onPick(tb.id) },
                    colors = CardDefaults.cardColors(containerColor = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(tb.title.ifEmpty { tb.host.ifEmpty { "(제목 없음)" } }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tb.host + tb.path, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val tags = buildList {
                            if (sel) add(s(R.string.web_tab_selected))
                            if (tb.active) add(s(R.string.web_tab_active))
                            if (tb.minimized) add(s(R.string.web_tab_minimized))
                        }
                        if (tags.isNotEmpty()) Text(tags.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        item { Text(s(R.string.web_controls_heading), style = MaterialTheme.typography.titleMedium) }
        if (t == null) {
            item { Text(s(R.string.web_pick_tab)) }
        } else {
            item {
                Text(
                    (tab?.browserName?.ifEmpty { null } ?: s(R.string.web_browser_generic)) + " · " + (tab?.let { WebMessages.backendLabel(it) } ?: ""),
                    style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                )
            }
            item {
                BtnRow(
                    s(R.string.web_scroll_up) to { run(s(R.string.web_scroll_up), { WebMessages.scroll(it, t, "up") }, "scroll", noop) },
                    s(R.string.web_scroll_down) to { run(s(R.string.web_scroll_down), { WebMessages.scroll(it, t, "down") }, "scroll", noop) }, enabled = !busy,
                )
            }
            item {
                BtnRow(
                    s(R.string.web_scroll_top) to { run(s(R.string.web_scroll_top), { WebMessages.scroll(it, t, "top") }, "scroll", noop) },
                    s(R.string.web_scroll_bottom) to { run(s(R.string.web_scroll_bottom), { WebMessages.scroll(it, t, "bottom") }, "scroll", noop) }, enabled = !busy,
                )
            }
            item {
                BtnRow(
                    s(R.string.web_back) to { run(s(R.string.web_back), { WebMessages.back(it, t) }, "back", noop) },
                    s(R.string.web_reload) to { run(s(R.string.web_reload), { WebMessages.reload(it, t) }, "reload", noop) },
                    s(R.string.web_forward) to { run(s(R.string.web_forward), { WebMessages.forward(it, t) }, "forward", noop) }, enabled = !busy,
                )
            }
            item { BtnRow(s(R.string.web_open_url) to onUrl, s(R.string.web_new_tab) to { run(s(R.string.web_new_tab), { WebMessages.newTab(it, null, tab?.windowId) }, "new_tab") { r -> onRefresh(true); r.newTabId?.let(onPick) } }, enabled = !busy) }
            item {
                BtnRow(
                    s(R.string.web_activate) to { run(s(R.string.web_activate), { WebMessages.activate(it, t) }, "activate_tab") { onRefresh(true) } },
                    s(R.string.web_close_tab) to onClose, enabled = !busy,
                )
            }
            if (tab?.minimized == true) item {
                OutlinedButton(onClick = { run(s(R.string.web_activate_restore), { WebMessages.activate(it, t, restore = true) }, "activate_tab") { onRefresh(true) } }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Text(s(R.string.web_activate_restore))
                }
            }
            item {
                Button(onClick = onElements, enabled = !busy, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(s(R.string.web_elements)) }
            }
            if (WebMessages.canOpenDedicated(reply)) item {
                OutlinedButton(
                    onClick = { onDedicated(if (tab != null && tab.backend == "ext" && tab.host.isNotEmpty()) tab.host + tab.path else "") },
                    enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp),
                ) { Text(s(R.string.web_open_dedicated_this)) }
            }
            item {
                OutlinedButton(
                    onClick = { run(s(R.string.web_screenshot), { WebMessages.screenshot(it, t) }, "screenshot") { r -> r.shot?.let(onShot) } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth().height(52.dp),
                ) { Text(s(R.string.web_screenshot)) }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }
}

@Composable
private fun BtnRow(vararg items: Pair<String, () -> Unit>, enabled: Boolean) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, click) in items) {
            Button(onClick = click, enabled = enabled, modifier = Modifier.weight(1f).height(56.dp)) { Text(label, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
        }
    }
}

@Composable
private fun ElementsPane(
    snap: WebMessages.Snapshot?, query: String, busy: Boolean, tab: WebMessages.Tab?, onQuery: (String) -> Unit, onLoad: () -> Unit, onBack: () -> Unit,
    trusted: Boolean, onTrusted: (Boolean) -> Unit, onPick: (WebMessages.Element) -> Unit,
) {
    val ctx = LocalContext.current
    val shown = snap?.let { WebMessages.filter(it.elements, query) }.orEmpty()
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack, modifier = Modifier.height(48.dp)) { Text(stringResource(R.string.web_back_to_tabs)) }
            Button(onClick = onLoad, enabled = !busy, modifier = Modifier.height(48.dp)) { Text(stringResource(R.string.web_elements_load)) }
        }
        Text(
            listOfNotNull(tab?.title?.takeIf { it.isNotEmpty() } ?: tab?.host).firstOrNull().orEmpty(),
            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp),
        )
        OutlinedTextField(
            value = query, onValueChange = onQuery, singleLine = true, label = { Text(stringResource(R.string.web_elements_search)) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        if (tab?.backend == "ext") {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { onTrusted(!trusted) }) {
                Checkbox(checked = trusted, onCheckedChange = onTrusted); Text(stringResource(R.string.web_trusted_click), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (snap != null) Text(stringResource(R.string.web_elements_count, shown.size, snap.elements.size), style = MaterialTheme.typography.labelMedium)
        if (snap != null && snap.truncated) Text(stringResource(R.string.web_elements_truncated), style = MaterialTheme.typography.bodySmall)
        if (snap == null || shown.isEmpty()) {
            Text(stringResource(R.string.web_elements_empty), modifier = Modifier.padding(top = 12.dp))
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(shown, key = { it.n }) { e ->
                    Card(Modifier.fillMaxWidth().clickable(enabled = !busy) { onPick(e) }) {
                        Column(Modifier.padding(12.dp).fillMaxWidth()) {
                            Text(e.label.ifEmpty { ctx.getString(R.string.web_no_name) }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                WebMessages.roleText(e.role) + if (e.kind == "password") " · 비밀번호" else "",
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBar(o: Outcome?, busy: Boolean) {
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                o?.text ?: stringResource(R.string.web_status_idle),
                style = MaterialTheme.typography.bodyMedium,
                color = if (o == null || o.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
            if (o?.retry != null && !busy) Button(onClick = { o.retry.invoke() }, modifier = Modifier.height(48.dp)) { Text(stringResource(R.string.web_retry)) }
        }
    }
}

@Composable
private fun TypeDialog(el: WebMessages.Element, onDismiss: () -> Unit, onSend: (String, Boolean, Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    var enter by remember { mutableStateOf(false) }
    var append by remember { mutableStateOf(false) }
    val tooLong = text.codePointCount(0, text.length) > WebMessages.MAX_TEXT
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.web_type_title) + " · " + el.label.ifEmpty { stringResource(R.string.web_no_name) }) },
        text = {
            Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, label = { Text(stringResource(R.string.web_type_hint)) }, isError = tooLong,
                    supportingText = { Text("${text.codePointCount(0, text.length)} / ${WebMessages.MAX_TEXT}") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Text),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { enter = !enter }) {
                    Checkbox(checked = enter, onCheckedChange = { enter = it }); Text(stringResource(R.string.web_type_enter))
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { append = !append }) {
                    Checkbox(checked = append, onCheckedChange = { append = it }); Text(stringResource(R.string.web_type_append))
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSend(text, enter, append) }, enabled = !tooLong) { Text(stringResource(R.string.web_type_send)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.web_cancel)) } },
    )
}

@Composable
private fun DedicatedDialog(initial: String, onDismiss: () -> Unit, onOpen: (String?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val ok = text.isBlank() || WebMessages.normalizeUrl(text) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.web_open_dedicated)) },
        text = {
            Column {
                Text(stringResource(R.string.web_dedicated_explain), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, singleLine = true, label = { Text(stringResource(R.string.web_url_hint)) },
                    isError = !ok, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onOpen(text.ifBlank { null }) }, enabled = ok) { Text(stringResource(R.string.web_url_open)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.web_cancel)) } },
    )
}

@Composable
private fun UrlDialog(onDismiss: () -> Unit, onOpen: (String, Boolean) -> Unit) {
    var text by remember { mutableStateOf("") }
    val ok = WebMessages.normalizeUrl(text) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.web_url_title)) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true, label = { Text(stringResource(R.string.web_url_hint)) },
                isError = text.isNotBlank() && !ok, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            Row {
                TextButton(onClick = { onOpen(text, true) }, enabled = ok || text.isBlank()) { Text(stringResource(R.string.web_url_in_new)) }
                TextButton(onClick = { onOpen(text, false) }, enabled = ok) { Text(stringResource(R.string.web_url_open)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.web_cancel)) } },
    )
}
