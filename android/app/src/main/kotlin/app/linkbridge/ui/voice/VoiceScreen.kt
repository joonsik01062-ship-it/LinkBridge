package app.linkbridge.ui.voice

import androidx.compose.ui.platform.LocalContext
import android.os.Build
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbridge.core.VoiceIntent
import app.linkbridge.core.VoiceTaught
import app.linkbridge.ui.ExitButton
import app.linkbridge.ui.LB
import app.linkbridge.ui.PhoneAiModel
import app.linkbridge.ui.aiLine
import app.linkbridge.ui.minTouch

@OptIn(ExperimentalLayoutApi::class)
/** 말로 조작의 큰 화면(그리기만). 멀리서 읽히게 들은 말과 하는 일을 크게, 그 밖의 설명은 아래에 작게 둔다. */
@Composable
fun VoiceScreen(ui: VoiceUi, onToggle: () -> Unit, onChoose: (Int) -> Unit, onSay: (String) -> Unit, onDialog: () -> Unit, onExit: () -> Unit, onMicSettings: () -> Unit = {}, onSpeak: (Boolean) -> Unit = {}, onAlarm: () -> Unit = {}, onForget: (String) -> Unit = {}, onPractice: (PracticeTap) -> Unit = {}, onClearToday: () -> Unit = {}, onCloseToday: () -> Unit = {}, onAddStudy: (String) -> Unit = {}, onRemoveStudy: (Int) -> Unit = {}, onClearLost: () -> Unit = {}, onDrill: (PracticeTap) -> Unit = {}) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        val wide = maxWidth >= 600.dp && maxWidth > maxHeight
        Column(Modifier.fillMaxSize()) {
            // 나가기와 켜기·끄기는 스크롤해도 늘 같은 자리에 있다.
            // 글자를 크게 하면 두 줄로 나뉜다.
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                ExitButton(onClick = onExit)
                Button(
                    onClick = onToggle, modifier = Modifier.heightIn(min = 56.dp),
                    colors = if (ui.on) ButtonDefaults.buttonColors(containerColor = LB.DangerSoft, contentColor = LB.OnDangerSoft) else ButtonDefaults.buttonColors(),
                ) { Text(if (ui.on) "끄기" else "🎤 켜기", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
            }
            if (wide) Row(Modifier.weight(1f).fillMaxWidth().padding(horizontal = LB.PagePad), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Scroll(Modifier.weight(1.3f), reset = ui.news) { ui.mine.today?.let { Today(it, onClearToday, onCloseToday) }; if (ui.mine.practice != null) Practice(ui.mine.practice, ui.mine.practiceNote, onPractice); if (ui.mine.drill != null) Drill(ui.mine.drill, ui.on, onDrill); Now(ui, onChoose, onSay, onDialog, onMicSettings, onAlarm) }
                Scroll(Modifier.weight(1f)) { if (ui.mine.practice == null) Practice(null, "", onPractice); if (ui.mine.drill == null) Drill(null, ui.on, onDrill); Study(ui.mine.study, ui.mine.studyNote, onAddStudy, onRemoveStudy); Taught(ui.mine.taught, onForget); Lost(ui.lost, onClearLost); Examples(ui, onSay, onSpeak) }
            } else Scroll(Modifier.weight(1f).padding(horizontal = LB.PagePad), reset = ui.news) { ui.mine.today?.let { Today(it, onClearToday, onCloseToday) }; if (ui.mine.practice != null) Practice(ui.mine.practice, ui.mine.practiceNote, onPractice); if (ui.mine.drill != null) Drill(ui.mine.drill, ui.on, onDrill); Now(ui, onChoose, onSay, onDialog, onMicSettings, onAlarm); if (ui.mine.practice == null) Practice(null, "", onPractice); if (ui.mine.drill == null) Drill(null, ui.on, onDrill); Study(ui.mine.study, ui.mine.studyNote, onAddStudy, onRemoveStudy); Taught(ui.mine.taught, onForget); Lost(ui.lost, onClearLost); Examples(ui, onSay, onSpeak) }
        }
    }
}

