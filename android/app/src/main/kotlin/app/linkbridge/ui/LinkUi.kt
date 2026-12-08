package app.linkbridge.ui

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.linkbridge.R
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.link.AuthHint
import app.linkbridge.core.link.LinkState
import app.linkbridge.core.link.PeerView
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun Context.isIgnoringBatteryOptimizations(): Boolean =
    getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

fun Context.notificationsAllowed(): Boolean =
    Build.VERSION.SDK_INT < 33 || hasPermissions(listOf(Manifest.permission.POST_NOTIFICATIONS))

/** 설정 앱에서 돌아왔을 때(ON_RESUME) 값을 다시 읽게 하는 신호. */
@Composable
fun rememberResumeTick(): Int {
    var tick by remember { mutableIntStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    return tick
}

@Composable
private fun NoticeCard(
    title: String, desc: String, error: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(desc, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}

/**
 * 기기 탭 맨 위 안내 카드들: 상대가 해제함 / 백그라운드 시작 막힘 / 상시 연결 꺼짐 / 알림 거부 / 배터리 설정.
 * 해당될 때만 보이고, 각 카드에는 실제로 동작하는 버튼만 둔다.
 */
@Composable
fun LinkBanners(hasPeers: Boolean, onOpenBattery: () -> Unit) {
    val ctx = LocalContext.current
    val tick = rememberResumeTick()
    val request = rememberPermissionRequester()
    var notifAsked by remember { mutableStateOf(false) }
    val alwaysOn = LinkRuntime.alwaysOn

    LinkRuntime.removedNotice?.let { name ->
        NoticeCard(stringResource(R.string.link_removed_by_peer, name), "") {
            TextButton(onClick = { LinkRuntime.removedNotice = null }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_dismiss)) }
        }
    }
    if (!hasPeers) return
    if (!alwaysOn) {
        NoticeCard(stringResource(R.string.link_off_title), stringResource(R.string.link_off_desc)) {
            Button(onClick = { LinkRuntime.setAlwaysOn(ctx, true) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_turn_on)) }
        }
        return
    }
    if (LinkRuntime.startBlocked) {
        NoticeCard(stringResource(R.string.link_off_title), stringResource(R.string.link_start_blocked), error = true) {
            Button(onClick = { LinkRuntime.ensureStarted(ctx) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_turn_on)) }
        }
    }
    val notifOk = run { tick; ctx.notificationsAllowed() }
    if (!notifOk) {
        NoticeCard(stringResource(R.string.link_notif_perm_title), stringResource(R.string.link_notif_perm_desc)) {
            Button(onClick = {
                notifAsked = true
                request(listOf(Manifest.permission.POST_NOTIFICATIONS)) { granted ->
                    // 두 번 거부하면 시스템 창이 더 안 뜬다: 이때는 앱 설정으로 보낸다.
                    if (!granted) ctx.openAppSettings()
                }
            }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_notif_perm_allow)) }
            OutlinedButton(onClick = { ctx.openAppSettings() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.perm_open_settings)) }
        }
    }
    val batteryOk = run { tick; ctx.isIgnoringBatteryOptimizations() }
    if (!batteryOk) {
        NoticeCard(stringResource(R.string.link_battery_card_title), stringResource(R.string.link_battery_card_desc)) {
            Button(onClick = onOpenBattery, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_battery_open)) }
        }
    }
}

internal fun Modifier.minTouch(): Modifier = this.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)

private val timeFmt get() = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA)

/** 등록된 기기 한 줄: 이름, 상태(🟢/🟡/⚪), 마지막 연결 시각, 상대 앱 버전, 지우기. */
@Composable
fun DeviceStatusCard(
    d: PairedDevice, view: PeerView?, networkAvailable: Boolean, removing: Boolean,
    platformLabel: String, onDelete: () -> Unit,
) {
    val alwaysOn = LinkRuntime.alwaysOn
    val state = view?.state ?: LinkState.OFF
    val statusText = when (state) {
        LinkState.CONNECTED -> R.string.link_state_connected
        LinkState.CONNECTING -> R.string.link_state_connecting
        LinkState.NOT_FOUND -> R.string.link_state_notfound
        LinkState.OFF -> R.string.link_state_off
    }
    val hint: Int? = when {
        state == LinkState.CONNECTED -> null
        view?.authHint == AuthHint.WRONG_IDENTITY -> R.string.link_hint_wrong_identity
        view?.authHint == AuthHint.PEER_REJECTS_US -> R.string.link_hint_rejects
        state == LinkState.OFF -> if (!alwaysOn) R.string.link_hint_off else R.string.link_hint_starting
        !networkAvailable -> R.string.link_hint_nowifi
        state == LinkState.NOT_FOUND -> R.string.link_hint_notfound
        else -> null
    }
    val last = view?.lastConnectedMs
    val lastText = when {
        state == LinkState.CONNECTED -> stringResource(R.string.link_last_now)
        last != null -> stringResource(R.string.link_last_at, timeFmt.format(Date(last)))
        else -> stringResource(R.string.link_last_never)
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(d.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(stringResource(statusText), style = MaterialTheme.typography.titleSmall)
                Text(lastText, style = MaterialTheme.typography.bodySmall)
                view?.peerAppVersion?.let { Text(stringResource(R.string.link_peer_version, it), style = MaterialTheme.typography.bodySmall) }
                Text(
                    "$platformLabel · ${d.fingerprintHex.take(8)}",
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                hint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            if (removing) {
                Text(stringResource(R.string.link_deleting), style = MaterialTheme.typography.bodySmall)
            } else {
                TextButton(onClick = onDelete, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_delete)) }
            }
        }
    }
}

/** 상대에게 아직 못 알린 해제(보류됨). */
@Composable
fun PendingUnpairRow(name: String) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.link_pending_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.link_pending_row, name), style = MaterialTheme.typography.bodySmall)
            if (!LinkRuntime.running) Text(stringResource(R.string.link_pending_engine_off), style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal fun hasPeersFlag(ctx: Context) = LinkPrefs.hasPeers(ctx)
