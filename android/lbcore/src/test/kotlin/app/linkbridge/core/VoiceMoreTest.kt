package app.linkbridge.core

import app.linkbridge.core.VoiceListen.Act
import app.linkbridge.core.VoiceMessages.St
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 번호표·옆·색, 예약, 번역, 몇 초·몇 줄·몇 %, 컴퓨터 사정, 설정, 마우스, 단축키. */
class VoiceMoreTest {
    private fun show(r: VoiceResult) = when (r) {
        is VoiceResult.Do -> r.steps.joinToString(" + ") { s -> s.op.wire + (s.s?.let { ":" + it.replace("\n", "/") } ?: "") + (s.n?.let { "#$it" } ?: "") }
        is VoiceResult.Unknown -> if (r.say != null) "못함" else "모름"
        is VoiceResult.Ignore -> "무시"
        is VoiceResult.Cancel -> "취소"
        is VoiceResult.StopListening -> "그만듣기"
    }
    private fun all(rows: String, ctx: VoiceContext = VoiceContext()) {
        val l = rows.trimIndent().lines().filter { it.isNotBlank() }.map { it.split(" => ") }
        assertEquals(l.joinToString("\n") { "${it[0]} => ${it[1]}" }, l.joinToString("\n") { "${it[0]} => ${show(VoiceRoute.route(listOf(it[0]), ctx).result)}" })
    }

    @Test fun `번호 보이기와 지우기`() = all("""
        번호 보여 줘 => marks:show
        번호 붙여 줘 => marks:show
        화면에 번호 좀 띄워 줄래 => marks:show
        번호 지워 줘 => marks:hide
        번호 없애 => marks:hide
        유튜브 열고 번호 보여 줘 => open:유튜브 + marks:show
        전화번호 보여 줘 => 무시
        번호 지웠어 => 무시
    """)

    @Test fun `번호가 떠 있을 때만 그 번호`() {
        all("""
            7번 => mark#7
            7 => mark#7
            칠 번 눌러 줘 => mark#7
            삼십이 번 => mark#32
            이번 눌러 => mark#2
            7번 버튼 클릭해 줘 => mark#7
            7번 누르고 안녕하세요라고 써 줘 => mark#7 + type:안녕하세요
            두 번째 거 눌러 => click_n#2
            3번 탭 => tab_n#3
            7번 채널 검색 => search:7번 채널
            소리 7로 => vol:set#7
            볼륨 7 => vol:set#7
            엔터 3번 => key:enter#3
            두 번 눌러 => 무시
            이번 => 무시
            오 => 무시
            5번 버스 타고 가 => 무시
            1번 출구로 나와 => 무시
            7번 더블클릭 => 못함
        """, VoiceContext(numbers = true))
        all("""
            7번 => 무시
            7 => 무시
            7번 눌러 줘 => click_n#7
            칠 번 눌러 => click_n#7
        """)
    }

    @Test fun `옆에 있는 것 누르기`() = all("""
        로그인 옆에 있는 거 눌러 => click_near:next/로그인
        로그인 버튼 오른쪽에 있는 거 눌러 줘 => click_near:right/로그인
        로그인 오른쪽 버튼 눌러 줘 => click_near:right/로그인
        비밀번호 찾기 왼쪽에 있는 거 눌러 => click_near:left/비밀번호 찾기
        검색창 밑에 있는 거 눌러 => click_near:down/검색창
        검색창 위에 있는 버튼 눌러 => click_near:up/검색창
        네이버 열고 로그인 옆에 있는 거 눌러 줘 => open:네이버 + click_near:next/로그인
        마우스 오른쪽 버튼 눌러 => mouse:right
        이거 옆에 있는 거 눌러 => 모름
        오른쪽 위에 있는 버튼 눌러 => 모름
        사진 오른쪽 버튼 클릭 => 모름
        맨 위에 있는 거 눌러 => click_n#1
    """)

    @Test fun `색으로 누르기`() {
        all("""
            빨간 버튼 눌러 => click_color:red
            주황색 버튼 눌러 => click_color:orange
            노란 거 눌러 줘 => click_color:yellow
            연두색 버튼 눌러 => click_color:green
            초록 버튼 클릭 => click_color:green
            파란색 버튼 눌러줘 => click_color:blue
            하늘색 버튼 눌러 => click_color:blue
            남색 버튼 눌러 => click_color:blue
            보라색 눌러 => click_color:purple
            핑크 버튼 눌러 => click_color:pink
            네이버 열고 초록색 버튼 눌러 => open:네이버 + click_color:green
            빨간 버튼 누르지 마 => 무시
            파란 하늘 눌러 => click:파란 하늘
        """)
        for (t in listOf("흰색 버튼 눌러", "검은 버튼 눌러 줘", "회색 버튼 눌러", "갈색 거 눌러")) assertEquals(VoiceMore.NO_COLOR, (VoiceIntent.parse(t) as VoiceResult.Unknown).say, t)
    }