/** 말을 못 알아듣는 폰에서 까닭을 찾는 [듣기 검사]. */
@Composable
private fun EarCheckPanel() {
    val ctx = LocalContext.current
    OutlinedButton(onClick = { if (EarCheck.running) EarCheck.cancel() else EarCheck.start(ctx) }) { Text(if (EarCheck.running) "검사 멈추기" else "듣기 검사 (말을 못 알아들을 때)", fontSize = 16.sp) }
    if (EarCheck.running) Text(EarCheck.step, fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, color = LB.Accent)
    if (EarCheck.report.isNotEmpty()) {
        Text(EarCheck.report, fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted)
        if (!EarCheck.running) Button(onClick = { ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("듣기 검사", EarCheck.report)) }) { Text("결과 복사", fontSize = 18.sp) }
    }
}

/** 새 소식([reset])이 오면 맨 위로 돌아온다(예시를 훑는 중에도 결과가 보이게). */
@Composable
private fun Scroll(modifier: Modifier, reset: Int = 0, content: @Composable ColumnScope.() -> Unit) {
    val s = rememberScrollState()
    LaunchedEffect(reset) { s.animateScrollTo(0) }
    Column(modifier.fillMaxWidth().verticalScroll(s).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
private fun ColumnScope.Now(ui: VoiceUi, onChoose: (Int) -> Unit, onSay: (String) -> Unit, onDialog: () -> Unit, onMicSettings: () -> Unit, onAlarm: () -> Unit) {
    val listening = ui.on && ui.resting == null && ui.problem == null && !ui.speaking
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Dot(listening)
        Text(
            when { !ui.on -> "말로 조작 꺼짐"; ui.problem != null -> ui.problem.title; ui.resting != null -> "쉬는 중"; ui.speaking -> "대답하는 중"; ui.dictating -> "받아 쓰는 중"; ui.busy -> "하는 중 · 듣고 있어요"; else -> "듣고 있어요" },
            fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, color = if (listening || ui.speaking) LB.Accent else if (ui.on && ui.problem != null) LB.Danger else LB.TextMuted, modifier = Modifier.semantics { heading() },
        )
    }
    if (ui.speaking) Button(onClick = { VoiceControl.tapped() }, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("그만", fontSize = 24.sp, fontWeight = FontWeight.Bold) }
    if (ui.on && ui.resting != null) Text(ui.resting + ".", style = MaterialTheme.typography.bodyLarge)
    if (ui.on && ui.problem != null) Text(ui.problem.help, fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold)
    if (ui.needMic) {
        Text("마이크 허락이 필요해요", fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold)
        Text("권한 > 마이크 > ‘앱 사용 중에만 허용’을 고르고 돌아오면 바로 들어요.", fontSize = 20.sp, lineHeight = 28.sp)
        Button(onClick = onMicSettings, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("허락하러 가기", fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold) }
    }

    if (ui.dictating) Text("말하는 대로 메모장에 적어요. 끝낼 때는 “그만”, 줄을 바꿀 때는 “줄 바꿔”.", fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
    val said = ui.partial.ifEmpty { ui.heard }
    when {
        said.isNotEmpty() -> Text("들은 말: “$said”", fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold, color = if (ui.partial.isEmpty()) LB.Text else LB.TextMuted)
        ui.needMic -> {}
        ui.on && ui.problem == null && ui.resting == null -> Text("바로 말하세요", fontSize = 34.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold)
        !ui.on -> Text("[켜기]를 누르고 폰을 내려놓은 채 말하세요", fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold)
    }

    if (ui.reply.isNotEmpty()) Text(ui.reply, fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, color = LB.Accent)
    if (ui.reply.isNotEmpty() && ui.aiSaid.isNotEmpty() && ui.aiSaid in ui.reply) Text("폰 안의 AI가 한 답", fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted)
    if (ui.on) aiLine(PhoneAiModel.ui, PhoneAiModel.ready()).let { if (it.isNotEmpty()) Text(it, fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted) }
    if (ui.alarm.isNotEmpty()) Button(onClick = onAlarm, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) { Text("⏰ ${ui.alarm}", fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold) }

    for (r in ui.rows) Column {
        Text(rowText(r), fontSize = 24.sp, lineHeight = 32.sp, fontWeight = if (r.mark == VoiceUi.Mark.DOING) FontWeight.Bold else FontWeight.Normal,
            color = when (r.mark) { VoiceUi.Mark.OK -> LB.Accent; VoiceUi.Mark.FAIL -> LB.Danger; VoiceUi.Mark.DOING -> LB.Text; VoiceUi.Mark.WAIT -> LB.TextMuted },
            modifier = Modifier.semantics { contentDescription = r.label + when (r.mark) { VoiceUi.Mark.OK -> " 됐어요"; VoiceUi.Mark.FAIL -> " 안 됐어요"; VoiceUi.Mark.DOING -> " 하는 중"; VoiceUi.Mark.WAIT -> " 기다리는 중" } })
        if (r.msg.isNotEmpty() && r.msg != ui.note) Text(if (r.mark == VoiceUi.Mark.FAIL) "왜 안 됐나: ${r.msg}" else r.msg, style = MaterialTheme.typography.bodyMedium, color = if (r.mark == VoiceUi.Mark.FAIL) LB.Danger else LB.TextMuted, modifier = Modifier.padding(start = 28.dp))
    }

    if (ui.timing.isNotEmpty()) Text("걸린 시간: ${ui.timing}", fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted)

    // 할 일의 이름은 위 줄에 이미 보이므로 되풀이하지 않는다.
    val bad = ui.rows.any { it.mark == VoiceUi.Mark.FAIL }
    if (ui.note.isNotEmpty() && ui.note != ui.problem?.help && ui.note != ui.rows.joinToString(" → ") { it.label }) Text(if (bad) "왜 안 됐나: ${ui.note}" else ui.note, fontSize = if (bad) 26.sp else 20.sp, lineHeight = if (bad) 34.sp else 28.sp, fontWeight = if (bad) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })

    if (ui.choices.isNotEmpty()) {
        Text("어느 것인가요? 누르거나 “두 번째”처럼 말하세요.", fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
        ui.choices.forEachIndexed { i, c ->
            Button(onClick = { onChoose(i) }, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp), shape = RoundedCornerShape(16.dp), colors = ButtonDefaults.buttonColors(containerColor = LB.SurfaceHigh, contentColor = LB.Text)) {
                Text("${i + 1}. $c", fontSize = 22.sp, lineHeight = 28.sp, modifier = Modifier.weight(1f))
            }
        }
    }
    if (ui.tips.isNotEmpty()) { Text("이런 뜻인가요?", style = MaterialTheme.typography.titleMedium); Chips(ui.tips, onSay) }
    if (ui.earTrouble) {
        Text("말 인식이 자꾸 멈춰요. 아래 단추로 폰의 음성 입력 창을 열어 한마디씩 시킬 수 있어요. 'Google' 앱을 업데이트하면 나아질 수 있어요.", style = MaterialTheme.typography.bodyLarge)
        OutlinedButton(onClick = onDialog, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("음성 입력 창으로 말하기") }
    }
    VoiceSettings(ui)
}

/** 말하는 중에도 "이지스"로 멈추는 전용 엔진: 기본 꺼짐, 모델은 누를 때만 받는다. */
@Composable
private fun StopWordSettings() {
    val ctx = LocalContext.current
    var on by remember { mutableStateOf(StopWord.enabled(ctx)) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("말하는 중 \"이지스\"로 멈추기 (시험)", fontSize = 18.sp, modifier = Modifier.weight(1f))
        Switch(on, onCheckedChange = { on = it; StopWord.setEnabled(ctx, it) })
    }
    // 받기·지우기가 끝날 때마다 다시 확인한다.
    var turn by remember { mutableStateOf(0) }
    val files = remember(turn, on, StopWord.busy) { StopWord.hasFiles(ctx) }
    if (!on) {
        if (StopWord.status.isNotEmpty()) Text(StopWord.status, fontSize = 14.sp, color = LB.TextMuted)
        if (files && !StopWord.busy) OutlinedButton(onClick = { StopWord.delete(ctx); turn++ }) { Text("듣기 파일 지우기", fontSize = 16.sp) }
        return
    }
    val ready = remember(turn, StopWord.busy) { StopWord.ready(ctx) }
    Text("폰이 대답하는 동안에만 마이크로 듣고, 소리는 폰 밖에 나가지 않아요. 켜 두면 메모리를 500MB쯤 써요. 실제 목소리로는 아직 재 보지 못했어요.", fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted)
    if (StopWord.status.isNotEmpty()) Text(StopWord.status, fontSize = 14.sp, color = LB.TextMuted)
    if (!ready) Button(onClick = { StopWord.download(ctx) }, enabled = !StopWord.busy) { Text("듣기 파일 받기 (82MB)", fontSize = 16.sp) }
    else OutlinedButton(onClick = { StopWord.delete(ctx); turn++ }) { Text("듣기 파일 지우기", fontSize = 16.sp) }
}

/** 진동 스위치와, 말을 못 알아들을 때만 여는 '문제 해결'(듣는 상태·도구 바꾸기·띵 소리·듣기 검사). */
@Composable
private fun VoiceSettings(ui: VoiceUi) {
    if (ui.on) {
        val sp = LocalContext.current.getSharedPreferences("voice", Context.MODE_PRIVATE)
        var buzz by remember { mutableStateOf(sp.getBoolean(VoiceControl.KEY_BUZZ, true)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("들음·실패를 진동으로 알리기", fontSize = 18.sp, modifier = Modifier.weight(1f))
            Switch(buzz, onCheckedChange = { buzz = it; sp.edit().putBoolean(VoiceControl.KEY_BUZZ, it).apply() })
        }
    }
    StopWordSettings()
    var open by rememberSaveable { mutableStateOf(false) }
    // 검사 중이거나 결과가 남아 있거나 인식에 탈이 난 때는 접지 않는다.
    val show = open || EarCheck.running || EarCheck.report.isNotEmpty() || ui.earTrouble
    TextButton(onClick = { open = !open }, modifier = Modifier.minTouch()) { Text(if (show) "▲ 문제 해결 접기" else "▼ 문제 해결 (말을 못 알아들을 때)", fontSize = 17.sp) }
    if (!show) return
    if (ui.on && PhoneEar.watched.isNotEmpty()) Text(PhoneEar.watched, fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted)
    if (ui.on && PhoneEar.status.isNotEmpty()) {
        Text(PhoneEar.status, fontSize = 14.sp, lineHeight = 20.sp, color = LB.TextMuted)
        OutlinedButton(onClick = { PhoneEar.swapAsked = true }) { Text("듣는 도구 바꾸기", fontSize = 16.sp) }
    }
    if (ui.on && Build.VERSION.SDK_INT >= 33) {
        val sp = LocalContext.current.getSharedPreferences("voice", Context.MODE_PRIVATE)
        // 귀가 이 스위치를 저절로 끄기도 한다: 듣기 상태가 바뀔 때마다 다시 읽어 실제대로 보인다.
        var own by remember(PhoneEar.status) { mutableStateOf(sp.getBoolean(PhoneEar.OWN, true)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("띵 소리 없이 듣기 (시험)", fontSize = 18.sp, modifier = Modifier.weight(1f))
            Switch(own, onCheckedChange = { own = it; sp.edit().putBoolean(PhoneEar.OWN, it).apply() })
        }
        if (own) Text("말을 못 알아들으면 끄세요.", fontSize = 14.sp, color = LB.TextMuted)
    }
    EarCheckPanel()
}

/** 못 알아들었거나 안 된 말: 복사해서 알려 주면 고칠 수 있다. 없으면 아무것도 보이지 않는다. */
@Composable
private fun Lost(words: List<String>, onClear: () -> Unit) {
    if (words.isEmpty()) return
    val ctx = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { open = !open }, modifier = Modifier.minTouch()) { Text((if (open) "▲" else "▼") + " 못 알아들었거나 안 된 말 ${words.size}개", fontSize = 17.sp) }
    if (!open) return
    Text(words.joinToString("\n"), fontSize = 18.sp, lineHeight = 26.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("못 알아들은 말", words.joinToString("\n"))) }) { Text("복사", fontSize = 16.sp) }
        OutlinedButton(onClick = onClear) { Text("지우기", fontSize = 16.sp) }
    }
    Text("이 폰의 메모리에만 있고, 앱을 끄면 사라져요.", fontSize = 14.sp, color = LB.TextMuted)
}

