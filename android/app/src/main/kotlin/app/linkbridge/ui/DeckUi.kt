@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package app.linkbridge.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ToolDeck

/* 도구 탭 덱의 모양: 바로 쓰기 2열 버튼, 구역 타일, 구역 화면, 접힌 한 줄. 좁은 화면·큰 글씨를 위해 높이는 고정하지 않고 칸은 weight 로 나눈다. */

private val ToolDeck.Zone.color: Color
    get() = when (this) {
        ToolDeck.Zone.SEND -> LB.ZoneSend
        ToolDeck.Zone.FIND -> LB.ZoneFind
        ToolDeck.Zone.GUARD -> LB.ZoneGuard
        ToolDeck.Zone.AUTO -> LB.ZoneAuto
        ToolDeck.Zone.STUDY -> LB.ZoneStudy
        ToolDeck.Zone.CONTROL -> LB.ZoneControl
    }

private val ToolDeck.Zone.icon: ImageVector
    get() = when (this) {
        ToolDeck.Zone.SEND -> Icons.AutoMirrored.Filled.Send
        ToolDeck.Zone.FIND -> Icons.Filled.Search
        ToolDeck.Zone.GUARD -> Icons.Filled.Lock
        ToolDeck.Zone.AUTO -> Icons.Filled.Refresh
        ToolDeck.Zone.STUDY -> Icons.Filled.Edit
        ToolDeck.Zone.CONTROL -> Icons.Filled.PlayArrow
    }

@Composable
private fun ZoneDot(z: ToolDeck.Zone) = Box(Modifier.size(8.dp).background(z.color, CircleShape))

/** 바로 쓰기에 고정·해제하는 별. */
@Composable
fun PinStar(pinned: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.minTouch().semantics { contentDescription = if (pinned) "고정 해제" else "바로 쓰기에 고정" }) {
        Text(if (pinned) "★" else "☆", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
    }
}

/** 바로 쓰기 칸 하나. */
class QuickItem(val title: String, val zone: ToolDeck.Zone, val pinned: Boolean, val onPin: () -> Unit, val onClick: () -> Unit)

