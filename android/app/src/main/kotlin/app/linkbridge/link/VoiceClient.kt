package app.linkbridge.link

import android.os.Handler
import android.os.Looper
import app.linkbridge.core.MsgType
import app.linkbridge.core.VoiceLook
import app.linkbridge.core.VoiceMessages
import app.linkbridge.core.VoiceStep
import java.util.concurrent.Executors

/**
 * 말로 조작의 보내기·받기 창구. 폰이 풀어 낸 단계만 같은 Wi-Fi 직접 연결로 보낸다(말소리·들은 글 전체는 보내지 않고 기록도 없다).
 * 콜백은 모두 메인 스레드.
 */
object VoiceClient {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-voice-io").apply { isDaemon = true } }
    @Volatile private var target = ""

    /** 노트북이 보낸 진행 상태를 받는 곳(하나). */
    @Volatile var onState: ((VoiceMessages.State) -> Unit)? = null

    fun run(device: String, id: String, steps: List<VoiceStep>, unnamed: Boolean, failed: () -> Unit) {
        val body = VoiceMessages.run(id, steps, unnamed)
        if (body == null) { main.post(failed); return }
        target = device
        io.execute { if (!LinkRuntime.sendScreenFrame(device, MsgType.VOICE_RUN, body)) main.post(failed) }
    }

    fun cancel(device: String, id: String) {
        target = device
        val body = VoiceMessages.cancel(id) ?: return
        io.execute { LinkRuntime.sendScreenFrame(device, MsgType.VOICE_RUN, body) }
    }

    /** 작은 답 창에 보낼 것([app.linkbridge.core.VoiceNote]). 못 보내도 말로 조작에는 상관없다. */
    fun note(device: String, body: ByteArray) {
        io.execute { LinkRuntime.sendScreenFrame(device, MsgType.VOICE_NOTE, body) }
    }

    /** 노트북 스위치가 켜져 있는지만 묻는다. */
    fun probe(device: String, id: String) {
        target = device
        val body = VoiceMessages.probe(id) ?: return
        io.execute { LinkRuntime.sendScreenFrame(device, MsgType.VOICE_RUN, body) }
    }

    /** 노트북이 보낸 단추 그림을 받는 곳(하나). 그림은 여기서 저장하지도 기록하지도 않는다. */
    @Volatile var onPic: ((VoiceLook.Pic) -> Unit)? = null

    fun onPicFrame(peerId: String, body: ByteArray) {
        if (!peerId.equals(target, ignoreCase = true)) return
        val p = VoiceLook.parsePic(body) ?: return
        main.post { onPic?.invoke(p) }
    }

    /** 시킨 적 없는 기기가 보낸 것은 버린다(요청 번호는 [app.linkbridge.core.VoiceListen]이 한 번 더 본다). */
    fun onFrame(peerId: String, body: ByteArray) {
        if (!peerId.equals(target, ignoreCase = true)) return
        val s = VoiceMessages.parseState(body) ?: return
        main.post { onState?.invoke(s) }
    }
}
