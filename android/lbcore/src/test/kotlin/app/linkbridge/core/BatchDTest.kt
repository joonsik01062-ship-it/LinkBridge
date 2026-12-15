package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ErrorHelperTest {
    private fun solved(t: String) = ErrorHelper.solve(t) as ErrorHelper.Result.Solved

    @Test fun `NameError 이름이 풀이에 들어간다`() {
        val r = solved("Traceback (most recent call last):\n  File \"a.py\", line 3, in <module>\n    print(x)\nNameError: name 'x' is not defined")
        assertEquals("name_not_defined", r.rule.id); assertEquals(3, r.line)
        assertTrue("'x'" in r.hint && "x = " in r.answer)
    }

    @Test fun `대표 오류들이 맞는 규칙에 걸린다`() {
        val cases = mapOf(
            "SyntaxError: expected ':'" to "syntax_colon",
            "IndentationError: expected an indented block after 'if' statement on line 2" to "indent_expected",
            "TypeError: can only concatenate str (not \"int\") to str" to "type_concat",
            "TypeError: 'int' object is not callable" to "type_not_callable",
            "TypeError: foo() missing 1 required positional argument: 'b'" to "type_missing_arg",
            "ValueError: invalid literal for int() with base 10: 'abc'" to "value_int",
            "IndexError: list index out of range" to "index_range",
            "KeyError: 'name'" to "key_error",
            "ZeroDivisionError: division by zero" to "zero_div",
            "AttributeError: 'NoneType' object has no attribute 'append'" to "attr_none",
            "ModuleNotFoundError: No module named 'requests'" to "module_not_found",
            "FileNotFoundError: [Errno 2] No such file or directory: 'a.txt'" to "file_not_found",
            "RecursionError: maximum recursion depth exceeded" to "recursion",
            "UnboundLocalError: cannot access local variable 'n' where it is not associated with a value" to "unbound_local",
        )
        for ((t, id) in cases) assertEquals(id, solved(t).rule.id, t)
    }

    @Test fun `모르는 오류는 해결 안 됨`() {
        val u = ErrorHelper.solve("ssl.SSLCertVerificationError: certificate verify failed") as ErrorHelper.Result.Unsolved
        assertTrue(u.tips.isNotEmpty())
        assertTrue(ErrorHelper.solve("안녕하세요 그냥 글") is ErrorHelper.Result.Unsolved)
        assertTrue(ErrorHelper.solve("   ") is ErrorHelper.Result.Unsolved)
    }

    @Test fun `비밀번호와 키는 가려진다`() {
        val raw = "password = \"hunter2\"\napi_key='sk-abcdefghijklmnopqrstuvwx'\nBearer abcdefgh12345678\nmail me a.b@ex.com\nAKIAABCDEFGHIJKLMNOP\nurl https://user:pw@host.com/x\nNameError: name 'y' is not defined"
        val m = ErrorHelper.mask(raw)
        for (s in listOf("hunter2", "sk-abcdef", "abcdefgh12345678", "a.b@ex.com", "AKIAABCDEF", "user:pw")) assertFalse(s in m, s)
        assertTrue("NameError: name 'y'" in m)
        assertEquals("name_not_defined", solved(raw).rule.id)
    }

    @Test fun `단계는 힌트 설명 정답 순서`() {
        assertEquals(ErrorHelper.Stage.HINT, ErrorHelper.next(null))
        assertEquals(ErrorHelper.Stage.EXPLAIN, ErrorHelper.next(ErrorHelper.Stage.HINT))
        assertEquals(ErrorHelper.Stage.ANSWER, ErrorHelper.next(ErrorHelper.Stage.EXPLAIN))
        assertNull(ErrorHelper.next(ErrorHelper.Stage.ANSWER))
    }

    @Test fun `자주 틀리는 오류 세기와 저장`() {
        var m = emptyMap<String, Int>()
        m = ErrorHelper.Stats.add(m, "zero_div"); m = ErrorHelper.Stats.add(m, "zero_div"); m = ErrorHelper.Stats.add(m, "key_error")
        assertEquals("zero_div", ErrorHelper.Stats.top(m).first().first.id)
        assertEquals(m, ErrorHelper.Stats.decode(ErrorHelper.Stats.encode(m)))
        assertTrue(ErrorHelper.Stats.decode("evil=5,zero_div=x").isEmpty())
    }

    @Test fun `규칙 번호는 겹치지 않고 모든 규칙에 3단계 글이 있다`() {
        assertEquals(ErrorHelper.RULES.size, ErrorHelper.RULES.map { it.id }.toSet().size)
        assertTrue(ErrorHelper.RULES.all { it.hint.isNotBlank() && it.explain.isNotBlank() && it.answer.isNotBlank() })
    }
}

