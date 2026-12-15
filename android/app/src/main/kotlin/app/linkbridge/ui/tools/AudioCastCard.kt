@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.core.NightLimit
import app.linkbridge.core.PcmQueue
import app.linkbridge.link.AudioCastPlayer
import app.linkbridge.link.AudioCastPlayer.Phase
import app.linkbridge.link.AudioCastPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.minTouch
import kotlinx.coroutines.delay

/**
 * 도구 탭 구역 D: 소리 넘겨받기. 같은 Wi-Fi로 직접 연결된 노트북이 있고 그 앱이 `audio_cast`를 알릴 때만 켤 수 있다
 * (인터넷 중계로는 안 된다). 폰 음량·지연 한도·밤 음량 제한은 이 카드에서 바로 바꾼다.
 */
@Composable
fun AudioCastCard() {
    val ctx = LocalContext.current
    val ui = AudioCastPlayer.ui
    val direct = LinkRuntime.directPeer(app.linkbridge.core.AudioCastMessages.FEATURE)
    val supported = direct != null && AudioCastPlayer.supported(direct.deviceId)
    val idle = ui.phase == Phase.IDLE

    var max by remember { mutableIntStateOf(1) }
    var vol by remember { mutableIntStateOf(0) }
    var headset by remember { mutableStateOf(false) }
    var limit by remember { mutableIntStateOf(AudioCastPrefs.limitMs(ctx)) }
    var nightOn by remember { mutableStateOf(AudioCastPrefs.nightOn(ctx)) }
    var nightPct by remember { mutableIntStateOf(AudioCastPrefs.nightPercent(ctx)) }
    // 폰의 음량 버튼으로 바꾼 값도 따라오게 0.5초마다 읽는다.
    LaunchedEffect(Unit) {
        while (true) {
            max = AudioCastPlayer.maxVolume(ctx).coerceAtLeast(1)
            vol = AudioCastPlayer.volume(ctx)
            headset = AudioCastPlayer.headsetConnected(ctx)
            delay(500)
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle(stringResource(R.string.audio_title), style = MaterialTheme.typography.titleMedium)
            HubDesc(stringResource(R.string.audio_desc), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.audio_warn_protected), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.audio_warn_latency), style = MaterialTheme.typography.bodySmall)
            when {
                direct == null -> Text(stringResource(R.string.audio_no_link), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                !supported -> Text(stringResource(R.string.audio_unsupported), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                else -> {}
            }
            FlowRow(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (idle) {
                    Button(onClick = { direct?.let { AudioCastPlayer.start(ctx, it.deviceId) } }, enabled = supported, modifier = Modifier.minTouch()) {
                        Text(stringResource(R.string.audio_on))
                    }
                } else {
                    Button(onClick = { AudioCastPlayer.stop() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.audio_off)) }
                    if (ui.phase == Phase.PAUSED) {
                        OutlinedButton(onClick = { AudioCastPlayer.userResume() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.audio_resume)) }
                    }
                }
            }
            if (ui.message.isNotBlank()) Text(ui.message, style = MaterialTheme.typography.bodyMedium)
            if (!idle && ui.phase != Phase.STARTING) {
                Text(
                    stringResource(R.string.audio_stats, ui.bufferedMs, ui.droppedChunks, ui.missingChunks),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(
                stringResource(if (headset) R.string.audio_out_headset else R.string.audio_out_phone),
                style = MaterialTheme.typography.bodySmall,
            )

            // 폰 음량(미디어 스트림)
            Text(stringResource(R.string.audio_volume, vol, max), style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = vol.toFloat(),
                onValueChange = { vol = AudioCastPlayer.setVolume(ctx, it.toInt()) },
                valueRange = 0f..max.toFloat(),
                steps = (max - 1).coerceAtLeast(0),
            )
            Text(stringResource(R.string.audio_volume_note), style = MaterialTheme.typography.bodySmall)

            // 지연 한도
            Text(stringResource(R.string.audio_latency_label, limit), style = MaterialTheme.typography.bodyMedium)
            Slider(
                value = limit.toFloat(),
                onValueChange = { limit = (it / 10).toInt() * 10 },
                onValueChangeFinished = { AudioCastPlayer.setLimit(ctx, limit) },
                valueRange = PcmQueue.MIN_LIMIT_MS.toFloat()..300f,
                steps = (300 - PcmQueue.MIN_LIMIT_MS) / 10 - 1,
            )
            Text(stringResource(R.string.audio_latency_note), style = MaterialTheme.typography.bodySmall)

            // 밤 음량 제한
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = nightOn, onCheckedChange = {
                    nightOn = it; AudioCastPrefs.setNightOn(ctx, it)
                    if (it) vol = AudioCastPlayer.setVolume(ctx, AudioCastPlayer.volume(ctx))
                })
                Text(stringResource(R.string.audio_night_label), style = MaterialTheme.typography.bodyMedium)
            }
            if (nightOn) {
                Text(stringResource(R.string.audio_night_percent, nightPct), style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = nightPct.toFloat(),
                    onValueChange = { nightPct = NightLimit.clampPercent((it / 5).toInt() * 5) },
                    onValueChangeFinished = {
                        AudioCastPrefs.setNightPercent(ctx, nightPct)
                        vol = AudioCastPlayer.setVolume(ctx, AudioCastPlayer.volume(ctx))
                    },
                    valueRange = NightLimit.MIN_PERCENT.toFloat()..NightLimit.MAX_PERCENT.toFloat(),
                    steps = (NightLimit.MAX_PERCENT - NightLimit.MIN_PERCENT) / 5 - 1,
                )
            }
            Text(stringResource(R.string.audio_night_note), style = MaterialTheme.typography.bodySmall)
        }
    }
}
