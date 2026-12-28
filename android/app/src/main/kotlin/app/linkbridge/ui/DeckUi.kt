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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ToolDeck

/* 도구 탭 덱의 모양: 바로 쓰기 2열 버튼, 구역 타일, 구역 화면, 기능 줄. 좁은 화면·큰 글씨를 위해 높이는 고정하지 않고 칸은 weight 로 나눈다. */

private val ToolDeck.Zone.icon: ImageVector
    get() = when (this) {
        ToolDeck.Zone.SEND -> Icons.AutoMirrored.Filled.Send
        ToolDeck.Zone.FIND -> Icons.Filled.Search
        ToolDeck.Zone.GUARD -> Icons.Filled.Lock
        ToolDeck.Zone.AUTO -> Icons.Filled.Refresh
        ToolDeck.Zone.STUDY -> Icons.Filled.Edit
        ToolDeck.Zone.CONTROL -> Icons.Filled.PlayArrow
    }

/** 줄·바로 쓰기의 아이콘(기능 아이디, 조종 도구는 "ctl:…"). */
internal fun featureIcon(id: String): ImageVector = when (ToolDeck.part(id)) {
    "bigsend", "pagesend", "ctl:cmd" -> Icons.AutoMirrored.Filled.Send
    "pushinbox" -> Icons.Filled.MailOutline
    "pocket", "clipsend" -> Icons.AutoMirrored.Filled.List
    "textcap", "signature" -> Icons.Filled.Create
    "dictation", "ctl:voice", "ctl:audio", "noise" -> Icons.Filled.Notifications
    "preflight", "doctor" -> Icons.Filled.CheckCircle
    "throw" -> Icons.AutoMirrored.Filled.ArrowForward
    "cutout", "color", "object" -> Icons.Filled.Face
    "find" -> Icons.Filled.Search
    "snap", "ctl:windows", "ctl:layout" -> Icons.Filled.Home
    "approve" -> Icons.Filled.Lock
    "vault" -> Icons.Filled.Star
    "guard" -> Icons.Filled.Warning
    "watch" -> Icons.Filled.Done
    "perf" -> Icons.Filled.Build
    "rescue" -> Icons.Filled.Favorite
    "focus", "ctl:touchpad", "ctl:remote" -> Icons.Filled.Phone
    "posture" -> Icons.Filled.Person
    "sched", "notice" -> Icons.Filled.DateRange
    "capsule" -> Icons.Filled.Refresh
    "macro", "ctl:fx" -> Icons.Filled.PlayArrow
    "sticker" -> Icons.Filled.Place
    "coach", "quiz" -> Icons.Filled.Edit
    "errorhelper" -> Icons.Filled.Info
    "ctl:web" -> Icons.Filled.Share
    "ctl:keys" -> Icons.Filled.Menu
    "handremote", "knock", "ctl:future" -> Icons.Filled.ThumbUp
    "ctl:holo" -> Icons.Filled.AccountBox
    else -> Icons.Filled.Settings
}

/** 바로 쓰기에 고정·해제하는 별. */
@Composable
fun PinStar(pinned: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.minTouch().semantics { contentDescription = if (pinned) "고정 해제" else "바로 쓰기에 고정" }) {
        Text(if (pinned) "★" else "☆", style = MaterialTheme.typography.titleMedium, maxLines = 1, softWrap = false)
    }
}

/** 바로 쓰기 칸 하나. */
class QuickItem(val id: String, val title: String, val onPin: () -> Unit, val onClick: () -> Unit)