class VoiceRuleTest {
    private fun ok(t: String) = (VoiceRule.parse(t) as VoiceRule.Parsed.Ok).draft
    private fun fail(t: String) = (VoiceRule.parse(t) as VoiceRule.Parsed.Fail).reason

    @Test fun `충전 80퍼센트면`() {
        val d = ok("충전 80%면 알려 줘")
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.PercentAtLeast(80)), d.conds)
        assertEquals(SchedMessages.Repeat.ONCE, d.repeat)
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.PercentAtLeast(80)), ok("충전 80프로면 알려줘").conds)
    }

    @Test fun `배터리 이하와 충전선`() {
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.PercentAtMost(20)), ok("배터리가 20% 이하면 알려 줘").conds)
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.Unplugged), ok("충전선 빠지면 알려 줘").conds)
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.Plugged), ok("충전선을 꽂으면 알려 줘").conds)
    }

    @Test fun `CPU와 시각`() {
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.Cpu(90, 5)), ok("CPU 90% 이상 5분 이어지면 알려 줘").conds)
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.Time(18, 30)), ok("오후 6시 30분에 알려 줘").conds)
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.Time(7, 0)), ok("오전 7시에 알려 줘").conds)
        assertEquals(listOf<SchedMessages.Cond>(SchedMessages.Cond.Time(18, 30)), ok("18:30에 알려 줘").conds)
    }

    @Test fun `조건 둘 묶기와 매번`() {
        val d = ok("배터리 20% 이하이고 충전선 빠지면 매번 알려 줘")
        assertEquals(2, d.conds.size); assertEquals(SchedMessages.Join.AND, d.join); assertEquals(SchedMessages.Repeat.EVERY, d.repeat)
        assertEquals(SchedMessages.Join.OR, ok("배터리 10% 이하거나 CPU 95% 이상 3분 이어지면 알려 줘").join)
    }

    @Test fun `위험한 동작과 모르는 말은 만들지 않는다`() {
        assertTrue("알려 줘" in fail("배터리 10%면 파일 삭제해 줘"))
        assertTrue("알려 줘" in fail("충전 80%면 노트북 꺼 줘"))
        assertTrue("이해하지 못했어요" in fail("비가 오면 알려 줘"))
        assertTrue("알려 줘" in fail("충전 80%면"))
        assertTrue("이상" in fail("배터리 30%면 알려 줘"))
        assertTrue("몇 분" in fail("CPU 90% 이상이면 알려 줘"))
        assertTrue(VoiceRule.parse("") is VoiceRule.Parsed.Fail)
        assertTrue(VoiceRule.parse("충전 150%면 알려 줘") is VoiceRule.Parsed.Fail)
    }

    @Test fun `만든 초안은 메시지로 보낼 수 있다`() {
        for (e in VoiceRule.EXAMPLES) assertNotNull(SchedMessages.add("r", ok(e)), e)
    }
}

class ReviewQuizTest {
    private val notes = """
        광합성은 식물이 빛 에너지를 이용해 포도당을 만드는 과정이다. 광합성은 엽록체에서 일어난다.
        엽록체에는 엽록소가 들어 있어 빛을 흡수한다. 포도당은 식물의 에너지원으로 쓰이고 남은 것은 녹말로 저장된다.
        기공은 잎의 표면에 있는 작은 구멍이며 기체가 드나든다. 광합성에는 이산화탄소와 물이 필요하다.
    """.trimIndent()

