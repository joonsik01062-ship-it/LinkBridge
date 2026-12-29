package app.linkbridge

import android.app.ActivityManager
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.linkbridge.ai.PhoneModel
import app.linkbridge.core.PhoneAiFile
import app.linkbridge.core.PhoneAiText
import app.linkbridge.ui.PhoneAiModel
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 폰 안의 AI를 **진짜 파일로** 켜고 한 마디 묻는다(android/ci/ai-device.sh 가 파일을 앱 폴더에 넣은 뒤에만 돌린다).
 * 라이브러리 판 충돌(NoSuchMethodError)·네이티브 죽음을 잡는 것이 목적이다. 그림 부품(GPU)으로 켜는 길은 에뮬레이터에서 못 본다.
 */
@RunWith(AndroidJUnit4::class)
class PhoneAiOnDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val dir = File(app.noBackupFilesDir, "ai")
    private val model = File(dir, PhoneAiFile.NAME)

    private fun memory(at: String) {
        val m = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        Log.i(TAG, "$at: 빈 메모리 ${m.availMem / 1_000_000}MB / ${m.totalMem / 1_000_000}MB")
    }

    /** 실행 도구를 바로 부른다: 터지면 까닭이 그대로 보인다. */
    @Test fun direct() {
        assertEquals(PhoneAiFile.SIZE, model.length(), "AI 파일이 없다: $model")
        memory("켜기 전")
        val t = SystemClock.elapsedRealtime()
        val cache = File(dir, "cache").apply { mkdirs() }
        PhoneModel(model.path, cache.path, false, 4096, false).use { m ->
            val loaded = SystemClock.elapsedRealtime()
            val said = m.ask(PhoneAiText.TALK, listOf("오늘 좀 피곤하네"), PhoneAiText.TALK_TOKENS, PhoneAiText.TALK_HEAT) { true }
            Log.i(TAG, "켜기 ${loaded - t}ms, 답 ${SystemClock.elapsedRealtime() - loaded}ms: $said")
            memory("답한 뒤")
            assertTrue(PhoneAiText.tidy(said) != null, "답이 없다: '$said'")
            // 도중에 그만두는 길(cancelProcess)과 그 뒤에 다시 묻는 길.
            m.ask(PhoneAiText.TALK, listOf("긴 이야기를 해 줘"), PhoneAiText.TALK_TOKENS, 0.0) { false }
            assertTrue(m.ask(PhoneAiText.ORDER, PhoneAiText.ORDER_EXAMPLES + "소리 좀 키워 줘", PhoneAiText.ORDER_TOKENS, 0.0) { true }.isNotBlank())
        }
    }

    /** 앱이 켜는 길 그대로([PhoneAiModel]): 말로 조작 화면에서 올리고 묻고 내린다. */
    @Test fun throughApp() {
        assertEquals(PhoneAiFile.SIZE, model.length(), "AI 파일이 없다: $model")
        File(dir, "mark2").writeText("cpu") // 에뮬레이터의 가짜 GPU는 폰과 달라 쓰지 않는다
        ActivityScenario.launch<VoiceActivity>(VoiceActivity.intent(app).putExtra(VoiceActivity.EXTRA_STAY_OFF, true)).use {
            inst.runOnMainSync { PhoneAiModel.open() }
            val end = SystemClock.elapsedRealtime() + 600_000
            var power = PhoneAiModel.Power.OFF
            while (SystemClock.elapsedRealtime() < end) {
                inst.runOnMainSync { power = PhoneAiModel.ui.power }
                if (power != PhoneAiModel.Power.LOADING) break
                Thread.sleep(500)
            }
            assertEquals(PhoneAiModel.Power.ON, power)
            val got = CountDownLatch(1)
            var said: String? = null
            inst.runOnMainSync { PhoneAiModel.ask(PhoneAiText.TALK, listOf("안녕 반가워"), PhoneAiText.TALK_TOKENS, PhoneAiText.TALK_HEAT, {}) { said = it; got.countDown() } }
            assertTrue(got.await(600, TimeUnit.SECONDS), "답이 안 온다")
            Log.i(TAG, "앱 길의 답: $said")
            assertTrue(!said.isNullOrBlank(), "답이 없다")
            // 그림 보기(사진 보고 누르기): 그림까지 켜졌는지 남기고, 켜졌으면 작은 그림 하나를 보인다.
            var sees = false
            inst.runOnMainSync { sees = PhoneAiModel.canSee() }
            Log.i(TAG, "그림 보기 켜짐: $sees")
            assertTrue(sees, "그림까지 켜지 못했다")
            val png = java.io.ByteArrayOutputStream().also { o ->
                val b = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(b).apply { drawColor(android.graphics.Color.WHITE); drawCircle(128f, 128f, 80f, android.graphics.Paint().apply { color = android.graphics.Color.RED }) }
                b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o)
            }.toByteArray()
            val seen = CountDownLatch(1)
            var what: String? = null
            inst.runOnMainSync { PhoneAiModel.see("한 낱말로만 답한다.", png, "이 그림의 색은?", 8) { what = it; seen.countDown() } }
            assertTrue(seen.await(600, TimeUnit.SECONDS), "그림 답이 안 온다")
            Log.i(TAG, "그림 답: $what")
            assertTrue(!what.isNullOrBlank(), "그림 답이 없다")
            inst.runOnMainSync { PhoneAiModel.close() }
            Thread.sleep(3_000)
        }
    }

    /** 설정의 [AI에게 시험] 단추 길: 말로 조작을 켜지 않아도 AI가 켜지고, 글자가 나오는 대로 보이고, 끝나면 내려간다. */
    @Test fun tryButton() {
        assertEquals(PhoneAiFile.SIZE, model.length(), "AI 파일이 없다: $model")
        File(dir, "mark2").writeText("cpu")
        ActivityScenario.launch<MainActivity>(android.content.Intent(app, MainActivity::class.java)).use {
            inst.runOnMainSync { PhoneAiModel.look(); PhoneAiModel.tryOut() }
            val end = SystemClock.elapsedRealtime() + 900_000
            var u = PhoneAiModel.ui
            val grew = LinkedHashSet<Int>()
            while (SystemClock.elapsedRealtime() < end) {
                inst.runOnMainSync { u = PhoneAiModel.ui }
                u.trial?.answer?.length?.let { if (it > 0) grew += it }
                if (u.trial?.busy != true) break
                Thread.sleep(50)
            }
            Log.i(TAG, "시험 단추: 글자가 늘어난 걸음 ${grew.size}, ${u.trial}\n${PhoneAiModel.report()}")
            assertTrue(u.trial != null && u.trial!!.error.isEmpty() && u.trial!!.answer.isNotBlank(), "시험이 답을 못 받았다: ${u.trial} ${u.why}")
            assertTrue(grew.size > 1, "글자가 나오는 대로 보이지 않았다: $grew")
            assertEquals(PhoneAiModel.Power.OFF, u.power, "끝난 뒤에도 켜져 있다")
            assertTrue("켜졌어요" in u.last, "마지막 결과가 남지 않았다: ${u.last}")
        }
    }

    private companion object { const val TAG = "LbAi" }
}