/** 바로 쓰기: 2열 큰 버튼(아이콘+이름). 길게 누르면 고정·해제. */
@Composable
fun QuickGrid(items: List<QuickItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (pair in items.chunked(2)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (it in pair) {
                    Card(
                        Modifier.weight(1f).fillMaxHeight()
                            .combinedClickable(role = Role.Button, onLongClickLabel = "바로 쓰기에 고정·해제", onLongClick = it.onPin, onClick = it.onClick),
                    ) {
                        Row(Modifier.heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(featureIcon(it.id), contentDescription = null, modifier = Modifier.size(24.dp), tint = LB.TextMuted)
                            Text(it.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (pair.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

/** 구역 타일 3열×2줄: 큰 아이콘과 짧은 이름만. */
@Composable
fun ZoneGrid(onOpen: (ToolDeck.Zone) -> Unit) {
    Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        for (row in ToolDeck.Zone.entries.chunked(3)) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (z in row) {
                    Column(
                        Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button) { onOpen(z) }.padding(vertical = 14.dp, horizontal = 2.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(z.icon, contentDescription = null, modifier = Modifier.size(36.dp), tint = LB.Accent)
                        Text(z.title, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center, maxLines = 2)
                    }
                }
            }
        }
    }
}

/** 구역 아래쪽의 덜 쓰는 것 접기·펴기. */
@Composable
fun MoreToggle(open: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth().minTouch().semantics { stateDescription = if (open) "펼쳐짐" else "접힘" }) {
        Text(if (open) "접기 ▴" else "더 보기 ▾")
    }
}

/** 구역 하나만 보이는 화면: 위에 ← 와 구역 이름(고정), 아래 스크롤. */
@Composable
fun ZonePage(zone: ToolDeck.Zone, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ExitButton(onClick = onBack, label = ExitLabels.BACK)
            Text(zone.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(LB.Line))
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
        )
    }
}

/**
 * 기능 한 줄: 접힌 상태는 아이콘 + 이름(못 쓰면 빨간 점, 고정했으면 ★). 누르면 그 자리에서 설명과 카드가 펼쳐진다. 길게 누르면 고정·해제.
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
        Row(
            Modifier.fillMaxWidth().bringIntoViewRequester(into)
                .semantics { if (zoneLabel == null) stateDescription = if (expanded) "펼쳐짐" else "접힘" }
                .combinedClickable(role = Role.Button, onLongClickLabel = "바로 쓰기에 고정·해제", onLongClick = onPin, onClick = onToggle)
                .heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(featureIcon(e.id), contentDescription = null, modifier = Modifier.size(26.dp), tint = if (expanded) LB.Accent else LB.TextMuted)
            Column(Modifier.weight(1f)) {
                Text(if (zoneLabel == null) bigTitle(e) else e.title, style = MaterialTheme.typography.titleMedium)
                if (zoneLabel != null) Text(zoneLabel, style = MaterialTheme.typography.labelSmall, color = LB.TextMuted)
            }
            if (!a.ready) Box(
                Modifier.size(8.dp).background(MaterialTheme.colorScheme.error, CircleShape)
                    .semantics { contentDescription = app.linkbridge.core.FeatureAvailability.badge(a) },
            )
            if (expanded) PinStar(pinned, onPin) else if (pinned) Text("★", style = MaterialTheme.typography.labelMedium, color = LB.TextMuted)
        }
        if (expanded) {
            Text(bigPurpose(e), style = MaterialTheme.typography.bodyMedium, color = LB.TextMuted)
            // 작은 기능을 품은 줄은 고른 것의 상태를 [content] 안에서 보인다.
            if (!a.ready && ToolDeck.partsOf(e.id).size == 1) StatusLine(a)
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
fun PageWithSearch() = TwoModes("page_search", "보던 페이지", "주소·검색어", { PageSendCard() }, { app.linkbridge.ui.tools.OpenSearchCard() })

@Composable
fun CapsuleWithBaton() = TwoModes("capsule_baton", "저장·복원", "목록만(바통)", { app.linkbridge.ui.tools.CapsuleCard() }, { app.linkbridge.ui.tools.BatonCard() })

@Composable
fun SpeechAll() = TwoModes("speech_script", "타이머", "슬라이드·대본", { app.linkbridge.ui.tools.SpeechCoachTool() }, { app.linkbridge.ui.tools.PresentationCoachCard() })

@Composable
fun FindAll() = TwoModes("find_summon", "찾기·질문", "지문으로 가져오기", { app.linkbridge.ui.tools.FindCard() }, { app.linkbridge.ui.tools.SummonCard() })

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