/** 고쳐 줘서 배운 말. 하나씩 지운다. 없으면 아무것도 보이지 않는다. */
@Composable
private fun Taught(words: List<VoiceTaught.Word>, onForget: (String) -> Unit) {
    if (words.isEmpty()) return
    Text("배운 말", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
    for (w in words) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("“${w.said}” → “${w.meant}”", fontSize = 18.sp, lineHeight = 24.sp, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { onForget(w.said) }, modifier = Modifier.minTouch().semantics { contentDescription = "배운 말 ${w.said} 지우기" }, border = BorderStroke(1.dp, LB.LineStrong)) { Text("지우기", fontSize = 16.sp) }
    }
}

/** '소리로 대답' 스위치. 줄 전체를 눌러도 된다. */
@Composable
private fun SpeakSwitch(ui: VoiceUi, onSpeak: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(value = ui.speak, role = Role.Switch, onValueChange = onSpeak),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text("소리로 대답", fontSize = 20.sp, lineHeight = 28.sp)
            if (ui.noVoice && ui.speak) Text(VoiceBrain.NO_VOICE + " 폰 설정의 '글자 읽어주기(TTS)'에서 한국어를 받을 수 있어요.", style = MaterialTheme.typography.bodyMedium, color = LB.TextMuted)
        }
        Switch(checked = ui.speak, onCheckedChange = null)
    }
}

