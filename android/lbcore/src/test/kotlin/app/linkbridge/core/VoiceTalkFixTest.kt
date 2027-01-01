package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 폰에서 들어온 신고: 이름이 다르게 적힘, 지어낸 지난 이야기, 방금 시킨 일을 가리키는 말. */
class VoiceTalkFixTest {
    @Test fun `이지스와 소리가 하나만 다른 것은 이름이다`() {
        for (n in listOf("이지스", "이지수", "이지쓰", "이즈스", "리지스", "이치스", "이지 스", "이 지 스", "2지스", "잊이스", "이 집사", "이지즈"))
            assertEquals("안녕", VoiceName.strip("$n 안녕")?.rest, n)
        assertEquals("이지스 안녕", VoiceName.fix("이지수 안녕")); assertEquals("이지스야, 안녕", VoiceName.fix("이지수야, 안녕")); assertEquals("이지스 안녕", VoiceName.fix("2지스 안녕"))
        assertEquals(true, VoiceName.strip("이지수야 안녕")?.sure); assertEquals("", VoiceName.strip("이즈스")?.rest)
    }

    @Test fun `띄어 적힌 이지 수도 이름이고 지워진 이름은 다시 붙인다`() {
        assertEquals("안녕", VoiceName.strip("이지 수 안녕")?.rest); assertEquals("이지스 안녕", VoiceName.fix("이지 수 안녕"))
        assertEquals(listOf("이지스 나 요즘 힘들어"), VoiceName.keep("이지스 나 요즘", listOf("나 요즘 힘들어")))
        assertEquals(listOf("창 닫아"), VoiceName.keep("이지스 나 요즘", listOf("창 닫아")))
        assertEquals(listOf("나 요즘"), VoiceName.keep("", listOf("나 요즘")))
        assertEquals("내일 뭐 하지", VoiceName.heard("내해 뭐 하지")); assertEquals("내일은 쉬어", VoiceName.heard("내해은 쉬어"))
        assertEquals("국내해운 검색", VoiceName.heard("국내해운 검색")); assertEquals("내해운대 가", VoiceName.heard("내해운대 가"))
    }

    @Test fun `대답 중에 섞여 들린 말에서도 이름을 찾는다`() {
        for (s in listOf("이지스", "공부가 안 될 때가 이지스", "있지요 이지 수 그만해")) assertTrue(VoiceName.calls(s), s)
        for (s in listOf("", "공부가 안 될 때가 있지요", "이 지수 뭐야", "이지훈 만났어")) assertTrue(!VoiceName.calls(s), s)
    }

    @Test fun `잘못 적힌 최저가를 바로잡고 지금 화면에서 고르기는 검색하지 않는다`() {
        assertEquals("카드 최저가 찾아 줘", VoiceName.heard("카드 최적과 찾아 줘")); assertEquals("카드 최저가", VoiceName.heard("카드 최적 가"))
        assertEquals("그래픽카드 최적화 해 줘", VoiceName.heard("그래픽카드 최적화 해 줘"))
        for (s in listOf("현재 탭에서 카드 최저가", "이 페이지에서 제일 싼 거 찾아 줘", "지금 화면에서 최저가 알려 줘")) {
            val r = VoiceIntent.parse(s)
            assertTrue(r is VoiceResult.Unknown && r.say?.contains("아직 못 해요") == true, "$s $r")
        }
        assertTrue(VoiceIntent.parse("에어팟 최저가 찾아 줘") is VoiceResult.Do)
    }

    @Test fun `마우스를 옮기는 여러 말은 대화로 넘어가지 않는다`() {
        fun steps(s: String) = (VoiceRoute.route(listOf("이지스 $s"), VoiceContext(), false).result as? VoiceResult.Do)?.steps?.map { it.op to it.s }
        val mid = listOf(VoiceOp.MOUSE_CELL to "20,13")
        for (s in listOf("마우스 포인터 가운데로 움직여", "마우스 포인터를 간으로 옮겨 줘", "마우스를 간으로 옮겨", "마우스 가운데로 가져가", "마우스 가운데로 갖다 놔", "가운데로 마우스 옮겨", "화면 가운데로 마우스 움직여", "마우스 화살표 가운데로 옮겨", "마우스 가운데 놔 줘", "마우스 커서를 화면 한가운데에 놓아 줘", "마우스 찾아 줘", "마우스 안 보여"))
            assertEquals(mid, steps(s), s)
        assertEquals(listOf(VoiceOp.MOUSE_CELL to "1,1"), steps("마우스를 왼쪽 위 구석으로"))
        assertEquals(listOf(VoiceOp.MOUSE_CELL to "40,25"), steps("마우스 오른쪽 아래 끝으로 보내"))
        assertEquals(VoiceOp.MOUSE_MOVE, steps("마우스 올려")?.single()?.first)
        for (s in listOf("마우스 움직여", "마우스로 끌어 줘")) assertTrue(VoiceRoute.route(listOf("이지스 $s"), VoiceContext(), false).result is VoiceResult.Unknown, s)
        for (s in listOf("마우스 포인터를 저기로 옮겨 줘", "마우스 좀 어떻게 해 줘", "볼륨 좀 어떻게 해 줘")) assertTrue(VoiceCommandish.looks(s), s)
        for (s in listOf("마우스 새로 샀어", "창밖에 눈 온다", "어제 유튜브 보다가 늦게 잤어", "목소리가 좋네", "수학 공부 어떻게 해")) assertTrue(!VoiceCommandish.looks(s), s)
        assertTrue(PhoneAiText.denies("저는 사용자의 마우스 포인터를 움직여 드릴 수 없습니다."))
        assertTrue(PhoneAiText.claims("마우스 포인터를 옮겼습니다."))
        for (s in listOf("마우스", "클릭", "소리", "밝기", "창", "글자", "영상", "아래로 내려", "열어", "그거"))
            assertTrue(VoiceRoute.route(listOf("이지스 " + VoiceCommandish.example(s)), VoiceContext(), false).result is VoiceResult.Do, s)
    }

