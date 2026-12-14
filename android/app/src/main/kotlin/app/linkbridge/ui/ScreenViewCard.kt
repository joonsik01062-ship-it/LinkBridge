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
import app.linkbridge.ScreenViewerActivity
import app.linkbridge.link.LinkRuntime

/** 전송 탭의 "노트북 화면 보기·조작" 카드. 같은 Wi-Fi로 직접 연결된 노트북이 있을 때만 시작할 수 있다. */
@Composable
fun ScreenViewCard() {
    val ctx = LocalContext.current
    val direct = LinkRuntime.reachable().firstOrNull { !it.viaRelay && LinkRuntime.screenSupport(it.deviceId).first }
    // 노트북이 조작을 못 받는 기기(맥 등)면 핸드폰 마우스는 쓸 수 없다.
    val canControl = direct?.let { LinkRuntime.screenSupport(it.deviceId).second } == true
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.screenview_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.screenview_desc), style = MaterialTheme.typography.bodyMedium)
            Button(
                onClick = {
                    if (app.linkbridge.link.ScreenSource.active || app.linkbridge.link.ScreenViewer.active) {
                        android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show()
                    } else direct?.let { ctx.startActivity(ScreenViewerActivity.intent(ctx, it.deviceId, true)) }
                },
                enabled = direct != null,
                modifier = Modifier.minTouch(),
            ) { Text(stringResource(if (direct != null) R.string.screenview_start else R.string.screenview_none)) }
            Text(stringResource(R.string.touchpad_desc), style = MaterialTheme.typography.bodyMedium)
            androidx.compose.material3.OutlinedButton(
                onClick = {
                    if (app.linkbridge.link.ScreenSource.active || app.linkbridge.link.ScreenViewer.active) {
                        android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show()
                    } else direct?.let { ctx.startActivity(app.linkbridge.TouchpadActivity.intent(ctx, it.deviceId)) }
                },
                enabled = direct != null && canControl,
                modifier = Modifier.minTouch(),
            ) { Text(stringResource(if (direct != null && !canControl) R.string.touchpad_unsupported else R.string.touchpad_start)) }
            Text(stringResource(R.string.dial_hint_line), style = MaterialTheme.typography.bodySmall)
            // 화면 나누기: 직접 연결된 노트북이 `layout` 기능을 알릴 때만 시작할 수 있다(Windows 노트북).
            val layoutDev = LinkRuntime.reachable().firstOrNull {
                !it.viaRelay && LinkRuntime.peerFeatures(it.deviceId)?.contains(app.linkbridge.core.LayoutMessages.FEATURE) == true
            }
            Text(stringResource(R.string.layout_card_desc), style = MaterialTheme.typography.bodyMedium)
            androidx.compose.material3.OutlinedButton(
                onClick = { layoutDev?.let { ctx.startActivity(app.linkbridge.LayoutActivity.intent(ctx, it.deviceId)) } },
                enabled = layoutDev != null,
                modifier = Modifier.minTouch(),
            ) { Text(stringResource(if (layoutDev != null) R.string.layout_card_start else if (direct != null) R.string.layout_card_unsupported else R.string.layout_card_none)) }
        }
    }
}
