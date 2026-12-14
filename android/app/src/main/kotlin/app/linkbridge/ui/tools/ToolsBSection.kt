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

/** 도구 탭 구역 B: 노트북 지킴이·상태(지킴이, 끝나면 알림, 느린 노트북, 배터리 구조대, 조건 예약, 집중 모드, 지문 열쇠). */
@Composable
fun ToolsBSection() {
    val ctx = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("노트북 지킴이·상태", style = MaterialTheme.typography.titleLarge)
        Text(
            "같은 Wi-Fi로 직접 연결된 노트북에서만 돼요. 노트북 앱의 '폰의 도구 허용'에서 항목마다 켜야 노트북이 반응해요(처음에는 모두 꺼져 있어요).",
            style = MaterialTheme.typography.bodyMedium,
        )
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
        GuardCard()
        WatchCard()
        PerfCard()
        PowerCard()
        RescueCard()
        FocusCard()
        ApprovalCard()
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
}
