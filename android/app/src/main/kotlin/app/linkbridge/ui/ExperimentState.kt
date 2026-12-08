package app.linkbridge.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/**
 * 실험 화면의 입력 칸과 결과 기록. 탭을 옮겨 화면이 사라져도 남도록 [AppRoot]가 들고 있다.
 * (시험 서버·기기 광고는 화면을 나가면 꺼진다. 그건 이 상태에 저장되지 않는다.)
 * 개인키·서명 값·코드는 여기에 넣지 않는다(지문 앞 8자, 길이, 성공/실패 원인만).
 */
class ExperimentState(host: String = "", port: String = "", pin: String = "", allow: String = "") {
    var hostIn by mutableStateOf(host)
    var portIn by mutableStateOf(port)
    var pinIn by mutableStateOf(pin)
    var allowPin by mutableStateOf(allow)

    val lines = mutableStateListOf<String>()

    /** 마지막 결과: null=아직 없음, true=성공, false=실패. */
    var lastOk by mutableStateOf<Boolean?>(null)
    var lastText by mutableStateOf("")

    /** 화면을 나가면서 서버·광고를 껐다는 안내(다시 시작하면 사라진다). */
    var leftNotice by mutableStateOf(false)

    @Volatile var resultSeq = 0

    fun log(s: String) {
        lines.add(0, s)
        while (lines.size > 200) lines.removeAt(lines.lastIndex)
    }

    fun result(ok: Boolean, text: String) {
        resultSeq++
        lastOk = ok
        lastText = text
        log((if (ok) "[성공] " else "[실패] ") + text)
    }

    companion object {
        val Saver = listSaver<ExperimentState, String>(
            save = { listOf(it.hostIn, it.portIn, it.pinIn, it.allowPin) },
            restore = { ExperimentState(it[0], it[1], it[2], it[3]) },
        )
    }
}
