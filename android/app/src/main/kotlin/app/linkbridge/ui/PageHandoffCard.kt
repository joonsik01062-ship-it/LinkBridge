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
import app.linkbridge.link.HandleOverlay
import app.linkbridge.link.HandlePrefs
import app.linkbridge.link.PageHandoffPrefs
import app.linkbridge.link.UrlReaderService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 설정의 "페이지 넘기기" 카드: 사용 스위치(기본 켜짐)와 지난 5번 기록. 화면 옆 버튼과 접근성 주소 읽기는 다음 단계라
 * 비활성 스위치에 "준비 중"만 보인다(동작하는 척 하지 않는다). 기록에는 사이트 이름만 있다.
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

            HandleControls()

            // 접근성 주소 읽기: 실제 동작한다(서비스를 설정에서 켜야 한다). 켜졌는지는 화면에 돌아올 때마다 다시 본다.
            val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
            var a11yOn by remember { mutableStateOf(UrlReaderService.isEnabled(ctx)) }
            androidx.compose.runtime.DisposableEffect(lifecycle) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                    if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) a11yOn = UrlReaderService.isEnabled(ctx)
                }
                lifecycle.addObserver(obs)
                onDispose { lifecycle.removeObserver(obs) }
            }
            Text(stringResource(R.string.pagehandoff_access), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(if (a11yOn) R.string.pagehandoff_access_on else R.string.pagehandoff_access_off),
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) },
                modifier = Modifier.minTouch(),
            ) { Text(stringResource(R.string.pagehandoff_access_open)) }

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

/** 옆 손잡이 스위치·위치·투명도·당기는 거리. 켤 때 "다른 앱 위에 표시" 권한이 없으면 시스템 설정으로 안내한다. */
@Composable
private fun HandleControls() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(HandlePrefs.enabled(ctx)) }
    var right by remember { mutableStateOf(HandlePrefs.rightSide(ctx)) }
    var opacity by remember { mutableIntStateOf(HandlePrefs.opacityPercent(ctx)) }
    var pull by remember { mutableStateOf(HandlePrefs.pullFraction(ctx)) }
    var canDraw by remember { mutableStateOf(HandleOverlay.canDraw(ctx)) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) { canDraw = HandleOverlay.canDraw(ctx); HandleOverlay.sync(ctx) }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    fun apply() = HandleOverlay.sync(ctx)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.pagehandoff_handle), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.handle_desc), style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = on, onCheckedChange = {
                on = it; HandlePrefs.setEnabled(ctx, it)
                if (it && !HandleOverlay.canDraw(ctx)) HandleOverlay.openPermissionSettings(ctx)
                apply()
            })
        }
        if (on && !canDraw) {
            Text(stringResource(R.string.handle_need_overlay), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { HandleOverlay.openPermissionSettings(ctx) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.handle_open_overlay)) }
        }
        Text(stringResource(R.string.handle_side), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, isRight) in listOf(R.string.handle_side_right to true, R.string.handle_side_left to false)) {
                (if (right == isRight) androidx.compose.material3.Button(onClick = {}, modifier = Modifier.minTouch()) { Text(stringResource(label)) }
                else OutlinedButton(onClick = { right = isRight; HandlePrefs.setRightSide(ctx, isRight); apply() }, modifier = Modifier.minTouch()) { Text(stringResource(label)) })
            }
        }
        Text(stringResource(R.string.handle_pull), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, f) in listOf(R.string.handle_pull_quarter to 0.25f, R.string.handle_pull_third to (1f / 3f), R.string.handle_pull_half to 0.5f)) {
                val sel = kotlin.math.abs(pull - f) < 0.02f
                (if (sel) androidx.compose.material3.Button(onClick = {}, modifier = Modifier.minTouch()) { Text(stringResource(label)) }
                else OutlinedButton(onClick = { pull = f; HandlePrefs.setPullFraction(ctx, f); apply() }, modifier = Modifier.minTouch()) { Text(stringResource(label)) })
            }
        }
        Text(stringResource(R.string.handle_opacity, opacity), style = MaterialTheme.typography.labelLarge)
        androidx.compose.material3.Slider(
            value = opacity.toFloat(), onValueChange = { opacity = it.toInt() },
            onValueChangeFinished = { HandlePrefs.setOpacityPercent(ctx, opacity); apply() },
            valueRange = 0f..100f,
        )
        Text(stringResource(R.string.handle_note), style = MaterialTheme.typography.bodySmall)
    }
}
