package app.linkbridge.ui.tools

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Practice
import app.linkbridge.core.PracticeHistory
import app.linkbridge.core.ScriptFollower
import app.linkbridge.core.SlideTimes
import app.linkbridge.core.SpeechCoach
import app.linkbridge.link.VolumeKeyPad
import app.linkbridge.ui.rememberPermissionRequester

private fun prefs(ctx: Context) = ctx.getSharedPreferences("coach2", Context.MODE_PRIVATE)
private fun buzz(ctx: Context, ms: Long) {
    runCatching { ctx.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)) }
}

/**
 * 발표 코치(슬라이드별 시간·대본 따라가기·연습 기록). 슬라이드는 화면의 큰 버튼(또는 켜 두면 볼륨 버튼)으로 넘김 표시를 하고, 한 장이 예산(목표/장수)의
 * 1.5배를 넘기면 짧게 진동해요. 대본 따라가기는 음성 인식(가능하면 기기 안)의 부분 결과를 글자 겹침으로 비교해 지금 문장을 색으로 보여 줘요.
 * 음성 인식이 없거나 거절되면 대본 따라가기는 [다음 문장] 버튼으로 손으로 하고, 시간·슬라이드 기록은 그대로 돼요. 인식된 글과 소리는 저장하지 않아요.
 */
