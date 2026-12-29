package app.linkbridge.core

import app.linkbridge.core.VoiceListen.Act
import app.linkbridge.core.VoiceListen.Fail
import app.linkbridge.core.VoiceMessages.St
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceListenTest {
    private var seq = 0
    private val v = VoiceListen(newId = { "id${++seq}" })
    private var now = 1000L
    private var turn = -1
    private val c = VoiceContext()

    private fun ran(a: List<Act>): List<Act> { a.filterIsInstance<Act.Listen>().lastOrNull()?.let { turn = it.turn }; return a }
    private fun on() = ran(v.turnOn(now))
    private fun say(s: String) = ran(v.heard(turn, listOf(s), c, now))
    private fun reply(st: St, id: String = v.running!!, choices: List<String> = emptyList(), i: Int = 0) = ran(v.state(VoiceMessages.State(id, i, st, null, choices), now))
    private inline fun <reified T> List<Act>.one(): T? = filterIsInstance<T>().singleOrNull()

    @Test
    fun runsAndKeepsListening() {
        assertNotNull(on().one<Act.Listen>())
        val a = say("구글 열어서 유튜브 검색")
        assertEquals(listOf(VoiceStep(VoiceOp.SEARCH_ON, "구글\n유튜브")), a.one<Act.Run>()!!.steps)
        assertNotNull(a.one<Act.Listen>())
        assertEquals("구글 열어서 유튜브 검색", v.last)
        reply(St.OK); assertNotNull(v.running)
        reply(St.DONE); assertNull(v.running)
        assertNotNull(say("탭 닫아").one<Act.Run>())
    }

    @Test
    fun handledAndTappedKeepListening() {
        on(); val old = turn
        assertTrue(v.current(old))
        assertNotNull(ran(v.handled(old, "이거 닫아", now)).one<Act.Listen>()); assertEquals("이거 닫아", v.last); assertNull(v.running)
        assertFalse(v.current(old)); assertTrue(v.handled(old, "이거 닫아", now).isEmpty()) // 늦게 온 옛 결과
        assertNotNull(v.tapped(listOf("뭐라고", "탭 불러와"), c, now).one<Act.Run>())
    }

    @Test
    fun chatterIsSilentAndUnknownShowsTips() {
        on()
        val a = say("내일 뭐 하지")
        assertEquals(1, a.size); assertNotNull(a.one<Act.Listen>()); assertEquals("", v.last)
        val b = say("소리 이백으로"); assertNotNull(b.one<Act.Clear>()) // 앞의 결과를 지운다
        assertTrue(b.one<Act.Show>()!!.tips.isNotEmpty()); assertNull(b.one<Act.Run>()); assertNotNull(b.one<Act.Listen>())
    }

    @Test
    fun busyQueuesOneLatest() {
        on(); say("유튜브 열어"); val first = v.running!!
        assertNull(say("소리 줄여").one<Act.Run>()); assertTrue(v.waiting)
        assertNull(say("소리 키워").one<Act.Run>())
        val a = reply(St.DONE, first)
        assertEquals(listOf(VoiceStep(VoiceOp.VOL, "up")), a.one<Act.Run>()!!.steps)
        assertFalse(v.waiting)
        // 앞의 일이 실패하면 맡아 둔 말은 하지 않는다.
        say("탭 닫아")
        val b = reply(St.FAIL)
        assertNull(b.one<Act.Run>()); assertNull(v.running); assertFalse(v.waiting)
    }

    @Test
    fun cancelNeverWaits() {
        on(); say("유튜브 열어"); say("탭 닫아")
        assertNotNull(say("멈춰").one<Act.Cancel>()) // 일하는 중의 "멈춰"는 취소
        assertNull(v.running); assertFalse(v.waiting)
        assertNotNull(say("취소").one<Act.Cancel>())
        assertEquals(VoiceOp.MEDIA, say("멈춰").one<Act.Run>()!!.steps[0].op) // 한가하면 영상 멈춤
    }

    @Test
    fun stopDuringShutdownCountdownCancels() {
        on(); say("노트북 꺼"); reply(St.DONE); now += 5000
        assertNotNull(say("멈춰").one<Act.Cancel>())
        say("노트북 꺼"); reply(St.DONE); now += 20_000
        assertNull(say("멈춰").one<Act.Cancel>())
    }

    @Test
    fun lateCancelOfShutdownIsShown() {
        on(); say("노트북 꺼"); val id = v.running!!; reply(St.DONE)
        // 연결이 끊겨 노트북이 스스로 끄기를 멈췄다.
        val a = ran(v.state(VoiceMessages.State(id, 0, St.CANCELLED, "폰과 연결이 끊겨서 멈췄어요."), now + 3000))
        assertEquals("폰과 연결이 끊겨서 멈췄어요.", a.one<Act.Show>()!!.text); assertNotNull(a.one<Act.Clear>())
        assertTrue(v.state(VoiceMessages.State(id, 0, St.CANCELLED), now + 4000).isEmpty()) // 한 번만
        // 다른 것을 시킨 뒤에도, 보내다 끊긴 뒤에도 알린다.
        say("노트북 다시 시작해 줘"); val b = v.running!!; v.sendFailed(b); say("소리 줄여")
        val c = v.state(VoiceMessages.State(b, 0, St.CANCELLED), now); assertNotNull(c.one<Act.Show>()); assertNull(c.one<Act.Clear>()); assertNotNull(v.running)
        // "취소"의 답도 보인다.
        reply(St.DONE); val x = say("취소").one<Act.Cancel>()!!.id
        assertEquals("멈출 것이 없어요.", v.state(VoiceMessages.State(x, 0, St.CANCELLED, "멈출 것이 없어요."), now).one<Act.Show>()!!.text)
    }

    @Test
    fun onceMoreRepeatsOnlyLightWork() {
        on(); assertNull(say("한 번 더").one<Act.Run>())
        say("소리 조금만 올려"); reply(St.DONE)
        assertEquals(listOf(VoiceStep(VoiceOp.VOL, "up", 5)), say("한 번 더").one<Act.Run>()!!.steps); reply(St.DONE)
        assertNotNull(say("다시 한번 해 줘").one<Act.Run>()); reply(St.DONE)
        say("창 닫아"); reply(St.DONE); assertNull(say("한 번 더").one<Act.Run>())
    }

    @Test
    fun backsOffOnTroubleOnly() {
        on()
        fun fail(f: Fail) = ran(v.failed(turn, f)).one<Act.Listen>()!!.delayMs
        assertEquals(VoiceListen.SILENCE_MS, fail(Fail.SILENCE)); assertEquals(VoiceListen.SILENCE_MS, fail(Fail.SILENCE))
        val w = List(12) { fail(Fail.TROUBLE) }
        assertEquals(listOf(500L, 1000L, 2000L, 4000L), w.take(4)); assertEquals(VoiceListen.MAX_WAIT_MS, w.last())
        say("음"); assertEquals(500L, fail(Fail.TROUBLE))
        assertNotNull(v.failed(turn, Fail.NO_PERMISSION).one<Act.Off>()); assertFalse(v.on)
    }

    @Test
    fun pausesWhilePhoneTalksOrMicIsTaken() {
        on(); val old = turn
        assertNotNull(v.micTaken(true).one<Act.StopMic>()); assertTrue(v.paused)
        assertTrue(v.heard(old, listOf("탭 닫아"), c, now).isEmpty()) // 늦게 온 옛 결과
        assertTrue(v.micTaken(true).isEmpty())
        assertNotNull(ran(v.micTaken(false)).one<Act.Listen>()); assertFalse(v.paused)
        assertTrue(v.micTaken(false).isEmpty())
        assertNotNull(say("탭 닫아").one<Act.Run>())
        // 쉬는 동안 노트북 소식이 와도 마이크를 켜지 않는다.
        v.micTaken(true); assertNull(reply(St.DONE).one<Act.Listen>())
        // 쉬는 동안 켜면 끝난 뒤에 듣는다.
        v.turnOff(); assertNull(v.turnOn(now).one<Act.Listen>()); assertNotNull(v.micTaken(false).one<Act.Listen>())
    }

    @Test
    fun warnsThenStopsWhenNothingIsAsked() {
        on(); now += 9 * 60_000 - 1; assertTrue(v.tick(now).isEmpty())
        now += 1; assertNotNull(v.tick(now).one<Act.Show>()); now += 1000; assertTrue(v.tick(now).isEmpty())
        say("소리 줄여"); reply(St.DONE); now += 60_000; assertTrue(v.tick(now).isEmpty() && v.on) // 시키면 다시 센다
        say("내일 뭐 하지") // 혼잣말은 세지 않는다
        now += 9 * 60_000; val a = v.tick(now)
        assertNotNull(a.one<Act.StopMic>()); assertNotNull(a.one<Act.Off>()); assertFalse(v.on); assertEquals("", v.last)
        assertTrue(v.tick(now + 1).isEmpty())
    }

    @Test
    fun silentLaptopDoesNotBlockForever() {
        on(); say("유튜브 열어"); say("소리 줄여"); now += 60_000
        val a = v.tick(now); assertEquals(VoiceListen.NO_REPLY, a.one<Act.Lost>()!!.text); assertNull(v.running); assertNull(a.one<Act.Run>()); assertFalse(v.waiting)
        assertNotNull(say("소리 줄여").one<Act.Run>())
        assertNull(say("화면 꺼").one<Act.Clear>()) // 하는 중인 일의 줄은 남긴다
        val l = v.sendFailed(v.running!!); assertEquals(VoiceListen.LOST, l.one<Act.Lost>()!!.text); assertNotNull(l.one<Act.Show>()); assertNull(v.running)
    }

    @Test
    fun choicesCanBeAnsweredByNumberOrName() {
        on(); say("한글 열어"); reply(St.FAIL, choices = listOf("한글 2022", "한글 2024"))
        assertEquals(listOf(VoiceStep(VoiceOp.CLICK_N, n = 2)), say("두 번째").one<Act.Run>()!!.steps)
        assertTrue(v.choices.isEmpty())
    }

    @Test
    fun turningOff() {
        on(); val old = turn
        val a = say("말로 조작 꺼")
        assertNotNull(a.one<Act.Off>()); assertNull(a.one<Act.Listen>()); assertFalse(v.on)
        assertTrue(v.heard(old, listOf("탭 닫아"), c, now).isEmpty()); assertTrue(v.turnOff().isEmpty())
        assertNotNull(v.tapped("탭 닫아", c, now).one<Act.Run>()) // 꺼져 있어도 예시를 누르면 한 번 한다
        assertTrue(on().isNotEmpty()); assertTrue(v.turnOn(now).isEmpty())
        assertTrue(v.state(VoiceMessages.State("남의것", 0, St.DONE), now).isEmpty())
    }
}
