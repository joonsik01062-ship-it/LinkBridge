package app.linkbridge

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.linkbridge.core.PhoneAiBrain
import app.linkbridge.core.PhoneAiEngine
import app.linkbridge.core.PhoneAiText
import app.linkbridge.core.PhoneAlarm
import app.linkbridge.core.RuleAnswer
import app.linkbridge.core.RuleTalk
import app.linkbridge.core.TalkState
import app.linkbridge.core.VoiceLook
import app.linkbridge.core.VoiceMessages
import app.linkbridge.core.VoiceStep
import app.linkbridge.say.SaySig
import app.linkbridge.ui.voice.AegisTalk
import app.linkbridge.ui.voice.PhoneSight
import app.linkbridge.ui.voice.VoiceBrain
import app.linkbridge.ui.voice.VoiceClock
import app.linkbridge.ui.voice.PhoneEar
import app.linkbridge.ui.voice.VoiceControl
import app.linkbridge.ui.voice.VoiceEar
import app.linkbridge.ui.voice.VoiceLaptop
import app.linkbridge.ui.voice.VoiceMouth
import app.linkbridge.ui.voice.VoiceProblem
import app.linkbridge.ui.voice.VoiceWindow
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue

/**
 * 컴퓨터(JVM) 시험이 못 잡는, 폰에서만 터지는 것: 정규식 엔진(ICU)이 달라서 앱이 꺼지거나 말을 다르게 읽는 일.
 * 말 목록(assets/say.tsv)은 lbcore 의 SayCorpusTest 가 만든다: `LB_SAY_OUT=… ./gradlew :lbcore:test --tests '*SayCorpusTest'`.
 */
