package app.linkbridge.ui.tools

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.minTouch

/** 알림이 꺼져 있으면 경보·끝남·조건 알림이 오지 않으니 허용을 권하는 카드(켜져 있으면 아무것도 안 그린다). */
@Composable
fun ToolsBNotifyNotice() {
    val ctx = LocalContext.current
    var asked by remember { mutableIntStateOf(0) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { asked++ }
    if (asked >= 0 && !ToolsBHub.notificationsOk(ctx)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("알림이 꺼져 있어요. 경보·끝남·조건 알림을 받으려면 알림을 허용해 주세요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                if (Build.VERSION.SDK_INT >= 33) {
                    Button(onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("알림 허용하기") }
                }
            }
        }
    }
}

/** 노트북이 폰에 보낸 최근 알림 목록(없으면 아무것도 안 그린다). */
@Composable
fun ToolsBRecentCard() {
    if (ToolsBHub.recent.isNotEmpty()) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("최근 알림", style = MaterialTheme.typography.titleMedium)
                ToolsBHub.recent.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                OutlinedButton(onClick = { ToolsBHub.clearRecent() }, modifier = Modifier.minTouch()) { Text("목록 지우기") }
            }
        }
    }
}