    @Test fun `예약`() {
        all("""
            30분 뒤에 노트북 꺼 줘 => timer:shutdown#30
            한 시간 반 뒤에 컴퓨터 꺼 => timer:shutdown#90
            한 시간 뒤 종료 예약해 줘 => timer:shutdown#60
            종료 예약 30분 => timer:shutdown#30
            이십 분 후에 재시작해 줘 => timer:restart#20
            10분 뒤에 절전 모드로 해 줘 => timer:sleep#10
            5분 뒤에 화면 잠가 줘 => timer:lock#5
            5분 뒤에 화면 꺼 줘 => timer:screen#5
            예약 취소 => timer_cancel
            종료 예약 취소해 줘 => timer_cancel
            화면 꺼 줘 => screen_off
            모니터 꺼 => screen_off
            전체 화면 꺼 줘 => fullscreen
            노트북 언제 꺼져 => info:timer
            30분 뒤에 노트북 끄지 마 => 무시
            30분 뒤에 노트북 끄자 => 모름
            10분 뒤 종료 => 못함
            10초 뒤에 노트북 꺼 => 못함
            영상 30분 뒤에 꺼 줘 => 못함
            10분 뒤에 알려 줘 => 못함
            2000분 뒤에 노트북 꺼 줘 => 모름
        """)
        // 10초 뒤 끄기가 걸려 있으면 그것을 멈춘다.
        all("종료 예약 취소 => 취소", VoiceContext(power = true))
        // 되돌리기 어려운 예약은 첫 후보일 때만, 다 들은 말일 때만.
        val off = "30분 뒤에 노트북 꺼 줘"
        assertTrue(VoiceIntent.parse(listOf("삼십 분 뒤에 놀 거야", off)) !is VoiceResult.Do)
        assertTrue(VoiceIntent.parse(off, VoiceContext(light = true)) !is VoiceResult.Do)
        assertTrue(VoiceIntent.heavy(VoiceStep(VoiceOp.TIMER, "restart", 5))); assertTrue(!VoiceIntent.heavy(VoiceStep(VoiceOp.TIMER, "screen", 5)))
    }

    @Test fun `번역`() = all("""
        안녕하세요 영어로 번역해 줘 => translate:en/안녕하세요
        네 알겠습니다 일본어로 번역해 줘 => translate:ja/네 알겠습니다
        밥 먹고 갈게 중국어로 번역해 줘 => translate:zh-CN/밥 먹고 갈게
        사과를 스페인어로 번역해 => translate:es/사과
        영어로 나 이제 갈게 번역해 줘 => translate:en/나 이제 갈게
        영어로 번역해 줘 => 못함
        이 페이지 번역해 줘 => 못함
        사과 우즈베크어로 번역해 줘 => 못함
        구글 번역 열어 => open:구글 번역
        안녕 영어로 번역해 줘라고 써 줘 => type:안녕 영어로 번역해 줘
    """)

    @Test fun `몇 초 몇 배 몇 줄 몇 퍼센트`() = all("""
        30초 앞으로 => seek:forward#30
        영상 1분 30초 뒤로 가 => seek:back#90
        삼십 초 되감아 => seek:back#30
        1분 건너뛰어 => seek:forward#60
        10초 앞으로 => media:seekf
        1.5배속 => speed_set#150
        일점오 배속으로 틀어 줘 => speed_set#150
        두 배속으로 해 줘 => speed_set#200
        1배속으로 => speed:reset
        세 줄 내려 줘 => scroll_lines:down#3
        위로 다섯 줄 => scroll_lines:up#5
        두 페이지 내려 => scroll_pages:down#2
        한 화면 더 아래로 내려 줘 => scroll:down
        화면 125퍼센트로 => zoom_set#125
        글자 크기 150퍼센트로 키워 줘 => zoom_set#150
        화면 100퍼센트로 => zoom:reset
        화면 밝기 50퍼센트 => bright:set#50
        3페이지로 가 => 못함
    """)

