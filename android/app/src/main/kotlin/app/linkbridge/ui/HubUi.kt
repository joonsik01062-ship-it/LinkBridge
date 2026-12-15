@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.linkbridge.core.FeatureAvailability
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime

/*
 * 조종·도구 탭이 함께 쓰는 틀. 기능 카드(기존 @Composable)는 그대로 두고, 이 틀이 "머리줄(이름·한 줄 설명·상태)"과 접고 펴기를 맡는다.
 * 규칙: 머리줄은 항상 같은 모양, 카드 본문(긴 설명 포함)은 펼쳤을 때만 보인다. 한 번에 하나만 펼친다.
 */

/** 기능이 노트북에서 필요로 하는 것. [features] 중 하나라도 노트북이 알리면 쓸 수 있다. */
class Need(
    val features: List<String> = emptyList(),
    val laptopSwitch: String = "",
    val laptopWhere: String = "",
    val needsDirect: Boolean = true,
)

/** 한 기능. [need]가 null이면 노트북 없이 폰만으로 되는 기능. [keywords]는 찾기 상자용 덧붙임 낱말. */
class HubEntry(
    val id: String,
    val title: String,
    val purpose: String,
    val keywords: String = "",
    val need: Need? = null,
    val content: @Composable () -> Unit,
) {
    fun withContent(c: @Composable () -> Unit) = HubEntry(id, title, purpose, keywords, need, c)
}

/** 도구 탭의 묶음 한 개. */
class HubCategory(val id: String, val title: String, val desc: String, val entries: List<HubEntry>)

/** 지금 연결 상태로 [need]를 쓸 수 있는지(화면 상태를 읽으므로 연결이 바뀌면 다시 그려진다). */
@Composable
fun rememberAvailability(need: Need?): FeatureAvailability.Result {
    val ctx = LocalContext.current
    if (need == null) return FeatureAvailability.evaluate(needsLaptop = false, hasPaired = true, direct = false)
    val reach = LinkRuntime.reachable()
    val directs = reach.filter { !it.viaRelay }
    val hasPaired = reach.isNotEmpty() || LinkRuntime.registered().isNotEmpty() || LinkPrefs.hasPeers(ctx)
    val advertised = need.features.isEmpty() ||
        directs.any { r -> LinkRuntime.peerFeatures(r.deviceId)?.any { it in need.features } == true }
    return FeatureAvailability.evaluate(
        needsLaptop = true, hasPaired = hasPaired, direct = directs.isNotEmpty(), viaRelay = reach.isNotEmpty(),
        advertised = advertised, needsDirect = need.needsDirect, laptopSwitch = need.laptopSwitch, laptopWhere = need.laptopWhere,
        // 알림이 곧 허용 켜짐인 기능은 5가지뿐이다. 나머지는 스위치가 꺼져도 알리므로 '지원함'으로만 말한다.
        hidesWhenOff = need.features.isEmpty() || need.features.any { it in FeatureAvailability.HIDES_WHEN_OFF },
        laptopOs = directs.firstOrNull()?.let { LinkRuntime.peerPlatform(it.deviceId) }?.let { osName(it) }.orEmpty(),
    )
}

private fun osName(p: app.linkbridge.core.Platform): String = when (p) {
    app.linkbridge.core.Platform.MACOS -> "맥"
    app.linkbridge.core.Platform.WINDOWS -> "윈도"
    else -> ""
}

/** 자주 쓰는 기능 기록(폰 안에만 저장, 펼친 횟수). */
object HubPrefs {
    private fun p(c: Context) = c.applicationContext.getSharedPreferences("hub_use", Context.MODE_PRIVATE)
    fun bump(c: Context, id: String) = p(c).edit().putInt(id, p(c).getInt(id, 0) + 1).apply()
    private fun pins(c: Context) = c.applicationContext.getSharedPreferences("hub_pins", Context.MODE_PRIVATE)
    fun pinned(c: Context): List<String> = pins(c).getString("ids", "")!!.split(',').filter { it.isNotEmpty() }
    fun togglePin(c: Context, id: String) {
        val l = pinned(c).toMutableList()
        if (!l.remove(id)) l += id
        pins(c).edit().putString("ids", l.joinToString(",")).apply()
    }
    fun counts(c: Context): Map<String, Int> = p(c).all.mapNotNull { (k, v) -> (v as? Int)?.takeIf { it > 0 }?.let { k to it } }.toMap()
    /** 고정한 것 먼저, 그다음 많이 편 순서. */
    fun top(c: Context, n: Int): List<String> = app.linkbridge.core.FrequentRank.pick(pinned(c), counts(c), n)
}

/** 카드가 도구·조종 틀 안에서 펼쳐져 있는가(그러면 카드 안 제목은 숨기고 긴 설명은 [자세히]로 접는다). */
val LocalHubEmbedded = compositionLocalOf { false }

/** 지금 어느 기능 안인지(실행 중 표시가 어느 기능의 것인지 알리는 데 쓴다). */
val LocalEntryId = compositionLocalOf<String?> { null }

