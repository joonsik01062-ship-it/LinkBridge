package app.linkbridge.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 폰 안의 AI: 다듬기, 제안, 고르는 순서, 받기, 죽음 표시. 실제 AI는 여기서 돌리지 않는다. */
class PhoneAiTest {
    // ── 다듬기 ──

    @Test fun `부르는 말과 느낌표와 이모지와 목록을 빼고 두 문장까지만 말한다`() {
        assertEquals("안녕하세요. 무엇을 도와드릴까요?", PhoneAiText.tidy("안녕하세요! 😊 무엇을 도와드릴까요?"))
        assertEquals("오늘은 쉬세요.", PhoneAiText.tidy("주인님, 오늘은 쉬세요!!"))
        assertEquals("물을 드세요. 일찍 주무세요.", PhoneAiText.tidy("- **물을 드세요**\n- 일찍 주무세요\n- 약을 드세요"))
        assertEquals("첫 문장입니다. 둘째 문장입니다.", PhoneAiText.tidy("첫 문장입니다. 둘째 문장입니다. 셋째 문장입니다."))
        assertEquals("원주율은 3.14쯤입니다.", PhoneAiText.tidy("원주율은 3.14쯤입니다."))
        assertEquals("온전한 문장입니다.", PhoneAiText.tidy("온전한 문장입니다. 그리고 잘린"))
        for (x in listOf("", "  \n", "😊", "!!!", "I am fine.", "<end_of_turn>")) assertNull(PhoneAiText.tidy(x), x)
        assertTrue(PhoneAiText.enough("하나입니다. 둘입니다. 셋")); assertFalse(PhoneAiText.enough("하나입니다. 둘입니다")); assertFalse(PhoneAiText.enough("1. 3.5입니다. 그"))
    }

    @Test fun `하지 않은 일을 했다거나 하겠다는 답을 가려낸다`() {
        for (x in listOf("알람을 7시로 맞췄습니다.", "네, 밝기를 낮추겠습니다.", "유튜브를 열어 드리겠습니다.", "노트북을 껐습니다.", "소리를 줄였어요.", "검색해 드릴게요.", "알겠습니다. 알람을 설정했습니다.", "화면을 켰습니다.", "전화하겠습니다.")) assertTrue(PhoneAiText.claims(x), x)
        for (x in listOf("오늘은 일찍 쉬시는 편이 좋겠습니다.", "알람을 맞춰 두시면 도움이 되겠습니다.", "저는 알람을 맞출 수 없습니다.", "시험을 보셨군요. 고생하셨습니다.", "많이 속상하셨겠습니다.", "창문을 열고 바람을 쐬어 보세요.", "제가 할 수 없는 일입니다.", "알람을 맞출까요?", "짧게 말씀드리겠습니다.", "저는 이지스이고 Gemma 모델을 씁니다.", "편하게 시작하시면 됩니다.")) assertFalse(PhoneAiText.claims(x), x)
    }

    // ── 제안 ──

    private val ctx = VoiceContext()
    private fun q(raw: String) = (PhoneAiOrder.plan(raw, "들은 말", ctx) as? PhoneAiOrder.Offer)?.question

    @Test fun `AI가 옮긴 말은 우리 명령일 때만 묻는다`() {
        assertEquals("밝기를 줄일까요?", q("밝기 낮춰 줘")); assertEquals("뒤로 갈까요?", q("뒤로 가기")); assertEquals("새 탭을 열까요?", q("새 탭 열어 줘"))
        val many = assertNotNull(q("유튜브에서 고양이 검색해 줘\n첫 번째 거 눌러 줘\n전체 화면")); assertTrue("고양이" in many && many.endsWith("이렇게 할까요?"), many)
        val type = assertNotNull(q("오늘은 여기까지라고 써 줘")); assertTrue("오늘은 여기까지" in type, "무엇을 쓸지 숨기지 않는다: $type")
        assertEquals(PhoneAiOrder.Not.TALK, PhoneAiOrder.plan("안함", "가", ctx)); assertEquals(PhoneAiOrder.Not.CANNOT, PhoneAiOrder.plan("못함.", "가", ctx))
        for (x in listOf("", "되묻기", "네, 밝기를 낮춰 드렸어요", "날씨가 좋네요", "○○ 열어 줘", "밝기 낮춰 줘\n아무 말이나", "뒤로 가기\n뒤로 가기\n뒤로 가기\n뒤로 가기\n뒤로 가기")) assertEquals(PhoneAiOrder.Not.UNCLEAR, PhoneAiOrder.plan(x, "가", ctx), x)
    }

