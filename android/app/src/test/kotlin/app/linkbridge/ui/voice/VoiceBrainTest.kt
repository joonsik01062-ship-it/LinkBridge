package app.linkbridge.ui.voice

import app.linkbridge.core.PhoneAlarm
import app.linkbridge.core.TalkBrain
import app.linkbridge.core.TalkReply
import app.linkbridge.core.TalkState
import app.linkbridge.core.VoiceListen
import app.linkbridge.core.VoiceLook
import app.linkbridge.core.VoiceMessages
import app.linkbridge.core.VoiceMessages.St
import app.linkbridge.core.VoiceMessages.State
import app.linkbridge.core.VoiceOp
import app.linkbridge.core.VoiceStep
import app.linkbridge.ui.LaptopLabels
import app.linkbridge.ui.voice.VoiceUi.Mark
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 말로 조작의 이음매: 가짜 귀·가짜 노트북으로 켜기 → 듣기 → 보내기 → 결과까지 본다. */
class VoiceBrainTest {
    private class Ear : VoiceEar {
        var turn = -1; var stops = 0; var starts = 0; lateinit var out: VoiceEar.Out
        override fun listen(turn: Int, delayMs: Long, out: VoiceEar.Out) { this.turn = turn; this.out = out; starts++ }
        override fun stop() { stops++; watching = null }
        var watching: (() -> Unit)? = null
        override fun watch(called: () -> Unit) { watching = called }
        fun hear(vararg t: String) = out.result(turn, t.toList())
    }
    private class Laptop : VoiceLaptop {
        val named = ArrayList<Boolean>(); var why: VoiceProblem? = null; var probes = ArrayList<String>(); val runs = ArrayList<Pair<String, List<VoiceStep>>>(); var cancels = 0; var asked = 0; var fail: () -> Unit = {}
        var open: List<VoiceWindow>? = listOf(VoiceWindow("받은 파일", "explorer.exe", true), VoiceWindow("날씨 - Chrome", "chrome.exe", false), VoiceWindow("우리반 게시판 - 엣지", "msedge.exe", false))
        override fun problem() = why
        override fun probe(id: String) { probes += id }
        override fun run(id: String, steps: List<VoiceStep>, unnamed: Boolean, failed: () -> Unit) { runs += id to steps; named += !unnamed; fail = failed }
        override fun cancel(id: String) { cancels++ }
        override fun windows(cb: (List<VoiceWindow>?) -> Unit) { asked++; cb(open) }
    }
    private val ear = Ear(); private val pc = Laptop(); private var now = 1_000L
    private val b = VoiceBrain(ear, pc, { now })
    private val ui get() = b.ui
    private fun reply(i: Int, st: St, msg: String? = null, choices: List<String> = emptyList()) = b.state(State(pc.runs.last().first, i, st, msg, choices))

