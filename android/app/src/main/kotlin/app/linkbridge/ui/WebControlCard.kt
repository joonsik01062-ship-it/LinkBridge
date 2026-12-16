package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.linkbridge.core.WebMessages
import app.linkbridge.link.WebControlClient
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.WebControlActivity
import app.linkbridge.link.LinkRuntime

/** 조종 탭의 "웹 페이지 조작" 카드. 같은 Wi-Fi로 직접 연결된 노트북이 있을 때만 연다(규격 2.9, 인터넷 중계로는 안 된다). */
@Composable
fun WebControlCard() {
    val ctx = LocalContext.current
    val direct = LinkRuntime.directPeer("web")
    var reply by remember { mutableStateOf<WebMessages.TabsReply?>(null) }
    var checking by remember { mutableStateOf(false) }
    fun check() {
        val d = direct ?: return
        if (checking) return
        checking = true
        WebControlClient.requestTabs(d.deviceId) { reply = it; checking = false }
    }
    // 카드가 보일 때 한 번 노트북에 물어 "정말 지금 되는지"를 이유와 함께 보여 준다(스위치·확장·암호·브라우저 상태를 노트북이 가려 준다).
    LaunchedEffect(direct?.deviceId) { reply = null; if (direct != null) check() }
    val real = reply?.takeIf { it.status != "no_link" && it.status != "no_answer" && it.status != "send_failed" }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle(stringResource(R.string.web_title), style = MaterialTheme.typography.titleMedium)
            HubDesc(stringResource(R.string.web_card_desc), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.web_card_warn), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            if (direct != null) {
                val ok = real != null && real.enabled && (real.extension || real.dedicated)
                Text(
                    if (checking && real == null) stringResource(R.string.web_card_status_checking) else if (real == null) stringResource(R.string.web_noway) else WebMessages.connectionText(real),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { direct?.let { ctx.startActivity(WebControlActivity.intent(ctx, it.deviceId)) } },
                enabled = direct != null,
                modifier = Modifier.minTouch(),
            ) { Text(stringResource(if (direct != null) R.string.web_card_start else R.string.web_card_none)) }
            if (direct != null) OutlinedButton(onClick = { check() }, enabled = !checking, modifier = Modifier.minTouch()) { Text(stringResource(R.string.web_card_recheck)) }
            }
        }
    }
}
