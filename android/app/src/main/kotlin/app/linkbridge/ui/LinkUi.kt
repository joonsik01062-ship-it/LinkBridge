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
import app.linkbridge.core.link.PeerEndReason
import app.linkbridge.core.link.PeerView
import app.linkbridge.core.relay.RelayPeerReason
import app.linkbridge.core.relay.RelayPeerState
import app.linkbridge.core.relay.RelayPeerView
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.WakeRuntime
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
    var notifDenied by remember { mutableIntStateOf(LinkPrefs.notifDenied(ctx)) }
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
    LinkRuntime.startFailure?.let { f ->
        val reason = when (f) {
            LinkRuntime.StartFailure.KEYSTORE -> R.string.link_start_failed_keystore
            LinkRuntime.StartFailure.PORT -> R.string.link_start_failed_port
            LinkRuntime.StartFailure.FOREGROUND -> R.string.link_start_failed_fg
            LinkRuntime.StartFailure.OTHER -> R.string.link_start_failed_other
        }
        NoticeCard(stringResource(R.string.link_start_failed_title), stringResource(reason), error = true) {
            Button(onClick = { LinkRuntime.ensureStarted(ctx, force = true) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_retry)) }
        }
    }
    if (LinkRuntime.startBlocked && LinkRuntime.startFailure == null) {
        NoticeCard(stringResource(R.string.link_off_title), stringResource(R.string.link_start_blocked), error = true) {
            Button(onClick = { LinkRuntime.ensureStarted(ctx, force = true) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_turn_on)) }
        }
    }
    val notifOk = run { tick; ctx.notificationsAllowed() }
    if (!notifOk) {
        val desc = stringResource(R.string.link_notif_perm_desc) +
            if (notifDenied == 1) "\n" + stringResource(R.string.link_notif_perm_denied_once) else ""
        NoticeCard(stringResource(R.string.link_notif_perm_title), desc) {
            Button(onClick = {
                request(listOf(Manifest.permission.POST_NOTIFICATIONS)) { granted ->
                    if (!granted) {
                        // 첫 거부에는 안내 문구만 보인다. 두 번째 거부부터는 시스템이 창을 더 안 띄우므로 앱 설정을 연다.
                        notifDenied += 1
                        LinkPrefs.setNotifDenied(ctx, notifDenied)
                        if (notifDenied >= 2) ctx.openAppSettings()
                    }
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
    platformLabel: String, onDelete: () -> Unit, relay: RelayPeerView? = null,
) {
    val alwaysOn = LinkRuntime.alwaysOn
    val state = view?.state ?: LinkState.OFF
    val authBad = state != LinkState.CONNECTED && view != null && view.authHint != AuthHint.NONE
    // 같은 Wi-Fi 직접 연결이 없을 때만 인터넷(중계) 경로를 보인다. 직접이 되면 항상 직접이다(상시 병행 없음).
    val relayUp = state != LinkState.CONNECTED && relay?.state == RelayPeerState.CONNECTED
    val relayTrying = state != LinkState.CONNECTED && !relayUp && relay != null &&
        (relay.state == RelayPeerState.CONNECTING || relay.state == RelayPeerState.WAITING_PEER)
    val statusText = when {
        relayUp -> R.string.link_state_relay
        authBad && !relayTrying -> R.string.link_state_auth_failed
        relayTrying && state != LinkState.OFF -> R.string.link_state_connecting
        else -> when (state) {
            LinkState.CONNECTED -> R.string.link_state_connected
            LinkState.CONNECTING -> R.string.link_state_connecting
            LinkState.NOT_FOUND -> R.string.link_state_notfound
            LinkState.OFF -> R.string.link_state_off
        }
    }
    val peerEnd: Int? = when (view?.peerEndReason) {
        PeerEndReason.USER_QUIT_OR_SHUTDOWN -> R.string.link_peer_end_quit
        PeerEndReason.BG_OFF -> R.string.link_peer_end_bgoff
        PeerEndReason.UNPAIR -> R.string.link_peer_end_unpair
        else -> null
    }
    // 연결 안 됨은 ⚪ + 이유 한 줄(노트북 화면과 같은 방식).
    val relayHint: Int? = if (state == LinkState.CONNECTED || relayUp || relay == null) null else when (relay.state) {
        RelayPeerState.NONE -> null
        RelayPeerState.CONNECTING ->
            if (relay.reason == RelayPeerReason.EXCHANGING) R.string.link_hint_relay_exchanging else R.string.link_hint_relay_connecting
        RelayPeerState.WAITING_PEER -> R.string.link_hint_relay_peer_offline
        RelayPeerState.CONNECTED -> null
        RelayPeerState.BLOCKED -> when (relay.reason) {
            RelayPeerReason.NEEDS_LOGIN -> R.string.link_hint_relay_relogin
            RelayPeerReason.QUOTA -> R.string.link_hint_relay_quota
            RelayPeerReason.NO_INTERNET -> R.string.link_hint_relay_nonet
            RelayPeerReason.SERVER_ERROR -> R.string.link_hint_relay_server
            RelayPeerReason.ACCESS_DENIED -> R.string.link_hint_relay_denied
            RelayPeerReason.KEY_PROBLEM -> R.string.link_hint_relay_key
            RelayPeerReason.RATE_LIMITED -> R.string.link_hint_relay_rate_limited
            RelayPeerReason.VERSION_BAD -> R.string.link_hint_relay_version
            else -> null
        }
    }
    val hint: Int? = when {
        state == LinkState.CONNECTED -> null
        relayUp -> null
        view?.authHint == AuthHint.PEER_REJECTS_US -> R.string.link_hint_rejects
        view?.authHint == AuthHint.WRONG_IDENTITY -> R.string.link_hint_wrong_identity
        relayHint != null && alwaysOn -> relayHint // 인터넷 경로를 시도 중이거나 막힌 이유(더 도움이 되는 한 줄)
        state == LinkState.OFF -> when {
            !alwaysOn -> R.string.link_hint_off
            LinkRuntime.startFailure != null || LinkRuntime.startBlocked -> R.string.link_hint_start_failed
            else -> R.string.link_hint_starting
        }
        !networkAvailable -> R.string.link_hint_nowifi
        peerEnd != null -> peerEnd
        state == LinkState.NOT_FOUND -> R.string.link_hint_notfound
        else -> null
    }
    var helpOpen by remember { mutableStateOf(false) }
    val last = view?.lastConnectedMs
    val lastText = when {
        state == LinkState.CONNECTED || relayUp -> stringResource(R.string.link_last_now)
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
                hint?.let {
                    Text(
                        stringResource(it), style = MaterialTheme.typography.bodySmall,
                        color = if (authBad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!removing && state != LinkState.CONNECTED && !relayUp) Text(stringResource(R.string.link_wake_hint), style = MaterialTheme.typography.bodySmall)
                WakeRuntime.texts[d.deviceId.lowercase()]?.let { // "노트북 깨우는 중…" / "깨우지 못했어요(이유)"
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = if (it.startsWith("깨우지")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
                if (state == LinkState.NOT_FOUND && networkAvailable) {
                    TextButton(onClick = { helpOpen = !helpOpen }, modifier = Modifier.minTouch()) {
                        Text(stringResource(if (helpOpen) R.string.link_help_hide else R.string.link_help_show))
                    }
                    if (helpOpen) Text(stringResource(R.string.link_help_body), style = MaterialTheme.typography.bodySmall)
                }
            }
            if (removing) {
                Text(stringResource(R.string.link_deleting), style = MaterialTheme.typography.bodySmall)
            } else {
                Column(horizontalAlignment = Alignment.End) {
                    if (state != LinkState.CONNECTED && !relayUp) {
                        val ctx = LocalContext.current
                        Button(onClick = { WakeRuntime.wake(ctx, d.deviceId) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_wake), maxLines = 1, softWrap = false) }
                    } else if (state == LinkState.CONNECTED) {
                        // 노트북에서 허용 스위치를 바꾼 뒤 새 허용 상태를 다시 받고 싶을 때: 연결을 끊고 바로 다시 연결한다.
                        androidx.compose.material3.OutlinedButton(onClick = { LinkRuntime.reconnect(d.deviceId) }, modifier = Modifier.minTouch()) { Text("다시 연결", maxLines = 1, softWrap = false) }
                    }
                    TextButton(onClick = onDelete, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_delete)) }
                }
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