    @Test fun `껐다 켠 뒤에도 이어 한 인사에 이름 없이 답한다`() {
        b.talk = object : TalkBrain { override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) = done(TalkReply("네, 안녕하세요.")) }
        pc.why = VoiceProblem("노트북 연결 안 됨", "연결해 주세요.")
        b.turnOn()
        for (s in listOf("안녕 반가워", "안녕하세요 반가워요")) {
            b.turnOff(); now += 20_000; b.turnOn()
            ear.hear(s); assertEquals("네, 안녕하세요.", ui.reply, s); now += 1_000
        }
    }

    @Test fun `이름·시킴·못 알아들음을 진동 신호로 알리고 흘려보낸 말에는 안 울린다`() {
        val cues = ArrayList<VoiceCue>(); b.cue = { cues += it }
        b.turnOn()
        ear.hear("이지스"); ear.hear("이지스 탭 닫아 줘"); ear.hear("어제 비가 왔어")
        assertEquals(listOf(VoiceCue.HEARD, VoiceCue.DONE), cues)
    }

    @Test fun `말 연습 중에는 노트북에 보내지 않고 맞힌 수만 센다`() {
        b.turnOn()
        b.drill(PracticeTap.START)
        ear.hear("새 탭"); ear.hear("탭 닫아"); ear.hear("안녕")
        assertTrue(pc.runs.isEmpty())
        assertEquals(3, ui.mine.drill!!.tries); assertEquals(2, ui.mine.drill!!.hits)
        b.said(listOf("새 탭"))
        assertTrue(pc.runs.isEmpty(), "연습 중에 누른 말")
        b.drill(PracticeTap.STOP)
        ear.hear("세 탭")
        assertEquals(listOf(VoiceOp.TAB_NEW), pc.runs.single().second.map { it.op })
    }

    @Test fun `말끝 전에 바로 하는 것은 한가할 때의 자주 쓰는 말뿐이다`() {
        b.turnOn()
        assertEquals(500L, ear.out.earlyMs(ear.turn, "새 탭"))
        assertEquals(null, ear.out.earlyMs(ear.turn, "탭 닫아"))
        assertEquals(null, ear.out.earlyMs(ear.turn - 1, "새 탭"))
        val turn = ear.turn
        ear.out.result(turn, listOf("새 탭"))
        assertEquals(null, ear.out.earlyMs(ear.turn, "새 탭"), "앞의 일이 도는 중")
        ear.out.result(turn, listOf("새 탭 열어")) // 뒤늦은 마지막 답
        assertEquals(1, pc.runs.size)
    }

    @Test fun `끄면 연습이 닫히고 바로 한 뒤의 말 꼬리는 흘린다`() {
        b.turnOn()
        b.drill(PracticeTap.START); b.turnOff()
        assertEquals(null, ui.mine.drill)
        b.turnOn()
        ear.out.result(ear.turn, listOf("새 탭")); ear.out.early()
        reply(0, St.DONE)
        ear.hear("열어 줘")
        assertEquals(1, pc.runs.size)
    }

    @Test fun `걸린 시간을 적고 안 된 말만 모았다가 지운다`() {
        b.turnOn()
        ear.hear("이지스 탭 닫아 줘"); now += 400; reply(0, St.DONE)
        assertTrue("노트북 첫 답 0.4초" in ui.timing && "끝 0.4초" in ui.timing, ui.timing)
        assertTrue(ui.lost.isEmpty())
        ear.hear("로그인 눌러"); reply(0, St.FAIL, "못 찾았어요.")
        assertEquals(listOf("로그인 눌러"), ui.lost)
        ear.hear("비밀번호 눌러"); reply(0, St.FAIL, "못 찾았어요.")
        assertEquals(listOf("로그인 눌러"), ui.lost)
        b.turnOff(); assertEquals(listOf("로그인 눌러"), ui.lost)
        b.clearLost(); assertTrue(ui.lost.isEmpty())
    }

    @Test fun `흘려보낸 말의 흐린 중간 글은 화면에 남지 않는다`() {
        var screen = VoiceUi()
        b.onChange = { screen = b.ui }
        b.turnOn()
        ear.out.partial(ear.turn, "어제 비가 왔어"); assertEquals("어제 비가 왔어", screen.partial)
        ear.hear("어제 비가 왔어")
        assertEquals("", screen.partial); assertTrue(pc.runs.isEmpty())
    }

    @Test fun `한마디로 바로 시키고 이어 듣는다`() {
        b.turnOn(); assertTrue(ui.on); val first = ear.turn
        ear.out.partial(ear.turn, "구글 열어서"); assertEquals("구글 열어서", ui.partial)
        ear.hear("구글 열어서 유튜브 검색")
        assertEquals(listOf(VoiceStep(VoiceOp.SEARCH_ON, "구글\n유튜브")), pc.runs.single().second)
        assertEquals("", ui.partial); assertEquals("구글 열어서 유튜브 검색", ui.heard); assertTrue(ear.turn > first, "다시 듣는다")
        ear.out.result(first, listOf("탭 닫아")); assertEquals(1, pc.runs.size) // 옛 듣기의 늦은 결과
    }

    @Test fun `단계마다 됨과 안 됨을 보인다`() {
        b.turnOn(); ear.hear("유튜브 열고 아이유 검색해서 첫 번째 거 눌러 줘")
        assertEquals(listOf(Mark.DOING, Mark.WAIT), ui.rows.map { it.mark })
        reply(0, St.OK, "열었어요."); assertEquals(listOf(Mark.OK, Mark.DOING), ui.rows.map { it.mark }); assertEquals("열었어요.", ui.rows[0].msg)
        reply(1, St.FAIL, "첫 번째 것을 못 찾았어요."); assertEquals(listOf(Mark.OK, Mark.FAIL), ui.rows.map { it.mark })
        assertEquals("첫 번째 것을 못 찾았어요.", ui.note); assertFalse(ui.busy)
        ear.hear("탭 불러와"); reply(0, St.DONE, "보냈어요."); assertEquals(listOf(Mark.OK), ui.rows.map { it.mark })
        assertEquals(VoiceOp.TAB_REOPEN, pc.runs.last().second.single().op)
    }

    @Test fun `보기는 눌러도 말해도 된다`() {
        b.turnOn(); ear.hear("로그인 눌러"); reply(0, St.FAIL, "여러 개예요.", listOf("로그인", "구글로 로그인", "네이버로 로그인"))
        assertEquals(3, ui.choices.size); assertTrue(ui.tips.isEmpty())
        b.choose(1); assertEquals(listOf(VoiceStep(VoiceOp.CLICK_N, n = 2)), pc.runs.last().second); assertTrue(ui.choices.isEmpty())
        reply(0, St.FAIL, "여러 개예요.", listOf("가", "나"))
        ear.hear("두 번째"); assertEquals(listOf(VoiceStep(VoiceOp.CLICK_N, n = 2)), pc.runs.last().second)
        for (i in 0 until 5) { reply(0, St.FAIL, "또요.", List(5) { "이름$it" }); b.choose(i); assertEquals(i + 1, pc.runs.last().second.single().n) }
    }

    @Test fun `노트북에서 꺼져 있으면 켤 스위치 이름을 그대로 말한다`() {
        b.turnOn(); ear.hear("소리 줄여"); reply(0, St.OFF)
        assertTrue(LaptopLabels.VOICE in ui.note && LaptopLabels.TAB_CONTROL in ui.note); assertEquals(Mark.FAIL, ui.rows.single().mark); assertTrue(ui.on)
    }

    @Test fun `시킬 수 없으면 보내지 않고 이유를 보인다`() {
        val old = VoiceProblem("오래됐어요", "노트북 앱을 업데이트해 주세요."); pc.why = old
        b.turnOn(); assertEquals(old, ui.problem)
        ear.hear("소리 줄여"); assertTrue(pc.runs.isEmpty()); assertEquals(old.help, ui.note); assertTrue(ui.rows.isEmpty()); assertFalse(ui.busy); assertTrue(ui.on)
        pc.why = null; ear.hear("소리 줄여"); assertEquals(1, pc.runs.size)
        pc.fail(); assertFalse(ui.busy); assertEquals(VoiceListen.LOST, ui.note); assertEquals(Mark.FAIL, ui.rows.single().mark)
    }

    @Test fun `끊기면 1초 안에 알고 하던 일은 안 된 것으로 보인다`() {
        b.turnOn(); assertNull(ui.problem); ear.hear("유튜브 열고 아이유 검색해서 첫 번째 거 눌러 줘"); reply(0, St.OK, "열었어요.")
        val gone = VoiceProblem("노트북 연결 안 됨", "연결해 주세요."); pc.why = gone; b.tick()
        assertEquals(gone, ui.problem); assertEquals(listOf(Mark.OK, Mark.FAIL), ui.rows.map { it.mark }); assertEquals(VoiceListen.LOST, ui.note); assertFalse(ui.busy)
        val n = ui.news; b.tick(); assertEquals(n, ui.news, "같은 까닭을 되풀이하지 않는다")
        pc.why = null; b.tick(); assertNull(ui.problem); assertEquals(VoiceBrain.READY, ui.note)
    }

    @Test fun `노트북 스위치를 끄고 켠 것을 시키지 않아도 안다`() {
        b.turnOn(); assertEquals(1, pc.probes.size); b.tick(); assertEquals(1, pc.probes.size, "자주 묻지 않는다")
        b.state(State(pc.probes.last(), 0, St.OFF)); assertEquals(VoiceBrain.OFF, ui.problem); assertTrue(ui.rows.isEmpty())
        now += VoiceBrain.PROBE_MS; b.tick(); assertEquals(2, pc.probes.size)
        b.state(State(pc.probes.last(), 0, St.BAD)); assertNull(ui.problem); assertTrue(pc.runs.isEmpty())
        b.hidden(true); now += 60_000; b.tick(); assertEquals(2, pc.probes.size, "뒤에 있을 때는 묻지 않는다")
        ear.stops = 0; b.turnOff(); b.tick(); assertNull(ui.problem)
    }

    @Test fun `못 알아들으면 앞의 결과 줄을 지운다`() {
        b.turnOn(); ear.hear("소리 줄여"); reply(0, St.DONE); assertEquals(1, ui.rows.size)
        ear.hear("소리 이백으로"); assertTrue(ui.rows.isEmpty()); assertTrue(ui.tips.isNotEmpty())
        ear.hear("소리 줄여"); now += 61_000; b.tick(); assertEquals(Mark.FAIL, ui.rows.single().mark); assertEquals(VoiceListen.NO_REPLY, ui.note)
    }

    @Test fun `마이크를 허락받지 못하면 그 까닭이 남고 켜지면 사라진다`() {
        b.needMic(true); assertTrue(ui.needMic && !ui.on); b.tick(); assertTrue(ui.needMic)
        b.turnOn(); assertFalse(ui.needMic); assertEquals(VoiceListen.START, ui.note); assertEquals("", ui.heard)
        ear.out.failed(ear.turn, VoiceListen.Fail.NO_PERMISSION); assertTrue(ui.needMic && !ui.on)
    }

    @Test fun `앱이 뒤로 가거나 다른 기능이 마이크를 쓰면 놓고 돌아오면 이어 듣는다`() {
        b.turnOn(); val s = ear.stops
        b.hidden(true); assertTrue(ear.stops > s); assertTrue(ui.on && ui.resting != null); val t = ear.starts
        b.otherMic(true); b.hidden(false); assertEquals(t, ear.starts, "아직 다른 기능이 쓰는 중"); assertTrue(ui.resting != null)
        b.otherMic(false); assertEquals(t + 1, ear.starts); assertNull(ui.resting)
        b.hidden(true); now += 11 * 60_000; b.tick(); assertFalse(ui.on); assertTrue("껐어요" in ui.note)
        b.hidden(false); assertEquals(t + 1, ear.starts, "꺼진 뒤에는 저절로 듣지 않는다")
    }

    @Test fun `끄면 들은 말이 지워진다`() {
        b.turnOn(); ear.hear("소리 줄여"); ear.hear("말로 조작 꺼")
        assertFalse(b.on); assertEquals("", ui.heard); assertTrue(ui.rows.isEmpty() && ui.partial.isEmpty()); assertTrue(ui.note.isNotEmpty())
    }

    @Test fun `가리킨 창에 대한 말은 노트북 단계로 보내지 않는다`() {
        val got = ArrayList<String>(); var aim: String? = "메모장"
        b.pointer = object : VoicePointer {
            override fun grab() = aim
            override fun act(target: Any, alternatives: List<String>) = if ("이거" in alternatives.first()) { got += alternatives.first(); "닫기 요청: $target" } else null
        }
        b.turnOn(); val t = ear.turn
        ear.hear("이거 닫아"); assertEquals(listOf("이거 닫아"), got); assertTrue(pc.runs.isEmpty()); assertEquals("닫기 요청: 메모장", ui.note); assertTrue(ear.turn > t)
        ear.hear("소리 줄여"); assertEquals(1, pc.runs.size)
        now += 5 * 60_000; ear.hear("이거 닫아"); now += 6 * 60_000; b.tick(); assertTrue(b.on, "가리켜 시킨 것도 시킨 말이다")
        // 말하는 사이 손이 다른 창으로 가도 시작할 때 겨눈 창에 한다.
        ear.out.began(ear.turn); aim = "엑셀"; ear.out.partial(ear.turn, "이거"); ear.hear("이거 닫아"); assertEquals("닫기 요청: 메모장", ui.note)
        // 시작할 때 아무것도 겨누지 않았으면 보통 말로 푼다.
        aim = null; ear.out.began(ear.turn); aim = "엑셀"; val n = got.size; ear.hear("이거 닫아"); assertEquals(n, got.size)
    }

    @Test fun `창 목록은 드물게 받고 앞 창과 창 이름을 해석에 쓴다`() {
        b.turnOn(); assertEquals(1, pc.asked)
        assertEquals("날씨 - Chrome chrome.exe", b.context().front); assertEquals(3, b.context().windows.size); assertTrue(ui.examples.isNotEmpty())
        repeat(20) { ear.out.partial(ear.turn, "말$it"); b.tick() }; assertEquals(1, pc.asked, "막 받았으면 다시 안 묻는다")
        now += 25_000; repeat(20) { ear.out.partial(ear.turn, "말$it"); b.tick() }; assertEquals(2, pc.asked)
        ear.hear("소리 줄여"); reply(0, St.DONE); b.tick(); assertEquals(2, pc.asked)
        // 1분 동안 쉬지 않고 시켜도 노트북 한도(1분 30번)에 한참 못 미친다.
        val from = pc.asked
        repeat(60) { now += 1000; ear.hear("소리 줄여"); if (b.ui.busy) reply(0, St.DONE); b.tick() }
        assertTrue(pc.asked - from in 1..7, "${pc.asked - from}번")
        ear.hear("우리반 게시판 열어"); assertEquals(VoiceOp.WIN_GO, pc.runs.last().second.single().op)
        pc.open = null; now += 60_000; ear.out.partial(ear.turn, "가"); assertNull(b.context().front, "오래된 목록은 모르는 것으로 친다")
        val sent = pc.runs.size; reply(0, St.DONE); ear.hear("닫아"); assertEquals(sent, pc.runs.size); assertTrue("창 닫아" in ui.note)
    }

    @Test fun `꺼져 있어도 예시를 누르면 한 번 한다`() {
        b.said(listOf("소리 줄여")); assertEquals(1, pc.runs.size); assertFalse(ui.on); assertEquals(0, ear.starts); assertTrue(b.alive)
        reply(0, St.DONE, "보냈어요."); assertEquals(Mark.OK, ui.rows.single().mark)
        now += 1000; b.tick(); now += 1000; b.tick(); assertFalse(b.alive, "할 일이 없으면 시계도 멈춘다")
        b.said(listOf("", " ")); assertEquals(1, pc.runs.size)
    }

    @Test fun `마지막 답이 비면 도중의 글로 하되 되돌리기 어려운 일은 하지 않는다`() {
        b.turnOn(); ear.out.partial(ear.turn, "소리 줄여"); now += 700; ear.out.failed(ear.turn, VoiceListen.Fail.SILENCE); assertEquals(1, pc.runs.size); reply(0, St.DONE)
        ear.out.partial(ear.turn, "소리"); ear.out.failed(ear.turn, VoiceListen.Fail.SILENCE); assertEquals(1, pc.runs.size, "막 바뀐 글은 쓰지 않는다")
        for (x in listOf("노트북 꺼", "창 닫아")) { ear.out.partial(ear.turn, x); ear.out.partial(ear.turn, x); ear.out.failed(ear.turn, VoiceListen.Fail.SILENCE) }
        assertEquals(1, pc.runs.size); assertTrue(ui.on && ui.partial.isEmpty())
    }

    @Test fun `전화가 오면 마이크를 놓고 끝나면 이어 듣는다`() {
        b.turnOn(); val n = ear.starts; b.call(true); assertTrue("통화" in ui.resting!!); b.tick(); assertEquals(n, ear.starts); b.call(false); assertEquals(n + 1, ear.starts); assertNull(ui.resting)
    }

    @Test fun `끊겼다 바로 이어지면 새 말이 막히지 않는다`() {
        b.turnOn(); ear.hear("유튜브 열어"); pc.why = VoiceProblem("노트북 연결 안 됨", "연결해 주세요."); ear.hear("소리 줄여"); assertEquals(1, pc.runs.size); assertFalse(ui.busy)
        pc.why = null; ear.hear("소리 줄여"); assertEquals(2, pc.runs.size)
    }

    @Test fun `예약된 끄기가 멈췄다는 늦은 소식을 보인다`() {
        b.turnOn(); ear.hear("노트북 꺼"); ear.hear("응"); val id = pc.runs.last().first; reply(0, St.DONE, "10초 뒤에 꺼요.")
        b.state(State(id, 0, St.CANCELLED, "연결이 끊겨서 멈췄어요.")); assertEquals("연결이 끊겨서 멈췄어요.", ui.note); assertTrue(ui.rows.isEmpty())
    }

    @Test fun `들을 길이 없는 폰은 음성 입력 창을 권한다`() { b.noEar("서비스가 없어요."); assertTrue(ui.earTrouble && !ui.on); b.said(listOf("소리 줄여")); assertTrue(ui.earTrouble) }

    @Test fun `취소는 바로 멈춘다`() {
        b.turnOn(); ear.hear("노트북 꺼"); ear.hear("응"); ear.hear("취소"); assertEquals(1, pc.cancels); assertFalse(ui.busy); assertTrue(ui.rows.isEmpty())
    }

    // ── 소리로 대답 ──

    private class Mouth(val log: MutableList<String>) : VoiceMouth {
        var ok = true; val said = ArrayList<String>(); var end: () -> Unit = {}; var stops = 0
        override fun ready() = ok
        override fun say(text: String, maxMs: Long, done: () -> Unit) { said += text; log += "말"; end = done }
        override fun stop() { stops++ }
    }
    private val log = ArrayList<String>()
    private val mouth = Mouth(log)
    private val pc2 = object : VoiceLaptop by pc { override fun run(id: String, steps: List<VoiceStep>, unnamed: Boolean, failed: () -> Unit) { log += "보냄"; pc.run(id, steps, unnamed, failed) } }
    private val t = VoiceBrain(ear, pc2, { now }, mouth = mouth)
    private fun back(st: St, msg: String? = null, choices: List<String> = emptyList(), i: Int = 0) = t.state(State(pc.runs.last().first, i, st, msg, choices))

    @Test fun `먼저 보내고 말하며 말하는 동안 듣지 않고 끝나면 바로 듣는다`() {
        t.turnOn(); val n = ear.starts; val old = ear.turn
        ear.hear("이지스, 구글 열어서 유튜브 검색")
        assertEquals(listOf("보냄", "말"), log); assertEquals("네.", mouth.said.single()); assertEquals("네, 구글을 열고 유튜브를 검색하겠습니다.", t.ui.reply)
        assertTrue(t.ui.speaking); assertEquals(n, ear.starts, "말하는 동안에는 듣기를 시작하지 않는다")
        ear.out.result(old, listOf("창 닫아")); assertEquals(1, pc.runs.size)
        back(St.DONE, "했어요."); assertEquals(1, mouth.said.size, "됐으면 ✓만")
        mouth.end(); assertFalse(t.ui.speaking); assertEquals(n + 1, ear.starts)
        mouth.end(); assertEquals(n + 1, ear.starts, "끝났다는 소식이 두 번 와도 한 번만")
    }

    @Test fun `안 되면 까닭을 말하고 가벼운 일은 조용하다`() {
        t.turnOn(); ear.hear("크롬 앞으로 가져와"); back(St.FAIL, "그 이름의 창을 찾지 못했어요."); assertEquals(1, mouth.said.size, "앞의 말이 끝난 뒤에")
        mouth.end(); assertEquals("크롬 창을 찾지 못했습니다.", mouth.said.last()); mouth.end()
        val n = mouth.said.size
        now += 11_000
        repeat(4) { now += 1_000; ear.hear("소리 줄여"); if (t.ui.speaking) mouth.end(); back(St.DONE) }
        assertEquals(n + 1, mouth.said.size); assertEquals("네.", mouth.said.last())
        ear.hear("배터리 얼마나 남았어"); assertEquals(n + 1, mouth.said.size); back(St.DONE, "배터리가 80퍼센트 남았어요."); assertEquals("배터리가 80퍼센트 남았습니다.", mouth.said.last()); mouth.end()
        // 말하는 도중에 온 실패는 끼어들지 않는다.
        ear.hear("소리 줄여"); if (t.ui.speaking) mouth.end(); ear.out.partial(ear.turn, "유튜브"); val m = mouth.said.size; back(St.FAIL, "열지 못했어요."); assertEquals(m, mouth.said.size); assertEquals("열지 못했어요.", t.ui.note)
    }

    @Test fun `만지거나 새로 누르거나 전화가 오면 말을 그친다`() {
        t.turnOn(); ear.hear("유튜브 열어"); val n = ear.starts
        t.hush(); assertEquals(1, mouth.stops); assertFalse(t.ui.speaking); assertEquals(n + 1, ear.starts)
        back(St.DONE); now += 11_000; ear.hear("구글 열어"); back(St.DONE); now += 11_000; t.said(listOf("네이버 열어")); assertEquals(2, mouth.stops); assertEquals("네, 네이버를 열겠습니다.", t.ui.reply); back(St.DONE)
        t.call(true); assertEquals(3, mouth.stops); assertFalse(t.ui.speaking); val m = mouth.said.size
        t.said(listOf("구글 열어")); assertEquals(m, mouth.said.size, "통화 중에는 소리 내지 않는다"); assertEquals("네, 구글을 열겠습니다.", t.ui.reply); back(St.DONE)
        t.call(false); now += 11_000; ear.hear("유튜브 열어"); assertTrue(t.ui.speaking); t.turnOff(); assertFalse(t.ui.speaking); assertEquals(4, mouth.stops)
        val k = ear.starts; t.turnOn(); assertEquals(k + 1, ear.starts, "끈 뒤 다시 켜면 바로 듣는다")
    }

    @Test fun `입이 먹통이어도 듣기가 돌아온다`() {
        t.turnOn(); ear.hear("유튜브 열어"); val n = ear.starts; t.tick(); assertEquals(n, ear.starts)
        now += 9_000; t.tick(); assertFalse(t.ui.speaking); assertEquals(n + 1, ear.starts)
    }

    @Test fun `스위치를 끄거나 목소리가 없으면 글로만 답한다`() {
        t.turnOn(); t.speak(false); ear.hear("유튜브 열어"); assertTrue(mouth.said.isEmpty()); assertEquals("네, 유튜브를 열겠습니다.", t.ui.reply); back(St.DONE)
        t.turnOff(); assertFalse(t.ui.speak, "꺼도 스위치는 그대로"); t.speak(true); t.turnOn()
        mouth.ok = false; t.noVoice(true); assertEquals(VoiceBrain.NO_VOICE, t.ui.note); val n = t.ui.news; t.noVoice(true); assertEquals(n, t.ui.news, "한 번만 말한다")
        ear.hear("구글 열어"); assertTrue(mouth.said.isEmpty()); assertEquals("네, 구글을 열겠습니다.", t.ui.reply)
    }

    @Test fun `시킬 수 없으면 하겠다고 하지 않고 까닭을 말한다`() {
        pc.why = VoiceProblem("연결 안 됨", "연결해 주세요.", "노트북이 연결되어 있지 않습니다."); t.turnOn(); ear.hear("유튜브 열어")
        assertEquals(listOf("노트북이 연결되어 있지 않습니다."), mouth.said); assertEquals("", t.ui.reply); assertTrue(pc.runs.isEmpty())
    }

    @Test fun `제 목소리 끝자락은 버린다`() {
        t.turnOn(); ear.hear("유튜브 열어"); back(St.DONE); mouth.end(); ear.hear("열겠습니다"); assertEquals(1, pc.runs.size); assertEquals("네, 유튜브를 열겠습니다.", t.ui.reply)
    }

    @Test fun `대화할 머리가 없으면 부른 때만 솔직히 말한다`() {
        t.turnOn(); ear.hear("오늘 너무 힘들었어"); assertEquals("", t.ui.reply)
        ear.hear("이지스 오늘 너무 힘들었어"); assertEquals("아직 대화는 못 합니다.", t.ui.reply); assertTrue(mouth.said.isEmpty() && pc.runs.isEmpty())
        ear.hear("이지스"); assertEquals("네, 말씀하세요.", mouth.said.single()); mouth.end()
        ear.hear("이지스 피곤한데 조용한 노래 틀어 줘"); assertEquals(1, pc.runs.size); assertEquals("네.", mouth.said.last())
    }

    @Test fun `대화할 머리가 있으면 일을 먼저 하고 이어서 답한다`() {
        val asked = ArrayList<String>(); var late: ((TalkReply?) -> Unit)? = null; var wait = false
        t.talk = object : TalkBrain { override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) { asked += text; if (wait) late = done else done(TalkReply("무리하신 것 같네요.")) } }
        t.turnOn(); ear.hear("이지스 피곤한데 조용한 노래 틀어 줘")
        assertEquals("보냄", log.first()); assertEquals(listOf("피곤한데"), asked); assertEquals(1, mouth.said.size); mouth.end(); assertEquals("무리하신 것 같네요.", mouth.said.last()); mouth.end(); back(St.DONE)
        // 답한 뒤 10초 동안은 이름이 없어도 된다.
        now += 9_000; ear.hear("맞아 좀 그랬어"); assertEquals("맞아 좀 그랬어", asked.last()); mouth.end()
        now += 11_000; ear.hear("맞아 좀 그랬어"); assertEquals(2, asked.size)
        // 늦게 온 옛 대답은 버린다.
        wait = true; ear.hear("이지스 심심하다"); ear.hear("유튜브 열어"); val n = mouth.said.size; late!!(TalkReply("늦은 답")); assertEquals(n, mouth.said.size)
    }

    @Test fun `이름 없는 이야기에는 대답하지 않고 화면에 들은 말과 부르는 법만 조용히 보인다`() {
        val asked = ArrayList<String>(); var big = true
        t.talk = object : TalkBrain { override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) { asked += text; done(TalkReply("그러셨군요.")) } }
        t.onScreen = { big }; t.turnOn(); val n = t.ui.news
        for (x in listOf("나 칭찬 받았어", "어제 영화를 봤는데 재미있었어", "배고프다")) {
            now += 6_000; ear.hear(x)
            assertEquals(x, t.ui.heard); assertEquals(VoiceBrain.CALL_ME, t.ui.note); assertEquals("", t.ui.reply)
        }
        assertTrue(asked.isEmpty() && mouth.said.isEmpty() && pc.runs.isEmpty()); assertEquals(n, t.ui.news)
        big = false; now += 6_000; ear.hear("나 시험 봤어"); assertEquals("배고프다", t.ui.heard)
        now += 6_000; ear.hear("유튜브"); assertTrue(pc.runs.isEmpty(), "이름 없는 한마디는 열지 않는다")
        ear.hear("이지스 나 칭찬 받았어"); assertEquals(listOf("나 칭찬 받았어"), asked); assertEquals("그러셨군요.", t.ui.reply)
    }

    @Test fun `비슷하게 적힌 이름은 화면에 이지스로 보인다`() {
        t.talk = object : TalkBrain { override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) = done(TalkReply("네, 안녕하세요.")) }
        t.turnOn(); ear.hear("이지수 안녕"); assertEquals("이지스 안녕", t.ui.heard); assertEquals("네, 안녕하세요.", t.ui.reply)
    }

    private class Clock : VoiceClock {
        var did = VoiceClock.Did.DONE; val set = ArrayList<PhoneAlarm>()
        override fun now(): java.time.LocalDateTime = java.time.LocalDateTime.of(2026, 12, 29, 22, 0)
        override fun set(alarm: PhoneAlarm): VoiceClock.Did { set += alarm; return did }
    }
    private val clock = Clock()
    private fun withClock(f: (String) -> TalkReply?) = VoiceBrain(ear, pc, { now }, mouth = mouth, clock = clock).also { v ->
        v.talk = object : TalkBrain { override fun reply(text: String, now: Long, state: TalkState, done: (TalkReply?) -> Unit) = done(f(text)) }
        v.turnOn()
    }

    @Test fun `이름 없이 알람을 말해도 맞추고 받은 뒤에만 맞췄다고 한다`() {
        val v = withClock { null }
        ear.hear("내일 아침 7시에 깨워 줘"); assertEquals(PhoneAlarm(7, 0), clock.set.single()); assertEquals("네, 내일 오전 7시 알람을 맞췄습니다.", v.ui.reply); assertEquals(v.ui.reply, mouth.said.last()); mouth.end()
        clock.did = VoiceClock.Did.NONE; ear.hear("10분 뒤에 알람 맞춰 줘"); assertEquals(600, clock.set.last().seconds); assertFalse("맞췄" in v.ui.reply); assertEquals("", v.ui.alarm); mouth.end()
        clock.did = VoiceClock.Did.BEHIND; ear.hear("7시에 알람 맞춰 줘"); assertFalse("맞췄" in v.ui.reply); assertEquals("내일 오전 7시 알람 맞추기", v.ui.alarm); mouth.end()
        clock.did = VoiceClock.Did.DONE; v.lateAlarm(); assertEquals("", v.ui.alarm); assertEquals("네, 내일 오전 7시 알람을 맞췄습니다.", v.ui.reply); val n = clock.set.size; v.lateAlarm(); assertEquals(n, clock.set.size)
        assertTrue(pc.runs.isEmpty())
    }

    @Test fun `알람을 물은 뒤의 응과 아니`() {
        val v = withClock { if ("피곤" in it) TalkReply("일찍 쉬시는 편이 좋겠습니다. 알람 맞춰 드릴까요?", asks = true) else null }
        ear.hear("나 피곤해"); assertEquals("", v.ui.reply); ear.hear("응"); assertEquals("", v.ui.reply)
        ear.hear("이지스 나 피곤해"); mouth.end(); ear.hear("아니"); assertEquals("네, 알겠습니다.", v.ui.reply); mouth.end(); assertTrue(clock.set.isEmpty())
        ear.hear("이지스 나 피곤해"); mouth.end(); ear.hear("응"); assertEquals("몇 시로 맞춰 드릴까요?", v.ui.reply); mouth.end(); ear.hear("일곱 시"); assertEquals(PhoneAlarm(7, 0), clock.set.single()); mouth.end()
        // 시간이 지나면 대답으로 치지 않는다.
        ear.hear("이지스 나 피곤해"); mouth.end(); now += 11_000; ear.hear("응"); ear.hear("7시"); assertEquals(1, clock.set.size)
        ear.hear("이지스 8시"); assertEquals(PhoneAlarm(8, 0), clock.set.last()) // 이름을 부르면 1분까지
    }

    @Test fun `노트북 일이 먼저 나가고 알람은 그 뒤다`() {
        val v = withClock { null }
        ear.hear("유튜브 열고 7시에 알람 맞춰 줘"); assertEquals(1, pc.runs.size); assertEquals(1, clock.set.size); assertEquals("네, 유튜브를 열겠습니다. 네, 내일 오전 7시 알람을 맞췄습니다.", v.ui.reply)
    }

    @Test fun `모르는 말에는 모른다고 하고 이름이 없으면 한 번만 한다`() {
        val v = withClock { if (it == "안녕") TalkReply("안녕하세요.") else null }
        ear.hear("이지스 아브라카다브라"); assertEquals("그건 아직 잘 모르겠습니다.", v.ui.reply); mouth.end()
        ear.hear("이지스 안녕"); mouth.end(); ear.hear("쿵짝쿵짝"); assertEquals("그건 아직 잘 모르겠습니다.", v.ui.reply); mouth.end()
        val n = mouth.said.size; ear.hear("쿵짝쿵짝"); assertEquals(n, mouth.said.size)
    }

    @Test fun `이지스가 준 알람도 시계 앱이 받은 뒤에 말한다`() {
        val v = withClock { TalkReply("네, 맞추겠습니다.", alarm = PhoneAlarm(6, 30)) }
        ear.hear("이지스 여섯 시 반쯤엔 일어나고 싶네"); assertEquals(PhoneAlarm(6, 30), clock.set.single()); assertEquals("네, 내일 오전 6시 30분 알람을 맞췄습니다.", v.ui.reply)
    }

    @Test fun `목소리는 폰에 있는 한국어가 먼저다`() {
        val a = MouthVoice("net", "ko", true, false, 500); val b = MouthVoice("local", "ko", false, false, 300); val c = MouthVoice("gone", "ko", false, true, 500); val d = MouthVoice("en", "en", false, false, 500)
        assertEquals(b, pickVoice(listOf(a, b, c, d))); assertEquals(a, pickVoice(listOf(a, c, d))); assertNull(pickVoice(listOf(c, d)))
    }

    @Test fun `인식이 거듭 안 되면 다른 길을 보이고 되면 지운다`() {
        b.turnOn(); repeat(3) { ear.out.failed(ear.turn, VoiceListen.Fail.TROUBLE) }; assertTrue(ui.earTrouble)
        ear.hear("안녕하세요"); assertFalse(ui.earTrouble)
        ear.out.failed(ear.turn, VoiceListen.Fail.NO_PERMISSION); assertFalse(ui.on); assertTrue(ui.needMic)
    }

    @Test fun `인식기는 되던 것을 쓰고 안 되면 바로 다음 것으로 바꾼다`() {
        run { val q = EarPicker(listOf(EarKind.ON_DEVICE, EarKind.DEFAULT)); q.next(); assertEquals(EarKind.DEFAULT, q.current); q.next(); assertEquals(EarKind.ON_DEVICE, q.current) }
        val p = EarPicker(EarKind.entries)
        assertEquals(EarKind.ON_DEVICE, p.current); assertTrue(p.failed(never = true)); assertEquals(EarKind.DEFAULT, p.current) // 한국어 모름 → 다시는 안 고른다
        assertTrue(p.failed(false)); assertEquals(EarKind.GOOGLE, p.current); p.ok(); assertEquals(EarKind.GOOGLE, p.current)
        assertTrue(p.failed(false)); assertEquals(EarKind.DEFAULT, p.current); assertFalse(p.failed(false), "한 바퀴 다 안 됐다")
        val one = EarPicker(listOf(EarKind.DEFAULT)); assertFalse(one.failed(true)); assertEquals(EarKind.DEFAULT, one.current)
        assertNull(EarPicker(emptyList()).current); assertFalse(EarPicker(emptyList()).failed(false))
    }

    @Test fun `오류 번호를 바르게 읽는다`() {
        for (c in listOf(6, 7)) assertEquals(VoiceListen.Fail.SILENCE, earFail(c, true))
        assertEquals(VoiceListen.Fail.NO_PERMISSION, earFail(9, false)); assertEquals(VoiceListen.Fail.TROUBLE, earFail(9, true))
        for (c in listOf(1, 2, 3, 4, 5, 8, 10, 11, 12, 13)) assertEquals(VoiceListen.Fail.TROUBLE, earFail(c, true))
        assertTrue(earNever(12) && earNever(13) && !earNever(5))
    }

    // ── 폰 안의 AI ──

    private val aiAnswers = ArrayDeque<String>(); private var aiAsked = 0; private var aiEnd: ((String?) -> Unit)? = null; private var aiSlow = false
    private var aiPart: (String) -> Unit = {}
    private fun withAi(): VoiceBrain {
        val ai = object : app.linkbridge.core.PhoneAiEngine {
            override fun ready() = true
            override fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit) { aiAsked++; if (aiSlow) { aiPart = part; aiEnd = end } else end(aiAnswers.removeFirstOrNull()) }
            override fun stop() {}
        }
        val rule = object : app.linkbridge.core.RuleTalk { override fun ask(text: String, now: Long, state: TalkState, done: (app.linkbridge.core.RuleAnswer) -> Unit) = done(app.linkbridge.core.RuleAnswer(TalkReply("규칙의 답."), "words")) }
        return VoiceBrain(ear, pc, { now }, mouth = mouth).also { it.talk = app.linkbridge.core.PhoneAiBrain(rule, ai) { _, _ -> }; it.turnOn() }
    }
    private fun VoiceBrain.ok() = state(State(pc.runs.last().first, 0, St.DONE))
    private fun VoiceBrain.offer() { aiAnswers += "밝기 낮춰 줘"; ear.hear("이지스 글씨가 번져서 못 보겠네 좀"); assertEquals("밝기를 줄일까요?", ui.reply); assertEquals(VoiceBrain.OFFER_TIPS, ui.tips); assertTrue(pc.runs.isEmpty(), "묻기 전에는 하지 않는다"); mouth.end() }

    @Test fun `대답 중에 이름을 부르면 말을 멈추고 듣는다`() {
        val v = withAi(); aiSlow = true
        ear.hear("이지스 나 오늘 상 받았어"); aiPart("정말 잘하셨습니다. 무")
        val n = ear.starts; val stops = mouth.stops
        ear.watching!!.invoke()
        assertTrue(!v.ui.speaking); assertEquals(stops + 1, mouth.stops); assertEquals(n + 1, ear.starts)
        val said = mouth.said.size
        aiEnd!!("정말 잘하셨습니다. 무슨 상입니까?")
        assertEquals(said, mouth.said.size, "멈추라고 한 뒤의 뒷말은 말하지 않는다")
    }

    @Test fun `AI의 첫 문장은 먼저 말하고 둘째 문장을 이어 말한 뒤에 듣는다`() {
        val v = withAi(); aiSlow = true
        ear.hear("이지스 나 오늘 상 받았어"); val n = ear.starts
        aiPart("정말 잘하셨습니다. 무")
        assertEquals("정말 잘하셨습니다.", v.ui.reply); assertEquals("정말 잘하셨습니다.", mouth.said.last())
        mouth.end(); assertTrue(v.ui.speaking); assertEquals(n, ear.starts, "뒷말을 기다리는 동안 듣지 않는다")
        aiEnd!!("정말 잘하셨습니다. 무슨 상입니까?")
        assertEquals("정말 잘하셨습니다. 무슨 상입니까?", v.ui.reply); assertEquals("무슨 상입니까?", mouth.said.last())
        mouth.end(); assertTrue(!v.ui.speaking); assertEquals(n + 1, ear.starts)
    }

    @Test fun `첫 문장 뒤에 AI가 끊기면 거기서 끝내고 다시 듣는다`() {
        val v = withAi(); aiSlow = true
        ear.hear("이지스 나 오늘 상 받았어"); val n = ear.starts
        aiPart("정말 잘하셨습니다. 무"); mouth.end(); aiEnd!!(null)
        assertEquals("정말 잘하셨습니다.", v.ui.reply); assertEquals("정말 잘하셨습니다.", mouth.said.last())
        assertTrue(!v.ui.speaking); assertEquals(n + 1, ear.starts)
    }

    @Test fun `AI가 한 답과 정해 둔 답을 가려 표시한다`() {
        val v = withAi()
        aiAnswers += "정말 잘하셨습니다."; ear.hear("이지스 나 오늘 상 받았어"); assertEquals("정말 잘하셨습니다.", v.ui.reply); assertEquals(v.ui.reply, v.ui.aiSaid); mouth.end()
        ear.hear("이지스 나 오늘 상 받았어"); assertEquals("규칙의 답.", v.ui.reply); assertEquals("", v.ui.aiSaid)
    }

    @Test fun `이름을 불러 시킨 가볍고 분명한 짐작은 묻지 않고 한다`() {
        val v = withAi(); aiAnswers += "밝기 낮춰 줘"; ear.hear("이지스 글씨가 번지는데 어떻게 좀 해 줘")
        assertEquals(VoiceOp.BRIGHT, pc.runs.single().second.single().op); assertTrue(v.ui.tips.isEmpty())
    }

    @Test fun `AI가 짐작한 일은 묻고 응일 때만 한다`() {
        val v = withAi(); v.offer(); ear.hear("응"); assertEquals(VoiceOp.BRIGHT, pc.runs.single().second.single().op); assertTrue(v.ui.tips.isEmpty()); assertEquals("네.", v.ui.reply)
        mouth.end(); v.ok(); ear.hear("응"); assertEquals(1, pc.runs.size, "한 번만 한다")
    }

    @Test fun `아니라고 하거나 다른 말을 하거나 시간이 지나면 하지 않는다`() {
        val v = withAi(); v.offer(); ear.hear("아니"); assertEquals(VoiceBrain.NOT_DONE, v.ui.reply); mouth.end(); ear.hear("응"); assertTrue(pc.runs.isEmpty())
        v.offer(); ear.hear("소리 줄여"); assertEquals(VoiceOp.VOL, pc.runs.single().second.single().op); mouth.end(); v.ok(); ear.hear("응"); assertEquals(1, pc.runs.size); pc.runs.clear()
        v.offer(); now += VoiceBrain.OFFER_MS + 1; ear.hear("응"); assertTrue(pc.runs.isEmpty())
        v.offer(); now += VoiceBrain.OFFER_MS + 1; v.tick(); assertTrue(v.ui.tips.isEmpty()); assertEquals("", v.ui.reply); assertEquals(VoiceBrain.OFFER_OVER, v.ui.note); ear.hear("응"); assertTrue(pc.runs.isEmpty())
        v.offer(); v.turnOff(); v.turnOn(); ear.hear("응"); assertTrue(pc.runs.isEmpty(), "끄면 지운다")
        v.offer(); v.said(listOf("아니")); assertTrue(pc.runs.isEmpty()); mouth.end(); v.offer(); v.said(listOf("응")); assertEquals(1, pc.runs.size, "눌러도 된다")
    }

    @Test fun `아는 말과 이름 없는 이야기에는 AI를 부르지 않고 늦은 답은 버린다`() {
        val v = withAi(); ear.hear("소리 줄여"); mouth.end(); v.ok(); ear.hear("어제 유튜브 보다가 늦게 잤어"); assertEquals(0, aiAsked)
        aiAnswers += "무리하신 것 같네요."; ear.hear("이지스 오늘 너무 힘들었어"); assertEquals("무리하신 것 같네요.", v.ui.reply); mouth.end()
        // 이어 한 말에도 세 번까지는 AI가 답하고, 그 뒤에는 규칙이 답하고 창을 닫는다.
        repeat(VoiceBrain.FREE) { aiAnswers += "그러셨군요."; ear.hear("맞아 좀 그랬어"); assertEquals("그러셨군요.", v.ui.reply); mouth.end() }
        ear.hear("맞아 좀 그랬어"); assertEquals(1 + VoiceBrain.FREE, aiAsked); assertEquals("규칙의 답.", v.ui.reply); mouth.end(); ear.hear("혼잣말이야"); assertEquals("규칙의 답.", v.ui.reply); assertEquals(1 + VoiceBrain.FREE, aiAsked)
        aiSlow = true; ear.hear("이지스 오늘 너무 힘들었어"); now += 1_200; v.tick(); assertEquals(VoiceBrain.THINKING, v.ui.note)
        ear.hear("소리 줄여"); val n = mouth.said.size; aiEnd!!("늦은 답입니다."); assertEquals(n, mouth.said.size); assertTrue("늦은" !in v.ui.reply)
        mouth.end(); v.ok(); ear.hear("이지스 글씨가 번져서 못 보겠네 좀"); ear.hear("소리 줄여"); aiEnd!!("밝기 낮춰 줘"); assertTrue(v.ui.tips.isEmpty())
    }

    private var disk = ""
    private fun book() = app.linkbridge.core.VoiceTaught.Book({ disk }, { disk = it })

    @Test fun `고쳐 주면 다음부터 그렇게 듣고 지우면 잊는다`() {
        b.taught = book(); b.turnOn()
        ear.hear("뽀로롱 뿅"); val before = pc.runs.size
        ear.hear("아니야 내 말은 아래로 내려")
        assertEquals(VoiceOp.SCROLL, pc.runs.last().second.single().op); assertEquals(before + 1, pc.runs.size)
        assertEquals("뽀로롱 뿅", ui.mine.taught.single().said); assertTrue("다음부터" in ui.note, ui.note)
        reply(0, St.DONE); ear.hear("뽀로롱 뿅"); assertEquals(before + 2, pc.runs.size); assertEquals(VoiceOp.SCROLL, pc.runs.last().second.single().op)
        b.turnOff(); assertEquals(1, ui.mine.taught.size, "꺼도 목록은 남는다")
        b.turnOn(); b.forget("뽀로롱 뿅"); assertTrue(ui.mine.taught.isEmpty())
        val n = pc.runs.size; ear.hear("뽀로롱 뿅"); assertEquals(n, pc.runs.size)
    }

    @Test fun `지우기·끄기는 배운 말이어도 물어보고 한다`() {
        b.taught = book(); b.turnOn()
        ear.hear("잘 자 컴퓨터야"); val n = pc.runs.size
        ear.hear("아니 내 말은 노트북 꺼"); assertEquals(n, pc.runs.size, "바로 끄지 않는다"); assertEquals(VoiceBrain.OFFER_TIPS, ui.tips)
        ear.hear("아니"); assertEquals(n, pc.runs.size)
        ear.hear("잘 자 컴퓨터야"); assertEquals(n, pc.runs.size); assertEquals(VoiceBrain.OFFER_TIPS, ui.tips)
        ear.hear("응"); assertEquals(VoiceOp.SHUTDOWN, pc.runs.last().second.single().op)
    }

    @Test fun `고칠 앞말이 없거나 멈추는 말·입력 글은 배우지 않는다`() {
        b.taught = book(); b.turnOn()
        ear.hear("아니야 내 말은 아래로 내려"); assertEquals(1, pc.runs.size); assertTrue(ui.mine.taught.isEmpty())
        reply(0, St.DONE); ear.hear("취소"); ear.hear("아니야 내 말은 아래로 내려"); assertTrue(ui.mine.taught.isEmpty())
        ear.hear("어쩌구 저쩌구"); ear.hear("아니야 내 말은 안녕이라고 써 줘"); assertTrue(ui.mine.taught.isEmpty())
        ear.hear("아니야 내 말은 뿌뿌뿌"); assertTrue("못 알아들었어요" in ui.reply, ui.reply)
    }

    @Test fun `따라 하기 연습은 된 것만 넘어가고 건너뛰고 그만둔다`() {
        b.turnOn(); b.practice(PracticeTap.START); assertEquals(0, ui.mine.practice)
        ear.hear("설정 눌러"); reply(0, St.FAIL, "못 찾았어요."); assertEquals(0, ui.mine.practice); assertTrue("건너뛰기" in ui.mine.practiceNote)
        ear.hear("설정 눌러"); reply(0, St.FAIL, "여러 개예요.", listOf("설정", "설정 2")); ear.hear("첫 번째"); reply(0, St.DONE); assertEquals(1, ui.mine.practice)
        ear.hear("유튜브 열어"); reply(0, St.DONE); assertEquals(1, ui.mine.practice, "다른 말로는 안 넘어간다")
        ear.hear("아래로 내려"); reply(0, St.DONE); assertEquals(2, ui.mine.practice)
        b.practice(PracticeTap.SKIP); assertEquals(3, ui.mine.practice)
        b.practice(PracticeTap.STOP); assertNull(ui.mine.practice)
    }

    @Test fun `못 알아들으면 닮은 말을 권하고 하지는 않는다`() {
        b.turnOn(); ear.hear("화면 학대")
        assertTrue(pc.runs.isEmpty(), "${pc.runs}"); assertTrue("화면 확대" in ui.tips, "${ui.tips}"); assertTrue(ui.tips.size <= 2, "${ui.tips}")
        b.said(listOf("화면 확대")); assertEquals(1, pc.runs.size)
    }

    @Test fun `오늘 뭐 했지는 시킨 일만 보이고 지운다`() {
        var d = ""
        b.today = app.linkbridge.core.VoiceToday.Book({ d }, { d = it }, { java.time.LocalDateTime.of(2026, 12, 30, 9, 0) })
        b.turnOn(); ear.hear("소리 줄여"); reply(0, St.DONE); ear.hear("안녕이라고 써 줘"); reply(0, St.DONE)
        val n = pc.runs.size; ear.hear("오늘 뭐 했지"); assertEquals(n, pc.runs.size)
        assertEquals(1, ui.mine.today?.size, "${ui.mine.today}"); assertTrue("1개" in ui.reply)
        b.clearToday(); assertEquals(emptyList<String>(), ui.mine.today); b.closeToday(); assertNull(ui.mine.today)
    }

    @Test fun `받아 써 하면 메모장에 말하는 대로 적고 그만에 끝난다`() {
        val open = VoiceStep(VoiceOp.OPEN, "메모장")
        b.turnOn(); ear.hear("이지스 받아 써")
        assertTrue(ui.dictating); assertEquals(listOf(open, VoiceStep(VoiceOp.HOTKEY, "ctrl+n")), pc.runs.last().second)
        ear.hear("오늘 배운 것"); ear.hear("노트북 꺼") // 메모장을 여는 중: 모아 둔다
        assertEquals(1, pc.runs.size)
        reply(0, St.DONE)
        assertEquals(listOf(open, VoiceStep(VoiceOp.TYPE, "오늘 배운 것 노트북 꺼 ")), pc.runs.last().second)
        reply(1, St.DONE); ear.hear("줄 바꿔")
        assertEquals(listOf(open, VoiceStep(VoiceOp.KEY, "enter")), pc.runs.last().second)
        reply(1, St.DONE); ear.hear("이지스 그만")
        assertFalse(ui.dictating); assertEquals(3, pc.runs.size); assertEquals(0, pc.cancels)
        ear.hear("소리 줄여"); assertEquals(VoiceOp.VOL, pc.runs.last().second.single().op)
    }

    @Test fun `받아 쓰는 중에 화면의 말을 누르면 적지 않고 끝낸 뒤 그 일을 한다`() {
        b.turnOn(); ear.hear("받아 써"); reply(0, St.DONE)
        b.said(listOf("소리 줄여"))
        assertFalse(ui.dictating); assertEquals(VoiceOp.VOL, pc.runs.last().second.single().op)
    }

    @Test fun `받아 적기가 안 되면 끝내고 알린다`() {
        b.turnOn(); ear.hear("받아쓰기 시작"); reply(0, St.FAIL, "메모장을 못 열었어요.")
        assertFalse(ui.dictating); assertEquals(VoiceBrain.DICTATE_FAIL, ui.reply)
        ear.hear("받아 써"); b.turnOff(); assertFalse(ui.dictating)
    }

    @Test fun `아까 그거 다시는 방금 보던 탭이나 창으로 간다`() {
        fun w(title: String, exe: String) = VoiceWindow(title, exe, false)
        pc.open = listOf(w("광합성 - YouTube - Chrome", "chrome.exe"), w("숙제 - 메모장", "notepad.exe"))
        b.turnOn() // 첫 목록: 유튜브가 앞
        ear.hear("아까 그거 다시")
        assertEquals(VoiceStep(VoiceOp.WIN_GO, "숙제 - 메모장"), pc.runs.last().second.single()) // 본 적이 하나뿐이면 둘째 창
        reply(0, St.DONE)
        pc.open = listOf(w("네이버 사전 - Chrome", "chrome.exe"), w("숙제 - 메모장", "notepad.exe"))
        ear.hear("이지스 아까 보던 거 다시 보여 줘")
        assertEquals(VoiceStep(VoiceOp.TAB_GO, "광합성 - YouTube"), pc.runs.last().second.single())
        reply(0, St.DONE)
        pc.open = null; ear.hear("방금 보던 창으로")
        assertEquals(VoiceBrain.NO_WINDOWS, ui.reply); assertEquals(2, pc.runs.size)
    }

    @Test fun `끄기·다시 시작·예약 끄기는 묻고 응일 때만 하며 닫기와 취소는 바로 한다`() {
        b.turnOn()
        for ((say, op, ask) in listOf(
            Triple("노트북 꺼", VoiceOp.SHUTDOWN, "노트북을 끌까요?"),
            Triple("컴퓨터 다시 시작해", VoiceOp.RESTART, "다시 시작할까요?"),
            Triple("30분 뒤에 컴퓨터 꺼 줘", VoiceOp.TIMER, "30분 뒤에 노트북을 끌까요?"),
        )) {
            var n = pc.runs.size
            ear.hear(say); assertEquals(n, pc.runs.size, say); assertTrue(ask in ui.reply, ui.reply)
            ear.hear("아니"); assertEquals(n, pc.runs.size, say)
            ear.hear(say); ear.hear("응"); assertEquals(op, pc.runs.last().second.single().op, say); reply(0, St.DONE)
            n = pc.runs.size
            b.said(listOf(say), spoken = true); assertEquals(n, pc.runs.size, say)
            ear.hear("취소"); assertEquals(n, pc.runs.size, say)
            ear.hear("응"); assertEquals(n, pc.runs.size, "취소한 뒤의 응")
        }
        assertEquals(3, pc.cancels)
        for ((say, op) in listOf("창 닫아" to VoiceOp.WIN_CLOSE, "탭 닫아" to VoiceOp.TAB_CLOSE)) {
            ear.hear(say); assertEquals(op, pc.runs.last().second.single().op, say); reply(0, St.DONE)
        }
    }

    @Test fun `말씀하신 다른 꼴로도 공부·아까 그 창·작은 화면을 알아듣는다`() {
        b.study = app.linkbridge.core.VoiceRoutine.Book({ "메모장 열어" }, {})
        b.turnOn()
        for (s in listOf("공부해", "공부 해 줘", "공부 모드 켜")) { ear.hear(s); assertEquals(VoiceOp.OPEN, pc.runs.last().second.single().op, s); assertEquals("메모장", pc.runs.last().second.single().s, s); reply(0, St.DONE) }
        for (s in listOf("작은 화면 최소화해", "작은 화면 내려 줘", "작은 창 최소화")) { ear.hear(s); assertEquals(VoiceStep(VoiceOp.WIN_MIN, "작은"), pc.runs.last().second.single(), s); reply(0, St.DONE) }
        for (s in listOf("아까 그 창", "아까 보던 영상 다시 틀어 줘")) { ear.hear(s); assertTrue(pc.runs.last().second.single().op in setOf(VoiceOp.WIN_GO, VoiceOp.TAB_GO), s); reply(0, St.DONE) }
    }

    @Test fun `이지스를 부르지 않은 말은 노트북에 그렇게 알린다`() {
        b.turnOn(); ear.hear("탭 닫아"); reply(0, St.DONE); ear.hear("이지스 탭 닫아"); reply(0, St.DONE)
        b.said(listOf("탭 닫아")); reply(0, St.DONE) // 화면을 눌렀다
        assertEquals(listOf(false, true, true), pc.named)
    }

    @Test fun `공부 한마디로 담은 일을 차례로 한다`() {
        var stored = ""
        b.study = app.linkbridge.core.VoiceRoutine.Book({ stored }, { stored = it })
        b.turnOn(); ear.hear("공부"); assertEquals(VoiceBrain.NO_STUDY, ui.reply); assertTrue(pc.runs.isEmpty())
        b.addStudy("노트북 꺼"); assertEquals(app.linkbridge.core.VoiceRoutine.CANNOT, ui.mine.studyNote)
        b.addStudy("메모장 열어"); b.addStudy("소리 줄여"); assertEquals(listOf("메모장 열어", "소리 줄여"), ui.mine.study); assertEquals("", ui.mine.studyNote)
        ear.hear("이지스 공부 시작")
        assertEquals(listOf(VoiceOp.OPEN, VoiceOp.VOL), pc.runs.single().second.map { it.op })
    }
}