    @Test fun `컴퓨터 사정과 설정`() = all("""
        씨피유 얼마나 써 => info:cpu
        메모리 사용량 알려 줘 => info:ram
        디스크 용량 얼마나 남았어 => info:disk
        노트북 켠 지 얼마나 됐어 => info:uptime
        윈도우 버전 알려 줘 => info:os
        아이피 주소 뭐야 => info:ip
        그래픽카드 온도 알려 줘 => 못함
        절전 설정 열어 => settings:powersleep
        정품 인증 설정 열어 줘 => settings:activation
        디스플레이 설정 열어 => open:디스플레이
    """)

    @Test fun `마우스와 모니터`() = all("""
        마우스 왼쪽으로 100 옮겨 => mouse_move:left#100
        마우스 위로 올려 => mouse_move:up
        마우스 아래로 조금 내려 => mouse_move:down#40
        마우스 가운데로 => mouse_cell:20,13
        마우스 가운데 클릭해 줘 => mouse:middle
        마우스 20열 13행 => mouse_cell:20,13
        마우스 가로 5 세로 7 클릭해 => mouse_cell:5,7 + mouse:left
        크롬 2번 모니터로 보내 => win_mon:크롬#2
        이 창 1번 모니터로 옮겨 줘 => win_mon#1
        다른 모니터로 보내 => win_other_mon
    """)

    @Test fun `단축키`() = all("""
        컨트롤 시프트 에스 눌러 => hotkey:ctrl+shift+s
        윈도우 브이 => hotkey:win+v
        윈도우 시프트 에스 => hotkey:shift+win+s
        컨트롤 시프트 왼쪽 세 번 눌러 => hotkey:ctrl+shift+left#3
        에프 투 눌러 => hotkey:f2
        상위 폴더로 가 => hotkey:alt+up
        부분 캡처 => hotkey:shift+win+s
        클립보드 기록 열어 => hotkey:win+v
        다음 데스크톱 => hotkey:ctrl+win+right
        컨트롤 에스 => edit:save
        컨트롤 시프트 티 => tab_reopen
        윈도우 알 => 무시
    """)

    /** 만드는 단축키·설정 이름은 노트북이 받는 꼴이고, 읽는 말과 보이는 말이 모두 있다. */
    @Test fun `모든 새 일에 대답과 이름이 있다`() {
        for (l in listOf("30분 뒤에 노트북 꺼 줘" to "네, 30분 뒤 노트북을 끄겠습니다.", "번호 보여 줘" to "네.", "안녕하세요 영어로 번역해 줘" to "네, 번역하겠습니다.", "로그인 옆에 있는 거 눌러" to "네, 로그인 옆 것을 누르겠습니다.",
            "빨간 버튼 눌러" to "네, 빨간색 버튼을 누르겠습니다.", "예약 취소" to "네, 예약을 없애겠습니다.", "크롬 2번 모니터로 보내" to "네, 크롬 창을 2번 모니터로 보내겠습니다.")) {
            val r = VoiceIntent.parse(l.first) as VoiceResult.Do
            assertEquals(l.second, VoiceReply().of(r.steps, l.first, 0), l.first)
            assertTrue(r.labels.all { it.isNotBlank() && "null" !in it }, r.labels.toString())
            assertTrue(VoiceIntent.parse(l.second) !is VoiceResult.Do, "제 말이 시킨 말이 되면 안 된다: ${l.second}")
        }
    }

    @Test fun `못 찾으면 번호를 권한다`() {
        val say = VoiceReply.failure("그 글자의 버튼이나 링크를 찾지 못했어요.", VoiceStep(VoiceOp.CLICK, "로그인"))
        assertTrue("“번호 보여 줘”" in say, say); assertTrue(VoiceIntent.parse(say) !is VoiceResult.Do)
        assertTrue("번호 보여 줘" !in VoiceReply.failure("그 이름의 창을 찾지 못했어요.", VoiceStep(VoiceOp.WIN_GO, "크롬")))
        assertTrue("번호 보여 줘" in VoiceIntent.EXAMPLES.flatMap { it.items })
    }

    // ── 번호를 말해도 되는 동안 ──

    private var seq = 0
    private val v = VoiceListen(newId = { "id${++seq}" })
    private var now = 1000L
    private fun say(s: String) = v.tapped(s, VoiceContext(), now).filterIsInstance<Act.Run>().singleOrNull()?.let { show(VoiceResult.Do(it.steps, it.labels, "")) }
    private fun reply(st: St, choices: List<String> = emptyList()) = v.state(VoiceMessages.State(assertNotNull(v.running), 0, st, null, choices), now)