    @Test fun `되돌리기 어려운 일은 묻지도 않는다`() {
        for (x in listOf("노트북 꺼 줘", "노트북 다시 시작해 줘", "노트북 절전 모드", "화면 잠가 줘", "창 닫아 줘", "크롬 닫아 줘", "탭 모두 닫아 줘", "창 모두 닫아 줘", "삼십 분 뒤에 노트북 꺼 줘", "새 탭 열어 줘\n노트북 꺼 줘")) assertTrue(PhoneAiOrder.plan(x, "가", ctx) in listOf(PhoneAiOrder.Not.HEAVY, PhoneAiOrder.Not.UNCLEAR), x)
        assertEquals(PhoneAiOrder.Not.HEAVY, PhoneAiOrder.plan("노트북 꺼 줘", "가", ctx)); assertEquals(PhoneAiOrder.Not.HEAVY, PhoneAiOrder.plan("위험", "가", ctx))
        for (op in listOf(VoiceOp.SHUTDOWN, VoiceOp.RESTART, VoiceOp.SLEEP, VoiceOp.LOCK, VoiceOp.WIN_CLOSE, VoiceOp.WIN_CLOSE_ALL, VoiceOp.TAB_CLOSE_ALL)) assertTrue(PhoneAiOrder.never(VoiceStep(op)), op.name)
    }

    @Test fun `응과 아니를 가린다`() {
        for (x in listOf("응", "어", "네", "그래", "해 줘", "응 해 줘", "좋아", "이지스 응", "네.", "응응")) assertEquals(true, PhoneAiOrder.answer(x), x)
        for (x in listOf("아니", "아니 됐어", "하지 마", "취소", "이지스 아니야")) assertEquals(false, PhoneAiOrder.answer(x), x)
        for (x in listOf("어제 뭐 했더라", "네이버 열어", "응급실 어디야", "아니 소리 줄여", "해가 졌네", "응 아니", "")) assertNull(PhoneAiOrder.answer(x), x)
    }

    // ── 고르는 순서 ──

