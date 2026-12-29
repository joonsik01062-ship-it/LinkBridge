package app.linkbridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import app.linkbridge.ui.PhoneAiModel.Get
import app.linkbridge.ui.PhoneAiModel.Power

/** '폰 안의 AI' 카드의 위쪽: 받아서 말로 조작에 쓰는 AI. */
@Composable
internal fun PhoneAiModelPart() {
    val u = PhoneAiModel.ui
    val ctx = LocalContext.current
    var sure by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { PhoneAiModel.look() }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("받아서 쓰는 AI", style = MaterialTheme.typography.titleSmall)
        Text("받아 두고 말로 조작을 켜면, “이지스”라고 부르고 한 말에 이 AI가 답해요. 못 알아들은 시킨 말은 짐작해서 먼저 물어봐요. 틀릴 때도 있어요.", style = MaterialTheme.typography.bodySmall)
        if (u.get == Get.NONE) Text("받을 때만 인터넷을 써요. 하는 말은 폰 밖으로 나가지 않아요.", style = MaterialTheme.typography.bodySmall)
        if (u.get != Get.NONE) Text(aiTitle(u), style = MaterialTheme.typography.bodyLarge)
        if (u.get in setOf(Get.GETTING, Get.WAITING, Get.PAUSED)) {
            LinearProgressIndicator(progress = { (u.got.toFloat() / PhoneAiModel.SIZE).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            Text("${PhoneAiModel.gb(PhoneAiModel.SIZE)} 중에 ${PhoneAiModel.gb(u.got)} 받았어요 (${u.got * 100 / PhoneAiModel.SIZE}%)", style = MaterialTheme.typography.bodySmall)
        }
        val more = aiHelp(u)
        if (more.isNotEmpty()) Text(more, style = MaterialTheme.typography.bodySmall)
        if (u.get == Get.READY && u.power == Power.LOADING) Text(aiWait(u.step, u.since, u.power), style = MaterialTheme.typography.bodyMedium)
        if (u.get == Get.READY && u.why.isNotEmpty()) Text((if (u.power == Power.ON) "GPU가 안 된 까닭: " else "") + u.why, style = MaterialTheme.typography.bodySmall)
        if (u.get == Get.READY && u.power == Power.OFF) Text(if (u.last.isEmpty()) "아직 한 번도 켜 보지 않았어요." else "마지막으로 켰을 때 · ${u.last}", style = MaterialTheme.typography.bodyMedium)
        if (u.answered + u.missed > 0) Text(aiCount(u), style = MaterialTheme.typography.bodySmall)
        if (u.note.isNotEmpty()) Text(u.note, style = MaterialTheme.typography.bodyMedium)
        if (u.get == Get.READY) u.trial?.let { t ->
            Text("물은 말: ${PhoneAi.SENTENCE}", style = MaterialTheme.typography.bodySmall)
            if (t.busy && t.answer.isEmpty() && u.power == Power.ON) Text(aiWait("답을 만드는 중", t.since, u.power), style = MaterialTheme.typography.bodyMedium)
            if (t.answer.isNotEmpty()) Text("AI의 답: ${t.answer}", style = MaterialTheme.typography.bodyLarge)
            if (t.detail.isNotEmpty()) Text(t.detail, style = MaterialTheme.typography.bodySmall)
            if (t.error.isNotEmpty()) Text(t.error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (u.get == Get.READY) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = PhoneAiModel::tryOut, enabled = u.trial?.busy != true) { Text("AI에게 시험") }
            if (u.trial?.busy == false || u.why.isNotEmpty()) TextButton(onClick = { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("폰 안의 AI", PhoneAiModel.report())) }) { Text("결과 복사") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (u.get) {
                Get.NONE -> Button(onClick = { PhoneAiModel.get() }) { Text("받기 ${PhoneAiModel.gb(PhoneAiModel.SIZE)}") }
                Get.GETTING, Get.WAITING, Get.CHECKING -> OutlinedButton(onClick = PhoneAiModel::pause) { Text("멈춤") }
                Get.PAUSED -> Button(onClick = { PhoneAiModel.get() }) { Text("이어받기") }
                Get.READY -> if (PhoneAiModel.wanted && (u.power == Power.STOPPED || u.power == Power.FAILED || u.power == Power.NO_MEMORY)) OutlinedButton(onClick = PhoneAiModel::again) { Text("다시 켜 보기") }
            }
            if (u.get == Get.PAUSED || u.get == Get.READY) TextButton(onClick = { sure = true }) { Text("지우기") }
        }
        Text("Gemma 4 E2B · 구글이 공개한 AI · Apache 2.0", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (u.askData) AlertDialog(
        onDismissRequest = PhoneAiModel::noData,
        title = { Text("와이파이가 아니에요") },
        text = { Text("지금 받으면 휴대폰 데이터를 ${PhoneAiModel.gb(PhoneAiModel.SIZE - u.got)} 써요. 돈이 더 나올 수 있어요. 그래도 받을까요?") },
        confirmButton = { TextButton(onClick = { PhoneAiModel.get(evenData = true) }) { Text("그래도 받기") } },
        dismissButton = { TextButton(onClick = PhoneAiModel::noData) { Text("안 받기") } },
    )
    if (sure) AlertDialog(
        onDismissRequest = { sure = false },
        title = { Text("AI를 지울까요?") },
        text = { Text("지우면 자리가 ${PhoneAiModel.gb(u.got)} 비어요. 다시 쓰려면 처음부터 받아야 해요.") },
        confirmButton = { TextButton(onClick = { sure = false; PhoneAiModel.delete() }) { Text("지우기") } },
        dismissButton = { TextButton(onClick = { sure = false }) { Text("그대로 두기") } },
    )
}

internal fun aiTitle(u: PhoneAiModel.Ui) = when (u.get) {
    Get.NONE -> "아직 받지 않았어요"
    Get.GETTING -> "받는 중이에요"
    Get.WAITING -> "와이파이를 기다리고 있어요"
    Get.CHECKING -> "받은 파일이 맞는지 보고 있어요"
    Get.PAUSED -> "받다가 멈췄어요"
    Get.READY -> when (u.power) {
        Power.OFF -> "다 받았어요"
        Power.LOADING -> "AI를 켜는 중이에요"
        Power.ON -> "AI가 켜져 있어요"
        Power.NO_MEMORY -> "메모리가 모자라 켜지 못했어요"
        Power.FAILED -> "AI가 켜지지 않아요"
        Power.STOPPED -> "AI를 꺼 두었어요"
    }
}

/** 켜거나 답하는 동안 몇 초째인지 보인다: 멈춘 것인지 하는 중인지 알 수 있게. */
@Composable
private fun aiWait(what: String, since: Long, power: Power): String {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(since, power) { while (true) { now = SystemClock.elapsedRealtime(); delay(1000) } }
    val s = (maxOf(0, now - since) / 1000).toInt()
    return "${what.ifEmpty { "준비하는 중" }} · ${s}초째" + if (power == Power.LOADING) aiSlow(s) else ""
}

internal fun aiSlow(s: Int) = if (s >= 120) ". 너무 오래 걸려요. 앱을 껐다가 켠 다음 다시 해 보세요." else if (s >= 20) ". 처음에는 1분쯤 걸릴 수 있어요." else ""

/** 말로 조작 화면의 작은 한 줄: AI가 지금 답할 수 있는지. 받지 않았으면 아무것도 보이지 않는다. */
internal fun aiLine(u: PhoneAiModel.Ui, ready: Boolean = true) = if (u.get != Get.READY) "" else when (u.power) {
    Power.OFF -> ""
    Power.LOADING -> "폰 안의 AI를 켜는 중이에요. 그동안에는 정해 둔 답만 해요."
    Power.ON -> if (!ready) "폰이 뜨겁거나 메모리가 모자라 폰 안의 AI가 잠깐 쉬어요. 정해 둔 답만 해요." else if (u.gpu) "폰 안의 AI 켜짐" else "폰 안의 AI 켜짐 (느린 CPU로)"
    Power.NO_MEMORY, Power.FAILED, Power.STOPPED -> "폰 안의 AI가 안 켜졌어요. 정해 둔 답만 해요. 설정의 [폰 안의 AI]에서 까닭을 볼 수 있어요."
}

/** 정말 쓰이는지 눈으로 보게 한다. */
internal fun aiCount(u: PhoneAiModel.Ui) = "지금까지 AI가 제때 답한 것 ${u.answered}번, 늦거나 안 돼서 원래 답을 쓴 것 ${u.missed}번" +
    (if (u.firstMs > 0) String.format(java.util.Locale.ROOT, ", 첫 글자까지 보통 %.1f초", u.firstMs / 1000.0) else "") + if (u.power == Power.ON) (if (u.gpu) " (빠른 부품 GPU로 도는 중)" else " (GPU가 안 돼서 느린 CPU로 도는 중)") else ""

internal fun aiHelp(u: PhoneAiModel.Ui) = when (u.get) {
    Get.GETTING -> "앱을 나가도 받아요. 앱을 완전히 닫으면 멈출 수 있어요."
    Get.WAITING -> "연결되면 받던 데부터 이어서 받아요."
    Get.READY -> when (u.power) {
        Power.OFF -> "말로 조작을 켜면 함께 켜져요. 지금 되는지 보려면 [AI에게 시험]을 누르세요."
        Power.LOADING -> "그동안에는 원래 하던 대로 답해요."
        Power.ON -> "말로 조작을 끄면 함께 꺼져요. “안녕” 같은 인사는 정해 둔 답이 먼저 나와요."
        Power.NO_MEMORY -> "다른 앱을 닫고 다시 켜 보세요. 그동안에는 원래 하던 대로 답해요."
        Power.FAILED -> "그동안에는 원래 하던 대로 답해요."
        Power.STOPPED -> "지난번에 AI를 쓰다가 앱이 꺼졌어요. 그래서 저절로 켜지 않아요. 말로 조작은 원래대로 돼요."
    }
    else -> ""
}
