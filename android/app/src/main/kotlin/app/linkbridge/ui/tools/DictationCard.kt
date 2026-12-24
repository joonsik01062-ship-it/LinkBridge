package app.linkbridge.ui.tools

import androidx.compose.runtime.rememberUpdatedState
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import app.linkbridge.ui.HubDesc
import app.linkbridge.ui.HubTitle

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Dictation
import app.linkbridge.core.QuickMessages
import app.linkbridge.ui.hasPermissions
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberPermissionRequester

internal fun speechError(code: Int): String = when (code) {
    SpeechRecognizer.ERROR_NO_MATCH -> "알아듣지 못했어요. 다시 말해 주세요."
    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말소리가 들리지 않았어요. 다시 눌러 말해 주세요."
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "음성 인식 서비스가 인터넷을 필요로 하는데 연결이 안 돼요."
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 필요해요."
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "음성 인식기가 바빠요. 잠시 뒤에 다시 해 주세요."
    SpeechRecognizer.ERROR_AUDIO -> "마이크를 쓸 수 없어요."
    else -> "폰의 음성 인식 서비스가 응답하지 않아요. ‘Google’ 앱을 켜고 업데이트한 뒤 다시 눌러 주세요."
}

/** 서비스 쪽 오류(새 인식기로 다시, 그래도 안 되면 시스템 음성 입력 창). 못 알아들음·무음은 아니다. */
internal fun speechRetryable(code: Int) = code != SpeechRecognizer.ERROR_NO_MATCH && code != SpeechRecognizer.ERROR_SPEECH_TIMEOUT

/** 시스템 음성 입력 창을 여는 함수를 돌려준다. */
@Composable
internal fun rememberSpeechDialog(onText: (String) -> Unit, onFail: (String) -> Unit): () -> Unit {
    val text by rememberUpdatedState(onText); val fail by rememberUpdatedState(onFail)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val best = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        if (best.isBlank()) fail("말소리를 못 받았어요. 다시 눌러 말해 주세요.") else text(best)
    }
    return {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
        runCatching { launcher.launch(i) }.onFailure { fail("이 폰에서 음성 입력을 열 수 없어요. ‘Google’ 앱을 켜고 업데이트해 주세요.") }
    }
}

/** [active]인 동안 박수 듣기가 마이크를 놓는다. 켤 때의 값을 기억해야 꺼질 때 반드시 풀린다. */
@Composable
internal fun HoldMicWhile(active: Boolean) {
    DisposableEffect(active) {
        val who = Any()
        if (active) app.linkbridge.ui.future.FxRuntime.holdMic(who, true)
        onDispose { if (active) app.linkbridge.ui.future.FxRuntime.holdMic(who, false) }
    }
}