/** 카드 안의 제목: 틀 안에서는 머리줄에 이미 있으므로 그리지 않는다. */
@Composable
fun HubTitle(text: String, style: TextStyle = MaterialTheme.typography.titleMedium, color: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    if (!LocalHubEmbedded.current) Text(text, style = style, color = color, modifier = modifier)
}

/** 카드 안의 긴 설명: 틀 안에서는 [자세히] 아래에 접어 둔다. */
@Composable
fun HubDesc(text: String, style: TextStyle = MaterialTheme.typography.bodyMedium, color: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    if (!LocalHubEmbedded.current) { Text(text, style = style, color = color, modifier = modifier); return }
    var open by rememberSaveable(text) { mutableStateOf(false) }
    Column {
        TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (open) "자세히 ▲" else "자세히 ▼") }
        if (open) Text(text, style = style, color = color, modifier = modifier)
    }
}

/** 지금 센서·마이크 등을 쓰고 있는 기능의 표시(카드를 접어도 위쪽 띠에 남는다). */
object LiveMarks {
    val active = mutableStateMapOf<Any, Pair<String, String?>>()
}

@Composable
fun LiveMark(text: String) {
    val id = LocalEntryId.current
    val key = remember { Any() }
    DisposableEffect(text, id) {
        LiveMarks.active[key] = text to id
        onDispose { LiveMarks.active.remove(key) }
    }
}

/** 도구 맨 위 띠: 접혀 있어도 돌고 있는 센서·마이크 기능을 보여 주고, 눌러서 그 기능을 펼쳐 끌 수 있게 한다. */
@Composable
fun LiveStrip(onOpen: (String) -> Unit) {
    val items = LiveMarks.active.values.toList()
    if (items.isEmpty()) return
    Card(Modifier.fillMaxWidth(), colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("지금 동작 중", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            for ((text, id) in items) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("● $text", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                    if (id != null) TextButton(onClick = { onOpen(id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("열어서 끄기") }
                }
            }
        }
    }
}

/** 탭 한 장의 바탕: 제목, 한 줄 안내, 스크롤되는 본문. */
@Composable
fun HubPage(title: String, sub: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Text(sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        content()
    }
}

/** 탭 안의 구역 제목(펼치는 것이 아니라 그냥 제목). */
@Composable
fun HubSectionTitle(title: String, desc: String) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        Text(desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StatusChip(a: FeatureAvailability.Result) {
    val blocked = !a.ready
    Surface(
        color = if (blocked) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            FeatureAvailability.badge(a),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (blocked) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/** 기능 한 줄. 접힌 상태: 이름 + 한 줄 설명 + 상태. 펼친 상태: 접기 줄 + 기존 카드. */
@Composable
fun HubEntryCard(e: HubEntry, expanded: Boolean, onToggle: () -> Unit, categoryLabel: String? = null, pinned: Boolean = false, onPin: (() -> Unit)? = null) {
    val a = rememberAvailability(e.need)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggle)
                    .semantics { stateDescription = if (expanded) "펼쳐짐" else "접힘" }
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (expanded) {
                        Text(e.title, style = MaterialTheme.typography.titleMedium)
                        Text("눌러서 접기", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    } else {
                        Text(e.title, style = MaterialTheme.typography.titleMedium)
                        Text(e.purpose, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (categoryLabel != null) Text(categoryLabel, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                StatusChip(a)
                Text(if (expanded) "▲" else "▼", style = MaterialTheme.typography.titleMedium)
            }
            if (!a.ready) {
                Text(
                    a.text,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (expanded) {
                Column(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onPin != null) TextButton(onClick = onPin, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (pinned) "★ 자주 쓰는 기능에서 빼기" else "☆ 자주 쓰는 기능에 고정") }
                    CompositionLocalProvider(LocalHubEmbedded provides true, LocalEntryId provides e.id) { e.content() }
                }
            }
        }
    }
}

/** 도구 탭의 묶음 머리: 이름 + 한 줄 설명 + 개수. 열려 있으면 안쪽([content])에 기능 줄들이 나온다. */
@Composable
fun HubCategoryCard(cat: HubCategory, open: Boolean, onToggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .clickable(role = Role.Button, onClick = onToggle)
                    .semantics { stateDescription = if (open) "펼쳐짐" else "접힘" }
                    .heightIn(min = 64.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(cat.title, style = MaterialTheme.typography.titleMedium)
                    Text(cat.desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("${cat.entries.size}개", style = MaterialTheme.typography.labelMedium)
                Text(if (open) "▲" else "▼", style = MaterialTheme.typography.titleMedium)
            }
            if (open) Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

/** 눌러서 바로 펼치는 작은 칩 줄(자주 쓰는 기능). */
@Composable
fun HubChipRow(items: List<Pair<String, () -> Unit>>) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, go) in items) {
            androidx.compose.material3.AssistChip(onClick = go, label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}

/** 접고 펴기 상태를 한 군데서 쓰기 위한 도우미: 같은 id를 다시 누르면 접는다. */
fun toggled(current: String?, id: String): String? = if (current == id) null else id