    @Test fun `테스터가 찾은 말`() {
        fun steps(s: String) = (VoiceRoute.route(listOf("이지스 $s"), VoiceContext(), false).result as? VoiceResult.Do)?.steps?.map { it.op }
        for (s in listOf("마우스 조금 올려", "마우스 더 내려 줘", "마우스 많이 올려")) assertEquals(listOf(VoiceOp.MOUSE_MOVE), steps(s), s)
        for (s in listOf("마우스 찾아 주세요", "마우스 어디 있어", "마우스 어딨어", "마우스 사라졌어", "마우스 가운데로 옮기라니까", "마우스 제자리로")) assertEquals(listOf(VoiceOp.MOUSE_CELL), steps(s), s)
        assertEquals(listOf(VoiceOp.MOUSE), steps("마우스로 눌러 줘"))
        for (s in listOf("마우스가 뭐야", "마우스 너무 비싸", "마우스 고장났어", "클릭이 잘 안 돼", "노트북 추천 좀 해 줘", "친구가 마음을 안 열어", "컴퓨터 좀 그만해 라고", "영상 찍을 때 팁 좀 줘")) assertTrue(!VoiceCommandish.looks(s), s)
        for (s in listOf("저는 마우스를 못 움직입니다", "마우스는 못 움직여요")) assertTrue(PhoneAiText.denies(s), s)
        assertTrue(!PhoneAiText.denies("컴퓨터 화면을 오래 보면 눈이 편히 쉬지 못해요"))
    }

    @Test fun `영상 속 말은 따르지 않고 추천해 달라는 말은 물음이다`() {
        for (s in listOf("구독과 좋아요 눌러 주세요", "구독 버튼 꼭 눌러 주세요", "영상 끝까지 봐 주세요"))
            assertTrue(VoiceRoute.route(listOf(s), VoiceContext(), true).result is VoiceResult.Ignore, s)
        for (s in listOf("좋아요 눌러 줘", "구독 눌러 줘"))
            assertTrue(VoiceRoute.route(listOf("이지스 $s"), VoiceContext(), false).result is VoiceResult.Do, s)
        assertTrue(VoiceCommandish.asks("이지스 노트북 추천해 줘"))
        assertTrue(PhoneAiText.denies("노트북 부탁은 제가 들어드릴 수 없습니다. 이야기와 계산, 알람은 도와드릴 수 있습니다."))
    }

    @Test fun `흔한 낱말과 사람 이름은 이름으로 먹지 않는다`() {
        for (s in listOf("이제 소리 줄여", "이거 눌러", "이지 모드 켜", "이치에 맞아", "의지가 약해", "이자 얼마야", "이사 가야 해", "이지러진 달", "이 지수 뭐야", "이 지시 따라", "이치수 재 줘", "미지수 구해",
            "이 지도 열어", "이 집 사진 보여줘", "이집 사", "이 짓을 왜 해", "이지훈 만났어", "이지은 노래 틀어 줘", "이지현 왔어", "이자수 놓았어", "이 주스 마셔", "이 즈음이면 돼", "유지수 왔어", "지수야 안녕", "이지수를 만났어", "아이스 먹자"))
            assertNull(VoiceName.strip(s), s)
    }

