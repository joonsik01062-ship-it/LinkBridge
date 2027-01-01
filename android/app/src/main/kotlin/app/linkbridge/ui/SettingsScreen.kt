package app.linkbridge.ui

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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

@Composable
fun SettingsScreen(onOpenExperiment: () -> Unit, onOpenBattery: () -> Unit = {}) {
    LazyColumn(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 16.dp)) }
        item { SectionTitle("연결", "노트북과 이어지는 방식과 권한을 점검해요.") }
        item { PermissionChecklistEntryCard() }
        item { AlwaysOnCard(onOpenBattery) }
        item { RelayCard() }
        item { SectionTitle("기능", "페이지 넘기기·알림 보여 주기 등 기능별 설정이에요.") }
        item { PageHandoffCard() }
        item { NotificationMirrorCard() }
        item { MediaShareCard() }
        item { PhoneAiCard() }
        item { SectionTitle("핸드폰 마우스·미래", "마우스(손가락)와 미래(센서·카메라·제스처)의 현재 값이에요. 바꾸는 곳은 핸드폰 마우스 화면의 링이에요.") }
        item { PadValuesCard() }
        item { SectionTitle("화면 보기", "노트북 화면을 볼 때의 화질·지연 표시·앱 고정이에요.") }
        item { ScreenQualityCard() }
        item { ScreenPerfCard() }
        item { ScreenLockCard() }
        item { ScreenPenCard() }
        // 아직 못 쓰는 기능(준비 중)은 숨긴다. 쓸 수 있는 것이 하나도 없으면 제목도 그리지 않는다(빈 제목 방지).
        val readyFeatures = Features.all.filter { it.available }
        if (readyFeatures.isNotEmpty()) {
            item { Text(stringResource(R.string.settings_features), style = MaterialTheme.typography.titleMedium) }
            items(readyFeatures, key = { it.id }) { FeatureRow(it) }
        }
        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
        item {
            var dev by rememberSaveable { mutableStateOf(false) }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { dev = !dev }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.settings_dev) + if (dev) " ▴" else " ▾") }
                if (dev) Card(Modifier.fillMaxWidth().clickable(onClick = onOpenExperiment)) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.settings_experiment), style = MaterialTheme.typography.bodyLarge)
                        Text(stringResource(R.string.settings_experiment_desc), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
        item {
            val ctx = LocalContext.current
            androidx.compose.material3.OutlinedButton(onClick = { app.linkbridge.IntroActivity.replay(ctx, false) }) { Text("인트로 다시 보기") }
            androidx.compose.material3.OutlinedButton(onClick = { app.linkbridge.IntroActivity.replay(ctx, true) }) { Text("처음 인트로 다시 보기") }
        }
        item {
            Text(
                stringResource(R.string.about_line, app.linkbridge.BuildConfig.BUILD_ID),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 16.dp),
            )
        }
    }
}

/**
 * 기능 스위치 한 줄. [FeatureSpec.available]이 false이면 비활성 + '준비 중'(동작하는 척 하지 않음).
 * true가 되면 켤 때 그 기능의 권한만 요청하고, 허용돼야 켜진다. 거부되면 이유와 '앱 설정 열기'를 보인다.
 * 특수 접근(알림 접근·접근성·화면 캡처)이 필요한 기능은 그 접근이 실제로 허용돼 있을 때만 '켜짐'이 된다.
 */