    @Test fun `문제를 만들고 같은 입력이면 같다`() {
        val a = ReviewQuiz.generate(notes, 6, 7); val b = ReviewQuiz.generate(notes, 6, 7)
        assertTrue(a.size >= 3); assertEquals(a, b)
        assertTrue(a.all { it.evidence in notes.replace("\n", " ") || notes.contains(it.evidence) })
        assertTrue(a.filter { it.kind == ReviewQuiz.Kind.CLOZE }.all { "____" in it.prompt && it.answer in it.evidence })
        assertTrue(a.any { it.kind == ReviewQuiz.Kind.OX })
    }

    @Test fun `OX의 X 문제는 근거와 다르다`() {
        val oxs = (1L..20L).flatMap { ReviewQuiz.generate(notes, 8, it) }.filter { it.kind == ReviewQuiz.Kind.OX }
        assertTrue(oxs.any { it.answer == "X" } && oxs.any { it.answer == "O" })
        for (q in oxs) if (q.answer == "X") assertTrue(q.prompt != q.evidence) else assertEquals(q.evidence, q.prompt)
    }

    @Test fun `정답 판정은 조사와 O X 표현을 받아준다`() {
        val c = ReviewQuiz.Q(1, ReviewQuiz.Kind.CLOZE, "____은 식물이 만든다", "포도당", "포도당은 식물이 만든다")
        assertTrue(ReviewQuiz.check(c, "포도당")); assertTrue(ReviewQuiz.check(c, " 포도당은 ")); assertFalse(ReviewQuiz.check(c, "녹말"))
        val o = ReviewQuiz.Q(2, ReviewQuiz.Kind.OX, "문장", "X", "근거")
        assertTrue(ReviewQuiz.check(o, "x")); assertTrue(ReviewQuiz.check(o, "ㅌ")); assertTrue(ReviewQuiz.check(o, "틀려")); assertFalse(ReviewQuiz.check(o, "O")); assertFalse(ReviewQuiz.check(o, "몰라"))
        assertTrue("근거" in ReviewQuiz.explain(o, false))
    }

    @Test fun `틀린 문제는 다시 나오고 두 번까지만`() {
        val q1 = ReviewQuiz.Q(1, ReviewQuiz.Kind.OX, "a", "O", "e"); val q2 = ReviewQuiz.Q(2, ReviewQuiz.Kind.OX, "b", "O", "e")
        var s = ReviewQuiz.start(listOf(q1, q2))
        s = ReviewQuiz.answer(s, "x").first // q1 오답 -> 뒤로
        assertEquals(2, s.current!!.id); assertEquals(2, s.queue.size)
        s = ReviewQuiz.answer(s, "o").first // q2 정답
        assertEquals(1, s.current!!.id)
        s = ReviewQuiz.answer(s, "x").first; s = ReviewQuiz.answer(s, "x").first // 오답 2번 더 -> 다시 내는 한도
        assertTrue(s.done); assertEquals(setOf(1), s.firstTryWrong); assertEquals(1, s.correctFirst)
        // 정답으로 끝나는 경우
        var t = ReviewQuiz.start(listOf(q1)); t = ReviewQuiz.answer(t, "x").first; t = ReviewQuiz.answer(t, "o").first
        assertTrue(t.done); assertEquals(0, t.correctFirst)
    }

    @Test fun `1 3 7일 복습 시기`() {
        val day = 86_400_000L
        var d = ReviewQuiz.Deck(1, "과학", 0, 0, emptyList())
        assertFalse(ReviewQuiz.isDue(d, day - 1)); assertTrue(ReviewQuiz.isDue(d, day))
        d = ReviewQuiz.markReviewed(d); assertEquals(3 * day, ReviewQuiz.dueAt(d))
        d = ReviewQuiz.markReviewed(d); assertEquals(7 * day, ReviewQuiz.dueAt(d))
        d = ReviewQuiz.markReviewed(d); assertNull(ReviewQuiz.dueAt(d)); assertFalse(ReviewQuiz.isDue(d, 100 * day))
        assertEquals(3, ReviewQuiz.markReviewed(d).stage)
    }

