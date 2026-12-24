package app.linkbridge.ui.tools

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.linkbridge.core.ConnectionDoctor
import app.linkbridge.core.DedupeGuard
import app.linkbridge.core.KnockAction
import app.linkbridge.core.KnockDetector
import app.linkbridge.core.NoiseLevel
import app.linkbridge.core.NoiseWatch
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.Pocket
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.SchedMessages
import app.linkbridge.core.SpeechCoach
import app.linkbridge.core.Stickers
import app.linkbridge.core.ThrowDetector
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.hasPermissions
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberPermissionRequester
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/*
 * 배치 B 구역(도구 탭): 연결 주치의, 발표 코치(13), 휙 던지기(14), 책상 마법 스티커(24), 책상 두드리기(27), 소음 감지 안내(37).
 * 규칙은 lbcore/BatchB.kt(순수, JVM 시험). 여기는 센서·마이크·NFC·설정 화면을 읽고 여는 화면 코드뿐이다.
 * 공통 원칙: 센서·마이크·NFC는 사용자가 카드를 켠 동안만, 화면에 표시등을 보이며 쓴다. 화면을 떠나거나 앱이 뒤로 가면(ON_STOP) 끈다.
 * 소리·센서 값은 저장하지 않는다(음량은 숫자 하나씩만 보고 버린다). 실제 기기에서는 확인하지 못했다.
 */

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

private val mainHandler = Handler(Looper.getMainLooper())

private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("batchb", Context.MODE_PRIVATE)

/** 앱이 화면에서 내려가면(ON_STOP) [onStop], 다시 보이면(ON_RESUME) [onResume]. */
@Composable
private fun LifecycleEffect(onStop: () -> Unit = {}, onResume: () -> Unit = {}) {
    val owner = LocalContext.current.activity() as? LifecycleOwner ?: return
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) onStop()
            if (e == Lifecycle.Event.ON_RESUME) onResume()
        }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o) }
    }
}

private fun vibrate(ctx: Context, ms: Long = 300) {
    runCatching { ctx.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) }
}

/** 폰 안 타이머(스티커·두드리기가 같이 쓴다). 끝나면 진동. */
internal class PhoneTimer {
    var endAt by mutableLongStateOf(0L)
    var label by mutableStateOf("")
    fun start(minutes: Int, label: String) { endAt = SystemClock.elapsedRealtime() + minutes * 60_000L; this.label = label }
    fun stop() { endAt = 0 }
}

@Composable
private fun Indicator(text: String) {
    app.linkbridge.ui.LiveMark(text)
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.small) {
        Text("● $text", modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onErrorContainer)
    }
}

@Composable
private fun Section(title: String, desc: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            app.linkbridge.ui.HubTitle(title, style = MaterialTheme.typography.titleMedium)
            app.linkbridge.ui.HubDesc(desc, style = MaterialTheme.typography.bodyMedium)
            content()
        }
    }
}

/** 폰 안 타이머는 앱 전체에서 하나(스티커·두드리기가 같이 쓴다). 카드를 접어도 끝날 때 진동하도록 도구 화면 맨 위([PhoneTimerBar])가 지킨다. */
internal val phoneTimer = PhoneTimer()

/** 돌고 있는 폰 타이머 표시줄(없으면 아무것도 안 그린다)과 끝났을 때 진동. 도구 화면 맨 위에 둔다. */
@Composable
fun PhoneTimerBar() {
    val timer = phoneTimer
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(timer.endAt) {
        while (timer.endAt > 0) {
            now = SystemClock.elapsedRealtime()
            kotlinx.coroutines.delay(500)
        }
    }
    val ctx = LocalContext.current
    LaunchedEffect(timer.endAt, now) {
        if (timer.endAt > 0 && now >= timer.endAt) { timer.stop(); vibrate(ctx, 800) }
    }
    if (timer.endAt > 0) {
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val left = ((timer.endAt - now) / 1000).coerceAtLeast(0)
                Text("타이머 ${timer.label}: %d:%02d 남음".format(left / 60, left % 60), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { timer.stop() }, modifier = Modifier.minTouch()) { Text("끝내기") }
            }
        }
    }
}

// 도구 화면([app.linkbridge.ui.ToolsScreen])이 카드를 하나씩 따로 불러 쓴다.
@Composable fun DoctorTool() = DoctorCard()
@Composable fun SpeechCoachTool() = SpeechCoachCard()
@Composable fun ThrowTool() = ThrowCard()
@Composable fun StickerTool() = StickerCard(phoneTimer)
@Composable fun KnockTool() = KnockCard(phoneTimer)
@Composable fun NoiseTool() = NoiseCard()

// ───────────────────────── 연결 주치의 ─────────────────────────

