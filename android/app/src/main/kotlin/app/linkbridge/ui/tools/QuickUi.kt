package app.linkbridge.ui.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import app.linkbridge.core.QuickMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.QuickClient

/** 빠른 전달(규격 2.11)을 받을 수 있는 노트북: 같은 Wi-Fi로 직접 연결된 것. [file]은 그림 파일 저장, [clip]은 클립보드·커서 입력이 되는가. */
internal class QuickTarget(val deviceId: String, val name: String, val file: Boolean, val clip: Boolean)

@Composable
internal fun rememberQuickTarget(): QuickTarget? {
    val r = LinkRuntime.reachable().firstOrNull { !it.viaRelay } ?: return null // 화면 상태를 읽으므로 연결이 바뀌면 다시 그려진다
    val (file, clip) = LinkRuntime.quickSupport(r.deviceId)
    return QuickTarget(r.deviceId, r.name, file, clip)
}

/** 글을 보낸다. 결과 문구(쉬운 말)를 [done]에 준다(메인 스레드, 정확히 한 번). 보낼 수 없는 글이면 보내지 않고 바로 알린다. */
internal fun sendQuickText(t: QuickTarget, kind: QuickMessages.Kind, text: String, done: (ok: Boolean, msg: String) -> Unit) {
    val req = QuickMessages.newReq()
    QuickClient.send(t.deviceId, req, QuickMessages.text(req, kind, text)) { r -> done(r.ok, QuickMessages.easy(r.status)) }
}

internal fun sendQuickImage(t: QuickTarget, kind: QuickMessages.Kind, png: ByteArray, done: (ok: Boolean, msg: String) -> Unit) {
    val req = QuickMessages.newReq()
    QuickClient.send(t.deviceId, req, QuickMessages.image(req, kind, png)) { r -> done(r.ok, QuickMessages.easy(r.status)) }
}

internal fun clipboardText(ctx: Context): String? =
    ctx.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()

internal fun copyToPhoneClipboard(ctx: Context, text: String) {
    ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("LinkBridge", text))
}
