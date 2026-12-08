package app.linkbridge.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R

/**
 * 배터리 설정 안내. 요청 창([Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS])은 시스템이 띄우는 정식 창이고,
 * 스토어 정책상 모든 앱이 쓸 수 있는 것은 아니다(직접 설치 전제, 화면에도 적는다). 안 열리면 목록 → 앱 설정 순으로 대체한다.
 * 삼성 안내 문구는 실제 갤럭시에서 확인하지 못했다(화면에도 적는다).
 */
@Composable
fun BatteryScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val tick = rememberResumeTick()
    var failed by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)
    val ok = run { tick; ctx.isIgnoringBatteryOptimizations() }

    fun open(intent: Intent): Boolean =
        runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TextButton(onClick = onBack, modifier = Modifier.minTouch()) { Text("← " + stringResource(R.string.battery_back)) }
        Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.battery_intro), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(if (ok) R.string.battery_status_ok else R.string.battery_status_no),
            style = MaterialTheme.typography.titleMedium,
        )
        if (!ok) {
            Button(
                onClick = {
                    val req = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                    failed = !(open(req) || open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)))
                },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            ) { Text(stringResource(R.string.battery_request)) }
            Text(stringResource(R.string.battery_request_note), style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(
            onClick = { failed = !open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.battery_open_list)) }
        OutlinedButton(
            onClick = {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null))
                failed = !open(i)
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.battery_open_app)) }
        if (failed) Text(stringResource(R.string.battery_failed), color = MaterialTheme.colorScheme.error)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.battery_samsung_title), style = MaterialTheme.typography.titleSmall)
                Text(stringResource(R.string.battery_samsung_body), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.battery_samsung_note), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