private fun readSnapshot(ctx: Context): ConnectionDoctor.Snapshot {
    val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val cm = ctx.getSystemService(ConnectivityManager::class.java)
    val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
    val pm = ctx.getSystemService(PowerManager::class.java)
    val nm = ctx.getSystemService(NotificationManager::class.java)
    val reach = LinkRuntime.reachable()
    val registered = LinkRuntime.registered().size.let { if (it == 0 && LinkPrefs.hasPeers(ctx)) 1 else it }
    return ConnectionDoctor.Snapshot(
        wifiRadioOn = wm?.isWifiEnabled ?: true,
        onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true,
        vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
        batteryOptimizationIgnored = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: true,
        powerSaveOn = pm?.isPowerSaveMode ?: false,
        dataSaverOn = cm?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED,
        notificationsAllowed = nm?.areNotificationsEnabled() ?: true,
        nearbyDenied = if (Build.VERSION.SDK_INT >= 33) !ctx.hasPermissions(listOf("android.permission.NEARBY_WIFI_DEVICES")) else null,
        registeredCount = registered,
        directConnected = reach.any { !it.viaRelay },
        relayConnected = reach.any { it.viaRelay },
        connecting = LinkRuntime.connecting(ctx),
    )
}

private fun openFix(ctx: Context, fix: ConnectionDoctor.Fix): Boolean {
    val pkg = Uri.parse("package:${ctx.packageName}")
    val intents: List<Intent> = when (fix) {
        ConnectionDoctor.Fix.WIFI -> listOf(Intent(Settings.ACTION_WIFI_SETTINGS))
        ConnectionDoctor.Fix.APP_DETAILS -> listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
        ConnectionDoctor.Fix.APP_NOTIFICATIONS -> listOf(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
        ConnectionDoctor.Fix.BATTERY_OPT -> listOf(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg), Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        ConnectionDoctor.Fix.BATTERY_SAVER -> listOf(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
        ConnectionDoctor.Fix.VPN -> listOf(Intent(Settings.ACTION_VPN_SETTINGS))
        ConnectionDoctor.Fix.DATA_SAVER -> listOf(Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, pkg))
        ConnectionDoctor.Fix.NONE -> emptyList()
    } + Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg) // 기기가 해당 화면을 못 열면 앱 정보로
    for (i in intents) {
        if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return true
    }
    return false
}

@Composable
private fun DoctorCard() {
    val ctx = LocalContext.current
    var findings by remember { mutableStateOf<List<ConnectionDoctor.Finding>?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    fun check() { findings = ConnectionDoctor.diagnose(readSnapshot(ctx)) }
    // 설정 화면에서 돌아오면 이미 검사한 적이 있을 때 다시 검사한다.
    LifecycleEffect(onResume = { if (findings != null) check() })
    Section("연결 주치의", "연결이 안 될 때 Wi-Fi·권한·배터리 절약 설정을 검사해 원인을 쉬운 말로 알려 드려요. 설정은 읽기만 하고 바꾸지 않아요. 바꾸려면 설정 화면으로 안내해요.") {
        Button(onClick = { msg = null; check() }, modifier = Modifier.minTouch()) { Text(if (findings == null) "검사하기" else "다시 검사하기") }
        findings?.forEach { f ->
            Surface(tonalElevation = 2.dp, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val mark = when (f.level) { ConnectionDoctor.Level.PROBLEM -> "문제"; ConnectionDoctor.Level.WARN -> "주의"; ConnectionDoctor.Level.INFO -> "안내"; ConnectionDoctor.Level.OK -> "정상" }
                    Text("[$mark] ${f.title}", style = MaterialTheme.typography.titleSmall)
                    Text(f.explain, style = MaterialTheme.typography.bodyMedium)
                    f.fixLabel?.let { label ->
                        OutlinedButton(onClick = { msg = if (openFix(ctx, f.fix)) null else "이 폰에서는 설정 화면을 열 수 없어요. 설정 앱에서 직접 찾아 주세요." }, modifier = Modifier.minTouch()) { Text(label) }
                    }
                }
            }
        }
        msg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        Text("노트북 쪽(방화벽, 앱이 켜져 있는지)은 폰에서 알 수 없어요. 확인된 것은 이 폰의 설정뿐이에요.", style = MaterialTheme.typography.bodySmall)
    }
}

