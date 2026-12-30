package app.linkbridge.ui.voice

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertTrue

/** [듣기 검사]가 처음부터 끝까지 돌고 글을 남긴다. 가상 폰에는 말하는 사람이 없어 알아듣는지는 여기서 모른다. */
@RunWith(AndroidJUnit4::class)
class EarCheckTest {
    @Test fun runsToTheEndAndWritesAReport() {
        val instr = InstrumentationRegistry.getInstrumentation()
        instr.runOnMainSync { EarCheck.start(instr.targetContext) }
        val t0 = SystemClock.elapsedRealtime()
        var running = true
        while (running && SystemClock.elapsedRealtime() - t0 < 150_000) {
            SystemClock.sleep(1_000)
            instr.runOnMainSync { running = EarCheck.running }
        }
        var report = ""
        instr.runOnMainSync { report = EarCheck.report }
        report.lines().forEach { Log.i("LbEar", it) }
        assertTrue(!running, report)
        assertTrue("① 마이크" in report && "검사 끝" in report, report)
    }
}
