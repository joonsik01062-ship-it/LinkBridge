package app.linkbridge.ui.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.QuickTransfer
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.QuickClient

/** 빠른 전달(규격 2.11)을 받을 수 있는 노트북: 같은 Wi-Fi로 직접 연결된 것. [file]은 그림 파일 저장, [clip]은 클립보드·커서 입력이 되는가. */
internal class QuickTarget(val deviceId: String, val name: String, val file: Boolean, val clip: Boolean, val image: Boolean = false, val paste: Boolean = false)

@Composable
internal fun rememberQuickTarget(): QuickTarget? {
    val r = LinkRuntime.directPeer(app.linkbridge.core.QuickMessages.FEATURE_FILE, app.linkbridge.core.QuickMessages.FEATURE_CLIP) ?: return null // 화면 상태를 읽으므로 연결이 바뀌면 다시 그려진다
    val (file, clip) = LinkRuntime.quickSupport(r.deviceId)
    val (image, paste) = LinkRuntime.quickSupportExt(r.deviceId)
    return QuickTarget(r.deviceId, r.name, file, clip, image, paste)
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

private val xferIo = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "lb-quick-xfer").apply { isDaemon = true } }
private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

/** 청크 전송 취소용 표식. [cancel]을 부르면 다음 청크 전에 멈춘다. */
internal class XferHandle { @Volatile var cancelled = false; fun cancel() { cancelled = true } }

/**
 * 큰 그림·문서 파일을 청크로 보낸다([QuickTransfer]). [dest]는 그림의 목적지(`clip`·`file`), [name]을 주면 문서 파일 전송.
 * [progress]·[done]은 메인 스레드에서 불린다([done]은 정확히 한 번). 노트북이 `quick_image`를 광고하지 않으면 보내지 않고 `unsupported`.
 */
internal fun sendQuickBytes(
    t: QuickTarget, data: ByteArray, dest: String?, name: String?, progress: (Int, Int) -> Unit, done: (ok: Boolean, msg: String) -> Unit,
): XferHandle {
    val h = XferHandle()
    if (!t.image) { mainHandler.post { done(false, QuickMessages.easy("unsupported")) }; return h }
    xferIo.execute {
        val r = QuickTransfer.run(
            data, dest, name,
            send = { body, req -> QuickClient.sendBlocking(t.deviceId, req, body, 15_000L) },
            progress = { d, n -> mainHandler.post { progress(d, n) } },
            cancelled = { h.cancelled },
        )
        mainHandler.post { done(r.ok, (if (r.status == "invalid") r.message else null) ?: QuickMessages.easy(r.status)) }
    }
    return h
}

/** 서명을 클립보드에 넣고 노트북에서 카운트다운(3초, 취소 가능) 뒤 Ctrl+V. [pos]/[of]는 몇 번째 위치인지. */
internal fun sendQuickPaste(t: QuickTarget, png: ByteArray, pos: Int, of: Int, done: (ok: Boolean, msg: String) -> Unit) {
    val req = QuickMessages.newReq()
    val body = QuickMessages.imagePaste(req, png, pos, of)
    QuickClient.send(t.deviceId, req, body, 20_000L) { r -> done(r.ok, QuickMessages.easy(r.status)) }
}

internal fun clipboardText(ctx: Context): String? =
    ctx.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()

internal fun copyToPhoneClipboard(ctx: Context, text: String) {
    ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("LinkBridge", text))
}