    @Test fun `번호 창은 60초`() {
        assertNull(say("7번"))
        assertEquals("marks:show", say("번호 보여 줘")); reply(St.DONE)
        now += 59_000; assertEquals("mark#7", say("7번")); reply(St.DONE)
        now += 2_000; assertNull(say("7번")); assertEquals("click_n#7", say("7번 눌러 줘"))
    }

    @Test fun `거절된 번호 뒤에는 새 번호가 떠 있다`() {
        say("번호 보여 줘"); reply(St.DONE)
        now += 50_000; say("7번"); reply(St.FAIL)
        now += 50_000; assertEquals("mark#3", say("3번"))
    }

    @Test fun `옆과 색이 되물으면 번호로 고른다`() {
        assertEquals("click_color:red", say("빨간 버튼 눌러")); reply(St.FAIL, listOf("확인", "취소하기"))
        assertEquals("mark#2", say("2번")); reply(St.DONE)
        // 바로 눌렀으면 번호가 없다.
        now += 61_000; say("로그인 옆에 있는 거 눌러"); reply(St.DONE); assertEquals("click_n#2", say("2번 눌러 줘"))
    }

    @Test fun `번호를 지우거나 다른 곳으로 가면 끝`() {
        say("번호 보여 줘"); reply(St.DONE); say("번호 지워"); reply(St.DONE); assertNull(say("7번"))
        say("번호 보여 줘"); reply(St.DONE); say("네이버 열어"); reply(St.DONE); assertEquals("click_n#3", say("3번 눌러"))
        // 이름으로 되물은 것은 늘 하던 대로 몇 번째로 고른다.
        reply(St.DONE); say("로그인 눌러"); reply(St.FAIL, listOf("로그인", "로그인 도움말")); assertEquals("click_n#2", say("2번 눌러"))
    }

    @Test fun `못 누른 뒤에 번호 보기를 권한다`() {
        say("로그인 눌러")
        assertEquals(listOf(VoiceMore.SHOW_NUMBERS), reply(St.FAIL).filterIsInstance<Act.Show>().last().tips)
    }

    @Test fun `예약 끄기는 되풀이하지 않는다`() {
        say("30분 뒤에 노트북 꺼 줘"); reply(St.DONE)
        assertNull(say("한 번 더")); assertEquals("timer_cancel", say("예약 취소"))
    }
}

/** 물어보는 꼴의 번역과 남은 시간. */
class VoiceAskTest {
    private fun ops(x: String, c: VoiceContext = VoiceContext()) = (VoiceIntent.parse(x, c) as? VoiceResult.Do)?.steps?.single()
    @kotlin.test.Test fun `무엇이 다른 나라 말로 뭐냐고 물으면 번역한다`() {
        for ((x, s) in listOf("고마워 일본어로 뭐야" to "ja\n고마워", "사과가 영어로 뭐야?" to "en\n사과", "안녕히 가세요 중국어로 뭐라고 해" to "zh-CN\n안녕히 가세요", "전문가 영어로 뭐예요" to "en\n전문가"))
            kotlin.test.assertEquals(VoiceStep(VoiceOp.TRANSLATE, s), ops(x), x)
        for (x in listOf("이거 영어로 뭐야", "그게 영어로 뭐야", "영어로 뭐야", "네 이름 영어로 뭐야")) kotlin.test.assertNull(ops(x), x)
    }
    @kotlin.test.Test fun `몇 분 남았는지는 예약해 두었을 때만 묻는다`() {
        kotlin.test.assertNull(ops("몇 분 남았어"))
        kotlin.test.assertEquals(VoiceStep(VoiceOp.INFO, "timer"), ops("몇 분 남았어", VoiceContext(timer = true)))
        val v = VoiceListen(); val c = VoiceContext()
        v.turnOn(0)
        fun timer(now: Long) = v.context(c, now).timer
        v.tapped("30분 뒤에 노트북 꺼 줘", c, 1_000); kotlin.test.assertTrue(timer(60_000)); kotlin.test.assertFalse(timer(31 * 60_000L))
        v.state(VoiceMessages.State(v.running!!, 0, VoiceMessages.St.DONE, null, emptyList()), 2_000)
        v.tapped("예약 취소", c, 20_000); kotlin.test.assertFalse(timer(60_000))
    }
}
