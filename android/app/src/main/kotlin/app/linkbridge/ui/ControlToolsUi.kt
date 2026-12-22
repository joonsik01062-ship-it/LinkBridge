package app.linkbridge.ui

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.linkbridge.ControlCardsActivity
import app.linkbridge.R
import app.linkbridge.core.ToolDeck
import app.linkbridge.ScreenViewerActivity
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ScreenViewer
import kotlinx.coroutines.delay

/** 화면 열기(노트북 화면 보기)가 켜져 있는가. 화면에서 읽으면 1초마다 갱신된다. */
@Composable
fun rememberViewerActive(): Boolean {
    var on by remember { mutableStateOf(ScreenViewer.active) }
    LaunchedEffect(Unit) { while (true) { on = ScreenViewer.active; delay(1000) } }
    return on
}

/** 화면 열기가 켜져 있으면 보이는 배너: 눌러서 화면 보기로 돌아간다. 도구·조종 탭 맨 위에 둔다. */
@Composable
fun ScreenOpenBanner() {
    val ctx = LocalContext.current
    if (!rememberViewerActive()) return
    Card(Modifier.fillMaxWidth().clickable(role = Role.Button) { if (ScreenViewer.active) ctx.startActivity(ScreenViewerActivity.resumeIntent(ctx)) }) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("화면 열기가 켜져 있어요", style = MaterialTheme.typography.titleMedium)
                Text("눌러서 노트북 화면 보기로 돌아가요. '조종' 구역에서는 화면을 켜 둔 채 쓸 수 있는지 줄마다 표시돼요.", style = MaterialTheme.typography.bodySmall)
            }
            FilledTonalButton(onClick = { if (ScreenViewer.active) ctx.startActivity(ScreenViewerActivity.resumeIntent(ctx)) }, modifier = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp)) { Text("돌아가기", maxLines = 1, softWrap = false) }
        }
    }
}

private fun directDevice() = LinkRuntime.reachable().firstOrNull { !it.viaRelay }

/** 화면 열기가 꺼져 있을 때 [키보드·단축키]를 누르면: 화면 열기를 시작한다(조종 탭의 [화면 열기]와 같은 규칙). */
private fun startScreen(ctx: Context) {
    if (busyNow()) { android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show(); return }
    val reach = LinkRuntime.reachable().filter { !it.viaRelay }
    val viewer = reach.firstOrNull { LinkRuntime.screenSupport(it.deviceId).first }
    val pad = reach.firstOrNull { LinkRuntime.screenSupport(it.deviceId).second }
    when {
        viewer != null -> ctx.startActivity(ScreenViewerActivity.intent(ctx, viewer.deviceId, true))
        pad != null -> ctx.startActivity(app.linkbridge.TouchpadActivity.intent(ctx, pad.deviceId))
    }
}

/** 조종 도구 한 줄을 연다. 최근 쓴 기능에도 남긴다(아이디는 "ctl:" + 도구 아이디). */
internal fun openControlTool(ctx: Context, t: ControlTools.Tool) {
    HubPrefs.pushRecent(ctx, "ctl:" + t.id)
    open(ctx, t)
}

private fun open(ctx: Context, t: ControlTools.Tool) {
    when (t.via) {
        // 세션 상태는 누른 시점에 다시 읽는다(화면에 그려진 값은 최대 1초 낡을 수 있다).
        ControlTools.Via.RING -> if (ScreenViewer.active) ctx.startActivity(ScreenViewerActivity.resumeIntent(ctx)) else startScreen(ctx)
        ControlTools.Via.CARDS -> ctx.startActivity(ControlCardsActivity.intent(ctx, t.target))
        ControlTools.Via.ACTIVITY -> {
            val d = directDevice()
            val i = d?.let { DialMenuView.build(ctx, t.target, it.deviceId) }
            if (i == null) android.widget.Toast.makeText(ctx, R.string.dial_open_failed, android.widget.Toast.LENGTH_LONG).show()
            else if (t.target == RingCatalog.CLS_PAD && busyNow()) android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show()
            else {
                if (t.id == "future" || t.id == "future_air") i.putExtra(app.linkbridge.TouchpadActivity.EXTRA_FUTURE, t.id)
                ctx.startActivity(i)
            }
        }
    }
}

/**
 * '조종' 구역의 조종 도구 줄: 조종과 관련된 기능을 한 곳에 모은 줄들. 줄을 한 번 누르면 바로 그 기능 화면으로 간다(두 번 누르지 않는다).
 * 화면 열기가 켜져 있으면 줄마다 '여기서 바로 가기' 또는 회색 + '함께 쓸 수 없음: …' 이유가 붙는다.
 */
@Composable
fun ControlToolsSection(pins: List<String>, onPin: (String) -> Unit, onOpened: () -> Unit, filter: ((ControlTools.Tool) -> Boolean)? = null) {
    val viewerActive = rememberViewerActive()
    val tools = ControlTools.ALL.filter { filter?.invoke(it) ?: true }
    for (t in tools) {
        val id = ToolDeck.CONTROL_PREFIX + t.id
        ControlToolRow(t, viewerActive, pinned = id in pins, onPin = { onPin(id) }, onOpened = onOpened)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ControlToolRow(t: ControlTools.Tool, viewerActive: Boolean, pinned: Boolean, onPin: () -> Unit, onOpened: () -> Unit) {
    val ctx = LocalContext.current
    val need = if (t.features.isEmpty() && t.laptopSwitch.isEmpty()) null else Need(t.features, t.laptopSwitch, t.laptopWhere)
    val a = rememberAvailability(need)
    val st = ControlTools.status(t, viewerActive)
    val conflict = st as? ControlTools.Status.Conflict
    val go = { openControlTool(ctx, t); onOpened() }
    // 누르면 바로 열고(함께 못 쓰는 때는 아무 일 없음), 길게 누르면 바로 쓰기에 고정·해제한다.
    OutlinedCard(
        Modifier.fillMaxWidth().alpha(if (conflict != null) 0.55f else 1f)
            .combinedClickable(role = Role.Button, onLongClickLabel = "바로 쓰기에 고정·해제", onLongClick = onPin) { if (conflict == null) go() },
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(t.title, style = MaterialTheme.typography.titleMedium)
                    Text(t.purpose, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (conflict == null) FilledTonalButton(onClick = go, modifier = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp)) {
                    Text(if (t.via == ControlTools.Via.RING) (if (viewerActive) "돌아가기" else "화면 열기") else "열기", maxLines = 1, softWrap = false)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    when (st) {
                        is ControlTools.Status.Conflict -> Text(st.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        is ControlTools.Status.GoHere -> Text("● " + st.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        ControlTools.Status.Normal -> StatusLine(a)
                    }
                }
                PinStar(pinned, onPin)
            }
        }
    }
}
