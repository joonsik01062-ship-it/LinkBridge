package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ToolsBHub

/** 같은 Wi-Fi로 직접 연결된 노트북(인터넷 중계로는 이 기능들이 동작하지 않는다). */
internal data class ToolsBTarget(val id: String, val name: String, val features: List<String>)

@Composable
internal fun directTarget(feature: String? = null): ToolsBTarget? {
    // 노트북이 여러 대면 그 기능을 알리는 직접 연결 노트북을 먼저 고른다.
    val r = (if (feature == null) LinkRuntime.directPeer() else LinkRuntime.directPeer(feature)) ?: return null
    return ToolsBTarget(r.deviceId, r.name, LinkRuntime.peerFeatures(r.deviceId) ?: emptyList())
}

/**
 * 도구 카드의 공통 틀. 직접 연결된 노트북이 없거나 [feature]를 지원하지 않으면 눌러 봐야 아무 일도 안 일어나는 버튼 대신 이유만 보여 준다.
 * [feature]가 null이면 노트북 없이도 쓰는 부분(폰 안의 기능)이라 항상 [content]를 보인다.
 */
@Composable
internal fun ToolsBCard(
    title: String,
    desc: String,
    target: ToolsBTarget?,
    feature: String?,
    content: @Composable ColumnScope.(ToolsBTarget?) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            app.linkbridge.ui.HubTitle(title, style = MaterialTheme.typography.titleMedium)
            app.linkbridge.ui.HubDesc(desc, style = MaterialTheme.typography.bodyMedium)
            when {
                feature == null -> content(target)
                target == null -> Text("같은 Wi-Fi로 직접 연결된 노트북이 없어요. 연결한 뒤에 쓸 수 있어요(인터넷 중계로는 안 돼요).", style = MaterialTheme.typography.bodySmall)
                feature !in target.features -> Text(
                    "연결된 노트북(${target.name})의 앱이 이 기능을 지원하지 않아요. 노트북 앱을 새 버전으로 바꾸거나, Windows 노트북인지 확인해 주세요.",
                    style = MaterialTheme.typography.bodySmall,
                )
                else -> content(target)
            }
        }
    }
}

/** [what] 요청의 진행·결과 문구. */
@Composable
internal fun StatusLine(what: String) {
    val busy = what in ToolsBHub.busy
    val msg = ToolsBHub.status[what].orEmpty()
    if (busy) Text("노트북에 물어보는 중…", style = MaterialTheme.typography.bodySmall)
    else if (msg.isNotEmpty()) Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

internal const val PERMISSION_HINT =
    "노트북 앱 [도구 허용] 화면의 '폰 도구 허용'에서 이 항목을 켜야 노트북이 반응해요(처음에는 모두 꺼져 있어요)."
