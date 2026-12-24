package app.linkbridge.ui.tools

import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.Manifest
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.linkbridge.core.ErrorHelper
import app.linkbridge.core.ReviewQuiz
import app.linkbridge.core.SchedMessages
import app.linkbridge.core.Situation
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.core.VoiceRule
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.QuizReminderReceiver
import app.linkbridge.link.ToolsBFocus
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.hasPermissions
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberPermissionRequester
import kotlinx.coroutines.delay
import java.util.Calendar
import java.util.TimeZone

private fun sp(c: Context, n: String) = c.applicationContext.getSharedPreferences(n, Context.MODE_PRIVATE)

@Composable
private fun Box2(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** 28 오류 해결사: 파이썬 오류 글을 규칙 사전으로 힌트 -> 설명 -> 정답. 폰 안에서만 풀고 어디로도 보내지 않는다. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ErrorHelperCard() {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<ErrorHelper.Result?>(null) }
    var shownMasked by remember { mutableStateOf("") }
    var stage by remember { mutableStateOf<ErrorHelper.Stage?>(null) }
    var notWorked by remember { mutableStateOf(false) }
    var stats by remember { mutableStateOf(ErrorHelper.Stats.decode(sp(ctx, "error_helper").getString("stats", null))) }
    Box2("오류 해결사") {
        HubDesc("파이썬 실행 창의 오류 글을 붙여 넣으면 힌트 -> 설명 -> 정답 순서로 알려 줘요. 폰 안의 규칙 사전으로만 풀고 인터넷·AI로 보내지 않아요. 사전에 없는 오류는 거짓으로 풀지 않고 '해결 안 됨'이라고 말해요.", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(text, { text = it.take(ErrorHelper.MAX_INPUT) }, label = { Text("오류 글(마지막 줄이 가장 중요해요)") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth())
        Button(onClick = {
            shownMasked = ErrorHelper.mask(text); result = ErrorHelper.solve(text); stage = ErrorHelper.next(null); notWorked = false
            (result as? ErrorHelper.Result.Solved)?.let { stats = ErrorHelper.Stats.add(stats, it.rule.id); sp(ctx, "error_helper").edit().putString("stats", ErrorHelper.Stats.encode(stats)).apply() }
        }, enabled = text.isNotBlank(), modifier = Modifier.fillMaxWidth().minTouch()) { Text("풀어 보기") }
        if (shownMasked.isNotEmpty()) {
            Text("분석한 글 전체(비밀번호·키·이메일처럼 보이는 부분은 ●●●●로 가렸어요)", style = MaterialTheme.typography.titleSmall)
            Text(shownMasked, style = MaterialTheme.typography.bodySmall)
        }
        when (val r = result) {
            is ErrorHelper.Result.Solved -> {
                Text(r.rule.title + (r.line?.let { " (${it}번째 줄 근처)" } ?: ""), style = MaterialTheme.typography.titleSmall)
                val s = stage
                Text("힌트: " + r.hint, style = MaterialTheme.typography.bodyLarge)
                if (s != null && s >= ErrorHelper.Stage.EXPLAIN) Text("설명: " + r.explain, style = MaterialTheme.typography.bodyLarge)
                if (s != null && s >= ErrorHelper.Stage.ANSWER) Text("정답: " + r.answer, style = MaterialTheme.typography.bodyLarge)
                ErrorHelper.next(s)?.let { n -> OutlinedButton(onClick = { stage = n }, modifier = Modifier.minTouch()) { Text(if (n == ErrorHelper.Stage.EXPLAIN) "설명 보기" else "정답 보기") } }
                if (s == ErrorHelper.Stage.ANSWER) {
                    OutlinedButton(onClick = { notWorked = true }, modifier = Modifier.minTouch()) { Text("해결 안 됨") }
                }
                if (notWorked) {
                    Text("해결 안 됨: 다른 원인을 확인해 보세요.", style = MaterialTheme.typography.titleSmall)
                    listOf("오류가 가리킨 줄 말고 바로 위 줄도 읽어 보세요.", "의심되는 줄에 print()로 값을 찍어 보세요.", "고친 파일을 저장한 뒤 다시 실행했는지 확인하세요.", "오류 마지막 줄을 개인 정보를 지운 채 검색해 보세요.").forEach { Text("- $it", style = MaterialTheme.typography.bodySmall) }
                }
            }
            is ErrorHelper.Result.Unsolved -> {
                Text("해결 안 됨", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                Text(r.reason, style = MaterialTheme.typography.bodyMedium)
                r.errorLine?.let { Text("찾은 오류 줄: $it", style = MaterialTheme.typography.bodySmall) }
                r.tips.forEach { Text("- $it", style = MaterialTheme.typography.bodySmall) }
            }
            null -> {}
        }
        val top = ErrorHelper.Stats.top(stats, 3)
        if (top.isNotEmpty()) {
            Text("자주 만나는 오류(복습)", style = MaterialTheme.typography.titleSmall)
            top.forEach { (rule, n) -> Text("${rule.title}: ${n}번 · 힌트 ${rule.hint}", style = MaterialTheme.typography.bodySmall) }
            TextButton(onClick = { stats = emptyMap(); sp(ctx, "error_helper").edit().clear().apply() }, modifier = Modifier.minTouch()) { Text("기록 지우기") }
        }
    }
}

/** 29 말로 규칙 만들기: 정해진 문형을 조건 예약으로. 음성은 17 받아쓰기와 같은 폰 음성 인식. 알림만 만들 수 있다. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VoiceRuleCard() {
    val ctx = LocalContext.current
    val available = remember { SpeechRecognizer.isRecognitionAvailable(ctx) }
    var text by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    HoldMicWhile(listening)
    var msg by remember { mutableStateOf<String?>(null) }
    var parsed by remember { mutableStateOf<VoiceRule.Parsed?>(null) }
    var sent by remember { mutableStateOf(false) }
    var rec by remember { mutableStateOf<SpeechRecognizer?>(null) }
    val requestPerm = rememberPermissionRequester()
    val t = directTarget(ToolsBMessages.F_SCHED)
    DisposableEffect(Unit) { onDispose { rec?.destroy(); rec = null } }
    fun heard(best: String) { text = best; parsed = VoiceRule.parse(best); msg = null; sent = false }
    val openDialog = rememberSpeechDialog(::heard) { msg = it }
    var stopping by remember { mutableStateOf(false) }
    fun listen(retried: Boolean = false) {
        stopping = false
        rec?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx); rec = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { msg = "듣고 있어요. 말씀하세요." }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onError(error: Int) {
                if (rec !== r) return
                listening = false
                if (stopping || !speechRetryable(error)) { msg = speechError(error); return }
                r.destroy(); rec = null
                if (!retried) listen(true) else openDialog()
            }
            override fun onResults(results: Bundle?) {
                listening = false
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (best.isBlank()) { msg = "알아듣지 못했어요."; return }
                heard(best)
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR").putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        listening = true
        runCatching { r.startListening(i) }.onFailure { listening = false; msg = "음성 인식을 시작하지 못했어요." }
    }
    Box2("말로 규칙 만들기") {
        HubDesc("정해진 문형으로 말하거나 쓰면 조건 예약(알림)을 만들어요. 알림만 만들 수 있고, 삭제·전송·종료 같은 동작은 말로 만들지 않아요. 만들기 전에 해석 결과를 먼저 보여 줘요.", style = MaterialTheme.typography.bodyMedium)
        Text("예시: " + VoiceRule.EXAMPLES.joinToString(" / "), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(text, { text = it.take(120); parsed = null; sent = false }, label = { Text("말한 내용(고쳐도 돼요)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (available) Button(onClick = {
                if (listening) { stopping = true; rec?.stopListening(); return@Button }
                if (ctx.hasPermissions(listOf(Manifest.permission.RECORD_AUDIO))) listen()
                else requestPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) listen() else msg = "마이크 권한이 없어요." }
            }, modifier = Modifier.minTouch()) { Text(if (listening) "말 끝내기" else "말하기") }
            OutlinedButton(onClick = { parsed = VoiceRule.parse(text) }, enabled = text.isNotBlank(), modifier = Modifier.minTouch()) { Text("해석하기") }
        }
        if (!available) Text("이 폰에는 음성 인식 서비스가 없어서 글로만 입력할 수 있어요.", style = MaterialTheme.typography.bodySmall)
        msg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        when (val p = parsed) {
            is VoiceRule.Parsed.Ok -> {
                Text("이렇게 이해했어요: " + p.summary, style = MaterialTheme.typography.bodyLarge)
                Button(onClick = { t?.let { ToolsBHub.schedAdd(it.id, p.draft); msg = null; sent = true } }, enabled = t != null && ToolsBMessages.F_SCHED in t.features, modifier = Modifier.fillMaxWidth().minTouch()) { Text("이 규칙 예약하기") }
                // 노트북의 답을 보고 말한다: 스위치가 꺼져 있거나 답이 없으면 그 이유가 빨간 줄로 나온다.
                if (sent) {
                    StatusLine("sched")
                    if ("sched" !in ToolsBHub.busy && ToolsBHub.status["sched"].isNullOrEmpty()) Text("예약했어요. 위쪽 '조건 예약' 카드에서 목록을 볼 수 있어요.", style = MaterialTheme.typography.bodySmall)
                }
                if (t == null || ToolsBMessages.F_SCHED !in t.features) Text("같은 Wi-Fi 직접 연결된 노트북(조건 예약 허용을 켠)이 있어야 예약돼요.", style = MaterialTheme.typography.bodySmall)
            }
            is VoiceRule.Parsed.Fail -> Text(p.reason + " 위쪽 '조건 예약' 카드에서 목록을 눌러 직접 만들 수도 있어요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            null -> {}
        }
        Text("끈 규칙은 실행되지 않아요(예약 삭제 = 끄기). 실행 기록·실패 이유는 '조건 예약' 카드의 목록과 최근 알림에 나와요. 한글로 읽은 숫자(\"팔십\")는 못 읽어요.", style = MaterialTheme.typography.bodySmall)
    }
}

private fun offset() = TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong()

/** 31 복습 퀴즈: 정리한 글에서 규칙으로 빈칸·OX 문제를 만들고 틀린 문제는 다시 내며, 1·3·7일 뒤 알림. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuizCard() {
    val ctx = LocalContext.current
    var decks by remember { mutableStateOf(ReviewQuiz.decode(sp(ctx, "review_quiz").getString("decks", null))) }
    fun save(l: List<ReviewQuiz.Deck>) { decks = l; sp(ctx, "review_quiz").edit().putString("decks", ReviewQuiz.encode(l)).apply(); QuizReminderReceiver.schedule(ctx, l, offset()) }
    LaunchedEffect(Unit) { QuizReminderReceiver.schedule(ctx, decks, offset()) }
    var notes by remember { mutableStateOf("") }
    var count by remember { mutableStateOf(6) }
    var generated by remember { mutableStateOf<List<ReviewQuiz.Q>?>(null) }
    var name by remember { mutableStateOf("") }
    var session by remember { mutableStateOf<ReviewQuiz.Session?>(null) }
    var reviewing by remember { mutableStateOf<Long?>(null) }
    var input by remember { mutableStateOf("") }
    var feedback by remember { mutableStateOf<String?>(null) }
    var reported by remember { mutableStateOf(false) }
    Box2("복습 퀴즈") {
        HubDesc("정리한 글을 붙여 넣으면 핵심어 빈칸·OX 문제를 규칙으로 만들어요(AI 아님). 틀린 문제는 다시 내고, 저장하면 1일·3일·7일 뒤에 복습 알림이 가요. 문제마다 글 속 근거 문장을 보여 줘요.", style = MaterialTheme.typography.bodyMedium)
        val s = session
        if (s == null) {
            OutlinedTextField(notes, { notes = it.take(ReviewQuiz.MAX_NOTES) }, label = { Text("정리한 글") }, minLines = 3, maxLines = 8, modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.Center) {
                listOf(4, 6, 10).forEach { n -> FilterChip(selected = count == n, onClick = { count = n }, label = { Text("${n}문제") }) }
            }
            Button(onClick = { val q = ReviewQuiz.generate(notes, count, System.currentTimeMillis()); generated = q; if (q.isNotEmpty()) { session = ReviewQuiz.start(q); reviewing = null; feedback = null; input = "" } }, enabled = notes.length >= 20, modifier = Modifier.fillMaxWidth().minTouch()) { Text("문제 만들기") }
            if (generated?.isEmpty() == true) Text("이 글에서는 문제를 만들지 못했어요. 문장이 12~160자인 글을 더 길게 적어 주세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        } else if (s.done) {
            val total = (generated ?: decks.firstOrNull { it.id == reviewing }?.questions).orEmpty().size
            Text("끝났어요! 처음에 맞힌 문제 ${s.correctFirst}/$total", style = MaterialTheme.typography.titleSmall)
            if (reviewing == null) {
                OutlinedTextField(name, { name = it.take(30) }, label = { Text("묶음 이름(저장하면 복습 알림이 와요)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = {
                    val now = System.currentTimeMillis() + offset()
                    save(ReviewQuiz.addDeck(decks, ReviewQuiz.Deck(System.currentTimeMillis(), name.ifBlank { "복습 묶음" }, now, 0, generated.orEmpty()))); session = null; generated = null; name = ""
                }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("저장하고 1·3·7일 알림 받기") }
            } else {
                Button(onClick = { save(decks.map { if (it.id == reviewing) ReviewQuiz.markReviewed(it) else it }); session = null; reviewing = null }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("복습 완료로 기록") }
            }
            OutlinedButton(onClick = { session = null; generated = null; reviewing = null }, modifier = Modifier.minTouch()) { Text("닫기") }
        } else {
            val q = s.current!!
            Text("남은 문제 ${s.queue.size}개" + if (q.id in s.reasks) " (틀려서 다시 나온 문제)" else "", style = MaterialTheme.typography.bodySmall)
            Text((if (q.kind == ReviewQuiz.Kind.OX) "O/X: " else "빈칸: ") + q.prompt, style = MaterialTheme.typography.titleSmall)
            if (feedback == null) {
                if (q.kind == ReviewQuiz.Kind.OX) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("O", "X").forEach { a -> Button(onClick = { val (n, ok) = ReviewQuiz.answer(s, a); feedback = (if (ok) "정답! " else "아쉬워요. ") + ReviewQuiz.explain(q, ok); session = n; reported = false }, modifier = Modifier.minTouch()) { Text(a) } }
                    }
                } else {
                    OutlinedTextField(input, { input = it }, label = { Text("빈칸에 들어갈 말") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(onClick = { val (n, ok) = ReviewQuiz.answer(s, input); feedback = (if (ok) "정답! " else "아쉬워요. ") + ReviewQuiz.explain(q, ok); session = n; input = ""; reported = false }, enabled = input.isNotBlank(), modifier = Modifier.minTouch()) { Text("확인") }
                }
            } else {
                Text(feedback!!, style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { feedback = null }, modifier = Modifier.minTouch()) { Text("다음") }
                    OutlinedButton(onClick = { reported = true; session = ReviewQuiz.drop(session!!, q.id); feedback = null }, enabled = !reported, modifier = Modifier.minTouch()) { Text("이상한 문제 신고(빼기)") }
                }
            }
            if (feedback == null) OutlinedButton(onClick = { session = null; generated = null; reviewing = null }, modifier = Modifier.minTouch()) { Text("그만하기") }
        }
        if (decks.isNotEmpty() && session == null) {
            val now = System.currentTimeMillis() + offset()
            Text("저장한 묶음", style = MaterialTheme.typography.titleSmall)
            decks.forEach { d ->
                val due = ReviewQuiz.isDue(d, now)
                val left = ReviewQuiz.dueAt(d)?.let { ((it - now) / 86_400_000L).coerceAtLeast(0) }
                Text(d.name + " · 문제 ${d.questions.size}개 · " + (if (left == null) "복습 3번 모두 끝" else if (due) "지금 복습할 차례예요(${ReviewQuiz.REVIEW_DAYS[d.stage]}일 복습)" else "다음 복습 ${left}일 뒤"), style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { session = ReviewQuiz.start(d.questions); reviewing = d.id; generated = null; feedback = null }, enabled = d.questions.isNotEmpty(), modifier = Modifier.minTouch()) { Text("풀기") }
                    ConfirmButton("퀴즈 묶음 지우기", "'${d.name}' 퀴즈 묶음을 지울까요?", "문제 ${d.questions.size}개와 복습 기록이 이 폰에서 사라지고 되돌릴 수 없어요.") { save(decks.filter { it.id != d.id }) }
                }
            }
        }
        Text("알림은 대략적인 알람이라 조금 늦을 수 있고 폰을 껐다 켜면 도구 탭을 열 때 다시 걸려요(알림 권한 필요). 문제는 글 속 단어 빈도로 고르는 규칙이라 어색할 수 있어요. 틀린 문제는 최대 ${ReviewQuiz.MAX_REASK}번 다시 나와요. 친구와 묶음 공유는 만들지 않았어요.", style = MaterialTheme.typography.bodySmall)
    }
}

/** 상황 알아채기: 시계·노트북 연결·폰 엎음을 보고 "집중 모드 켤까요?"를 **묻기만** 한다. 도구 탭을 보고 있을 때만 판단한다. 기본 꺼짐. */
@Composable
fun SituationCard() {
    val ctx = LocalContext.current
    val p = remember { sp(ctx, "situation") }
    var set by remember { mutableStateOf(Situation.Settings(enabled = p.getBoolean("on", false), studyFrom = p.getInt("from", 19 * 60), studyTo = p.getInt("to", 22 * 60), weekdaysOnly = p.getBoolean("wd", true))) }
    var st by remember { mutableStateOf(Situation.State(p.getLong("last", 0), p.getLong("mute", 0), p.getInt("n", 0), p.getLong("day", -1))) }
    var confirmOn by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<Situation.Suggestion?>(null) }
    var downSince by remember { mutableStateOf(0L) }
    var faceDown by remember { mutableStateOf(false) }
    fun persist(s: Situation.State) { st = s; p.edit().putLong("last", s.lastAskMs).putLong("mute", s.mutedUntilMs).putInt("n", s.askedToday).putLong("day", s.day).apply() }
    fun setS(s: Situation.Settings) { set = s; p.edit().putBoolean("on", s.enabled).putInt("from", s.studyFrom).putInt("to", s.studyTo).putBoolean("wd", s.weekdaysOnly).apply() }
    DisposableEffect(set.enabled) {
        val sm = ctx.getSystemService(SensorManager::class.java)
        val acc = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val down = e.values[2] < -7.0f
                if (down && !faceDown) downSince = System.currentTimeMillis()
                faceDown = down
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        if (set.enabled && acc != null) sm.registerListener(l, acc, SensorManager.SENSOR_DELAY_NORMAL)
        onDispose { sm?.unregisterListener(l) }
    }
    LaunchedEffect(set, st.mutedUntilMs) {
        while (set.enabled) {
            val now = System.currentTimeMillis(); val local = now + offset()
            if (ask == null) {
                val cal = Calendar.getInstance()
                val dow = (cal.get(Calendar.DAY_OF_WEEK) + 5) % 7 + 1
                val c = Situation.Ctx(cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE), dow, LinkRuntime.directPeer() != null, faceDown, if (faceDown) ((now - downSince) / 1000).toInt() else 0, ToolsBFocus.active)
                Situation.suggest(set, c, st, local)?.let { ask = it; persist(Situation.asked(st, local)) }
            }
            delay(5_000)
        }
    }
    if (set.enabled) app.linkbridge.ui.LiveMark("집중 모드 추천 켜짐 (폰을 엎었는지 가속도 센서로 살펴요)")
    Box2("집중 모드 추천") {
        HubDesc("시계·노트북 연결·폰을 엎어 둔 것을 보고 '집중 모드를 켤까요?'라고 물어봐요. 묻기만 하고, [켜기]를 눌러야 켜져요. 하루 3번까지, 거절하면 쉬어요. 도구 탭을 보고 있는 동안만 살펴보고(백그라운드에서 센서를 읽지 않아요) 아무 데로도 보내지 않아요.", style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = set.enabled, onCheckedChange = { if (it) confirmOn = true else setS(set.copy(enabled = false)) })
            Text(if (set.enabled) "켜짐" else "꺼짐(기본)", style = MaterialTheme.typography.bodyMedium)
        }
        if (set.enabled) {
            Text("공부 시간대(시): 시작 ${set.studyFrom / 60}시 ~ 끝 ${set.studyTo / 60}시", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField((set.studyFrom / 60).toString(), { v -> v.toIntOrNull()?.takeIf { it in 0..23 }?.let { setS(set.copy(studyFrom = it * 60)) } }, label = { Text("시작") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                OutlinedTextField((set.studyTo / 60).toString(), { v -> v.toIntOrNull()?.takeIf { it in 0..23 }?.let { setS(set.copy(studyTo = it * 60)) } }, label = { Text("끝") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            }
            FlowRowChips(set.weekdaysOnly) { setS(set.copy(weekdaysOnly = it)) }
        }
        Text("공부 시간 규칙은 '노트북이 같은 Wi-Fi로 연결돼 있을 때'만 물어봐요. 폰이 엎어진 것은 가속도 센서로 알아요(없는 폰에서는 이 규칙이 안 돼요).", style = MaterialTheme.typography.bodySmall)
    }
    if (confirmOn) AlertDialog(
        onDismissRequest = { confirmOn = false },
        title = { Text("집중 모드 추천을 켤까요?") },
        text = { Text("도구 탭이 열려 있는 동안 지금 시각, 노트북 연결 여부, 폰이 엎어져 있는지를 살펴보고 '집중 모드를 켤까요?'라고 물어봐요. 내용은 폰 밖으로 나가지 않고, 묻기만 해요(켜려면 [켜기]를 눌러야 해요).") },
        confirmButton = { TextButton(onClick = { setS(set.copy(enabled = true)); confirmOn = false }, modifier = Modifier.minTouch()) { Text("켜기") } },
        dismissButton = { TextButton(onClick = { confirmOn = false }, modifier = Modifier.minTouch()) { Text("취소") } },
    )
    ask?.let { a ->
        AlertDialog(
            onDismissRequest = { ask = null; persist(Situation.declined(st, System.currentTimeMillis() + offset(), false)) },
            title = { Text("집중 모드") },
            text = { Text(a.question) },
            confirmButton = { TextButton(onClick = { ToolsBFocus.manualStart(); ask = null }, modifier = Modifier.minTouch()) { Text("켜기") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { ask = null; persist(Situation.declined(st, System.currentTimeMillis() + offset(), false)) }, modifier = Modifier.minTouch()) { Text("나중에") }
                    TextButton(onClick = { ask = null; persist(Situation.declined(st, System.currentTimeMillis() + offset(), true)) }, modifier = Modifier.minTouch()) { Text("오늘은 그만") }
                }
            },
        )
    }
}

@Composable
private fun FlowRowChips(weekdays: Boolean, set: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = weekdays, onClick = { set(true) }, label = { Text("평일만") })
        FilterChip(selected = !weekdays, onClick = { set(false) }, label = { Text("매일") })
    }
}