// ───────────────────────── 13 발표 코치 ─────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeechCoachCard() {
    val ctx = LocalContext.current
    val requestPerm = rememberPermissionRequester()
    var goalMin by remember { mutableStateOf(prefs(ctx).getInt("coach_goal", 5).toFloat()) }
    var useMic by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var startAt by remember { mutableLongStateOf(0L) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var report by remember { mutableStateOf<SpeechCoach.Report?>(null) }
    var prevReport by remember { mutableStateOf(SpeechCoach.decode(prefs(ctx).getString("coach_last", null))) }
    var recognizerOk by remember { mutableStateOf(true) }
    var recNote by remember { mutableStateOf<String?>(null) }
    var buzzed by remember { mutableStateOf(false) }
    val text = remember { StringBuilder() } // 인식된 글은 메모리에서 세기만 하고 저장하지 않는다
    var rec by remember { mutableStateOf<SpeechRecognizer?>(null) }
    val available = remember { SpeechRecognizer.isRecognitionAvailable(ctx) }
    val onDevice = remember { Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }
    var runningRef by remember { mutableStateOf(false) }

    HoldMicWhile(running && useMic)

    fun stopRec() { rec?.destroy(); rec = null }

    fun finish() {
        if (!running) return
        running = false; runningRef = false; stopRec()
        val ms = SystemClock.elapsedRealtime() - startAt
        val r = SpeechCoach.report(ms, (goalMin * 60_000).toLong(), text.toString(), useMic && recognizerOk && text.isNotBlank())
        report = r
        prefs(ctx).edit().putString("coach_last", SpeechCoach.encode(r)).apply()
    }

    fun startRec(fails: Int = 0) {
        stopRec()
        // 기기 안 인식이 실패하면 폰의 기본 인식 서비스로 바꿔 본다.
        val r = if (onDevice && fails == 0) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx)
        rec = r
        fun again(n: Int = fails) { if (runningRef) mainHandler.postDelayed({ if (runningRef && rec === r) startRec(n) }, 300) } // 말마다 새 인식기
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onError(error: Int) {
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> again()
                    else -> if (fails < 2) again(fails + 1) else { recognizerOk = false; recNote = "음성 인식 서비스가 응답하지 않아 이후는 시간만 쟀어요. (‘Google’ 앱을 켜고 업데이트해 보세요.)" }
                }
            }
            override fun onResults(results: Bundle?) {
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { text.append(it).append(' ') }
                again(minOf(fails, 1)) // 성공했으면 실패 횟수를 되돌린다(기기 안 인식 포기는 유지)
            }
        })
        runCatching { r.startListening(recIntent()) }.onFailure { recognizerOk = false; recNote = "음성 인식을 시작하지 못해 시간만 재요." }
    }

    fun begin() {
        text.setLength(0); report = null; recNote = null; recognizerOk = true; buzzed = false
        startAt = SystemClock.elapsedRealtime(); elapsed = 0; running = true; runningRef = true
        prevReport = SpeechCoach.decode(prefs(ctx).getString("coach_last", null))
        if (useMic) startRec()
    }

    LaunchedEffect(running) {
        while (running) {
            elapsed = SystemClock.elapsedRealtime() - startAt
            if (!buzzed && goalMin > 0 && elapsed >= goalMin * 60_000) { buzzed = true; vibrate(ctx, 600) }
            kotlinx.coroutines.delay(500)
        }
    }
    DisposableEffect(Unit) { onDispose { runningRef = false; rec?.destroy(); rec = null } }
    LifecycleEffect(onStop = { if (running) { finish() } })

    Section("발표 코치", "목표 시간을 정하고 연습하면 걸린 시간을 재고, 목표 시간이 되면 진동해요. '음성 인식도 쓰기'를 켜면 말 속도와 '음·어' 횟수도 세요(켜지 않으면 시간만 재요).") {
        Text("목표 시간 ${goalMin.toInt()}분", style = MaterialTheme.typography.bodyMedium)
        Slider(value = goalMin, onValueChange = { goalMin = it.toInt().toFloat(); prefs(ctx).edit().putInt("coach_goal", goalMin.toInt()).apply() }, valueRange = 1f..30f, steps = 28, enabled = !running)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = useMic, onCheckedChange = { want ->
                if (!want) useMic = false
                else if (!available) recNote = "이 폰에는 음성 인식 서비스가 없어 시간만 잴 수 있어요."
                else requestPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) { useMic = true; recNote = null } else recNote = "마이크 권한이 없어서 시간만 재요." }
            }, enabled = !running)
            Text("음성 인식도 쓰기(마이크)", style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            when {
                !available -> "이 폰: 음성 인식 서비스 없음 → 시간만 재요."
                onDevice -> "이 폰: 기기 안 음성 인식을 쓸 수 있어요(소리가 폰 밖으로 나가지 않아야 하지만 기기 제조사 구현에 따라 달라요)."
                else -> "이 폰: 기기 안 인식을 확인하지 못했어요. 폰의 음성 인식 서비스가 소리를 인터넷으로 보낼 수 있어요."
            }, style = MaterialTheme.typography.bodySmall,
        )
        if (running) {
            if (useMic) Indicator("마이크 켜짐 (글자만 세고 녹음하지 않아요)") else Indicator("시간 재는 중")
            Text(SpeechCoach.fmt(elapsed) + " / 목표 " + SpeechCoach.fmt((goalMin * 60_000).toLong()), style = MaterialTheme.typography.headlineSmall)
            Button(onClick = { finish() }, modifier = Modifier.minTouch()) { Text("연습 끝내기") }
        } else {
            Button(onClick = { begin() }, modifier = Modifier.minTouch()) { Text("연습 시작") }
        }
        recNote?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        report?.let { r ->
            SpeechCoach.summary(r).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            SpeechCoach.compare(prevReport, r)?.let { Text("지난 연습과 비교: $it", style = MaterialTheme.typography.bodyMedium) }
        }
        Text("측정 시간은 폰 시계 기준이에요(실제 초시계와 비교하는 시험은 아직 못 했어요). 슬라이드별 시간·대본 따라가기는 만들지 않았어요.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun recIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

// ───────────────────────── 14 휙 던지기 ─────────────────────────

/** 가속도 센서를 [active]인 동안만 켜서 [onSample](ms, x, y, z)로 준다. */
@Composable
private fun AccelEffect(active: Boolean, periodUs: Int, onSample: (Long, Double, Double, Double) -> Unit) {
    val ctx = LocalContext.current
    val cur = androidx.compose.runtime.rememberUpdatedState(onSample)
    DisposableEffect(active) {
        val sm = ctx.getSystemService(SensorManager::class.java)
        val s = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { cur.value(e.timestamp / 1_000_000L, e.values[0].toDouble(), e.values[1].toDouble(), e.values[2].toDouble()) }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (active && s != null) sm.registerListener(l, s, periodUs)
        onDispose { sm?.unregisterListener(l) }
    }
    LifecycleEffect(onStop = { /* 화면이 내려가면 Compose가 곧 정리하지만, 눌린 상태가 남지 않게 호출 쪽에서 active를 끈다 */ })
}

private fun hasAccelerometer(ctx: Context) = ctx.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThrowCard() {
    val ctx = LocalContext.current
    val target = rememberQuickTarget()
    val hasSensor = remember { hasAccelerometer(ctx) }
    val items = remember { PocketStore.load(ctx).bags.flatMap { it.items } .take(8) }
    var pick by remember { mutableStateOf<Pocket.Item?>(items.firstOrNull()) }
    var armed by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val det = remember { ThrowDetector() }
    val dedupe = remember { DedupeGuard() }

    fun send(viaThrow: Boolean) {
        val it = pick ?: run { msg = "던질 항목을 먼저 골라 주세요."; return }
        val t = target ?: run { msg = "같은 Wi-Fi로 직접 연결된 노트북이 없어요."; return }
        val key = "pocket:${it.id}:${it.text.hashCode()}"
        val now = SystemClock.elapsedRealtime()
        if (busy) return
        if (!dedupe.allow(key, now)) { msg = "이미 보낸 항목이에요(10분 안에는 같은 것을 다시 보내지 않아요). 아래 [다시 보낼 수 있게 하기]를 누르세요."; return }
        busy = true
        val done: (Boolean, String) -> Unit = { ok, m -> busy = false; msg = (if (viaThrow) "던졌어요: " else "") + m; if (ok) { dedupe.markSent(key, SystemClock.elapsedRealtime()); vibrate(ctx, 120) } }
        when (it.type) {
            Pocket.Type.IMAGE -> {
                val bytes = PocketStore.readImage(ctx, it.id)
                if (bytes == null) { busy = false; msg = "그림 파일을 읽지 못했어요." }
                else sendQuickBytes(t, bytes, "clip", null, { _, _ -> }, done)
            }
            else -> sendQuickText(t, QuickMessages.Kind.CLIP_TEXT, it.text, done)
        }
    }

    AccelEffect(active = armed, periodUs = 20_000) { ms, x, y, z -> if (det.feed(ms, x, y, z)) send(true) }

    Section("흔들어 보내기", "작업 주머니의 글·링크·그림을 고른 뒤, 아래 [누른 채 던지기]를 손가락으로 누르고 있는 동안에만 폰을 노트북 쪽으로 휙 움직이면 노트북 클립보드로 보내요. 손을 떼면 센서가 꺼져요.") {
        if (!hasSensor) { Text("이 폰에는 가속도 센서가 없어 던지기를 쓸 수 없어요. [보내기] 버튼을 쓰세요.", style = MaterialTheme.typography.bodyMedium) }
        if (items.isEmpty()) Text("작업 주머니가 비어 있어요. 위의 '작업 주머니' 카드에 글이나 그림을 먼저 담아 주세요.", style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items.forEach { it -> FilterChip(selected = pick?.id == it.id, onClick = { pick = it }, label = { Text(it.text.replace('\n', ' ').take(14)) }) }
        }
        if (target == null) Text("같은 Wi-Fi로 직접 연결된 노트북이 있어야 해요(노트북 앱에서 '폰이 보낸 글·그림 받기'도 켜 두세요).", style = MaterialTheme.typography.bodySmall)
        else if (pick?.type == Pocket.Type.IMAGE && !target.image) Text("연결된 노트북이 그림 전송을 지원하지 않아요.", style = MaterialTheme.typography.bodySmall)
        else if (pick?.type != Pocket.Type.IMAGE && !target.clip) Text("연결된 노트북이 클립보드 전달을 지원하지 않아요(Windows 노트북 앱 필요).", style = MaterialTheme.typography.bodySmall)
        val ready = target != null && pick != null && !busy
        if (hasSensor) {
            Surface(
                color = if (armed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth().minTouch().pointerInput(ready) {
                    detectTapGestures(onPress = { if (ready) { armed = true; msg = null; tryAwaitRelease(); armed = false } })
                },
            ) {
                Box(Modifier.padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(if (armed) "누르는 중… 지금 휙!" else "누른 채 던지기", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (armed) Indicator("가속도 센서 켜짐 (손을 떼면 꺼져요, 저장 안 함)")
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { send(false) }, enabled = ready, modifier = Modifier.minTouch()) { Text(if (busy) "보내는 중…" else "보내기") }
            OutlinedButton(onClick = { dedupe.clear(); msg = "이제 다시 보낼 수 있어요." }, modifier = Modifier.minTouch()) { Text("다시 보낼 수 있게 하기") }
        }
        msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        Text("같은 항목은 10분 안에 두 번 보내지 않아요. '당겨서 가져오기'와 여러 장 한 번에 던지기는 만들지 않았어요. 던지는 세기 기준은 추정치라 기기에서 맞춰 봐야 해요.", style = MaterialTheme.typography.bodySmall)
    }
}

// ───────────────────────── 24 책상 마법 스티커 ─────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StickerCard(timer: PhoneTimer) {
    val ctx = LocalContext.current
    val activity = ctx.activity()
    val nfc = remember { NfcAdapter.getDefaultAdapter(ctx) }
    var list by remember { mutableStateOf(Stickers.decode(prefs(ctx).getString("stickers", null))) }
    val session = remember { Stickers.Session() }
    var reading by remember { mutableStateOf(false) }
    var registering by remember { mutableStateOf<Triple<String, Stickers.Kind, String>?>(null) }
    var label by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(Stickers.Kind.OPEN_URL) }
    var arg by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    val schedTarget = directTarget(ToolsBMessages.F_SCHED)

    fun save(l: List<Stickers.Sticker>) { list = l; prefs(ctx).edit().putString("stickers", Stickers.encode(l)).apply() }

    // 스티커는 남이 붙여 둔 것을 대는 일이 있어, 주소를 열기 전에 항상 한 번 확인한다.
    var confirmOpen by remember { mutableStateOf<Stickers.Sticker?>(null) }

    // 예약은 노트북의 답을 받은 뒤에야 됐다고 말한다('조건 예약' 스위치가 꺼져 있으면 거절된다).
    var schedPending by remember { mutableStateOf<Pair<String, String>?>(null) }
    val schedBusy = "sched" in ToolsBHub.busy
    LaunchedEffect(schedPending, schedBusy) {
        val (name, done) = schedPending ?: return@LaunchedEffect
        if (schedBusy) return@LaunchedEffect
        val err = ToolsBHub.status["sched"].orEmpty()
        msg = if (err.isEmpty()) done else "「$name」: 예약하지 못했어요. $err 노트북 [도구 허용]의 '조건 예약' 스위치를 확인해 주세요."
        schedPending = null
    }

    fun run(s: Stickers.Sticker, starting: Boolean) {
        when (s.kind) {
            Stickers.Kind.OPEN_URL -> confirmOpen = s
            Stickers.Kind.TIMER -> {
                if (starting) { timer.start(s.arg.toIntOrNull() ?: 25, s.label); msg = "「${s.label}」 타이머를 시작했어요. 같은 스티커를 다시 대면 끝나요." }
                else { timer.stop(); msg = "「${s.label}」 타이머를 끝냈어요." }
            }
            Stickers.Kind.SCHED_AFTER -> {
                val mins = s.arg.toIntOrNull() ?: 10
                val cal = java.util.Calendar.getInstance()
                val at = Stickers.timeAfter(cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), mins)
                when {
                    schedTarget == null || ToolsBMessages.F_SCHED !in schedTarget.features -> msg = "「${s.label}」: 조건 예약을 지원하는 노트북이 직접 연결돼 있지 않아요."
                    at == null -> msg = "「${s.label}」: ${mins}분 뒤가 자정을 넘어서 예약할 수 없어요."
                    else -> {
                        ToolsBHub.schedAdd(schedTarget.id, SchedMessages.Draft(listOf(SchedMessages.Cond.Time(at.first, at.second)), SchedMessages.Join.AND, SchedMessages.Repeat.ONCE))
                        msg = "「${s.label}」: 조건 예약을 요청하는 중…"
                        schedPending = s.label to "「${s.label}」: %02d:%02d에 폰에 알림이 오도록 예약했어요.".format(at.first, at.second)
                    }
                }
            }
        }
    }

    confirmOpen?.let { st ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmOpen = null },
            title = { Text("「${st.label}」 주소를 열까요?") },
            text = { Text("노트북에서 이 주소를 열어요.\n${st.arg}") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    confirmOpen = null
                    val r = LinkRuntime.reachable().firstOrNull()
                    if (r == null) { msg = "「${st.label}」: 연결된 노트북이 없어요." }
                    else {
                        msg = "「${st.label}」: 노트북에 열기를 요청했어요…"
                        LinkRuntime.sendPageHandoffAsync(r.deviceId, st.arg) { res -> mainHandler.post { msg = "「${st.label}」: " + HandoffMessages.text(ctx, res) } }
                    }
                }, modifier = Modifier.minTouch()) { Text("열기") }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmOpen = null }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }

    fun onKey(key: String?) {
        if (key == null) { msg = "읽을 수 없는 스티커예요(이 NFC는 읽을 때마다 번호가 바뀌는 종류일 수 있어요)."; return }
        val reg = registering
        if (reg != null) {
            val err = Stickers.validate(reg.first, reg.second, reg.third, list, key)
            if (err != null) { msg = err; registering = null; return }
            save(list + Stickers.Sticker(key, reg.first.trim(), reg.second, reg.third.trim()))
            registering = null; label = ""; arg = ""
            msg = "「${reg.first.trim()}」 스티커를 등록했어요."
            return
        }
        when (val o = session.scan(list, key, SystemClock.elapsedRealtime())) {
            is Stickers.Outcome.Unknown -> msg = "등록하지 않은 스티커라 아무것도 하지 않았어요."
            is Stickers.Outcome.Repeat -> {}
            is Stickers.Outcome.Fire -> run(o.sticker, o.starting)
        }
    }

    // NFC 읽기: 켜 둔 동안, 도구 탭에 있을 때(카드를 접어도 계속)
    DisposableEffect(reading, nfc != null && nfc.isEnabled) {
        if (reading && activity != null && nfc != null && nfc.isEnabled) {
            nfc.enableReaderMode(activity, { tag -> val k = Stickers.keyForNfc(tag.id); mainHandler.post { onKey(k) } },
                NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V, null)
        }
        onDispose { if (activity != null && nfc != null) runCatching { nfc.disableReaderMode(activity) } }
    }
    LifecycleEffect(onStop = { reading = false })

    fun scanQr() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(ctx, opts).startScan()
            .addOnSuccessListener { onKey(Stickers.keyForQr(it.rawValue)) }
            .addOnFailureListener { msg = "QR 스캐너를 쓸 수 없어요(Google Play 서비스 필요)." }
    }

    Section("NFC 스티커", "NFC 스티커에 폰을 대거나 QR 스티커를 읽으면, 미리 등록한 동작(사이트 열기·타이머·N분 뒤 알림)을 해요. 등록하지 않은 스티커는 무시해요.") {
        when {
            nfc == null -> Text("이 폰에는 NFC가 없어서 NFC 스티커는 쓸 수 없어요. 아래 QR 스티커를 쓰세요.", style = MaterialTheme.typography.bodyMedium)
            !nfc.isEnabled -> {
                Text("폰의 NFC가 꺼져 있어요. 켜야 NFC 스티커를 읽어요.", style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { runCatching { ctx.startActivity(Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }, modifier = Modifier.minTouch()) { Text("NFC 설정 열기") }
            }
            else -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = reading, onCheckedChange = { reading = it })
                    Text("NFC 읽기 켜기(도구 탭에 있는 동안 동작해요. 카드를 접어도 계속 읽고, 다른 탭으로 가면 멈춰요. 위 띠에서 끌 수 있어요)", style = MaterialTheme.typography.bodyMedium)
                }
                if (reading) Indicator("NFC 읽는 중")
            }
        }
        OutlinedButton(onClick = { scanQr() }, modifier = Modifier.minTouch()) { Text("QR 스티커 읽기") }

        Text("등록된 스티커 ${list.size}/${Stickers.MAX}", style = MaterialTheme.typography.titleSmall)
        list.forEach { s ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${s.label} · ${s.kind.label}${if (s.kind != Stickers.Kind.OPEN_URL) " ${s.arg}분" else ""} (${if (s.key.startsWith("nfc")) "NFC" else "QR"})", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick = { save(list.filter { it.key != s.key }) }, modifier = Modifier.minTouch()) { Text("지우기") }
            }
        }

        Text("새 스티커 등록", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(value = label, onValueChange = { label = it.take(20) }, label = { Text("이름(예: 과학 공부)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Stickers.Kind.values().forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k; arg = "" }, label = { Text(k.label) }) }
        }
        OutlinedTextField(
            value = arg, onValueChange = { arg = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (kind == Stickers.Kind.OPEN_URL) "열 주소(https://…)" else "분(1~180)") },
        )
        Button(onClick = {
            // 스티커를 읽기 전에 입력 오류부터 알린다(키는 아직 없으므로 임시 키로 검사).
            val err = Stickers.validate(label, kind, arg, list, "pending")
            if (err != null) msg = err else { registering = Triple(label, kind, arg); msg = "이제 등록할 스티커를 대거나 [QR 스티커 읽기]를 누르세요." ; if (nfc != null && nfc.isEnabled) reading = true }
        }, enabled = registering == null, modifier = Modifier.minTouch()) { Text("등록할 스티커 읽기") }
        if (registering != null) OutlinedButton(onClick = { registering = null; msg = "등록을 취소했어요." }, modifier = Modifier.minTouch()) { Text("등록 취소") }
        msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        Text("스티커에는 아무것도 쓰지 않아요. NFC는 스티커의 고유 번호만 읽고, 번호가 매번 바뀌는 카드(교통카드 등 일부)는 등록할 수 없어요. 아무 QR 코드나 스티커로 쓸 수 있어요. 스티커를 여러 번 대면 시작·끝이 바뀌는 것은 타이머만 해요.", style = MaterialTheme.typography.bodySmall)
    }
}