    @Test fun `저장 형식 왕복과 한도`() {
        val qs = ReviewQuiz.generate(notes, 4, 3)
        val decks = (1L..12L).fold(emptyList<ReviewQuiz.Deck>()) { l, i -> ReviewQuiz.addDeck(l, ReviewQuiz.Deck(i, "묶음$i", i, 1, qs)) }
        assertEquals(ReviewQuiz.MAX_DECKS, decks.size)
        assertEquals(decks, ReviewQuiz.decode(ReviewQuiz.encode(decks)))
        assertTrue(ReviewQuiz.decode("깨진 글").isEmpty())
    }

    @Test fun `글이 너무 짧으면 문제가 없다`() {
        assertTrue(ReviewQuiz.generate("짧다", 5).isEmpty())
    }
}

class SituationTest {
    private val on = Situation.Settings(enabled = true)
    private val day = 86_400_000L
    private fun ctx(min: Int = 20 * 60, dow: Int = 2, lap: Boolean = true, down: Boolean = false, secs: Int = 0, focus: Boolean = false) = Situation.Ctx(min, dow, lap, down, secs, focus)
    private val t0 = 10 * day + 20 * 3_600_000L

    @Test fun `꺼져 있으면 절대 묻지 않는다`() {
        assertNull(Situation.suggest(Situation.Settings(), ctx(), Situation.State(), t0))
        assertFalse(Situation.Settings().enabled)
    }

    @Test fun `공부 시간대와 노트북 연결일 때만 묻는다`() {
        assertEquals(Situation.Why.STUDY_TIME, Situation.suggest(on, ctx(), Situation.State(), t0)!!.why)
        assertNull(Situation.suggest(on, ctx(lap = false), Situation.State(), t0))
        assertNull(Situation.suggest(on, ctx(min = 12 * 60), Situation.State(), t0))
        assertNull(Situation.suggest(on, ctx(dow = 6), Situation.State(), t0)) // 주말은 기본 제외
        assertNotNull(Situation.suggest(on.copy(weekdaysOnly = false), ctx(dow = 6), Situation.State(), t0))
    }

    @Test fun `폰을 엎어 두면 묻는다`() {
        assertNull(Situation.suggest(on.copy(studyRule = false), ctx(down = true, secs = 5), Situation.State(), t0))
        assertEquals(Situation.Why.FLIPPED, Situation.suggest(on.copy(studyRule = false), ctx(down = true, secs = 30), Situation.State(), t0)!!.why)
    }

    @Test fun `이미 집중 중이면 묻지 않는다`() {
        assertNull(Situation.suggest(on, ctx(focus = true), Situation.State(), t0))
    }

    @Test fun `간격 하루 한도 거절 쉬기`() {
        var st = Situation.asked(Situation.State(), t0)
        assertNull(Situation.suggest(on, ctx(), st, t0 + 60_000))
        assertNotNull(Situation.suggest(on, ctx(), st, t0 + Situation.MIN_GAP_MS))
        st = Situation.asked(Situation.asked(st, t0 + 1 * 3_600_000L), t0 + 2 * 3_600_000L)
        assertEquals(3, st.askedToday); assertNull(Situation.suggest(on, ctx(), st, t0 + 3 * 3_600_000L))
        assertNotNull(Situation.suggest(on, ctx(), st, t0 + day)) // 다음 날은 다시
        val later = Situation.declined(Situation.State(), t0, false)
        assertNull(Situation.suggest(on, ctx(), later, t0 + 3_600_000L)); assertNotNull(Situation.suggest(on, ctx(), later, t0 + Situation.SNOOZE_MS + 1))
        val today = Situation.declined(Situation.State(), t0, true)
        assertNull(Situation.suggest(on, ctx(), today, t0 + 2 * 3_600_000L))
    }

