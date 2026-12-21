package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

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
import androidx.compose.ui.unit.dp
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.UniInput
import app.linkbridge.link.UniInputPrefs
import app.linkbridge.link.UrlReaderService
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberResumeTick

/**
 * 도구 탭 구역 E: "노트북 키보드·마우스로 이 폰 조작"(통합 입력, 규격 2.11).
 * 폰이 허용해야만 시작된다: 스위치(기본 꺼짐) + 시작할 때마다 허용 카드. 조작 중에는 중단 단추가 보인다.
 */
@Composable
fun UniInputCard() {
    val ctx = LocalContext.current
    val tick = rememberResumeTick()
    var enabled by remember { mutableStateOf(UniInputPrefs.enabled(ctx)) }
    var always by remember { mutableStateOf(UniInputPrefs.alwaysAllowed(ctx)) }
    val a11y = run { tick; UrlReaderService.isEnabled(ctx) }
    val ui = UniInput.ui
    var clipMsg by remember { mutableStateOf("") }
    val alwaysName = always?.let { id -> LinkRuntime.registered().firstOrNull { it.deviceId.equals(id, true) }?.name ?: "등록된 노트북" }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("노트북 키보드·마우스로 이 폰 조작", style = MaterialTheme.typography.titleMedium)
            HubDesc(
                "노트북에서 마우스를 화면 가장자리 밖으로 밀면 이 폰 화면에 커서가 나타나요. 클릭·끌기·스크롤·영문·한글 입력이 폰으로 가요. " +
                    "같은 Wi-Fi로 연결된 내 노트북(Windows)만 되고, 시작할 때마다 여기서 허용해야 해요. 노트북 앱 [${app.linkbridge.ui.LaptopLabels.TAB_CONTROL}] 탭 [노트북 키보드·마우스로 폰 조작 (통합 입력)] 카드에서 [${app.linkbridge.ui.LaptopLabels.UNI}]를 켜면 시작할 수 있어요.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = enabled, onCheckedChange = {
                    enabled = it; UniInputPrefs.setEnabled(ctx, it)
                    if (!it) UniInput.userStop(ctx)
                })
                Text("노트북이 키보드·마우스로 이 폰을 조작하도록 허용", style = MaterialTheme.typography.bodyLarge)
            }
            if (enabled && !a11y) {
                Text("조작하려면 접근성 서비스(LinkBridge)를 켜야 해요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                OutlinedButton(
                    onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    modifier = Modifier.minTouch(),
                ) { Text("접근성 설정 열기") }
            }
            when (ui.phase) {
                UniInput.Phase.CONSENT -> {
                    Text("${ui.deviceName}이(가) 키보드·마우스로 이 폰을 조작하려고 해요. 허용할까요? (12초 안에)", style = MaterialTheme.typography.bodyLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { UniInput.consent(ctx, UniInput.ACT_ALLOW) }, modifier = Modifier.minTouch()) { Text("허용") }
                        OutlinedButton(onClick = { UniInput.consent(ctx, UniInput.ACT_DENY) }, modifier = Modifier.minTouch()) { Text("거절") }
                    }
                    OutlinedButton(onClick = { UniInput.consent(ctx, UniInput.ACT_ALWAYS); always = UniInputPrefs.alwaysAllowed(ctx) }, modifier = Modifier.minTouch()) {
                        Text("이 노트북은 항상 허용")
                    }
                }
                UniInput.Phase.ACTIVE -> {
                    Text(
                        if (ui.focused) "● 지금 ${ui.deviceName}의 키보드·마우스로 조작 중이에요." else "● ${ui.deviceName} 연결됨 — 노트북 마우스를 화면 가장자리로 밀면 넘어와요.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text("한/영: ${if (ui.lang == "ko") "한글" else "영문"} (노트북 한/영 키로 바꿔요)", style = MaterialTheme.typography.bodySmall)
                    if (ui.sensitive) Text("비밀번호 칸이에요. 노트북 키보드 입력은 받지 않아요. 이 폰에서 직접 입력해 주세요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                    if (ui.clip) {
                        OutlinedButton(onClick = { UniInput.sendClipboardToLaptop(ctx) { clipMsg = it } }, modifier = Modifier.minTouch()) { Text("노트북으로 복사 보내기") }
                        Text("이 폰에서 복사한 글자를 노트북 클립보드로 보내요(누를 때만 읽어요).", style = MaterialTheme.typography.bodySmall)
                        if (clipMsg.isNotEmpty()) Text(clipMsg, style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(onClick = { UniInput.userStop(ctx) }, modifier = Modifier.minTouch()) { Text("조작 중단") }
                }
                UniInput.Phase.IDLE -> {}
            }
            if (ui.message.isNotEmpty()) Text(ui.message, style = MaterialTheme.typography.bodyMedium)
            if (alwaysName != null) {
                Text("항상 허용 중인 노트북: $alwaysName", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { UniInputPrefs.setAlwaysAllowed(ctx, null); always = null }, modifier = Modifier.minTouch()) { Text("항상 허용 해제") }
            }
            Text("노트북에서 바로 끝내려면 Ctrl+Alt+Shift+F12(긴급 해제)를 누르세요.", style = MaterialTheme.typography.bodySmall)
            Text(
                "안 되는 것: 파일 끌어다 놓기, 마우스 올려 놓기(호버), F1~F12·Insert 같은 키. 클릭한 채 가만히 있다가 움직이면 '길게 눌러 끌기'(글자 선택)가 돼요. " +
                    "방향키는 입력칸에서는 커서, 아니면 포커스 이동이에요. 가로 휠·Shift+휠은 가로 스와이프예요. " +
                    "오른쪽 버튼은 '뒤로', 노트북 Win 키는 '홈', Alt+Tab은 '최근 앱'이에요. 비밀번호 칸·잠금 화면은 조작하지 않아요.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
