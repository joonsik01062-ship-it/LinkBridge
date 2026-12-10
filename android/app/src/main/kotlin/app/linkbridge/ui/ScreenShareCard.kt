package app.linkbridge.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import app.linkbridge.link.ScreenSource
import app.linkbridge.link.ScreenSourcePrefs
import app.linkbridge.link.UrlReaderService

/** 전송 탭의 "노트북이 폰 화면 보기·조작" 카드: 허용 스위치, 조작에 필요한 접근성 상태, 진행 중이면 끝내기. */
@Composable
fun ScreenShareCard() {
    val ctx = LocalContext.current
    val tick = rememberResumeTick()
    var enabled by remember { mutableStateOf(ScreenSourcePrefs.enabled(ctx)) }
    val a11y = run { tick; UrlReaderService.isEnabled(ctx) }
    val active = ScreenSource.active
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.screenshare_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.screenshare_desc), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = enabled, onCheckedChange = { enabled = it; ScreenSourcePrefs.setEnabled(ctx, it); if (!it) ScreenSource.userStop() })
                Text(stringResource(R.string.screenshare_switch), style = MaterialTheme.typography.bodyLarge)
            }
            if (!a11y) {
                Text(stringResource(R.string.screenshare_need_a11y), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                OutlinedButton(
                    onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    modifier = Modifier.minTouch(),
                ) { Text(stringResource(R.string.screenshare_open_a11y)) }
            }
            if (active) {
                Text(stringResource(R.string.screenshare_active), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { ScreenSource.userStop() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.screenshare_stop)) }
            }
        }
    }
}