class VoiceLookFlowTest {
    private class Ear : VoiceEar {
        var turn = 0; lateinit var out: VoiceEar.Out
        override fun listen(turn: Int, delayMs: Long, out: VoiceEar.Out) { this.turn = turn; this.out = out }
        override fun stop() {}
        fun hear(t: String) = out.result(turn, listOf(t))
    }
    private class Laptop : VoiceLaptop {
        var eyes = true; val runs = ArrayList<Pair<String, List<VoiceStep>>>()
        override fun seesIcons() = eyes
        override fun problem(): VoiceProblem? = null
        override fun probe(id: String) {}
        override fun run(id: String, steps: List<VoiceStep>, unnamed: Boolean, failed: () -> Unit) { runs += id to steps }
        override fun cancel(id: String) {}
        override fun windows(cb: (List<VoiceWindow>?) -> Unit) = cb(null)
    }
    private class Sight : VoiceSight {
        var on = true; var names = "1: Heart icon\n2: Trash can"; var one = "Heart icon"; var held: (() -> Unit)? = null; var hold = false
        override fun ready() = on
        override fun list(pic: VoiceLook.Pic, end: (String?) -> Unit) { if (hold) held = { end(names) } else end(names) }
        override fun again(pic: VoiceLook.Pic, no: Int, end: (String?) -> Unit) = end(one)
        override fun stop() {}
    }
    private val ear = Ear(); private val pc = Laptop(); private val eye = Sight(); private var now = 1_000L
    private val b = VoiceBrain(ear, pc, { now }).also { it.sight = eye; it.turnOn() }
    private fun reply(st: VoiceMessages.St, msg: String? = null) = b.state(VoiceMessages.State(pc.runs.last().first, 0, st, msg))
    private fun pic(heavy: Set<Int> = emptySet()) = b.pic(VoiceLook.Pic(pc.runs.last().first, listOf(20 to 10, 80 to 10), heavy, 5, 64, ByteArray(0)))
    private fun ops() = pc.runs.map { it.second.single() }
    private fun notFound() { reply(VoiceMessages.St.FAIL, "그 글자의 버튼이나 링크를 찾지 못했어요.") }

