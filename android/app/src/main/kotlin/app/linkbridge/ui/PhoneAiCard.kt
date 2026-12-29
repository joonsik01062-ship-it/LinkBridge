package app.linkbridge.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * 폰에 들어 있는 AI를 이 폰에서 쓸 수 있는지만 알아본다(아직 대화에 쓰지 않는다).
 * 버튼을 누르기 전에는 아무것도 만들거나 부르지 않는다. 사용자가 한 말은 넣지 않고 정해 둔 문장 하나만 시험한다.
 */
object PhoneAi {
    enum class Can { UNKNOWN, YES, DOWNLOAD, DOWNLOADING, NO }
    data class Ui(val can: Can = Can.UNKNOWN, val busy: Boolean = false, val title: String = "아직 확인하지 않았어요", val detail: String = "", val code: String = "", val answer: String = "")

    var ui by mutableStateOf(Ui()); private set
    /** 화면을 떠나도 받는 중의 모습이 이어지게 화면이 아니라 여기서 돌린다. */
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }

    fun check() = work("확인하는 중이에요") { m ->
        when (val s = withTimeout(CHECK_MS) { m.checkStatus() }) {
            FeatureStatus.AVAILABLE -> {
                val name = runCatching { withTimeout(CHECK_MS) { m.getBaseModelName() } }.getOrNull().orEmpty()
                Ui(Can.YES, title = "쓸 수 있음", detail = if (name.isEmpty()) "" else "모델: $name", code = "상태 $s")
            }
            FeatureStatus.DOWNLOADABLE -> Ui(Can.DOWNLOAD, title = "받아야 함", detail = "크기는 받기 시작해야 알 수 있어요. 와이파이에서 받으세요.", code = "상태 $s")
            FeatureStatus.DOWNLOADING -> Ui(Can.DOWNLOADING, title = "받는 중", detail = "폰이 받고 있어요. 조금 뒤에 다시 확인하세요.", code = "상태 $s")
            else -> Ui(Can.NO, title = "이 폰에서는 안 됨", code = "상태 $s")
        }
    }

    /** 사용자가 [받기]를 눌렀을 때만. */
    fun download() = work("받기 시작하는 중이에요") { m ->
        var all = 0L
        var end = Ui(Can.DOWNLOADING, title = "받는 중", detail = "조금 뒤에 다시 확인하세요.")
        m.download().collect { d ->
            when (d) {
                is DownloadStatus.DownloadStarted -> { all = d.bytesToDownload; ui = Ui(Can.DOWNLOADING, busy = true, title = "받는 중", detail = if (all > 0) "모두 ${mb(all)}" else "") }
                is DownloadStatus.DownloadProgress -> ui = Ui(Can.DOWNLOADING, busy = true, title = "받는 중", detail = mb(d.totalBytesDownloaded) + if (all > 0) " / ${mb(all)}" else "")
                is DownloadStatus.DownloadFailed -> end = failed(d.e, "받지 못했어요").copy(can = Can.DOWNLOAD)
                is DownloadStatus.DownloadCompleted -> end = Ui(Can.YES, title = "쓸 수 있음", detail = "다 받았어요.")
                else -> {}
            }
        }
        end
    }

    fun tryOut() = work("답을 기다리는 중이에요") { m ->
        val t = SystemClock.elapsedRealtime()
        val said = withTimeout(ANSWER_MS) { m.generateContent(PROMPT) }.candidates.firstOrNull()?.text?.trim().orEmpty()
        val s = (SystemClock.elapsedRealtime() - t) / 1000.0
        Ui(Can.YES, title = "쓸 수 있음", detail = "답하는 데 ${String.format(java.util.Locale.ROOT, "%.1f", s)}초 걸렸어요.", answer = said.ifEmpty { "(빈 답)" })
    }

    private fun work(doing: String, f: suspend (GenerativeModel) -> Ui) {
        if (ui.busy) return
        val was = ui.can
        ui = Ui(was, busy = true, title = doing)
        scope.launch {
            var m: GenerativeModel? = null
            // 부품이 아예 없는 폰에서는 Error 로 끝날 수도 있어 모두 잡는다.
            ui = try { m = Generation.getClient(); f(m) } catch (e: Throwable) { failed(e, if (was == Can.YES) "답을 받지 못했어요" else "이 폰에서는 안 됨").copy(can = if (was == Can.UNKNOWN) Can.NO else was) }
            runCatching { m?.close() }
        }
    }

    private fun failed(e: Throwable, title: String): Ui {
        val code = when (e) {
            is GenAiException -> "오류 ${e.errorCode} · 안쪽 ${e.aiCoreErrorType}/${e.aiCoreErrorCode} · ${e.message.orEmpty()}"
            is TimeoutCancellationException -> "시간 초과"
            else -> "${e.javaClass.simpleName} · ${e.message.orEmpty()}"
        }
        return Ui(Can.NO, title = title, code = code.take(400))
    }

    private fun mb(b: Long) = "${b / 1_000_000}MB"

    fun report() = listOf("폰 안의 AI: ${ui.title}", ui.detail, ui.code, "${android.os.Build.MODEL} · 안드로이드 ${android.os.Build.VERSION.RELEASE}").filter { it.isNotEmpty() }.joinToString("\n")

    private const val CHECK_MS = 20_000L
    private const val ANSWER_MS = 60_000L
    const val SENTENCE = "나 오늘 학교에서 칭찬받았어"
    private const val PROMPT = "너는 예의 바르고 따뜻한 비서다. 존댓말로 한두 문장만 짧게 답해라. 별표나 목록은 쓰지 마라.\n상대: $SENTENCE\n비서:"
}

@Composable
internal fun PhoneAiCard() {
    val ctx = LocalContext.current
    val u = PhoneAi.ui
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("폰 안의 AI", style = MaterialTheme.typography.titleMedium)
            PhoneAiModelPart()
            HorizontalDivider(Modifier.padding(vertical = 6.dp))
            Text("원래 들어 있는 AI", style = MaterialTheme.typography.titleSmall)
            Text("이 폰에 들어 있는 AI를 쓸 수 있는지 알아봐요. 이 AI는 말로 조작에 쓰지 않아요.", style = MaterialTheme.typography.bodySmall)
            Text(u.title, style = MaterialTheme.typography.bodyLarge)
            if (u.detail.isNotEmpty()) Text(u.detail, style = MaterialTheme.typography.bodySmall)
            if (u.answer.isNotEmpty()) {
                Text("물은 말: ${PhoneAi.SENTENCE}", style = MaterialTheme.typography.bodySmall)
                Text("답: ${u.answer}", style = MaterialTheme.typography.bodyMedium)
            }
            if (u.code.isNotEmpty()) Text(u.code, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = PhoneAi::check, enabled = !u.busy) { Text("확인") }
                if (u.can == PhoneAi.Can.DOWNLOAD) OutlinedButton(onClick = PhoneAi::download, enabled = !u.busy) { Text("받기") }
                if (u.can == PhoneAi.Can.YES) OutlinedButton(onClick = PhoneAi::tryOut, enabled = !u.busy) { Text("시험") }
                if (!u.busy && u.can != PhoneAi.Can.UNKNOWN) TextButton(onClick = { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("폰 안의 AI", PhoneAi.report())) }) { Text("결과 복사") }
            }
        }
    }
}