@Composable
private fun Dot(on: Boolean) {
    if (!on) { Box(Modifier.size(22.dp).background(LB.LineStrong, CircleShape)); return }
    val t = rememberInfiniteTransition(label = "listen")
    val a by t.animateFloat(1f, 0.35f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "dot")
    Box(Modifier.size(22.dp).alpha(a).background(LB.Accent, CircleShape))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(items: List<String>, onSay: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (x in items) OutlinedButton(onClick = { onSay(x) }, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("“$x”", fontSize = 17.sp, lineHeight = 22.sp) }
    }
}

@Composable
private fun ColumnScope.Examples(ui: VoiceUi, onSay: (String) -> Unit, onSpeak: (Boolean) -> Unit) {
    SpeakSwitch(ui, onSpeak)
    Text("이렇게 말해 보세요", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 12.dp).semantics { heading() })
    Text("테두리가 있는 말은 눌러도 바로 해요.", style = MaterialTheme.typography.bodyMedium, color = LB.TextMuted)
    val (top, rest) = remember(ui.examples) { VoiceIntent.exampleLayout(ui.examples) }
    Chips(top, onSay)
    var more by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { more = !more }, modifier = Modifier.minTouch()) { Text(if (more) "▲ 예시 접기" else "▼ 예시 더 보기", fontSize = 17.sp) }
    if (more) for (g in rest) {
        Text(g.title, style = MaterialTheme.typography.titleMedium, color = LB.Accent, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
        // 되돌리기 어려운 것은 눌러서 되지 않고 읽기만 한다(훑다가 잘못 눌러 노트북이 꺼지지 않게).
        val (read, tap) = g.items.partition { it in READ_ONLY }
        if (tap.isNotEmpty()) Chips(tap, onSay)
        if (read.isNotEmpty()) Text(read.joinToString("  ·  ") { "“$it”" }, style = MaterialTheme.typography.bodyLarge)
    }
    Text(HELP, style = MaterialTheme.typography.bodyMedium, color = LB.TextMuted, modifier = Modifier.padding(top = 8.dp))
}