    private class Ai : PhoneAiEngine {
        var on = true; val asked = ArrayList<Pair<String, List<String>>>(); val answers = ArrayDeque<String?>(); var hang = false; var stops = 0; val counts = ArrayList<Boolean>()
        var cpu = false
        override fun slow() = cpu
        override fun count(ok: Boolean) { counts += ok }
        var part: (String) -> Unit = {}; var end: (String?) -> Unit = {}
        override fun ready() = on
        override fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit) { asked += system to turns; this.part = part; this.end = end; if (!hang) end(answers.removeFirstOrNull()) }
        override fun stop() { stops++ }
    }
    private val ai = Ai()
    private val timers = ArrayList<() -> Unit>()
    private var rule = RuleAnswer(TalkReply("규칙의 답."), "words", "", 0.6)
    private val brain = PhoneAiBrain(object : RuleTalk { override fun ask(text: String, now: Long, state: TalkState, done: (RuleAnswer) -> Unit) = done(rule) }, ai) { _, f -> timers += f }
    private fun pass(ms: Long) = repeat((ms / 500).toInt()) { val l = timers.toList(); timers.clear(); l.forEach { it() } }
    private var got: PhoneAiBrain.Answer? = null
    private fun say(t: String, order: Boolean = false, called: Boolean = true, now: Long = 1_000) { got = null; brain.answer(t, now, TalkState(true), if (order) ctx else null, called) { got = it } }
    private val text get() = (got as? PhoneAiBrain.Answer.Say)?.reply?.text

    @Test fun `첫 문장이 나오면 먼저 알리고 뒤가 틀어지면 첫 문장만 남긴다`() {
        ai.hang = true
        val heads = ArrayList<String>()
        fun ask() { got = null; heads.clear(); brain.answer("나 힘들어", 1_000, TalkState(true), null, true, { heads += it }) { got = it } }
        ask(); ai.part("무리하신 것"); assertTrue(heads.isEmpty()); ai.part("무리하신 것 같네요. 오"); ai.part("무리하신 것 같네요. 오늘은 ")
        assertEquals(listOf("무리하신 것 같네요."), heads); ai.end("무리하신 것 같네요. 오늘은 일찍 주무세요."); assertEquals("무리하신 것 같네요. 오늘은 일찍 주무세요.", text)
        for (bad in listOf(null, "무리하신 것 같네요. 알람을 맞췄습니다.")) { ask(); ai.part("무리하신 것 같네요. "); ai.end(bad); assertEquals("무리하신 것 같네요.", text) }
        ask(); ai.part("네, 알람을 맞췄습니다. "); assertTrue(heads.isEmpty())
    }

    @Test fun `규칙이 분명히 알면 AI를 부르지 않는다`() {
        for (r in listOf(RuleAnswer(TalkReply("가."), "safety"), RuleAnswer(TalkReply("가."), "alarm"), RuleAnswer(TalkReply("바로 119에 전화하세요."), "words", "", 0.5), RuleAnswer(TalkReply("가."), "core", "시각", 1.0), RuleAnswer(TalkReply("가."), "know", "", 0.95), RuleAnswer(TalkReply("가."), "cant", "날씨", 0.9), RuleAnswer(TalkReply("가."), "rule", "인사", 1.0))) {
            rule = r; say("오늘 물음"); assertEquals(r.reply!!.text, text); assertTrue(ai.asked.isEmpty(), r.matched)
        }
        rule = RuleAnswer(TalkReply("바로 119에 전화하세요."), "words"); say("불이 났어 어떡해 좀", order = true); assertTrue(ai.asked.isEmpty())
    }

    @Test fun `모르면 AI가 답하고 안 되면 규칙이 답한다`() {
        ai.answers += "무리하신 것 같네요!"; say("나 힘들어"); assertEquals("무리하신 것 같네요.", text); assertEquals(PhoneAiText.TALK, ai.asked.last().first)
        for (bad in listOf(null, "", "OK")) { ai.answers += bad; say("나 힘들어"); assertEquals("규칙의 답.", text) }
        ai.answers += "네, 알람을 맞췄습니다."; say("나 힘들어"); assertEquals("규칙의 답.", text)
        rule = RuleAnswer(null, "none"); ai.answers += "네, 알람을 맞췄습니다."; say("그거"); assertEquals(VoiceReply.CANNOT_DO, text)
        rule = RuleAnswer(TalkReply("규칙의 답."), "words"); val n = ai.asked.size
        say("나 힘들어", called = false); assertEquals("규칙의 답.", text); ai.on = false; say("나 힘들어"); assertEquals("규칙의 답.", text); assertEquals(n, ai.asked.size)
    }

    @Test fun `짧은 말에 딱 맞는 규칙의 답은 AI보다 먼저다`() {
        rule = RuleAnswer(TalkReply("규칙의 답."), "words", "펭귄", 0.85); say("펭귄은 새야?"); assertEquals("규칙의 답.", text); assertTrue(ai.asked.isEmpty())
        ai.answers += "멋지네요."; say("내 그림이 복도 게시판에 걸렸어"); assertEquals("멋지네요.", text)
        rule = RuleAnswer(TalkReply("규칙의 답."), "words", "이지스 만든 이", 0.85); say("누가 만들었어"); assertEquals(PhoneAiBrain.MADE_BY, text); ai.on = false; say("누가 만들었어"); assertEquals("규칙의 답.", text); ai.on = true
        // 시킨 말일 수 있으면 짐작이 먼저다.
        rule = RuleAnswer(TalkReply("규칙의 답."), "words", "", 0.85); ai.answers += "안함"; say("이것 좀 봐 줘", order = true); assertEquals("규칙의 답.", text)
        ai.answers += "못함"; say("이것 좀 봐 줘", order = true); assertEquals(VoiceReply.CANNOT, text)
    }

    @Test fun `규칙이 딴 이야기를 하면 AI가 답하고 위급한 말은 그대로다`() {
        fun by(r: RuleAnswer, q: String): Boolean { rule = r; ai.asked.clear(); ai.answers.clear(); ai.answers += "그렇습니다."; say(q); return ai.asked.isNotEmpty() }
        assertTrue(by(RuleAnswer(TalkReply("탁자 아래로 들어가세요. 멈추면 나가세요."), "everyday", "지진", 0.9), "지진은 왜 나"))
        assertTrue(by(RuleAnswer(TalkReply("창에서 떨어져 계시면 안전합니다. 밖이시라면 안으로 들어가세요."), "everyday", "천둥", 0.9), "천둥은 왜 쳐"))
        assertFalse(by(RuleAnswer(TalkReply("탁자 아래로 들어가세요. 멈추면 나가세요."), "everyday", "지진", 0.9), "지진 났어"))
        assertFalse(by(RuleAnswer(TalkReply("바로 나가세요. 119에 전화하세요."), "everyday", "불", 0.9), "왜 불이 나"))
        assertTrue(by(RuleAnswer(TalkReply("날씨는 아직 못 봅니다."), "cant", "날씨", 0.9), "삼각형 각을 다 더하면 몇 도야"))
        assertFalse(by(RuleAnswer(TalkReply("날씨는 아직 못 봅니다."), "cant", "날씨", 0.9), "내일 몇 도야"))
        assertTrue(by(RuleAnswer(TalkReply("오늘은 29일입니다."), "core", "날짜", 0.95), "일주일은 며칠이야"))
        assertFalse(by(RuleAnswer(TalkReply("오늘은 29일입니다."), "core", "날짜", 0.95), "오늘 며칠이야"))
        assertTrue(by(RuleAnswer(TalkReply("경기 결과는 못 봅니다."), "cant", "경기", 0.9), "축구하다가 자책골 넣었어"))
        assertFalse(by(RuleAnswer(TalkReply("경기 결과는 못 봅니다."), "cant", "경기", 0.9), "어제 축구 누가 이겼어"))
    }

    @Test fun `느린 폰에서는 첫 글자를 두 배까지 기다린다`() {
        ai.hang = true; ai.cpu = true
        say("나 힘들어"); pass(5_500); assertEquals(null, got); ai.part("푹 "); ai.end("푹 쉬세요."); assertEquals("푹 쉬세요.", text)
        say("나 힘들어"); pass(6_000); assertEquals("규칙의 답.", text)
        ai.cpu = false; say("나 힘들어"); pass(3_000); assertEquals("규칙의 답.", text)
    }

    @Test fun `모르는 이름과 해와 수는 지어내지 않는다`() {
        rule = RuleAnswer(TalkReply("파이썬은 제가 가진 자료에 없습니다."), "echo", "", 0.5); say("파이썬은 누가 만들었어"); assertEquals(rule.reply!!.text, text); assertTrue(ai.asked.isEmpty())
        ai.answers += "빛이 꺾여서입니다."; say("무지개는 왜 생겨"); assertEquals("빛이 꺾여서입니다.", text)
        ai.answers += "같은 일을 되풀이할 때 씁니다."; say("반복문은 언제 써"); assertEquals("같은 일을 되풀이할 때 씁니다.", text)
        rule = RuleAnswer(TalkReply("네, 말씀하세요."), "rule", "근데", 0.95); ai.answers += "밥을 더 넣어 보세요."; say("근데 너무 짜"); assertEquals("밥을 더 넣어 보세요.", text)
    }

    @Test fun `못 해 주는 일을 해 주겠다는 문장은 뺀다`() {
        assertEquals("힘드셨겠네요.", PhoneAiText.tidy("힘드셨겠네요. 따뜻한 차를 준비해 드릴까요?"))
        assertEquals("고양이가 사용자님을 좋아합니다.", PhoneAiText.tidy("고양이가 당신을 좋아합니다."))
        assertNull(PhoneAiText.tidy("영화를 찾아 드릴까요?")); assertNull(PhoneAiText.tidy("약 9조 1000만 1000만 1000만 1000만"))
        assertEquals("방법을 알려 드릴까요?", PhoneAiText.tidy("방법을 알려 드릴까요?"))
        assertFalse(PhoneAiText.claims("도움이 되도록 노력하겠습니다."))
    }

    @Test fun `남의 이야기는 명령으로 옮겨도 묻지 않는다`() {
        for (x in listOf("글씨가 못생겨서 선생님이 못 읽겠대", "처음으로 내 코드 올려 봤어", "그 유튜버 요즘 영상 안 올리더라", "전체화면으로 하면 렉이 덜 걸려?", "소리 크게 트는 사람 싫어")) assertEquals(PhoneAiOrder.Not.TALK, PhoneAiOrder.plan("전체 화면", x, ctx), x)
        for (x in listOf("옆방에서 시끄럽대", "엄마가 소리 줄이래", "화면 좀 꽉 채워 줘", "형이 준 노래 틀어 줘")) assertTrue(PhoneAiOrder.plan("전체 화면", x, ctx) is PhoneAiOrder.Offer, x)
    }

    @Test fun `늦으면 규칙이 답하고 새 물음이 옛 물음을 그만두게 한다`() {
        ai.hang = true
        say("가"); pass(2_500); assertNull(got); pass(500); assertEquals("규칙의 답.", text)
        say("가"); ai.part("무리"); pass(7_500); assertNull(got); pass(500); assertEquals("규칙의 답.", text)
        say("가"); ai.part("하나입니다. 둘입니다. 셋"); assertEquals("하나입니다. 둘입니다.", text)
        // 두 번 물어도 모두 합쳐 12초다.
        say("그거 좀", order = true); ai.part("안"); pass(10_000); ai.end("안함"); assertEquals(PhoneAiText.TALK, ai.asked.last().first); ai.part("음"); pass(1_500); assertNull(got); pass(500); assertEquals("규칙의 답.", text)
        val s = ai.stops; say("나"); assertTrue(ai.stops > s)
        // 규칙이 되묻기만 하는 말에는 더 기다린다.
        rule = RuleAnswer(TalkReply("되묻는 말."), "echo", "", 0.5); say("가"); pass(500); got = null; pass(5_000); assertNull(got); pass(500); assertEquals("되묻는 말.", text)
        assertEquals(listOf(false, false, true, true, false, false), ai.counts)
    }

    @Test fun `시킨 말은 짐작해 묻고 이야기면 대화한다`() {
        ai.answers += "밝기 낮춰 줘"; say("화면 때문에 눈 아파", order = true); assertEquals("밝기를 줄일까요?", (got as PhoneAiBrain.Answer.Ask).offer.question); assertEquals("화면 때문에 눈 아파", ai.asked.last().second.last())
        ai.answers += "못함"; say("폴더 지워 줘", order = true); assertEquals(VoiceReply.CANNOT, text)
        ai.answers += listOf("안함", "그러셨군요."); say("나 좀 봐 줘", order = true); assertEquals("그러셨군요.", text)
        ai.answers += "노트북 꺼 줘"; say("다 꺼 버려", order = true); assertEquals(PhoneAiOrder.HEAVY, text)
        var o: PhoneAiOrder.Offer? = null; ai.answers += "뒤로 가기"; brain.guess("아까 그 화면", ctx) { o = it }; assertEquals("뒤로 갈까요?", o?.question)
        ai.answers += "안함"; brain.guess("아까 그 화면", ctx) { o = it }; assertNull(o)
    }

    @Test fun `나눈 말은 최근 몇 마디만 메모리에 둔다`() {
        for (i in 1..8) { ai.answers += "답 $i."; say("말 $i") }
        assertEquals((2..7).flatMap { listOf("말 $it", "답 $it.") } + "말 8", ai.asked.last().second)
        rule = RuleAnswer(TalkReply("옛말."), "core", "다시", 1.0); say("다시 말해 줘"); assertEquals("답 8.", text)
        rule = RuleAnswer(TalkReply("규칙의 답."), "words"); ai.answers += "답."; say("새 말", now = 1_000 + PhoneAiBrain.FORGET_MS + 1); assertEquals(listOf("새 말"), ai.asked.last().second)
        brain.close(); ai.answers += "답."; say("또"); assertEquals(listOf("또"), ai.asked.last().second)
    }

    @Test fun `이름을 안 부른 이야기는 짐작하지 않는다`() {
        fun h(t: String) = PhoneAiBrain.order(VoiceRoute.route(listOf(t), ctx))
        for (t in listOf("어제 유튜브 보다가 늦게 잤어", "어제 영화 보고 울었어", "이지스 오늘 너무 힘들었어", "이지스", "소리 줄여 줘")) assertFalse(h(t), t)
        assertFalse(PhoneAiBrain.order(VoiceRoute.Heard(VoiceResult.Unknown("가", emptyList(), "못 해요"), true)), "못 하는 까닭을 이미 안다")
        assertTrue(PhoneAiBrain.order(VoiceRoute.Heard(VoiceResult.Unknown("가", emptyList()), false)))
        assertTrue(PhoneAiBrain.order(VoiceRoute.Heard(VoiceResult.Ignore("가"), true, "글씨가 개미만 해"))); assertFalse(PhoneAiBrain.order(VoiceRoute.Heard(VoiceResult.Ignore("가"), false, "글씨가 개미만 해")))
    }

    @Test fun `규칙 답의 분류를 읽는다`() {
        val r = RuleAnswer.of("""{"text":"가","topic":"시각","confidence":0.95,"matched":"core"}""", TalkReply("가")); assertTrue(r.first); assertEquals(0.95, r.sure)
        assertFalse(RuleAnswer.of("깨진 글", TalkReply("가")).first); assertFalse(RuleAnswer.of("""{"matched":"core","topic":"고르기","confidence":1}""", TalkReply("가")).known(false))
    }

    // ── 받기 ──

    private val dir: File = Files.createTempDirectory("ai").toFile()
    private val body = ByteArray(3_000_000) { (it * 31 + it / 977).toByte() }
    private val hash = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    private val ranges = ArrayList<String?>()
    private var serve: (HttpExchange) -> Unit = ::good
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/a") { x -> x.responseHeaders.add("Location", "/b"); x.sendResponseHeaders(302, -1); x.close() }
        createContext("/b") { x -> ranges += x.requestHeaders.getFirst("Range"); runCatching { serve(x) }; x.close() }
        start()
    }
    @AfterTest fun done() { server.stop(0); dir.deleteRecursively() }
    private fun from(x: HttpExchange) = x.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
    private fun good(x: HttpExchange) = send(x, body)
    private fun send(x: HttpExchange, b: ByteArray, cut: Int = b.size) {
        val f = from(x)
        if (f != null) x.responseHeaders.add("Content-Range", "bytes $f-${b.size - 1}/${b.size}")
        x.sendResponseHeaders(if (f != null) 206 else 200, (b.size - (f ?: 0)).toLong()); x.responseBody.write(b, f ?: 0, minOf(cut, b.size) - (f ?: 0)); x.responseBody.flush()
    }
    private fun file(free: Long = Long.MAX_VALUE / 2, sha: String = hash) = PhoneAiFile(dir, "http://127.0.0.1:${server.address.port}/a", body.size.toLong(), sha, "m", 1_000, { free }) {}
    private val part get() = File(dir, "m.part")

    @Test fun `다 받아 맞을 때만 쓴다`() {
        val f = file(); val seen = ArrayList<Pair<Long, Boolean>>()
        assertNull(f.ready); assertEquals(PhoneAiFile.End.DONE, f.run({ true }) { n, c -> seen += n to c })
        assertTrue(f.ready!!.readBytes().contentEquals(body)); assertFalse(part.exists()); assertEquals(body.size.toLong() to true, seen.last()); assertEquals(listOf<String?>(null), ranges)
        assertEquals(PhoneAiFile.End.DONE, f.run({ true })); assertEquals(1, ranges.size, "다시 받지 않는다")
        f.cache.mkdirs(); f.delete(); assertNull(f.ready); assertEquals(0, f.have); assertFalse(f.cache.exists())
    }

    @Test fun `끊기거나 멈추면 받던 데부터 잇는다`() {
        var n = 0; serve = { x -> if (n++ == 0) send(x, body, 1_000_000) else good(x) }
        assertEquals(PhoneAiFile.End.DONE, file().run({ true })); assertNull(ranges[0]); assertTrue(ranges[1]!!.startsWith("bytes=") && ranges[1] != "bytes=0-"); file().delete(); ranges.clear()
        var left = 4; assertEquals(PhoneAiFile.End.STOPPED, file().run({ left-- > 0 })); val had = part.length(); assertTrue(had in 1 until body.size); assertEquals(had, file().have)
        ranges.clear(); assertEquals(PhoneAiFile.End.DONE, file().run({ true })); assertEquals("bytes=$had-", ranges.single()); assertTrue(file().ready!!.readBytes().contentEquals(body))
    }

    @Test fun `서버가 처음부터 주면 처음부터 쓴다`() {
        dir.mkdirs(); part.writeBytes(ByteArray(500)); serve = { x -> x.sendResponseHeaders(200, body.size.toLong()); x.responseBody.write(body) }
        assertEquals(PhoneAiFile.End.DONE, file().run({ true })); assertTrue(file().ready!!.readBytes().contentEquals(body))
    }

    @Test fun `다른 파일이면 지우고 알린다`() {
        val f = file(sha = "0".repeat(64)); assertEquals(PhoneAiFile.End.WRONG, f.run({ true })); assertNull(f.ready); assertEquals(0, f.have); assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun `빈자리가 없거나 서버가 안 되면 그렇게 알린다`() {
        assertEquals(PhoneAiFile.End.NO_SPACE, file(free = body.size + 999L).run({ true })); assertTrue(ranges.isEmpty(), "묻지도 않는다")
        serve = { x -> x.sendResponseHeaders(500, -1) }; assertEquals(PhoneAiFile.End.NO_NET, file().run({ true })); assertNull(file().ready)
        serve = { x -> x.sendResponseHeaders(200, 0); x.responseBody.write(body); x.responseBody.write(body) }; assertEquals(PhoneAiFile.End.NO_NET, file().run({ true })); assertNull(file().ready)
    }

    // ── 죽음 표시 ──

    @Test fun `켜다가 앱이 꺼졌으면 저절로 켜지 않는다`() {
        val m = File(dir, "mark"); var died: Boolean? = true; fun g() = PhoneAiGuard(m, { died }, { 77 })
        assertFalse(g().stopped); g().run { enter(); leave() }; assertFalse(m.exists()); assertFalse(g().stopped)
        g().enter(); val a = g(); assertTrue(a.stopped && a.cpuOnly); assertTrue(g().stopped, "다음에도 그대로다")
        a.again(); val b = g(); assertTrue(!b.stopped && b.cpuOnly, "다시 켜면 그림 부품 없이"); b.reset(); assertFalse(g().cpuOnly)
        died = false; g().enter(); assertFalse(g().stopped, "사용자가 닫은 것이다"); died = null; g().enter(); assertTrue(g().stopped, "모르면 고장으로 본다")
    }
}
