package app.linkbridge.ui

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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.PageHandoffPrefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 설정의 "페이지 넘기기" 카드: 사용 스위치(기본 켜짐)와 지난 5번 기록. 옆 손잡이와 접근성 주소 읽기는 다음 단계라
 * 비활성 스위치에 "준비 중(다음 단계)"만 보인다(동작하는 척 하지 않는다). 기록에는 사이트 이름만 있다.
 */
@Composable
fun PageHandoffCard() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(PageHandoffPrefs.enabled(ctx)) }
    var version by remember { mutableIntStateOf(0) }
    val history = run { version; PageHandoffPrefs.history(ctx) }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.KOREA) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.pagehandoff_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.pagehandoff_switch), style = MaterialTheme.typography.bodyLarge)
                }
                Switch(checked = on, onCheckedChange = { on = it; PageHandoffPrefs.setEnabled(ctx, it) })
            }
            Text(stringResource(R.string.pagehandoff_desc), style = MaterialTheme.typography.bodyMedium)

            for (label in listOf(R.string.pagehandoff_handle, R.string.pagehandoff_access)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.pagehandoff_next_step), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Switch(checked = false, enabled = false, onCheckedChange = {})
                }
            }

            Text(stringResource(R.string.pagehandoff_history_title), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 4.dp))
            if (history.isEmpty()) {
                Text(stringResource(R.string.pagehandoff_history_empty), style = MaterialTheme.typography.bodyMedium)
            } else {
                for (h in history) {
                    Text(
                        stringResource(R.string.pagehandoff_history_row, fmt.format(Date(h.atMs)), h.host.ifEmpty { "-" }, HandoffMessages.text(ctx, h.outcome)),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(stringResource(R.string.pagehandoff_history_note), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { PageHandoffPrefs.clearHistory(ctx); version++ }, modifier = Modifier.minTouch()) {
                    Text(stringResource(R.string.pagehandoff_history_clear))
                }
            }
        }
    }
}