/** 바로 쓰기: 2열 큰 버튼. 길게 누르면 고정·해제. */
@Composable
fun QuickGrid(items: List<QuickItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (pair in items.chunked(2)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (it in pair) {
                    OutlinedCard(
                        Modifier.weight(1f).fillMaxHeight()
                            .combinedClickable(role = Role.Button, onLongClickLabel = "바로 쓰기에 고정·해제", onLongClick = it.onPin, onClick = it.onClick),
                        border = BorderStroke(1.dp, LB.Line),
                    ) {
                        Row(Modifier.heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ZoneDot(it.zone)
                            Text((if (it.pinned) "★ " else "") + it.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (pair.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

/** 구역 타일 2열×3줄: 색 선, 아이콘, 개수, 이름, 안에 든 것. */
@Composable
fun ZoneGrid(count: (ToolDeck.Zone) -> Int, onOpen: (ToolDeck.Zone) -> Unit) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (pair in ToolDeck.Zone.entries.chunked(2)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (z in pair) {
                    OutlinedCard(Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button) { onOpen(z) }, border = BorderStroke(1.dp, LB.Line)) {
                        Box(Modifier.fillMaxWidth().height(2.dp).background(z.color))
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) { Icon(z.icon, contentDescription = null, tint = z.color) }
                                Text("${count(z)}개", style = MaterialTheme.typography.labelMedium, color = LB.TextMuted, maxLines = 1)
                            }
                            Text(z.title, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                            Text(z.examples, style = MaterialTheme.typography.bodySmall, color = LB.TextMuted, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** 구역 하나만 보이는 화면: 위에 ← 와 구역 이름(고정), 아래 스크롤. */
@Composable
fun ZonePage(zone: ToolDeck.Zone, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onBack, modifier = Modifier.minTouch().semantics { contentDescription = "뒤로" }) { Text("←", style = MaterialTheme.typography.titleLarge) }
            ZoneDot(zone)
            Text(zone.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(zone.color.copy(alpha = 0.5f)))
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
        )
    }
}

/**
 * 기능 한 줄: 접힌 상태는 이름 + 짧은 설명 + 상태 점 + 별. 누르면 그 자리에서 카드가 펼쳐진다. 길게 누르면 고정·해제.
 * [zoneLabel]은 찾기 결과에서 어느 구역인지 보일 때 쓴다(그때는 누르면 화면 가득 연다).
 */
@Composable
fun DeckRow(
    e: HubEntry, expanded: Boolean, pinned: Boolean, onToggle: () -> Unit, onPin: () -> Unit,
    zoneLabel: String? = null, content: @Composable () -> Unit,
) {
    val a = rememberAvailability(e.need)
    val into = remember { BringIntoViewRequester() }
    // 위쪽에서 펼쳐져 있던 줄이 접히면 누른 줄이 화면 밖으로 밀릴 수 있어 다시 보이게 한다.
    LaunchedEffect(expanded) { if (expanded) { withFrameNanos { }; into.bringIntoView() } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedCard(
            Modifier.fillMaxWidth().bringIntoViewRequester(into)
                .semantics { if (zoneLabel == null) stateDescription = if (expanded) "펼쳐짐" else "접힘" }
                .combinedClickable(role = Role.Button, onLongClickLabel = "바로 쓰기에 고정·해제", onLongClick = onPin, onClick = onToggle),
            border = BorderStroke(1.dp, if (expanded) MaterialTheme.colorScheme.primary else LB.Line),
        ) {
            Row(Modifier.heightIn(min = 56.dp).padding(start = 14.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier.size(8.dp).background(if (a.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error, CircleShape)
                        .semantics { contentDescription = app.linkbridge.core.FeatureAvailability.badge(a) },
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(e.title, style = MaterialTheme.typography.titleMedium)
                    Text(e.purpose, style = MaterialTheme.typography.bodySmall, color = LB.TextMuted, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                    if (zoneLabel != null) Text(zoneLabel, style = MaterialTheme.typography.labelSmall, color = LB.TextMuted)
                }
                PinStar(pinned, onPin)
            }
        }
        if (expanded) {
            if (!a.ready) StatusLine(a)
            content()
        }
    }
}

/** 합친 줄의 두 방식 고르기. 마지막에 고른 것을 기억한다. */
@Composable
private fun TwoModes(key: String, first: String, second: String, a: @Composable () -> Unit, b: @Composable () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { ctx.applicationContext.getSharedPreferences("hub_mode", android.content.Context.MODE_PRIVATE) }
    var useSecond by rememberSaveable { mutableStateOf(prefs.getBoolean(key, false)) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, value) in listOf(first to false, second to true)) {
                val pick = { useSecond = value; prefs.edit().putBoolean(key, value).apply() }
                val mod = Modifier.weight(1f).heightIn(min = 48.dp).semantics { stateDescription = if (useSecond == value) "선택됨" else "선택 안 됨" }
                if (useSecond == value) androidx.compose.material3.Button(onClick = pick, modifier = mod) { Text(label, maxLines = 2) }
                else OutlinedButton(onClick = pick, modifier = mod) { Text(label, maxLines = 2) }
            }
        }
        if (useSecond) b() else a()
    }
}

/** 카드 아래에 접어 두는 덧붙임. */
@Composable
private fun Fold(label: String, content: @Composable () -> Unit) {
    var open by rememberSaveable(label) { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.fillMaxWidth().minTouch()) { Text(label + if (open) " ▴" else " ▾") }
    if (open) content()
}

@Composable
fun ColorCard() = TwoModes("color_live", "사진으로", "실시간", { app.linkbridge.ui.tools.ColorPickCard() }, { app.linkbridge.ui.tools.cam.LiveColorCard() })

@Composable
fun ObjectCard() = TwoModes("object_photo", "QR로", "사진 인식으로", { app.linkbridge.ui.tools.ObjectShortcutCard() }, { app.linkbridge.ui.tools.cam.ObjectImageCard() })

@Composable
fun SchedCard() = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    app.linkbridge.ui.tools.PowerCard()
    Fold("말로 규칙 만들기") { app.linkbridge.ui.tools.VoiceRuleCard() }
}

@Composable
fun VaultWithAdmin() = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    app.linkbridge.ui.tools.VaultCard()
    Fold("관리(보관본 지우기·검사)") { app.linkbridge.ui.tools.VaultAdminCard() }
}
