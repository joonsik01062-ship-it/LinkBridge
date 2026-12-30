package app.linkbridge.ui.voice

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 마이크 소리를 흘려 넣는 파이프: 받는 쪽이 읽지 않아도 쓰는 쪽이 멎지 않는다. */
@RunWith(AndroidJUnit4::class)
class OwnMicPipeTest {
    private val chunk = ByteArray(3200) { it.toByte() }

    @Test fun givesUpWhenNobodyReads() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        val t0 = SystemClock.elapsedRealtime()
        var sent = 0
        while (sent < 200 && OwnMic.send(write.fileDescriptor, chunk, chunk.size, { true }, 500)) sent++
        assertTrue(sent in 1..199, "$sent")
        assertTrue(SystemClock.elapsedRealtime() - t0 < 5_000)
        // 끄라고 하면 기다리지 않고 나온다.
        assertFalse(OwnMic.send(write.fileDescriptor, chunk, chunk.size, { false }, 500))
        read.close(); write.close()
    }

    @Test fun everythingArrivesWhenRead() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        var got = 0
        val reader = thread { ParcelFileDescriptor.AutoCloseInputStream(read).use { i -> val b = ByteArray(1000); while (true) { val n = i.read(b); if (n < 0) break; got += n } } }
        repeat(100) { assertTrue(OwnMic.send(write.fileDescriptor, chunk, chunk.size, { true }, 2_000)) }
        write.close()
        reader.join(10_000)
        assertEquals(100 * chunk.size, got)
    }
}