/**
 * 도구 탭 카드 "속삭임 받아쓰기": 폰의 음성 인식(SpeechRecognizer)으로 받아쓴 글을 확인·고친 뒤 노트북 커서 위치에 입력한다(QUICK_SEND type_text).
 * 앱은 인식된 **글만** 노트북에 보내고 소리는 저장·전송하지 않는다(인식은 폰의 음성 인식 서비스가 하며, 그 서비스가 소리를 인터넷으로 보낼 수 있다).
 * 폰에 음성 인식 서비스가 없으면 안내만 하고 버튼을 막는다. "줄 바꿔"·"지워" 말 편집은 [Dictation]이 처리한다.
 * 존댓말로 다듬기·원문 보관은 AI가 필요해 만들지 않았다.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DictationCard() {
    val ctx = LocalContext.current
    val available = remember { SpeechRecognizer.isRecognitionAvailable(ctx) }
    var state by remember { mutableStateOf(Dictation.State()) }
    var text by remember { mutableStateOf("") }
    var listening by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    val target = rememberQuickTarget()
    val requestPerm = rememberPermissionRequester()
    var recognizer by remember { mutableStateOf<SpeechRecognizer?>(null) }

    DisposableEffect(Unit) { onDispose { recognizer?.destroy(); recognizer = null } }
    // 음성 인식 중에는 박수 듣기가 마이크를 놓는다.
    HoldMicWhile(listening)

    fun setState(s: Dictation.State) { state = s; text = s.text }

    fun heard(best: String) {
        // 사용자가 글을 직접 고쳤으면 고친 글을 기준으로 이어 붙인다.
        val base = if (text != state.text) Dictation.edited(text) else state
        setState(Dictation.feed(base, best)); msg = null
    }
    val openDialog = rememberSpeechDialog(::heard) { msg = it }
    var stopping by remember { mutableStateOf(false) }

    fun startListening(retried: Boolean = false) {
        stopping = false
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { msg = "듣고 있어요. 말씀하세요." }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partialResults: Bundle?) {
                partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            }
            override fun onError(error: Int) {
                if (recognizer !== r) return
                listening = false; partial = ""
                if (stopping || !speechRetryable(error)) { msg = speechError(error); return }
                r.destroy(); recognizer = null
                if (!retried) startListening(true) else openDialog()
            }
            override fun onResults(results: Bundle?) {
                listening = false; partial = ""
                val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (best.isBlank()) { msg = "알아듣지 못했어요. 다시 말해 주세요."; return }
                heard(best)
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        listening = true
        runCatching { r.startListening(i) }.onFailure { listening = false; msg = "음성 인식을 시작하지 못했어요." }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle("속삭임 받아쓰기", style = MaterialTheme.typography.titleMedium)
            HubDesc("폰에 말하면 글로 바꿔요. 확인하고 고친 뒤 [노트북에 입력]을 누르면 노트북의 커서 위치에 입력돼요. 말로 \"줄 바꿔\", \"지워\"(방금 말한 것), \"다 지워\"도 돼요.", style = MaterialTheme.typography.bodyMedium)
            if (!available) {
                Text("이 폰에는 음성 인식 서비스가 없어서 쓸 수 없어요. (구글 앱 등 음성 인식 서비스를 설치·켜 주세요.)", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        if (listening) { stopping = true; recognizer?.stopListening(); return@Button }
                        if (ctx.hasPermissions(listOf(Manifest.permission.RECORD_AUDIO))) startListening()
                        else requestPerm(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (ok) startListening() else msg = "마이크 권한이 없어서 쓸 수 없어요. 설정에서 허용해 주세요." }
                    }, enabled = !sending, modifier = Modifier.minTouch()) { Text(if (listening) "말 끝내기" else "말하기") }
                    OutlinedButton(onClick = { recognizer?.destroy(); recognizer = null; listening = false; partial = ""; setState(Dictation.State()); msg = null }, modifier = Modifier.minTouch()) { Text("모두 지우기") }
                }
                if (listening && partial.isNotBlank()) Text("듣는 중: $partial", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, label = { Text("받아쓴 글(틀린 곳은 직접 고치세요)") },
                    modifier = Modifier.fillMaxWidth(), minLines = 3, maxLines = 8,
                )
                Button(onClick = {
                    val t = target ?: return@Button
                    sending = true
                    val sent = text
                    sendQuickText(t, QuickMessages.Kind.TYPE_TEXT, sent) { ok, m ->
                        sending = false; msg = m
                        if (ok) setState(Dictation.State()) // 입력이 끝났으면 비운다(실패하면 남겨서 다시 보낼 수 있다)
                    }
                }, enabled = !sending && !listening && target?.clip == true && Dictation.sendable(Dictation.edited(text)), modifier = Modifier.minTouch()) { Text(if (sending) "보내는 중..." else "노트북에 입력") }
                Text("[노트북에 입력]을 누르기 전에는 노트북에 아무것도 가지 않아요. 입력한 뒤에는 노트북에서 직접 실행 취소(Ctrl+Z)해야 해요. 먼저 노트북에서 글을 넣을 곳을 눌러 두세요.", style = MaterialTheme.typography.bodySmall)
                Text("음성 인식은 폰의 음성 인식 서비스가 해요(기기에 따라 소리가 서비스 제공자에게 보내질 수 있어요). LinkBridge는 소리를 저장하지 않고 인식된 글만 노트북에 보내요.", style = MaterialTheme.typography.bodySmall)
                if (target == null) Text("같은 Wi-Fi로 연결된 노트북이 있어야 입력할 수 있어요.", style = MaterialTheme.typography.bodySmall)
                else if (!target.clip) Text("연결된 노트북은 커서 입력을 지원하지 않아요(Windows 노트북 앱이 필요해요).", style = MaterialTheme.typography.bodySmall)
                else Text("노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요(기본은 꺼짐).", style = MaterialTheme.typography.bodySmall)
            }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary) }
        }
    }
}