    @Test fun `비슷한 이름으로 불러도 조종 판정과 위험한 일 확인은 같다`() {
        for (s in listOf("노트북 꺼", "창 닫아", "소리 줄여", "피곤한데 노트북 꺼"))
            assertEquals(VoiceRoute.route(listOf("이지스 $s"), VoiceContext()).result, VoiceRoute.route(listOf("이즈스 $s"), VoiceContext()).result.let { r -> if (r is VoiceResult.Do) r.copy(heard = r.heard.replace("이즈스", "이지스")) else r }.let { r -> if (r is VoiceResult.Unknown) r.copy(heard = r.heard.replace("이즈스", "이지스")) else r }, s)
    }

    @Test fun `나눈 말을 묻는 말을 알아본다`() {
        for (q in listOf("내가 지금까지 한 얘기가 뭐야", "지금까지 한 얘기가 뭐야", "내가 방금 뭐라고 했어", "방금 내가 뭐랬어", "내가 뭐라고 했지", "아까 내가 한 말 뭐였지", "내 말 기억해", "내가 말한 거 뭐야"))
            assertEquals(VoiceRecall.Ask.SAID, VoiceRecall.of(q), q)
        for (q in listOf("방금 뭐라고 했어", "우리 무슨 얘기 했지", "지금까지 나눈 얘기 뭐야")) assertEquals(VoiceRecall.Ask.BOTH, VoiceRecall.of(q), q)
        for (q in listOf("아까 뭐 시켰지", "내가 방금 뭘 시켰어", "방금 시킨 거 뭐야")) assertEquals(VoiceRecall.Ask.DID, VoiceRecall.of(q), q)
        for (q in listOf("뭐라고", "다시 말해 줘", "친구가 아까 뭐라고 했어", "친구한테 내가 한 말이 심했어", "내가 한 말 취소해", "나 오늘 생일임", "아까 말한 거 해 줘", "무슨 얘기 할까"))
            assertNull(VoiceRecall.of(q), q)
    }

    @Test fun `나눈 말을 묻는 말은 불렀을 때 대화로 간다`() {
        for (q in listOf("내가 지금까지 한 얘기가 뭐야", "내가 방금 뭐라고 했어", "방금 뭐라고 했어", "아까 뭐 시켰지", "내 말 기억해", "우리 무슨 얘기 했지")) {
            val h = VoiceRoute.route(listOf("이지스 $q"), VoiceContext())
            assertEquals(q, h.talk, "$q ${h.result}"); assertTrue(h.result !is VoiceResult.Do, q)
        }
    }

    @Test fun `부르고 아는 이름만 말하면 연다`() {
        for (t in listOf("이지스 유튜브", "이지스야 유튜브", "이즈스 유튜브", "이지수 유튜브", "이 집사 유튜브.", "이지스 네이버", "이지스 메모장")) {
            val r = VoiceRoute.route(listOf(t), VoiceContext()).result
            assertTrue(r is VoiceResult.Do && r.steps.single().op == VoiceOp.OPEN, "$t $r")
        }
        for (t in listOf("유튜브", "네이버", "이지스 피곤해", "이지스 안녕", "이지스 오늘")) assertTrue(VoiceRoute.route(listOf(t), VoiceContext()).result !is VoiceResult.Do, t)
    }

    @Test fun `그거 더는 가벼운 일만 기억으로 다시 한다`() {
        fun by(q: String, vararg last: VoiceStep) = VoiceRoute.route(listOf(q), VoiceContext(last = last.toList())).result
        val vol = VoiceStep(VoiceOp.VOL, "up")
        for (q in listOf("그거 더", "그거 더 해 줘", "그거 조금 더 해", "아까 말한 거 해 줘", "방금 시킨 거 다시 해 줘")) assertEquals(listOf(vol), (by(q, vol) as? VoiceResult.Do)?.steps, q)
        for (s in listOf(VoiceStep(VoiceOp.WIN_CLOSE), VoiceStep(VoiceOp.TAB_CLOSE), VoiceStep(VoiceOp.KEY, "delete"), VoiceStep(VoiceOp.KEY, "enter"))) {
            val r = by("그거 더 해 줘", s); assertTrue(r is VoiceResult.Unknown, "$s $r")
        }
        assertTrue(by("그거 더") is VoiceResult.Ignore); assertTrue(by("아까 말한 거", vol) !is VoiceResult.Do)
    }

