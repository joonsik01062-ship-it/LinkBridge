package app.linkbridge.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.link.MediaServer
import kotlinx.coroutines.delay

/** '노트북에서 내 사진 보기' 스위치와 사진 권한. 기본 꺼짐. */
@Composable
fun MediaShareCard() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(MediaServer.enabled(ctx)) }
    var access by remember { mutableIntStateOf(MediaServer.access(ctx)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { access = MediaServer.access(ctx) }
    // 폰 설정에서 권한을 바꾸고 돌아올 수 있다.
    LaunchedEffect(Unit) { while (true) { delay(1_000); access = MediaServer.access(ctx) } }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("노트북에서 내 사진 보기", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Switch(on, onCheckedChange = {
                    on = it; MediaServer.setEnabled(ctx, it)
                    if (it && access == 0) ask.launch(MediaServer.permissions())
                })
            }
            Text("켜면 같은 Wi-Fi의 내 노트북이 이 폰의 최근 사진·영상을 보고 골라 가져갈 수 있어요. 다른 파일은 보지 못해요. 쓰지 않을 때는 꺼 두세요.", style = MaterialTheme.typography.bodyMedium)
            if (on && access != 2) {
                Text(if (access == 1) "지금은 고른 사진만 보여요." else "사진 권한이 없어서 아직 보이지 않아요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { ask.launch(MediaServer.permissions()) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("사진 권한 허락하기") }
            }
        }
    }
}
