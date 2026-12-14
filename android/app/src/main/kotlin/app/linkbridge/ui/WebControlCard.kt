package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.WebControlActivity
import app.linkbridge.link.LinkRuntime

/** 전송·조작 탭의 "웹 페이지 조작" 카드. 같은 Wi-Fi로 직접 연결된 노트북이 있을 때만 연다(규격 2.9, 인터넷 중계로는 안 된다). */
@Composable
fun WebControlCard() {
    val ctx = LocalContext.current
    val direct = LinkRuntime.reachable().firstOrNull { !it.viaRelay }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.web_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.web_card_desc), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.web_card_warn), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Button(
                onClick = { direct?.let { ctx.startActivity(WebControlActivity.intent(ctx, it.deviceId)) } },
                enabled = direct != null,
                modifier = Modifier.minTouch(),
            ) { Text(stringResource(if (direct != null) R.string.web_card_start else R.string.web_card_none)) }
        }
    }
}
