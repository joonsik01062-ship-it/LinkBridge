package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.QuickMessages

/** 폰 클립보드의 글을 노트북 클립보드로 보낸다(누를 때만 클립보드를 읽는다). */
@Composable
private fun QClip() {
    val ctx = LocalContext.current
    val t = rememberQuickTarget()
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Button(
            onClick = {
                val text = clipboardText(ctx)?.takeIf { it.isNotBlank() }
                if (text == null) { msg = "폰에 복사해 둔 글이 없어요."; return@Button }
                busy = true; msg = null
                sendQuickText(t!!, QuickMessages.Kind.CLIP_TEXT, text) { _, m -> busy = false; msg = m }
            },
            enabled = t != null && t.clip && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (busy) "보내는 중…" else "복사한 글 보내기", maxLines = 1) }
        // 버튼이 꺼져 있는 이유를 보인다.
        if (t == null) Text("같은 Wi-Fi로 직접 연결된 노트북이 있어야 보낼 수 있어요.", style = MaterialTheme.typography.bodySmall)
        else if (!t.clip) Text("이 노트북은 클립보드로 받기를 지원하지 않아요(노트북 앱을 최신으로 바꿔 주세요).", style = MaterialTheme.typography.bodySmall)
        if (msg != null) Text(msg!!, style = MaterialTheme.typography.bodySmall)
    }
}

/** 복사한 글 보내기 카드. */
@Composable
fun QuickClipDetail() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("폰에서 복사한 글을 [복사한 글 보내기]로 노트북 클립보드에 넣어요. 노트북에서는 붙여넣기(Ctrl+V)만 하면 돼요. 누를 때만 폰 클립보드를 읽고, 4000자까지 보내요.", style = MaterialTheme.typography.bodyMedium)
        QClip()
        Text("글자 입력 위치로 바로 쳐 넣거나 그림·파일을 보내려면 [작업 주머니]를 쓰세요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