    @Test fun `밤을 넘는 시간대`() {
        assertTrue(Situation.inWindow(23 * 60, 22 * 60, 2 * 60)); assertTrue(Situation.inWindow(60, 22 * 60, 2 * 60)); assertFalse(Situation.inWindow(12 * 60, 22 * 60, 2 * 60))
    }
}

class CapsuleMessagesTest {
    @Test fun `명령 만들기`() {
        assertTrue("\"cmd\":\"baton\"" in CapsuleMessages.baton("r").toString(Charsets.UTF_8))
        assertNull(CapsuleMessages.save("r", "d1", "  ", false, emptySet()))
        val s = CapsuleMessages.save("r", "d1", "과학", true, setOf(2, 0))!!.toString(Charsets.UTF_8)
        assertTrue("\"kind\":\"macro\"" in s && "[0,2]" in s)
        assertNull(CapsuleMessages.edit("r", "c1"))
        assertTrue("add_url" in CapsuleMessages.edit("r", "c1", addUrl = "https://a.com")!!.toString(Charsets.UTF_8))
    }

    @Test fun `상태 읽기`() {
        val body = """{"req":"k1","cmd":"snapshot","ok":true,"draft":"d1","items":[{"kind":"site","text":"과학 (a.com/x)","exe":"","restore":"새 탭"}],"coverage":["a"],"capsules":[{"id":"c1","name":"과제","kind":"capsule","created_ms":5,"steps":["사이트 열기: a.com/x"]}]}"""
        val st = CapsuleMessages.parseState(body.toByteArray())!!
        assertEquals("d1", st.draft); assertEquals(1, st.items!!.size); assertEquals("과제", st.capsules!![0].name)
        val ev = CapsuleMessages.parseState("""{"ev":"run","state":"asking","name":"과제","msg":"계속할까요?","idx":2,"total":5}""".toByteArray())!!
        assertEquals("asking", ev.run!!.state)
        val bad = CapsuleMessages.parseState("""{"req":"k","cmd":"list","ok":false,"error":"disabled"}""".toByteArray())!!
        assertFalse(bad.ok); assertTrue("스위치" in CapsuleMessages.errorText(bad.error) && "켜 주세요" in CapsuleMessages.errorText(bad.error))
        assertNull(CapsuleMessages.parseState("not json".toByteArray()))
    }

    @Test fun `새 번호는 허용 범위 안이고 중계가 막혀 있다`() {
        for (t in listOf(MsgType.CAPSULE_CMD, MsgType.CAPSULE_STATE)) {
            assertTrue(t.value in 0x1101..0x11FF); assertFalse(app.linkbridge.core.relay.RelayRoutes.allowed(t))
        }
        assertTrue(MsgType.CAPSULE_CMD in app.linkbridge.core.link.LinkFrames.OUT && MsgType.CAPSULE_STATE in app.linkbridge.core.link.LinkFrames.IN)
    }

    @Test fun `바통 목록과 인수인계 글 저장`() {
        val items = listOf(CapsuleMessages.Item("site", "과학 (a.com/x)", "", ""), CapsuleMessages.Item("window", "메모.txt", "notepad.exe", ""))
        val e = Baton.make(1000, "  표 만드는 중\n 끝  ", "그래프 그리기", items)
        assertEquals("표 만드는 중 끝", e.memo); assertEquals(2, e.lines.size)
        val h = Baton.handover(e, "12월 15일")
        assertTrue("사이트: 과학" in h && "메모: 표 만드는 중 끝" in h && "다음에 할 일: 그래프 그리기" in h)
        val list = (1L..12L).fold(emptyList<Baton.Entry>()) { l, i -> Baton.add(l, e.copy(atMs = i)) }
        assertEquals(Baton.MAX_SAVED, list.size); assertEquals(list, Baton.decode(Baton.encode(list)))
        assertTrue(Baton.decode("???").isEmpty())
    }
}
