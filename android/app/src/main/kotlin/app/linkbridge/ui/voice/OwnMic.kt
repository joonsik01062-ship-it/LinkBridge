package app.linkbridge.ui.voice

import android.annotation.SuppressLint
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.speech.RecognizerIntent
import androidx.annotation.RequiresApi
import app.linkbridge.core.VoiceEndpoint

/**
 * '띵' 소리 없는 듣기(시험): 마이크를 앱이 열어 소리를 인식기에 흘려 넣는다. 인식기가 마이크를 열지 않으면 소리도 안 낼 수 있다.
 * 이 길을 받는 인식기는 폰마다 다르다. 소리는 저장하지 않는다. 안드로이드 13부터.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class OwnMic private constructor(private val rec: AudioRecord, private val read: ParcelFileDescriptor, write: ParcelFileDescriptor, private val ended: () -> Unit) {
    @Volatile private var on = true
    @Volatile private var cut = false

    init {
        Thread {
            val buf = ByteArray(3200)
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
                    rec.startRecording()
                    // 말이 끝나면 소리를 끊는다: 그래야 인식기가 바로 답한다.
                    val end = VoiceEndpoint()
                    while (on && !cut) { val n = rec.read(buf, 0, buf.size); if (n <= 0) break; out.write(buf, 0, n); if (end.hear(buf, n)) break }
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

        @SuppressLint("MissingPermission") // 부르는 쪽이 마이크 허락을 먼저 본다.
        fun open(ended: () -> Unit): OwnMic? = runCatching {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val r = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400) * 2)
            if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
            val (read, write) = ParcelFileDescriptor.createPipe()
            OwnMic(r, read, write, ended)
        }.getOrNull()
    }
}
