package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ScreenQuality
import app.linkbridge.link.ScreenPerfPrefs

/** 설정 → "화면 보기 화질"(빠르게 / 균형 / 선명하게). 화질과 속도는 서로 당기므로 고르게 한다. 다음에 노트북 화면 보기를 시작할 때부터 적용된다(docs/제작-지연.md 2차). */
@Composable
fun ScreenQualityCard() {
    val ctx = LocalContext.current
    var cur by remember { mutableStateOf(ScreenPerfPrefs.quality(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("화면 보기 화질", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (id in ScreenQuality.ids) {
                    FilterChip(
                        selected = cur == id,
                        onClick = { cur = id; ScreenPerfPrefs.setQuality(ctx, id) },
                        label = { Text(ScreenQuality.label(id)) },
                    )
                }
            }
            Text(ScreenQuality.hint(cur), style = MaterialTheme.typography.bodySmall)
            Text("다음에 노트북 화면 보기를 시작할 때부터 바뀌어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