@Composable
fun PresentationCoachCard() {
    val ctx = LocalContext.current
    val requestPerm = rememberPermissionRequester()
    var script by remember { mutableStateOf(prefs(ctx).getString("script", "") ?: "") }
    var goalMin by remember { mutableStateOf(prefs(ctx).getInt("goal", 5)) }
    var slides by remember { mutableStateOf(prefs(ctx).getInt("slides", 5)) }
    var history by remember { mutableStateOf(PracticeHistory.decode(prefs(ctx).getString("history", ""))) }
    var running by remember { mutableStateOf(false) }
    var useMic by remember { mutableStateOf(false) }
    var useVolume by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(0L) }
    var slideNo by remember { mutableStateOf(1) }
    var cur by remember { mutableStateOf(-1) }
    var result by remember { mutableStateOf<Practice?>(null) }
    var warned by remember { mutableStateOf(-1) }
    val follower = remember(script) { ScriptFollower(script) }
    val times = remember { SlideTimes() }
    val spoken = remember { StringBuilder() }
    val available = remember { SpeechRecognizer.isRecognitionAvailable(ctx) }
    val onDevice = remember { Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) }
    val h = remember { Handler(Looper.getMainLooper()) }
    var rec by remember { mutableStateOf<SpeechRecognizer?>(null) }
    var alive by remember { mutableStateOf(false) }
    var startAt by remember { mutableLongStateOf(0L) }
    var pad by remember { mutableStateOf<VolumeKeyPad?>(null) }

    fun mark() {
        if (running && times.mark(SystemClock.elapsedRealtime())) { slideNo = times.slide; warned = -1; buzz(ctx, 80) }
    }
    HoldMicWhile(running && useMic)
    fun stopAll() { alive = false; rec?.destroy(); rec = null; pad?.stop(); pad = null }
    fun finish() {
        if (!running) return
        running = false
        val end = SystemClock.elapsedRealtime()
        val slideMs = times.finish(end)
        stopAll()
        val txt = spoken.toString()
        val p = Practice(System.currentTimeMillis(), end - startAt, goalMin * 60_000L, slideMs, SpeechCoach.words(txt), SpeechCoach.fillers(txt),
            follower.reached, follower.sentences.size, !(useMic && txt.isNotBlank()))
        result = p
        history = PracticeHistory.add(history, p)
        prefs(ctx).edit().putString("history", PracticeHistory.encode(history)).apply()
        spoken.setLength(0)
    }
    fun startRec(fails: Int = 0) {
        rec?.destroy()
        // 기기 안 인식이 실패하면 폰의 기본 인식 서비스로 바꿔 본다.
        val r = if (onDevice && fails == 0) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) else SpeechRecognizer.createSpeechRecognizer(ctx)
        rec = r
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR").putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        fun again(n: Int = fails) { if (alive) h.postDelayed({ if (alive && rec === r) startRec(n) }, 300) } // 말마다 새 인식기
        fun feed(partial: String) { if (follower.onText(spoken.toString() + " " + partial)) cur = follower.current }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(b: Bundle?) { b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(::feed) }
            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) again()
                else if (fails < 2) again(fails + 1)
                else { note = "음성 인식 서비스가 응답하지 않아 대본 따라가기를 손으로 바꿨어요. 시간 기록은 계속돼요. (‘Google’ 앱을 켜고 업데이트해 보세요.)"; useMic = false }
            }
            override fun onResults(b: Bundle?) {
                b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { spoken.append(it).append(' '); feed("") }
                again(minOf(fails, 1)) // 성공했으면 실패 횟수를 되돌린다(기기 안 인식 포기는 유지)
            }
        })
        runCatching { r.startListening(intent) }.onFailure { note = "음성 인식을 시작하지 못해 손으로 따라가요."; useMic = false }
    }
    fun begin() {
        if (script.isBlank() && useMic) { note = "대본을 붙여 넣어야 따라갈 수 있어요."; return }
        spoken.setLength(0); follower.reset(); cur = -1; result = null; note = null; warned = -1; slideNo = 1
        startAt = SystemClock.elapsedRealtime(); times.start(startAt); running = true; alive = true
        if (useMic) startRec()
        if (useVolume) {
            val p = VolumeKeyPad(ctx) { _ -> h.post { mark() } }
            if (p.start()) pad = p else note = "이 폰에서는 볼륨 버튼을 쓸 수 없어요. 화면의 [다음 슬라이드]를 눌러 주세요."
        }
    }
    LaunchedEffect(running) {
        while (running) {
            now = SystemClock.elapsedRealtime()
            val budget = if (slides > 0) goalMin * 60_000L / slides else 0L
            if (budget > 0 && times.currentSlideMs(now) > budget * 3 / 2 && warned != times.slide) { warned = times.slide; buzz(ctx, 400) }
            kotlinx.coroutines.delay(300)
        }
    }
    DisposableEffect(Unit) { onDispose { stopAll() } }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("발표 코치(슬라이드별 시간·대본 따라가기)", style = MaterialTheme.typography.titleMedium)
            if (!running) {
                OutlinedTextField(value = script, onValueChange = { script = it.take(30_000); prefs(ctx).edit().putString("script", script).apply() }, label = { Text("대본 붙여넣기(폰에만 저장돼요, 비워도 돼요)") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("목표 ${goalMin}분", Modifier.weight(1f))
                    OutlinedButton(onClick = { goalMin = (goalMin - 1).coerceAtLeast(1); prefs(ctx).edit().putInt("goal", goalMin).apply() }) { Text("−") }
                    OutlinedButton(onClick = { goalMin = (goalMin + 1).coerceAtMost(60); prefs(ctx).edit().putInt("goal", goalMin).apply() }) { Text("+") }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("슬라이드 ${slides}장(장마다 쓸 시간 = 목표÷장수)", Modifier.weight(1f))
                    OutlinedButton(onClick = { slides = (slides - 1).coerceAtLeast(1); prefs(ctx).edit().putInt("slides", slides).apply() }) { Text("−") }
                    OutlinedButton(onClick = { slides = (slides + 1).coerceAtMost(99); prefs(ctx).edit().putInt("slides", slides).apply() }) { Text("+") }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = useMic, onCheckedChange = { want ->
                        if (!want) useMic = false
                        else if (!available) note = "이 폰에는 음성 인식 서비스가 없어요. 대본은 [다음 문장] 버튼으로 손으로 따라가고, 시간·슬라이드 기록은 그대로 돼요."
                        else requestPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) { useMic = true; note = null } else note = "마이크 권한이 없어서 손으로 따라가요." }
                    })
                    Text("음성 인식으로 대본 따라가기(마이크)", style = MaterialTheme.typography.bodyMedium)
                }
                Text(if (!available) "이 폰: 음성 인식 서비스 없음 → 손으로 따라가기만 가능." else if (onDevice) "이 폰: 기기 안 음성 인식을 쓸 수 있어요(구현은 제조사마다 달라요)." else "이 폰: 기기 안 인식을 확인하지 못했어요. 인식 서비스가 소리를 인터넷으로 보낼 수 있어요.", style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = useVolume, onCheckedChange = { useVolume = it })
                    Text("볼륨 버튼으로 슬라이드 넘김 표시(폰에 따라 안 될 수 있어요)", style = MaterialTheme.typography.bodyMedium)
                }
                Button(onClick = ::begin) { Text("연습 시작") }
            } else {
                Text("${SpeechCoach.fmt(now - startAt)} / 목표 ${SpeechCoach.fmt(goalMin * 60_000L)} · 슬라이드 $slideNo/${slides} · 이번 장 ${SpeechCoach.fmt(times.currentSlideMs(now))}", style = MaterialTheme.typography.titleSmall)
                Button(onClick = ::mark, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) { Text("다음 슬라이드 ▶ (눌러서 표시)") }
                if (follower.sentences.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("대본 ${(cur + 1).coerceAtLeast(0)}/${follower.sentences.size}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        if (!useMic) OutlinedButton(onClick = { cur = (cur + 1).coerceAtMost(follower.sentences.size - 1) }) { Text("다음 문장") }
                    }
                    val from = (cur - 1).coerceAtLeast(0)
                    for (i in from..(from + 4).coerceAtMost(follower.sentences.size - 1)) {
                        Text(follower.sentences[i], Modifier.fillMaxWidth().background(if (i == cur) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface).padding(6.dp),
                            style = if (i == cur) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium)
                    }
                }
                Button(onClick = ::finish) { Text("연습 끝내기") }
            }
            note?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            result?.let { p ->
                val prev = history.dropLast(1).lastOrNull()
                Text(PracticeHistory.export(p, history), style = MaterialTheme.typography.bodyMedium)
                for (l in PracticeHistory.compare(prev, p)) if (l.isNotBlank()) Text("· $l", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, PracticeHistory.export(p, history))
                    ctx.startActivity(Intent.createChooser(send, "연습 요약 내보내기").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }) { Text("요약 내보내기(글만, 대본 내용은 안 들어가요)") }
            }
            if (!running && history.isNotEmpty()) {
                Text("연습 기록(최근 ${history.size}번)", style = MaterialTheme.typography.titleSmall)
                PracticeHistory.trend(history)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                for (p in history.takeLast(5).reversed()) Text("${java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.KOREA).format(java.util.Date(p.dateMs))}  ${PracticeHistory.fmt(p.totalMs)}  슬라이드 ${p.slideMs.size}장" + if (!p.timingOnly) "  군더더기 ${p.fillers}" else "", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { history = emptyList(); result = null; prefs(ctx).edit().remove("history").apply() }) { Text("기록 지우기") }
            }
        }
    }
}