    @Test fun `이름으로 못 찾은 모양은 그림을 보고 번호를 누른다`() {
        ear.hear("하트 모양 눌러 줘"); notFound()
        assertEquals(VoiceOp.LOOK, ops().last().op)
        reply(VoiceMessages.St.DONE); pic()
        assertEquals(VoiceStep(VoiceOp.MARK, n = 1), ops().last())
    }

    @Test fun `규칙이 모르는 모양 말은 바로 그림을 본다`() {
        eye.names = "1: Menu icon\n2: Star"; eye.one = "Hamburger menu"
        ear.hear("줄 세 개 눌러 줘")
        assertEquals(VoiceOp.LOOK, ops().single().op)
        reply(VoiceMessages.St.DONE); pic()
        assertEquals(VoiceStep(VoiceOp.MARK, n = 1), ops().last())
    }

    @Test fun `지우기로 보이거나 확실하지 않으면 누르지 않고 묻는다`() {
        ear.hear("휴지통 눌러"); notFound(); reply(VoiceMessages.St.DONE); eye.one = "Trash can"; pic()
        assertEquals(VoiceOp.LOOK, ops().last().op)
        assertEquals(VoiceLook.weighty(2), b.ui.reply)
        for ((names, one, heavy) in listOf(Triple("1: Heart\n2: Heart", "Heart", emptySet<Int>()), Triple("1: Star\n2: Sun", "Star", emptySet()), Triple("1: Heart\n2: Sun", "Thumbs up", emptySet()), Triple("1: Heart\n2: Sun", "Heart", setOf(1)))) {
            eye.names = names; eye.one = one
            ear.hear("하트 눌러"); notFound(); reply(VoiceMessages.St.DONE); pic(heavy)
            assertEquals(VoiceOp.LOOK, ops().last().op)
        }
    }

    @Test fun `그 사이에 다른 것을 시키면 늦은 답으로 누르지 않는다`() {
        eye.hold = true
        ear.hear("하트 눌러"); notFound(); reply(VoiceMessages.St.DONE); pic()
        ear.hear("새 탭 열어 줘")
        eye.held!!()
        assertEquals(VoiceOp.TAB_NEW, ops().last().op)
    }

    @Test fun `AI나 노트북이 그림을 못 보면 전과 같다`() {
        for (off in listOf({ eye.on = false }, { eye.on = true; pc.eyes = false })) {
            off()
            ear.hear("하트 모양 눌러 줘"); notFound()
            assertEquals(VoiceOp.CLICK, ops().last().op)
        }
    }

    @Test fun `모양이 아닌 이름은 그림을 보지 않는다`() {
        ear.hear("로그인 눌러 줘"); notFound()
        assertEquals(VoiceOp.CLICK, ops().single().op)
    }

}