    @Test fun `지시문의 본보기는 나눈 말로 넣지 않는다`() {
        val asked = ArrayList<Pair<String, List<String>>>()
        val ai = object : PhoneAiEngine {
            override fun ready() = true
            override fun ask(system: String, turns: List<String>, tokens: Int, heat: Double, part: (String) -> Unit, end: (String?) -> Unit) { asked += system to turns; end("축하드립니다.") }
            override fun stop() {}
        }
        var rule = RuleAnswer(TalkReply("생일 축하드립니다."), "rule", "생일", 0.95)
        val brain = PhoneAiBrain(object : RuleTalk { override fun ask(text: String, now: Long, state: TalkState, done: (RuleAnswer) -> Unit) = done(rule) }, ai) { _, _ -> }
        fun say(t: String, now: Long = 1_000): String? { var got: String? = null; brain.answer(t, now, TalkState(false), null, true) { got = (it as? PhoneAiBrain.Answer.Say)?.reply?.text }; return got }

        assertEquals("제가 기억하는 말씀은 없습니다.", say("내가 지금까지 한 얘기가 뭐야"))
        say("나 오늘 생일임") // 규칙이 답한 말도 기억한다
        val a = assertNotNull(say("내가 지금까지 한 얘기가 뭐야"))
        assertTrue("생일" in a, a); for (made in listOf("우산", "수영", "무지개", "레고", "빵집")) assertTrue(made !in a, a)
        assertTrue(asked.isEmpty(), "AI에게 맡기지 않는다")
        assertTrue("생일 축하드립니다" in say("방금 뭐라고 했어")!!)
        rule = RuleAnswer(null, "none"); say("케이크 뭐 먹지")
        assertEquals(listOf("나 오늘 생일임", "생일 축하드립니다.", "케이크 뭐 먹지"), asked.last().second)
        assertTrue(asked.last().first.contains("[예시]"))
        brain.note(2_000, "소리 줄여", listOf("소리 줄이기")); assertTrue("소리 줄이기" in say("아까 뭐 시켰지", 3_000)!!)
        brain.close(); assertEquals("제가 기억하는 말씀은 없습니다.", say("내가 방금 뭐라고 했어", 4_000))
    }

    private fun sure(order: String, said: String) = (PhoneAiOrder.plan(order, said, VoiceContext()) as? PhoneAiOrder.Offer)?.sure

    @Test fun `AI 짐작은 가볍고 분명할 때만 바로 한다`() {
        assertEquals(true, sure("밝기 낮춰 줘", "글씨가 번지는데 어떻게 좀 해 줘"))
        assertEquals(false, sure("밝기 낮춰 줘", "글씨가 번져서 못 보겠네"))
        assertEquals(false, sure("밝기 낮춰 줘\n소리 줄여 줘", "어떻게 좀 해 줘"))
    }

    @Test fun `처음 보는 말에 위험한 실행은 없다`() {
        val said = "그거 알아서 처리해 줘"
        for (o in listOf("노트북 꺼 줘", "다시 시작해 줘", "절전 모드", "화면 잠가 줘", "창 닫아 줘", "모든 창 닫아 줘", "탭 모두 닫아 줘", "탭 닫아 줘",
                "삭제 눌러 줘", "휴지통 비우기 눌러 줘", "보내기 눌러 줘", "결제하기 눌러 줘", "저장 안 함 눌러 줘", "확인 눌러 줘", "엔터 눌러 줘", "지우기 키 눌러 줘", "새로고침"))
            assertTrue(sure(o, said) != true, o)
        for (x in listOf("그 메일 지워 줘", "이거 보내 줘", "이거 결제해 줘", "저장 안 하고 해 줘", "싹 다 꺼 줘")) assertTrue(sure("뒤로 가기", x) != true, x)
    }

    private fun steps(t: String) = VoiceRoute.route(listOf(t), VoiceContext()).result.let { (it as? VoiceResult.Do)?.steps ?: it }

    @Test fun `잘못 적히거나 줄여 말한 낱말도 같은 일을 한다`() {
        for ((a, b) in listOf("구팡에서 물티슈 검색해 줘" to "쿠팡에서 물티슈 검색해 줘", "너튜브 틀어" to "유튜브 틀어", "컴터 꺼" to "컴퓨터 꺼",
                "랩탑 잠궈" to "노트북 잠궈", "볼륨 쫌만 올려주라" to "볼륨 조금만 올려 줘", "소리 두 칸 올려" to "소리 올려",
                "유튜브 켜 가지고 아이유 틀어 줘" to "유튜브 켜서 아이유 틀어 줘"))
            assertEquals(steps(b), steps(VoiceName.heard(a)), a)
    }

    @Test fun `하면 안 돼는 하지 않는다`() {
        for (t in listOf("소리 줄이면 안 돼", "소리 키우면 안 돼", "이지스 밝기 낮추면 안 돼"))
            assertTrue(VoiceRoute.route(listOf(t), VoiceContext()).result !is VoiceResult.Do, t)
    }

    @Test fun `더 이을 말이 없는 짧은 말은 일찍 끊는다`() {
        for (t in listOf("소리 키워", "소리 줄여", "다음 곡", "이지스 새 탭", "음소거")) assertTrue(VoiceEndpoint.quickWords(t), t)
        for (t in listOf("유튜브 켜", "창 닫아", "뒤로", "다음")) assertTrue(!VoiceEndpoint.quickWords(t), t)
    }
}
