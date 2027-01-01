package app.linkbridge.ui.voice

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbridge.core.VoicePractice
import app.linkbridge.ui.LB
import app.linkbridge.ui.minTouch
import app.linkbridge.core.VoiceFast
import app.linkbridge.core.VoiceDrill
import androidx.compose.ui.platform.LocalContext
import android.content.ClipboardManager
import android.content.ClipData

/** 따라 하기 연습. 안 하는 중이면 시작하는 단추만, 하는 중이면 지금 할 말을 크게. */
@Composable
internal fun Practice(at: Int?, note: String, on: (PracticeTap) -> Unit) {
    if (at == null) {
        OutlinedButton(onClick = { on(PracticeTap.START) }, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("따라 하기 연습", fontSize = 18.sp) }
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val step = VoicePractice.STEPS.getOrNull(at)
        if (step == null) {
            Text("연습 끝! 잘했어요.", fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, color = LB.Accent)
            Button(onClick = { on(PracticeTap.STOP) }, modifier = Modifier.heightIn(min = 56.dp)) { Text("닫기", fontSize = 20.sp) }
            return@Column
        }
        Text("따라 하기 연습 ${at + 1}/${VoicePractice.STEPS.size}", style = MaterialTheme.typography.titleMedium)
        Text("“${step.say}”라고 말해 보세요", fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, color = LB.Accent)
        Text("① 노트북을 연결해 두고 ② 위의 말을 폰에 소리 내어 한 다음 ③ 노트북 화면을 보세요. 되면 저절로 다음으로 넘어가요.", fontSize = 18.sp, lineHeight = 26.sp)
        Text(step.watch, fontSize = 18.sp, lineHeight = 26.sp)
        if (note.isNotEmpty()) Text(note, fontSize = 18.sp, lineHeight = 26.sp, color = LB.Danger)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { on(PracticeTap.SKIP) }, modifier = Modifier.heightIn(min = 56.dp)) { Text("건너뛰기", fontSize = 18.sp) }
            OutlinedButton(onClick = { on(PracticeTap.STOP) }, modifier = Modifier.heightIn(min = 56.dp), border = BorderStroke(1.dp, LB.LineStrong)) { Text("그만하기", fontSize = 18.sp) }
        }
    }
}

/** 자주 쓰는 말 연습: 노트북은 움직이지 않고 맞힌 수만 센다. */
@Composable
internal fun Drill(d: VoiceDrill?, listening: Boolean, on: (PracticeTap) -> Unit) {
    if (d == null) {
        OutlinedButton(onClick = { on(PracticeTap.START) }, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("자주 쓰는 말 ${VoiceFast.PHRASES.size}개 연습", fontSize = 18.sp) }
        return
    }
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("맞음 ${d.hits} / 말한 수 ${d.tries} (연습 중에는 노트북이 움직이지 않아요)", style = MaterialTheme.typography.titleMedium)
        Text(if (listening) "“${d.want}”" else "[🎤 켜기]를 눌러 주세요", fontSize = 32.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, color = LB.Accent)
        if (d.last.isNotEmpty()) Text(d.last, fontSize = 18.sp, lineHeight = 26.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = { on(PracticeTap.SKIP) }, modifier = Modifier.heightIn(min = 56.dp)) { Text("건너뛰기", fontSize = 18.sp) }
            OutlinedButton(onClick = { on(PracticeTap.STOP) }, modifier = Modifier.heightIn(min = 56.dp), border = BorderStroke(1.dp, LB.LineStrong)) { Text("닫기", fontSize = 18.sp) }
        }
        OutlinedButton(onClick = { ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("말 연습", d.report())) }, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("결과 복사", fontSize = 18.sp) }
    }
}

/** "오늘 뭐 했지": 오늘 시킨 일. */
@Composable
internal fun Today(list: List<String>, onClear: () -> Unit, onClose: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("오늘 시킨 일", style = MaterialTheme.typography.titleLarge)
        if (list.isEmpty()) Text("없어요.", fontSize = 20.sp)
        for (x in list) Text(x, fontSize = 20.sp, lineHeight = 28.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (list.isNotEmpty()) OutlinedButton(onClick = onClear, modifier = Modifier.heightIn(min = 56.dp), border = BorderStroke(1.dp, LB.LineStrong)) { Text("지우기", fontSize = 18.sp) }
            Button(onClick = onClose, modifier = Modifier.heightIn(min = 56.dp)) { Text("닫기", fontSize = 18.sp) }
        }
    }
}

/** "공부" 한마디로 할 일을 정한다. 접어 두고, 펼치면 담은 것과 적는 칸. */
@Composable
internal fun Study(list: List<String>, note: String, onAdd: (String) -> Unit, onRemove: (Int) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (!open) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("“공부” 한마디 정하기", fontSize = 18.sp) }
        return
    }
    var text by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("“공부”라고 하면 차례대로 해요", style = MaterialTheme.typography.titleLarge)
        list.forEachIndexed { i, x ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${i + 1}. $x", fontSize = 18.sp, lineHeight = 24.sp, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { onRemove(i) }, modifier = Modifier.minTouch(), border = BorderStroke(1.dp, LB.LineStrong)) { Text("빼기", fontSize = 16.sp) }
            }
        }
        OutlinedTextField(text, { text = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text("시킬 말 (예: 메모장 열어)") })
        if (note.isNotEmpty()) Text(note, fontSize = 18.sp, lineHeight = 26.sp, color = LB.Danger)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (text.isNotBlank()) Button(onClick = { onAdd(text); text = "" }, modifier = Modifier.heightIn(min = 56.dp)) { Text("넣기", fontSize = 18.sp) }
            OutlinedButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 56.dp), border = BorderStroke(1.dp, LB.LineStrong)) { Text("접기", fontSize = 18.sp) }
        }
    }
}