private val READ_ONLY = setOf("노트북 꺼", "노트북 절전 모드", "화면 잠가", "말로 조작 꺼")

private const val HELP = "• 아는 말은 다시 묻지 않고 바로 해요. 잘못했으면 “되돌려”나 “닫은 탭 다시 열어”라고 하세요. 노트북 끄기는 10초 안에 “취소”라고 하면 멈춰요.\n" +
    "• 앞에 “이지스”를 붙여도 되고 안 붙여도 돼요. 대답하는 동안에는 듣지 않아요. 화면을 누르면 대답을 그쳐요.\n" +
    "• 이야기를 걸 때는 “이지스”를 붙여 불러 주세요. 이름이 없으면 들은 말만 보이고 대답하지 않아요.\n" +
    "• “이지스, 나 피곤해”처럼 말을 걸면 대답해요. 대답은 폰 안에서 인터넷 없이 만들고, 나눈 말은 끄면 지워요.\n" +
    "• 설정의 '폰 안의 AI'를 받아 두면, 못 알아들은 말은 짐작해서 물어봐요. “응”이라고 하면 하고, “아니”라고 하면 안 해요.\n" +
    "• “내일 아침 7시에 깨워 줘”라고 하면 폰의 시계 앱에 알람을 맞춰요. 끄거나 지우는 것은 시계 앱에서 해 주세요.\n" +
    "• 폰 위에서 내려 빠른 설정에 [말로 조작] 타일을 넣으면, 한 번 눌러 바로 말할 수 있어요. 잠겨 있으면 잠금을 푼 뒤에 켜져요.\n" +
    "• 이 화면을 나가도 앱 안에서는 계속 들어요. 앱에서 나가면 마이크를 놓고, 돌아오면 이어 들어요.\n" +
    "• 켜져 있는 동안에는 폰을 눕혀도 핸드폰 마우스로 바뀌지 않아요.\n" +
    "• 10분 동안 시킨 말이 없으면 저절로 꺼져요.\n" +
    "• 잘못 알아들었으면 “아니야, 내 말은 유튜브 열어”처럼 말하세요. 다음부터 기억해요. 지우기·보내기·결제·끄기는 배운 말이어도 다시 물어요.\n" +
    "• “받아 써”라고 하면 메모장을 열고 말하는 대로 적어요. “그만”이라고 하면 끝나요. 영상 소리도 받아 적힐 수 있어요.\n" +
    "• “필기할게”는 영상을 멈추고, “다 썼어”는 5초 앞에서 다시 틀어요. 검색한 뒤 “네이버에서도”라고 하면 같은 말을 네이버에서도 찾아요.\n" +
    "• “아까 그거 다시”라고 하면 방금 보던 창이나 탭으로 가요.\n" +
    "• 노트북에서 소리가 날 때는 “이지스, 창 닫아”처럼 이름을 불러야 닫거나 꺼요(노트북 앱이 새것일 때).\n" +
    "• '공부 한마디'에 일을 넣어 두면 “공부”라고만 해도 차례대로 해요.\n" +
    "• “오늘 뭐 했지”라고 하면 오늘 시킨 일을 보여 줘요.\n" +
    "• 말소리는 저장하지 않아요. 고쳐 준 말과 오늘 시킨 일만 폰에 남고 [지우기]로 없애요. 오늘 시킨 일은 그날만 남고, 비밀번호 같은 말과 받아쓴 글은 담지 않아요. 노트북에는 할 일만 보내요. 다만 '소리로 대답'을 끄면 들은 말과 대답을 노트북의 작은 창에도 잠깐 보여 줘요(저장하지 않아요). 폰의 음성 인식 서비스가 말소리를 인터넷으로 보낼 수 있어요."