@Composable
private fun FeatureRow(f: FeatureSpec) {
    val ctx = LocalContext.current
    val request = rememberPermissionRequester()
    var wantOn by rememberSaveable(f.id) { mutableStateOf(false) }
    var denied by rememberSaveable(f.id) { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val perms = f.permissions(Build.VERSION.SDK_INT)

    // 설정 앱에서 돌아왔을 때(ON_RESUME) 권한 상태를 다시 읽는다.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val permsGranted = run { tick; ctx.hasPermissions(perms) }
    val specialOk = run { tick; ctx.specialAccessGranted(f.special) }
    // 권한이 회수되면 저장된 '켜짐'도 꺼진 것으로 본다(권한 없이 켜짐이 되지 않게).
    val checked = f.available && wantOn && permsGranted && specialOk
    val showDenied = f.available && denied && !(permsGranted && specialOk)

    val permText = when {
        f.special != SpecialAccess.NONE -> R.string.perm_special
        perms.isEmpty() -> R.string.perm_none
        permsGranted -> R.string.perm_granted
        else -> R.string.perm_needed
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(f.title), style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(f.desc), style = MaterialTheme.typography.bodySmall)
                    val extra = if (f.lanOnly) stringResource(R.string.lan_only) else ""
                    if (f.available) {
                        val perm = stringResource(R.string.perm_status_label, stringResource(permText))
                        Text(if (extra.isEmpty()) perm else "$perm · $extra", style = MaterialTheme.typography.labelSmall)
                    } else {
                        // 아직 못 쓰는 기능에는 '권한: 필요함'을 보이지 않는다.
                        Text(
                            if (extra.isEmpty()) stringResource(R.string.not_ready) else "${stringResource(R.string.not_ready)} · $extra",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Switch(
                    checked = checked,
                    enabled = f.available,
                    onCheckedChange = { on ->
                        if (!f.available) return@Switch // 방어: 준비 중 기능은 켜지지 않는다
                        if (!on) { wantOn = false; return@Switch }
                        denied = false
                        request(perms) { granted ->
                            tick++
                            val special = ctx.specialAccessGranted(f.special)
                            wantOn = granted && special
                            denied = !(granted && special)
                        }
                    },
                )
            }
            if (showDenied) {
                val reason = if (!specialOk && permsGranted) R.string.perm_special_missing else R.string.perm_denied_reason
                Text(stringResource(reason), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 4.dp))
                OutlinedButton(onClick = { ctx.openAppSettings() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.perm_open_settings)) }
            }
        }
    }
}

/** 상시 연결 스위치(기본 켜짐). 끄면 서비스와 알림이 사라지고 연결도 모두 끊긴다(상대에게는 BYE로 알린다). */
@Composable
private fun AlwaysOnCard(onOpenBattery: () -> Unit) {
    val ctx = LocalContext.current
    val hasPeers = app.linkbridge.link.LinkPrefs.hasPeers(ctx)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.link_settings_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.link_settings_switch), style = MaterialTheme.typography.bodyLarge)
                }
                Switch(
                    checked = app.linkbridge.link.LinkRuntime.alwaysOn,
                    onCheckedChange = { app.linkbridge.link.LinkRuntime.setAlwaysOn(ctx, it) },
                )
            }
            Text(stringResource(R.string.link_settings_desc), style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.link_stop_on_close_switch), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(
                    checked = app.linkbridge.link.LinkRuntime.stopOnTaskRemoved,
                    onCheckedChange = { app.linkbridge.link.LinkRuntime.setStopOnTaskRemoved(ctx, it) },
                )
            }
            Text(stringResource(R.string.link_stop_on_close_desc), style = MaterialTheme.typography.bodySmall)
            if (!hasPeers) Text(stringResource(R.string.link_settings_nopeers), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onOpenBattery, modifier = Modifier.minTouch()) { Text(stringResource(R.string.link_battery_button)) }
        }
    }
}

