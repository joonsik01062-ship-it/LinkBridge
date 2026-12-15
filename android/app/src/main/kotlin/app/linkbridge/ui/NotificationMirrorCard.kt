package app.linkbridge.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.link.NotificationMirrorPrefs
import app.linkbridge.link.NotificationMirrorService

/** 설정 탭: 폰 알림을 노트북에 보여 주기(기본 켜짐, 앱별로 끌 수 있다). */
@Composable
fun NotificationMirrorCard() {
    val ctx = LocalContext.current
    val tick = rememberResumeTick() // 시스템 설정에서 허용하고 돌아오면 다시 읽는다
    val granted = run { tick; NotificationMirrorService.accessGranted(ctx) }
    var on by remember { mutableStateOf(NotificationMirrorPrefs.enabled(ctx)) }
    var msgBody by remember { mutableStateOf(NotificationMirrorPrefs.messengerBody(ctx)) }
    var syncDismiss by remember { mutableStateOf(NotificationMirrorPrefs.syncDismissFromLaptop(ctx)) }
    var replyOn by remember { mutableStateOf(NotificationMirrorPrefs.replyFromLaptop(ctx)) }
    var version by remember { mutableStateOf(0) }
    val apps = run { version; tick; NotificationMirrorPrefs.seenApps(ctx).toList().sortedBy { it.second } }
    val disabled = run { version; NotificationMirrorPrefs.disabledApps(ctx) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.nm_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.nm_desc), style = MaterialTheme.typography.bodyMedium)
            if (!granted) {
                Text(stringResource(R.string.nm_need_access), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                Button(onClick = { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }, modifier = Modifier.minTouch()) {
                    Text(stringResource(R.string.nm_open_access))
                }
            } else {
                Text(stringResource(R.string.nm_access_ok), style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.nm_switch), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = { on = it; NotificationMirrorPrefs.setEnabled(ctx, it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.nm_messenger), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = msgBody, onCheckedChange = { msgBody = it; NotificationMirrorPrefs.setMessengerBody(ctx, it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("노트북에서 알림을 닫으면 폰에서도 닫기 (폰에서 닫은 것은 항상 노트북에도 반영돼요)", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = syncDismiss, onCheckedChange = { syncDismiss = it; NotificationMirrorPrefs.setSyncDismissFromLaptop(ctx, it) })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("노트북에서 알림에 빠른 답장 허용 (답장 칸이 있는 알림만, 메신저는 내용 보내기를 켠 경우만)", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = replyOn, onCheckedChange = { replyOn = it; NotificationMirrorPrefs.setReplyFromLaptop(ctx, it) })
            }
            Text(stringResource(R.string.nm_stats, NotificationMirrorPrefs.sent(ctx), NotificationMirrorPrefs.blocked(ctx)), style = MaterialTheme.typography.bodySmall)
            if (apps.isNotEmpty()) {
                Text(stringResource(R.string.nm_apps), style = MaterialTheme.typography.bodyLarge)
                for ((pkg, name) in apps) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Switch(checked = pkg !in disabled, onCheckedChange = { NotificationMirrorPrefs.setAppEnabled(ctx, pkg, it); version++ })
                    }
                }
            }
        }
    }
}