@RunWith(AndroidJUnit4::class)
class SayOnDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val main = Handler(Looper.getMainLooper())

    private val corpus: List<Pair<String, String>> by lazy {
        inst.context.assets.open("say.tsv").bufferedReader().readLines().map { it.substringBefore('\t') to it.substringAfter('\t') }
    }

    /** 말 읽기의 모든 class 를 불러 미리 만들어 두는 정규식을 폰의 엔진으로 컴파일시킨다. */
    @Suppress("DEPRECATION")
    @Test fun everyCoreClass() {
        val names = dalvik.system.DexFile(app.packageCodePath).entries().toList().filter { it.startsWith("app.linkbridge.core.") }
        assertTrue(names.size > 200 && "app.linkbridge.core.VoiceTidy" in names && "app.linkbridge.core.VoiceSense" in names, "class 를 못 찾았다: ${names.size}")
        val bad = names.mapNotNull { n -> runCatching { Class.forName(n, true, app.classLoader) }.exceptionOrNull()?.let { "$n: ${it.cause ?: it}" } }
        assertTrue(bad.isEmpty(), bad.take(10).joinToString("\n"))
    }

    /** 말 수만 개를 말 읽기 전체에 통과시키고 컴퓨터의 답과 견준다. */
    @Test fun everySaying() {
        assertTrue(corpus.size > 10_000, "말 목록이 모자라다: ${corpus.size}")
        val t = SystemClock.elapsedRealtime()
        // 여러 갈래로 나누면 시험 프로세스가 까닭 모르게 죽었다(2026-12-29 CI). 폰처럼 한 갈래로 돌린다(에뮬레이터에서 약 26분).
        val bad = ArrayList<String>()
        var n = 0
        for ((said, want) in corpus) {
            try { if (SaySig.hash(said) != want) { n++; if (bad.size < 20) bad += "$said\n    폰: ${SaySig.of(said)}" } }
            catch (e: Throwable) { n++; if (bad.size < 20) bad += "$said\n    터짐: $e ${e.stackTrace.take(5).joinToString()}" }
        }
        Log.i(TAG, "말 ${corpus.size}개 ${SystemClock.elapsedRealtime() - t}ms, 다름·터짐 $n")
        assertTrue(n == 0, "컴퓨터와 다르거나 터진 말 $n/${corpus.size}\n" + bad.joinToString("\n"))
    }

    private class Ear : VoiceEar {
        var turn = -1; var out: VoiceEar.Out? = null
        override fun listen(turn: Int, delayMs: Long, out: VoiceEar.Out) { this.turn = turn; this.out = out }
        override fun stop() {}
    }

    /** 귀에 말이 들어온 것처럼 넣어, 규칙 뇌(진짜 aegis-brain.js)와 AI 잇기(가짜 AI)까지 처음부터 끝까지 돌린다. */
    @Test fun heardThroughBrain() {
        val pending = AtomicInteger()
        val aegis = AegisTalk(app, main)
        val rule = object : RuleTalk {
            override fun ask(text: String, now: Long, state: TalkState, done: (RuleAnswer) -> Unit) { pending.incrementAndGet(); aegis.ask(text, now, state) { done(it); pending.decrementAndGet() } }
        }
        var asked = 0
        val ai = object : PhoneAiEngine {
            private var no = 0
            override fun ready() = true
            override fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit) {
                val my = ++no
                asked++
                val order = system == PhoneAiText.ORDER
                val say = if (order) listOf(turns.last(), "밝기 낮춰 줘", "안함", "못함", "되묻기")[asked % 5]
                else listOf("그러셨군요. 오늘은 편히 쉬세요.", "알람을 맞췄습니다.", "**좋아요!** 주인님 😀", "")[asked % 4]
                pending.incrementAndGet()
                main.post { if (my == no) { part(say); if (my == no) end(say) }; pending.decrementAndGet() }
            }
            override fun stop() { no++ }
        }
        val ear = Ear()
        var runs = 0
        var ran: Pair<String, Int>? = null
        val laptop = object : VoiceLaptop {
            override fun problem(): VoiceProblem? = null
            override fun probe(id: String) {}
            override fun run(id: String, steps: List<VoiceStep>, failed: () -> Unit) { runs++; ran = id to steps.size }
            override fun cancel(id: String) {}
            override fun windows(cb: (List<VoiceWindow>?) -> Unit) = cb(listOf(VoiceWindow("YouTube - Chrome", "chrome.exe", false)))
        }
        var spoken = 0
        val mouth = object : VoiceMouth {
            override fun ready() = true
            override fun say(text: String, maxMs: Long, done: () -> Unit) { spoken++; main.post(done) }
            override fun stop() {}
        }
        val clock = object : VoiceClock {
            override fun now(): LocalDateTime = LocalDateTime.now()
            override fun set(alarm: PhoneAlarm) = VoiceClock.Did.DONE
        }
        lateinit var brain: VoiceBrain
        inst.runOnMainSync {
            aegis.open()
            brain = VoiceBrain(ear, laptop, SystemClock::elapsedRealtime, mouth = mouth, clock = clock)
            brain.talk = PhoneAiBrain(rule, ai) { ms, f -> main.postDelayed(f, ms) }
        }
        val start = SystemClock.elapsedRealtime()
        while (!aegis.isReady && SystemClock.elapsedRealtime() - start < 60_000) Thread.sleep(50)
        assertTrue(aegis.isReady, "규칙 뇌가 60초 안에 준비되지 않았다")
        val step = maxOf(1, corpus.size / 1500)
        var sent = 0
        for ((i, line) in corpus.withIndex()) {
            if (i % step != 0) continue
            // 반은 이름을 부른다: 대화 쪽까지 간다.
            val said = if (sent % 2 == 0) "이지스 ${line.first}" else line.first
            inst.runOnMainSync {
                if (!brain.on) brain.turnOn()
                brain.tick()
                ear.out?.let { it.partial(ear.turn, said); it.result(ear.turn, listOf(said)) }
            }
            sent++
            inst.waitForIdleSync()
            val t = SystemClock.elapsedRealtime()
            while (pending.get() > 0 && SystemClock.elapsedRealtime() - t < 5_000) Thread.sleep(2)
            assertTrue(pending.get() == 0, "답이 안 온다: $said")
            inst.runOnMainSync { ran?.let { (id, n) -> ran = null; brain.state(VoiceMessages.State(id, n - 1, VoiceMessages.St.DONE)) } }
        }
        inst.runOnMainSync { brain.turnOff(); aegis.close() }
        Log.i(TAG, "처음부터 끝까지: 말 $sent, 노트북에 보냄 $runs, AI에 물음 $asked, 소리 $spoken")
        assertTrue(sent >= 1000 && runs > 100 && asked > 50 && spoken > 100, "길이 끊겼다: 말 $sent, 보냄 $runs, AI $asked, 소리 $spoken")
    }

    /** 말로 조작 화면을 켠 채 진짜 [VoiceControl] 에 말을 넣는다(노트북은 없다). 알람 말은 진짜 시계 앱을 열어서 뺀다. */
    @Test fun heardOnScreen() {
        ActivityScenario.launch<VoiceActivity>(VoiceActivity.intent(app).putExtra(VoiceActivity.EXTRA_STAY_OFF, true)).use { s ->
            s.onActivity { VoiceControl.turnOn(it) }
            SystemClock.sleep(3_000)
            val lines = corpus.map { it.first }.filterNot { Regex("알람|타이머|깨워").containsMatchIn(it) }
            val step = maxOf(1, lines.size / 200)
            for ((i, line) in lines.withIndex()) {
                if (i % step != 0) continue
                inst.runOnMainSync { VoiceControl.said(listOf(if (i % 2 == 0) "이지스 $line" else line)) }
                SystemClock.sleep(100)
                inst.runOnMainSync { if (i / step % 10 == 0 || !VoiceControl.on) Log.i(TAG, "DIAG $i on=${VoiceControl.on} heard=[${VoiceControl.ui.heard}] note=[${VoiceControl.ui.note}] said=[$line] ear=[${PhoneEar.status}]") }
            }
            var heard = ""
            inst.runOnMainSync { heard = VoiceControl.ui.heard; VoiceControl.turnOff() }
            assertTrue(heard.isNotEmpty(), "말이 화면까지 가지 않았다")
        }
    }

    /** 사진 보고 누르기의 그림 다루기(안드로이드 Bitmap)는 컴퓨터 시험이 못 돌린다: 그림 모음을 받아 AI에게 보일 PNG를 만든다. */
    @Test fun iconSheet() {
        val shown = ArrayList<ByteArray>()
        val ai = object : PhoneAiEngine {
            override fun ready() = true
            override fun canSee() = true
            override fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit) = end(null)
            override fun see(system: String, png: ByteArray, text: String, tokens: Int, end: (String?) -> Unit) { shown += png; end("") }
            override fun stop() {}
        }
        val sight = PhoneSight(ai)
        fun size(b: ByteArray) = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size).let { it.width to it.height }
        // 하나, 한 줄이 안 차는 수, 많은 수.
        for ((n, cols) in listOf(1 to 1, 5 to 3, 40 to 8)) {
            val sheet = android.graphics.Bitmap.createBitmap(cols * 64, (n + cols - 1) / cols * 64, android.graphics.Bitmap.Config.ARGB_8888)
            val jpg = java.io.ByteArrayOutputStream().also { sheet.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
            val pic = VoiceLook.Pic("t", List(n) { 50 to 50 }, emptySet(), cols, 64, jpg)
            shown.clear()
            var answers = 0
            sight.list(pic) { if (it != null) answers++ }
            sight.again(pic, n) { if (it != null) answers++ }
            assertTrue(answers == 2 && shown.size == 2, "$n: 그림이 안 만들어졌다")
            assertTrue(size(shown[0]) == 768 to 768 && size(shown[1]) == 256 to 256, "$n: ${size(shown[0])} ${size(shown[1])}")
        }
        // 말한 크기와 다르거나 깨진 그림은 터지지 않고 버린다.
        for (bad in listOf(ByteArray(10), ByteArray(0))) {
            var got: String? = "안 불림"
            sight.list(VoiceLook.Pic("t", listOf(1 to 1), emptySet(), 1, 64, bad)) { got = it }
            assertTrue(got == null)
        }
    }

    private companion object { const val TAG = "LbSay" }
}