@Composable
internal fun SectionTitle(text: String, desc: String = "") {
    Column(Modifier.padding(top = 16.dp, bottom = 2.dp)) {
        Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        if (desc.isNotEmpty()) Text(desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 폰으로 노트북 화면을 볼 때 위에 지연 상태 한 줄을 띄우는 스위치(기본 꺼짐). 느리게 느껴질 때 숫자를 알려 주려고 켠다(docs/제작-지연.md). */
@Composable
private fun ScreenPerfCard() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(app.linkbridge.link.ScreenPerfPrefs.overlay(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("노트북 화면 지연 상태 표시", style = MaterialTheme.typography.titleMedium)
                    Text("켜면 노트북 화면을 볼 때 위쪽에 캡처·인코딩·전송·표시 시간(ms)과 프레임·크기가 한 줄로 보여요.", style = MaterialTheme.typography.bodySmall)
                    // 읽는 법(docs/제작-지연.md): 숫자의 뜻을 한 줄로
                    Text("읽는 법: 합계가 100ms 아래면 빠른 편이에요. 합계에는 터치→노트북 반영 왕복이 들어 있지 않아요. 전송이나 입력 왕복이 길면 와이파이 문제일 가능성이 커요. 캡처·인코딩이 길면 노트북이 바쁜 거예요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = on, onCheckedChange = { on = it; app.linkbridge.link.ScreenPerfPrefs.setOverlay(ctx, it) })
            }
        }
    }
}

/** S펜 호버로 노트북 커서 이동(화면 보기 모드). 기본 켜짐. */
@Composable
private fun ScreenPenCard() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(app.linkbridge.link.ScreenPenPrefs.enabled(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("S펜 호버로 커서 이동", style = MaterialTheme.typography.titleMedium)
                Text("펜을 화면에 띄우면 노트북 커서가 따라오고, 닿으면 클릭돼요(펜 버튼=오른쪽 클릭). 노트북 화면 보기에서만 동작해요(핸드폰 마우스에서는 안 돼요). 화면 보기를 새로 열 때부터 적용돼요. 실제 S펜 기기에서는 아직 확인하지 못했어요.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = on, onCheckedChange = { on = it; app.linkbridge.link.ScreenPenPrefs.setEnabled(ctx, it) })
        }
    }
}

/** 조종 중 화면 고정(앱 고정) 선택 항목. 기본 꺼짐. */
@Composable
private fun ScreenLockCard() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(app.linkbridge.link.ScreenLockPrefs.enabled(ctx)) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("조종 중 화면 고정", style = MaterialTheme.typography.titleMedium)
                    Text("앱 고정을 쓰지 않아도 상단을 눌렀을 때 상태바가 터치를 막지 않게 해 두었어요(알림창을 내리는 동작까지 완전히 막지는 못해요). 실제 기기에서는 아직 확인하지 못해서 기기마다 다를 수 있어요. 이 항목을 켜면 앱 고정으로 알림창과 뒤로가기도 막아요. 화면 보기를 끝내면 앱 고정도 풀려요. 켜 두면 다른 앱이나 [도구] 탭으로 나갈 수 없고 폰이 잠긴 것처럼 보이니, 평소에는 꺼 두세요.", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = on, onCheckedChange = { on = it; app.linkbridge.link.ScreenLockPrefs.setEnabled(ctx, it) })
            }
        }
    }
}

/** 핸드폰 마우스 화면의 값(마우스·미래)을 한눈에 보인다. 마우스 쪽은 링 > 마우스, 미래 쪽은 아래 [미래 설정]에서 바꾼다. */
@Composable
private fun PadValuesCard() {
    val ctx = LocalContext.current
    // 핸드폰 마우스 화면과 같은 저장소("touchpad"). 다른 화면에서 바꾸고 돌아오면(ON_RESUME) 다시 읽는다.
    var tick by remember { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    @Suppress("UNUSED_EXPRESSION") tick
    val p = ctx.getSharedPreferences("touchpad", android.content.Context.MODE_PRIVATE)
    val hasAccel = ctx.getSystemService(android.hardware.SensorManager::class.java)?.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) != null
    val speedIdx = p.getInt("speed2", app.linkbridge.core.PadMotion.DEFAULT_SPEED)
    val air = if (p.contains("air_speed2")) p.getInt("air_speed2", app.linkbridge.core.PadMotion.DEFAULT_SPEED) else speedIdx
    val tiltLabel = app.linkbridge.core.FtTiltMode.values().getOrNull(p.getInt("ft_tilt", 0))?.label ?: "끔"
    val tilt = if (hasAccel) tiltLabel else "지원 안 함"
    val swipe = app.linkbridge.core.FtSwipe3Map.values().getOrNull(p.getInt("ft_swipe3", 0))?.label ?: "-"
    val shake = app.linkbridge.core.FtShakeMap.values().getOrNull(p.getInt("ft_shake", 0))?.label ?: "-"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            var show by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { show = !show }, modifier = Modifier.minTouch()) { Text(if (show) "지금 값 접기 ▴" else "지금 값 보기 ▾") }
            if (show) {
            Text("마우스", style = MaterialTheme.typography.titleSmall)
            Text(PadValueSummary.mouse(if (p.contains("speed2")) speedIdx else null, p.getBoolean("haptic", true), p.getBoolean("lefty", false)), style = MaterialTheme.typography.bodyMedium)
            Text("미래", style = MaterialTheme.typography.titleSmall)
            Text(PadValueSummary.future(air, p.getInt("ft_sens", 3), tilt, swipe, shake), style = MaterialTheme.typography.bodyMedium)
            }
            OutlinedButton(onClick = { ctx.startActivity(app.linkbridge.ControlCardsActivity.intent(ctx, app.linkbridge.ControlCardsActivity.PAGE_FUTURE)) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("미래 설정 열기") }
        }
    }
}