// ───────────────────────── 27 책상 두드리기 ─────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KnockCard(timer: PhoneTimer) {
    val ctx = LocalContext.current
    val hasSensor = remember { hasAccelerometer(ctx) }
    var on by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf(prefs(ctx).getBoolean("knock_live", false)) }
    var sens by remember { mutableStateOf(prefs(ctx).getInt("knock_sens", 3).toFloat()) }
    var a2 by remember { mutableStateOf(runCatching { KnockAction.valueOf(prefs(ctx).getString("knock_a2", "") ?: "") }.getOrDefault(KnockAction.SHOW_MARK)) }
    var a3 by remember { mutableStateOf(runCatching { KnockAction.valueOf(prefs(ctx).getString("knock_a3", "") ?: "") }.getOrDefault(KnockAction.NONE)) }
    var url by remember { mutableStateOf(prefs(ctx).getString("knock_url", "") ?: "") }
    var last by remember { mutableStateOf<String?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    var cooldownUntil by remember { mutableLongStateOf(0L) }
    val det = remember(sens.toInt()) { KnockDetector(sens.toInt()) }

    fun doAction(a: KnockAction) {
        when (a) {
            KnockAction.NONE -> {}
            KnockAction.SHOW_MARK -> msg = "동작: 표시했어요."
            KnockAction.TIMER_5 -> { timer.start(5, "두드리기"); msg = "동작: 5분 타이머를 시작했어요." }
            KnockAction.OPEN_URL -> {
                val r = LinkRuntime.reachable().firstOrNull()
                if (!PageHandoff.validateUrl(url.trim()).ok) msg = "열 주소가 올바르지 않아요."
                else if (r == null) msg = "연결된 노트북이 없어요."
                else LinkRuntime.sendPageHandoffAsync(r.deviceId, url.trim()) { res -> mainHandler.post { msg = "동작: " + HandoffMessages.text(ctx, res) } }
            }
        }
    }

    AccelEffect(active = on && hasSensor, periodUs = 5_000) { ms, x, y, z ->
        val n = det.feed(ms, x, y, z)
        if (n != null) {
            last = "${n}번 두드림 인식" + if (!live) " (연습 중: 동작은 하지 않았어요)" else ""
            if (live && SystemClock.elapsedRealtime() >= cooldownUntil) {
                cooldownUntil = SystemClock.elapsedRealtime() + 5_000
                doAction(if (n == 2) a2 else a3)
            }
        } else det.lastRejected?.let { r -> if (last != r) last = r }
    }
    LifecycleEffect(onStop = { on = false })

    Section("책상 두드리기", "폰을 책상 위에 평평하게 두고 책상을 두 번·세 번 두드리면 정해 둔 동작을 해요. 동작은 안전한 것(표시·타이머·정한 주소 열기)만 고를 수 있고, 파일 삭제·종료·입력 같은 위험한 동작은 연결할 수 없어요.") {
        if (!hasSensor) { Text("이 폰에는 가속도 센서가 없어 쓸 수 없어요.", style = MaterialTheme.typography.bodyMedium); return@Section }
        Text("민감도 ${sens.toInt()} (1 둔함 ~ 5 예민)", style = MaterialTheme.typography.bodyMedium)
        Slider(value = sens, onValueChange = { sens = it.toInt().toFloat(); prefs(ctx).edit().putInt("knock_sens", sens.toInt()).apply() }, valueRange = 1f..5f, steps = 3)
        Text("두 번 두드리면", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { KnockAction.values().forEach { a -> FilterChip(selected = a2 == a, onClick = { a2 = a; prefs(ctx).edit().putString("knock_a2", a.name).apply() }, label = { Text(a.label) }) } }
        Text("세 번 두드리면", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { KnockAction.values().forEach { a -> FilterChip(selected = a3 == a, onClick = { a3 = a; prefs(ctx).edit().putString("knock_a3", a.name).apply() }, label = { Text(a.label) }) } }
        if (a2 == KnockAction.OPEN_URL || a3 == KnockAction.OPEN_URL) {
            OutlinedTextField(value = url, onValueChange = { url = it; prefs(ctx).edit().putString("knock_url", it).apply() }, label = { Text("열 주소(https://…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = live, onCheckedChange = { live = it; prefs(ctx).edit().putBoolean("knock_live", it).apply() })
            Text(if (live) "실제로 동작 실행(연습 끔)" else "연습 중: 인식만 하고 동작은 안 해요", style = MaterialTheme.typography.bodyMedium)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = on, onCheckedChange = { on = it; if (it) { last = null; msg = null } })
            Text("두드림 감지 켜기(도구 탭에 있는 동안 동작해요. 카드를 접어도 계속 감지하고, 다른 탭으로 가면 멈춰요. 위 띠에서 끌 수 있어요)", style = MaterialTheme.typography.bodyMedium)
        }
        if (on) Indicator("가속도 센서 켜짐 (값은 저장하지 않아요)")
        last?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        Text("오작동을 줄이려고: 폰이 평평하지 않거나 움직이는 중이면 무시, 한 번만 두드리면 무시, 타자처럼 빠르고 많은 진동은 무시, 실행 뒤 5초는 쉬어요. 순서는 '켜기 → 연습으로 민감도 맞추기 → 동작 지정 → 실행'을 권해요. 합성 진동으로만 시험했고 실제 책상·키보드 10분 시험은 못 했어요.", style = MaterialTheme.typography.bodySmall)
    }
}

// ───────────────────────── 37 소음 감지 안내 ─────────────────────────

@Composable
private fun NoiseCard() {
    val ctx = LocalContext.current
    val requestPerm = rememberPermissionRequester()
    var on by remember { mutableStateOf(false) }
    var level by remember { mutableStateOf(0.0) }
    var thr by remember { mutableStateOf(prefs(ctx).getInt("noise_thr", 50).toFloat()) }
    var suggest by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }

    DisposableEffect(on) {
        var thread: Thread? = null
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        if (on) {
            val watch = NoiseWatch(thr.toDouble())
            thread = Thread {
                val rate = 16_000
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = runCatching { AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 4096)) }.getOrNull()
                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    mainHandler.post { err = "마이크를 열 수 없어요(다른 앱이 쓰는 중일 수 있어요)."; on = false }
                    rec?.release(); return@Thread
                }
                val buf = ShortArray(rate / 10) // 0.1초 덩어리: 음량 숫자를 구한 뒤 바로 덮어쓰며 어디에도 저장하지 않는다
                try {
                    rec.startRecording()
                    while (!stop.get()) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        val lv = NoiseLevel.level(buf, n)
                        val ev = watch.feed(SystemClock.elapsedRealtime(), lv)
                        mainHandler.post {
                            level = lv
                            if (ev == NoiseWatch.Event.SUGGEST) suggest = true
                            if (ev == NoiseWatch.Event.CALM) { suggest = false; note = "조용해졌어요. 켜 둔 자막 등은 직접 끄시면 돼요(앱이 바꾼 설정은 없어요)." }
                        }
                    }
                } catch (e: IllegalStateException) {
                    mainHandler.post { err = "마이크를 열 수 없어요(다른 앱이 쓰는 중일 수 있어요)."; on = false }
                } finally { runCatching { rec.stop() }; rec.release() }
            }.also { it.isDaemon = true; it.start() }
        }
        onDispose { stop.set(true); level = 0.0 }
    }
    LifecycleEffect(onStop = { on = false })

    Section("소음 감지 안내", "마이크로 주변 소리의 '크기 숫자'만 읽어요. 소리를 녹음하거나 저장하거나 보내지 않아요. 시끄러운 상태가 5초 이어지면 자막을 켜 보라고 안내해요(자동으로 켜지 않아요).") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = on, onCheckedChange = { want ->
                if (!want) { on = false; suggest = false }
                else requestPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) { on = true; err = null; note = null; suggest = false } else err = "마이크 권한이 없어서 쓸 수 없어요. 앱 설정에서 허용해 주세요." }
            })
            Text("소음 감지 켜기(도구 탭에 있는 동안 동작해요. 카드를 접어도 계속 재고, 다른 탭으로 가면 멈춰요. 위 띠에서 끌 수 있어요)", style = MaterialTheme.typography.bodyMedium)
        }
        Text("시끄럽다고 볼 기준 ${thr.toInt()}", style = MaterialTheme.typography.bodyMedium)
        Slider(value = thr, onValueChange = { thr = it.toInt().toFloat(); prefs(ctx).edit().putInt("noise_thr", thr.toInt()).apply() }, valueRange = 30f..75f, enabled = !on)
        if (on) {
            Indicator("마이크 켜짐 (음량 숫자만 읽고 녹음하지 않아요)")
            LinearProgressIndicator(progress = { (level / 90.0).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            Text("지금 소리 크기 ${level.toInt()} (${NoiseLevel.label(level)}) — 보정되지 않은 상대값이라 실제 dB과 달라요", style = MaterialTheme.typography.bodyMedium)
        }
        if (suggest) {
            Surface(tonalElevation = 4.dp, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("주변이 계속 시끄러워요. 자막을 켜 볼까요?", style = MaterialTheme.typography.titleSmall)
                    Text("영상·소리를 듣는 중이라면 음량을 올리거나 이어폰을 쓰는 것도 좋아요.", style = MaterialTheme.typography.bodyMedium)
                    OutlinedButton(onClick = {
                        if (!runCatching { ctx.startActivity(Intent(Settings.ACTION_CAPTIONING_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) note = "이 폰에서는 자막 설정을 열 수 없어요. 설정 앱에서 '자막'을 찾아 주세요."
                    }, modifier = Modifier.minTouch()) { Text("자막 설정 열기(내가 직접 켜요)") }
                    OutlinedButton(onClick = { suggest = false }, modifier = Modifier.minTouch()) { Text("괜찮아요") }
                }
            }
        }
        err?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        note?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        Text("한 번 제안한 뒤에는 조용해질 때까지 다시 제안하지 않아요. 과목·장소별 기준 저장은 만들지 않았어요. 앱이 자막 설정을 대신 바꾸지는 않아요.", style = MaterialTheme.typography.bodySmall)
    }
}
