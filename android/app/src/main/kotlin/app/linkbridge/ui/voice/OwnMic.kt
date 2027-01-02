package app.linkbridge.ui.voice

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.speech.RecognizerIntent
import androidx.annotation.RequiresApi
import app.linkbridge.core.VoiceEndpoint
import app.linkbridge.core.VoiceFast
import java.io.FileDescriptor

/**
 * '띵' 소리 없는 듣기(시험): 마이크를 앱이 열어 소리를 인식기에 흘려 넣는다. 인식기가 마이크를 열지 않으면 소리도 안 낼 수 있다.
 * 이 길을 받는 인식기는 폰마다 다르다. 소리는 저장하지 않는다. 안드로이드 13부터.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class OwnMic private constructor(private val rec: AudioRecord, private val read: ParcelFileDescriptor, write: ParcelFileDescriptor, private val skipMs: Long, private val floor: Double, private val voice: () -> Unit, private val ended: () -> Unit) {
    @Volatile private var on = true
    @Volatile private var cut = false
    /** [VoiceEndpoint.quick] */
    @Volatile var quick = false
    /** [VoiceEndpoint.open] */
    @Volatile var open = false
    /** 말소리가 멈춘 시간(ms). 바로 하기가 아직 말하는 중인지 본다. */
    @Volatile var quietMs = 0L
        private set

    init {
        Thread {
            val buf = ByteArray(3200)
            runCatching {
                write.use { out ->
                    rec.startRecording()
                    val end = VoiceEndpoint(RATE, floor)
                    // 방금 울린 '띵'을 말소리로 알고 또 켜지 않게, 그동안의 소리는 버린다.
                    var skip = skipMs * RATE * 2 / 1000
                    while (on && !cut && skip > 0) { val n = rec.read(buf, 0, buf.size); if (n <= 0) return@use; skip -= n }
                    // 마이크는 켜 둔 채 말소리를 기다린다. 앞머리가 잘리지 않게 바로 앞 소리를 조금 들고 있는다.
                    val before = ArrayDeque<ByteArray>()
                    while (on && !cut && !end.started) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) return@use
                        end.hear(buf, n)
                        before.addLast(buf.copyOf(n)); if (before.size > BEFORE) before.removeFirst()
                    }
                    if (!on || cut) return@use
                    voice()
                    for (b in before) if (!send(out.fileDescriptor, b, b.size, { on })) return@use
                    // 말이 끝나면 소리를 끊는다: 그래야 인식기가 바로 답한다.
                    while (on && !cut) { val n = rec.read(buf, 0, buf.size); if (n <= 0 || !send(out.fileDescriptor, buf, n, { on })) break; end.quick = quick; end.open = open
                        val over = end.hear(buf, n)
                        // 조용해서 끊었으면 더 듣지 않으니 조용함은 확인된 것이다(긴 말 제한으로 끊은 것은 아니다).
                        quietMs = if (over && end.quietMs >= 300) maxOf(end.quietMs, VoiceFast.SILENT_MS) else end.quietMs
                        if (over) break
                    }
                    // 소리를 닫기 전에 빈 소리를 조금 붙인다: 끝소리까지 적고 마지막 답을 내라는 뜻.
                    val tail = ByteArray(buf.size)
                    var left = TAIL
                    while (on && left-- > 0 && send(out.fileDescriptor, tail, tail.size, { on })) Unit
                }
            }
            runCatching { rec.stop() }
            rec.release()
            if (on) ended()
        }.start()
    }

    /** 인식기가 적은 글이 더 안 바뀐다: 소리를 여기서 끊는다. */
    fun finish() { cut = true }

    fun into(i: Intent): Intent = i
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, read)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)

    fun close() { on = false; runCatching { read.close() } }

    companion object {
        private const val RATE = 16_000
        /** 말소리 앞에 함께 보낼 조각 수(한 조각 0.1초). */
        private const val BEFORE = 8
        /** 끝에 붙이는 빈 소리 조각 수(0.5초). */
        private const val TAIL = 5
        private const val POLL_MS = 100
        /** 이만큼 받아 가지 않으면 그만 보낸다. */
        private const val STALL_MS = 6_000
        /** 인식기가 늦게 켜져도 그사이 소리를 잃지 않게 2초 치를 담는다. */
        private const val ROOM = 64_000

        /** 파이프가 받을 수 있을 때만 쓴다: 받는 쪽이 읽지 않아도 스레드와 마이크가 붙잡히지 않는다. 한 조각은 한 쪽(4096)보다 작아 막히지 않는다. */
        internal fun send(fd: FileDescriptor, b: ByteArray, len: Int, on: () -> Boolean, stallMs: Int = STALL_MS): Boolean {
            var off = 0
            var waited = 0
            while (on() && off < len) {
                val p = StructPollfd().also { it.fd = fd; it.events = OsConstants.POLLOUT.toShort() }
                if (Os.poll(arrayOf(p), POLL_MS) == 0) { waited += POLL_MS; if (waited >= stallMs) return false }
                else off += Os.write(fd, b, off, len - off)
            }
            return off == len
        }

        @SuppressLint("MissingPermission") // 부르는 쪽이 마이크 허락을 먼저 본다.
        fun open(skipMs: Long, floor: Double, voice: () -> Unit, ended: () -> Unit, echo: Boolean = false): OwnMic? = runCatching {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // [echo]=폰이 말하는 동안 듣는다: 제 소리를 빼 주는 통화용 길을 쓴다(폰마다 얼마나 빼는지 다르다).
            val r = AudioRecord(if (echo) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, ROOM))
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
            val (read, write) = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse { r.release(); return null }
            OwnMic(r, read, write, skipMs, floor, voice, ended)
        }.getOrNull()
    }
}
