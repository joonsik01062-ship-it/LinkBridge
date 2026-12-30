package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 말로 조작 해석: 말뭉치(표)로 시험한다. `말 => 단계 | 단계`, 단계는 `op 글 #숫자`(search_on 의 줄바꿈은 /). */
class VoiceIntentTest {
    private fun show(r: VoiceResult): String = when (r) {
        is VoiceResult.Do -> r.steps.joinToString(" | ") { s -> s.op.wire + (s.s?.let { " " + it.replace("\n", "/") } ?: "") + (s.n?.let { " #$it" } ?: "") }
        is VoiceResult.Unknown -> "모름"
        is VoiceResult.Ignore -> "무시"
        is VoiceResult.Cancel -> "취소"
        is VoiceResult.StopListening -> "그만듣기"
    }

    private fun rows(t: String) = t.trimIndent().lines().filter { it.isNotBlank() && !it.startsWith("//") }

    private fun table(t: String, ctx: VoiceContext = VoiceContext()) {
        val bad = rows(t).mapNotNull { line ->
            val (say, want) = line.split("=>").map { it.trim() }
            val got = show(VoiceIntent.parse(say, ctx))
            if (got == want) null else "$say\n    바람: $want\n    실제: $got"
        }
        assertTrue(bad.isEmpty(), "${bad.size}개 틀림\n" + bad.joinToString("\n"))
    }

    @Test fun chains() = table(CHAINS)
    @Test fun openAndSearch() = table(OPEN)
    @Test fun tabsAndWindows() = table(TABS)
    @Test fun pageAndTyping() = table(PAGE)
    @Test fun soundMediaPower() = table(SOUND)
    @Test fun trickyPairs() = table(PAIRS)
    @Test fun controlWords() = table(CONTROL)
    @Test fun morePhrases() = table(MORE)
    @Test fun newLaptopWork() = table(NEW)

    private fun cannot(x: String, ctx: VoiceContext = VoiceContext()) {
        val u = VoiceIntent.parse(x, ctx)
        assertTrue(u is VoiceResult.Unknown && u.say?.startsWith("아직 못 하는 말이에요") == true, "$x -> ${show(u)}")
        for (t in u.suggestions) assertIs<VoiceResult.Do>(VoiceIntent.parse(t), "$x 의 권하는 말 '$t'")
    }

    @Test
    fun saysHonestlyWhatItCannotDo() = rows(CANNOT).forEach { cannot(it) }

    @Test
    fun askedToCloseWhat() {
        for (x in listOf("닫아", "이거 닫아", "닫아 줘", "이거 좀 닫아 줘", "저장하고 닫아")) {
            val u = assertIs<VoiceResult.Unknown>(VoiceIntent.parse(x), x)
            assertTrue("탭 닫아" in u.say!! && "창 닫아" in u.say!!, x)
        }
    }

    @Test
    fun heavyOnlyFromFirstAlternativeAndRealOrders() {
        fun p(vararg a: String) = show(VoiceIntent.parse(a.toList()))
        for (l in listOf(arrayOf("컴퓨터 끄고 자", "컴퓨터 꺼 줘"), arrayOf("문 닫아", "창 닫아"), arrayOf("탑 다 닫아", "탭 다 닫아"), arrayOf("크롱 닫아", "크롬 닫아"), arrayOf("노트북 재워", "노트북 꺼").reversedArray().reversedArray().let { arrayOf("노트북 뭐", "노트북 꺼") }, arrayOf("잠깐", "잠가", "화면 잠가")))
            assertTrue(p(*l) in setOf("모름", "무시"), l.joinToString() + " -> " + p(*l))
        assertEquals("win_close", p("창 닫아", "문 닫아")); assertEquals("vol down", p("소이 줄여", "소리 줄여"))
        val bad = rows(ANNOUNCE).mapNotNull { x -> show(VoiceIntent.parse(x, VoiceContext(front = "메모장", windows = listOf("메모장")))).takeIf { it != "무시" && it != "모름" }?.let { "$x -> $it" } }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
        // 끝까지 못 들은 말로는 가벼운 일만 한다.
        assertEquals("무시", show(VoiceIntent.parse("노트북 꺼", VoiceContext(light = true)))); assertEquals("vol down", show(VoiceIntent.parse("소리 줄여", VoiceContext(light = true))))
    }

    @Test
    fun closesByNameOnlyWhatItKnows() {
        val open = VoiceContext(windows = listOf("과제1.docx - Word", "카스온라인"))
        table("과제 닫아 => win_close 과제\n카스온라인 꺼 줘 => win_close 카스온라인\n카스온라인 종료해 줘 => win_close 카스온라인\n과제 끝내 => 무시\n카스온라인 종료 => 무시\n숙제 닫아 => 모름", open)
        table("카스온라인 닫아 => 모름\n메모장 닫아 => win_close 메모장")
    }

    @Test
    fun nothingHappens() {
        val bad = rows(NOTHING).mapNotNull { s ->
            val r = VoiceIntent.parse(s)
            if (r is VoiceResult.Unknown || r is VoiceResult.Ignore) null else "$s -> ${show(r)}"
        }
        assertTrue(bad.isEmpty(), "${bad.size}개가 실행됨\n" + bad.joinToString("\n"))
    }

    @Test
    fun silentChatterIsIgnoredNotUnknown() {
        val bad = rows(SILENT).mapNotNull { s -> VoiceIntent.parse(s).let { if (it is VoiceResult.Ignore) null else "$s -> ${show(it)}" } }
        assertTrue(bad.isEmpty(), "${bad.size}개\n" + bad.joinToString("\n"))
    }

    @Test
    fun corpusIsBigEnough() {
        val good = listOf(CHAINS, OPEN, TABS, PAGE, SOUND, PAIRS, CONTROL).flatMap { rows(it) }
        assertTrue(good.size >= 300, "명령 ${good.size}")
        assertTrue(rows(NOTHING).size >= 80, "무시 ${rows(NOTHING).size}")
        println("말뭉치: 명령 ${good.size}개, 아무 일도 없어야 하는 말 ${rows(NOTHING).size + rows(SILENT).size}개")
    }

    @Test
    fun contextChangesMeaning() {
        table("닫아 => tab_close\n이거 닫아 => tab_close\n창 닫아 => win_close", VoiceContext(front = "Google Chrome"))
        table("닫아 => win_close\n이거 닫아 줘 => win_close\n저장하고 닫아 => edit save | win_close", VoiceContext(front = "메모장"))
        table("멈춰 => 취소\n멈춰 줘 => 취소\n영상 멈춰 => media pause", VoiceContext(busy = true))
        table("멈춰 줘 => media pause\n정지 => media pause")
        table("과제 열어 => win_go 과제\n학교 공지 열어 => tab_go 학교 공지\n공지로 가 => tab_go 공지", VoiceContext(tabs = listOf("우리 학교 공지사항"), windows = listOf("과제1.docx - Word")))
        table("두 번째 => click_n #2\n첫 번째 거 => click_n #1\n한글 2024 => click_n #2", VoiceContext(choices = listOf("한글 2022", "한글 2024")))
        table("유튜브에서 아이유 틀어 줘 => search_on 유튜브/아이유", VoiceContext(playFirst = false))
    }

    @Test
    fun alternatives() {
        fun p(vararg a: String) = show(VoiceIntent.parse(a.toList()))
        assertEquals("open 유튜브", p("유튜브 열오", "유튜브 열어")) // 첫 후보가 안 풀리면 다음 후보
        assertEquals("tab_close", p("탭 닫아", "탭 달라", "창 닫아")) // 서로 달라도 첫 후보
        assertEquals("무시", p("탭 닫지 마", "탭 닫아")) // 첫 후보가 부정이면 뒤는 안 본다
        assertEquals("open 카카오톡", p("카카오독 열어", "카카오톡 열어")) // 모르는 이름보다 아는 이름
        assertEquals("open 카카오톡", p("카카오독 열어", "탭 닫아")) // 다른 일로는 바꾸지 않는다
        assertEquals("무시", p())
        assertEquals("무시", p("", " "))
    }

    @Test
    fun labelsAndSuggestions() {
        val r = assertIs<VoiceResult.Do>(VoiceIntent.parse("구글 열어서 유튜브 검색하고 전체 화면"))
        assertEquals(listOf("구글에서 '유튜브' 검색", "전체 화면 켜기·끄기"), r.labels)
        for (s in rows(UNKNOWN)) {
            val u = VoiceIntent.parse(s)
            assertIs<VoiceResult.Unknown>(u, "$s -> ${show(u)}")
            assertTrue(u.suggestions.size in 1..3, s)
            for (x in u.suggestions) assertIs<VoiceResult.Do>(VoiceIntent.parse(x), "$s 의 권하는 말 '$x'")
        }
    }

    @Test
    fun helpExamplesAllWork() {
        for (g in VoiceIntent.EXAMPLES) for (x in g.items) {
            val r = VoiceIntent.parse(x)
            assertTrue(r is VoiceResult.Do || r is VoiceResult.Cancel || r is VoiceResult.StopListening, "$x -> ${show(r)}")
        }
        for (f in listOf(null, "Google Chrome", "유튜브 - Chrome", "메모장", "파일 탐색기", "Notepad")) for (x in VoiceIntent.examplesFor(f, 5)) assertIs<VoiceResult.Do>(VoiceIntent.parse(x), x)
    }

    @Test
    fun everyResultFitsTheWire() {
        for (l in listOf(CHAINS, OPEN, TABS, PAGE, SOUND, PAIRS, NEW).flatMap { rows(it) }) {
            val r = VoiceIntent.parse(l.substringBefore("=>")) as? VoiceResult.Do ?: continue
            assertEquals(r.steps.size, r.labels.size)
            assertTrue(r.labels.all { it.isNotBlank() && '\n' !in it }, l)
            val b = VoiceMessages.run("a1", r.steps)
            assertEquals(r.steps, VoiceMessages.parseRun(b!!)!!.steps, l)
        }
        val used = (listOf(CHAINS, OPEN, TABS, PAGE, SOUND, PAIRS, NEW).flatMap { rows(it) } + "화면 읽어 줘" + "여기 크게 보여 줘" + "계속 내려" + "이 문제 저장해" + "이 파일 폰으로 보내").flatMap { (VoiceIntent.parse(it.substringBefore("=>")) as? VoiceResult.Do)?.steps ?: emptyList() }.map { it.op }.toSet()
        assertEquals(setOf(VoiceOp.WIN_CLOSE_ALL, VoiceOp.LOOK), VoiceOp.entries.toSet() - used, "말로 부를 수 없는 op") // LOOK 은 앱이 이름으로 못 찾은 뒤에만 보낸다
    }

    @Test
    fun neverSlowOrCrashing() {
        val t = System.nanoTime()
        VoiceIntent.parse("유튜브 열고 " + "소리 줄이고 닫고 열고 ".repeat(12) + "끝")
        VoiceIntent.parse("가".repeat(5000))
        VoiceIntent.parse(List(400) { "열어서" }.joinToString(" "))
        VoiceIntent.parse("(((( [[ \\\\ $^ *+?")
        assertTrue(System.nanoTime() - t < 3_000_000_000L)
        // 9단계는 보내지 않는다.
        assertIs<VoiceResult.Unknown>(VoiceIntent.parse("새 탭 열고 탭 닫고 새 탭 열고 탭 닫고 새 탭 열고 탭 닫고 새 탭 열고 탭 닫고 새 탭 열어")).let { }
    }

    companion object {
        const val NEW = """
            이 창 중요해 => important on
            2배속으로 해 줘 => speed_set #200
            갤럭시 버즈3 프로 최저가 찾아 줘 => price 갤럭시 버즈3 프로
            이배속으로 해 줘 => speed_set #200
            두 배속으로 틀어 줘 => speed_set #200
            1.5배속으로 바꿔 줘 => speed_set #150
            영상 2배속으로 재생해 줘 => speed_set #200
            30분 뒤에 노트북 꺼 줘 => timer shutdown #30
            예약 취소 => timer_cancel
            안녕하세요 영어로 번역해 줘 => translate en/안녕하세요
            30초 앞으로 => seek forward #30
            세 줄 내려 줘 => scroll_lines down #3
            두 페이지 내려 => scroll_pages down #2
            화면 125퍼센트로 => zoom_set #125
            절전 설정 열어 => settings powersleep
            마우스 왼쪽으로 100 옮겨 => mouse_move left #100
            마우스 가운데로 => mouse_cell 20,13
            크롬 2번 모니터로 보내 => win_mon 크롬 #2
            컨트롤 시프트 에스 => hotkey ctrl+shift+s
            번호 보여 줘 => marks show
            번호 보여 주고 7번 눌러 => marks show | mark #7
            로그인 옆에 있는 거 눌러 => click_near next/로그인
            빨간 버튼 눌러 => click_color red
            마우스 클릭 => mouse left
            마우스 클릭해 줘 => mouse left
            마우스로 클릭해 => mouse left
            여기 클릭해 줘 => mouse left
            이거 눌러 => mouse left
            아니 유튜브 말고 네이버 열어 => open 네이버
            클릭해 줘 => mouse left
            왼쪽 버튼 클릭 => mouse left
            마우스 눌러 줘 => mouse left
            더블 클릭 => mouse double
            더블 클릭해 줘 => mouse double
            더블클릭 해 => mouse double
            마우스 더블 클릭 => mouse double
            여기 더블 클릭해 줘 => mouse double
            두 번 클릭해 줘 => mouse double
            오른쪽 클릭 => mouse right
            오른쪽 클릭해 줘 => mouse right
            마우스 오른쪽 클릭 => mouse right
            우클릭해 줘 => mouse right
            마우스 오른쪽 버튼 눌러 줘 => mouse right
            오른쪽 버튼 클릭 => mouse right
            휠 클릭 => mouse middle
            휠 클릭해 줘 => mouse middle
            가운데 버튼 클릭 => mouse middle
            마우스 가운데 클릭해 줘 => mouse middle
            마우스 휠 눌러 줘 => mouse middle
            로그인 클릭해 줘 => click 로그인
            오른쪽 클릭하고 복사 눌러 줘 => mouse right | click 복사
            자막 켜 줘 => caption on
            자막 좀 켜 => caption on
            한글 자막 켜 줘 => caption on
            영상 자막 틀어 줘 => caption on
            자막 나오게 해 줘 => caption on
            자막 꺼 줘 => caption off
            자막 없애 줘 => caption off
            영상 자막 꺼 => caption off
            자막 좀 꺼 줘 => caption off
            자막 안 나오게 해 줘 => caption off
            자막 바꿔 줘 => caption toggle
            자막 전환해 줘 => caption toggle
            자막 토글 => caption toggle
            자막 버튼 눌러 줘 => caption toggle
            자막 켜고 끄기 => caption toggle
            유튜브에서 아이유 틀고 자막 켜 줘 => search_on 유튜브/아이유 | click_n #1 | caption on
            자막 켜고 전체 화면 => caption on | fullscreen
            영상 빠르게 => speed up
            영상 더 빠르게 해 줘 => speed up
            영상 속도 올려 줘 => speed up
            재생 속도 높여 줘 => speed up
            배속 올려 줘 => speed up
            유튜브 빠르게 틀어 줘 => speed up
            영상 느리게 => speed down
            영상 천천히 틀어 줘 => speed down
            영상 속도 줄여 줘 => speed down
            재생 속도 낮춰 줘 => speed down
            배속 내려 => speed down
            원래 속도로 => speed reset
            영상 속도 원래대로 해 줘 => speed reset
            보통 속도로 틀어 줘 => speed reset
            배속 꺼 줘 => speed reset
            일배속으로 해 줘 => speed reset
            새 창 열어 줘 => win_new
            새 창 하나 열어 => win_new
            새 창 띄워 줘 => win_new
            새 창 => win_new
            크롬 새 창 열어 줘 => open 크롬 | win_new
            엣지 새 창 켜 줘 => open 엣지 | win_new
            크롬 하나 더 열어 줘 => open 크롬 | win_new
            새 창에서 네이버 열어 줘 => win_new | open 네이버
            새 창 열고 날씨 검색해 줘 => win_new | search 날씨
            시크릿 창 열어 줘 => win_private
            시크릿 모드 켜 줘 => win_private
            비공개 창 열어 => win_private
            크롬 시크릿 창 열어 줘 => open 크롬 | win_private
            시크릿 창 열고 네이버 들어가 줘 => win_private | open 네이버
            시크릿 창에서 유튜브 열어 줘 => win_private | open 유튜브
            시크릿 모드로 구글에서 날씨 검색해 줘 => win_private | search_on 구글/날씨
            탭 다 닫아 줘 => tab_close_all
            탭 전부 닫아 => tab_close_all
            모든 탭 닫아 줘 => tab_close_all
            탭 모두 닫아 줘 => tab_close_all
            탭 싹 다 닫아 줘 => tab_close_all
            열려 있는 탭 다 닫아 줘 => tab_close_all
            크롬 탭 다 꺼 줘 => win_go 크롬 | tab_close_all
            슬라이드쇼 시작 => slide start
            슬라이드 쇼 실행해 줘 => slide start
            파워포인트 슬라이드쇼 시작 => win_go 파워포인트 | slide start
            파워포인트에서 슬라이드쇼 틀어 줘 => win_go 파워포인트 | slide start
            피피티 발표 시작해 줘 => win_go 파워포인트 | slide start
            발표 시작 => slide start
            슬라이드쇼 끝내 줘 => slide stop
            슬라이드쇼 꺼 줘 => slide stop
            슬라이드쇼 종료해 줘 => slide stop
            슬라이드쇼 멈춰 줘 => slide stop
            슬라이드쇼에서 나가 줘 => slide stop
            지금 가고 있어요 써 줘 => type 지금 가고 있어요
            지금 가고 있어요라고 써 줘 => type 지금 가고 있어요
            이제 자러 갈게요 써 줘 => type 이제 자러 갈게요
            혹시 시간 있어요라고 적어 줘 => type 혹시 시간 있어요
            네 알겠습니다라고 써 줘 => type 네 알겠습니다
            그래 좋아라고 써 줘 => type 그래 좋아
            노트북에 안녕이라고 써 줘 => type 안녕
            이제 메모장 열어서 지금 간다고 써 줘 => open 메모장 | type 지금 간다
        """
        const val MORE = """
            더 크게 => zoom in
            유튜브에서 침착맨 영상 보여 줘 => search_on 유튜브/침착맨 영상
            유튜브에서 고양이 보여 줘 => search_on 유튜브/고양이
            유튜브에서 아이유 콘서트 영상 좀 보여 줘 => search_on 유튜브/아이유 콘서트 영상
            네이버에서 강아지 사진 보여 줘 => search_on 네이버/강아지 사진
            쿠팡에서 노트북 가방 보여 줄래 => search_on 쿠팡/노트북 가방
            넷플릭스에서 드라마 보여 줘 => search_on 넷플릭스/드라마
            유튜브 검색창에 고양이 쳐 줘 => search_on 유튜브/고양이
            유튜브 검색창에 고양이 써 줘 => search_on 유튜브/고양이
            유튜브 검색창에 아이유라고 쳐 줘 => search_on 유튜브/아이유
            유튜브 검색창에다가 요리 영상 쳐 봐 => search_on 유튜브/요리 영상
            네이버 검색창에 날씨 입력해 줘 => search_on 네이버/날씨
            구글 검색창에 환율 쳐 => search_on 구글/환율
            주소창에 네이버 닷컴 쳐 줘 => open 네이버
            주소창에 네이버 쳐 => open 네이버
            주소창에 유튜브 닷컴 입력해 줘 => open 유튜브
            주소창에 example.com 쳐 줘 => url https://example.com
            주소창에 example 점 com 써 줘 => url https://example.com
            크롬 주소창에 네이버 닷컴 쳐 줘 => open 네이버
            주소창에 고양이 사료 쳐 줘 => search 고양이 사료
            쿠팡 들어가서 마우스 찾아봐 => search_on 쿠팡/마우스
            쿠팡 들어가서 마우스 찾아 => search_on 쿠팡/마우스
            쿠팡 열어서 무선 키보드 찾아 줘 => search_on 쿠팡/무선 키보드
            네이버 켜서 맛집 찾아봐 => search_on 네이버/맛집
            유튜브 가서 요리 영상 찾아봐 => search_on 유튜브/요리 영상
            구글 들어가서 환율 찾아봐 줘 => search_on 구글/환율
            소리 다시 켜 줘 => vol unmute
            소리 다시 켜 => vol unmute
            소리 좀 다시 켜 줘 => vol unmute
            볼륨 다시 켜 줘 => vol unmute
            노트북 소리 다시 켜 줘 => vol unmute
            소리 켜 줄래 => vol unmute
            노래 하나 틀어 줘 => media play
            노래 한 곡 틀어 줘 => media play
            노래 아무거나 틀어 줘 => media play
            음악 하나 틀어 줘 => media play
            노래 좀 틀어 줘 => media play
            영상 하나 틀어 줘 => media play
            안녕하세요 써 줘 => type 안녕하세요
            안녕하세요 써 주세요 => type 안녕하세요
            감사합니다 써 줘 => type 감사합니다
            내일 만나요 써 줘 => type 내일 만나요
            곧 도착해요 써 줘 => type 곧 도착해요
            유튜브 다시 켜 줘 => open 유튜브
            생일 축하해 써 줘 => type 생일 축하해
            소리 너무 커 => vol down
            소리 너무 커요 => vol down
            소리 너무 크다 => vol down
            볼륨 너무 커 => vol down
            소리 좀 커 => vol down
            소리 왜 이렇게 커 => vol down
            소리 너무 작아 => vol up
            소리 너무 작아요 => vol up
            소리 좀 작아 => vol up
            볼륨 너무 작다 => vol up
            소리 왜 이렇게 작아 => vol up
            영상 크게 해 줘 => fullscreen
            영상 크게 => fullscreen
            영상 좀 크게 해 줘 => fullscreen
            영상 더 크게 보여 줘 => fullscreen
            동영상 크게 해 줘 => fullscreen
            유튜브 크게 해 줘 => fullscreen
            영상 키워 줘 => fullscreen
            노래 크게 틀어 줘 => vol up
            메모장 닫고 저장 => win_go 메모장 | edit save | win_close 메모장
            창 닫고 저장해 => edit save | win_close
            메모장 닫고 저장해 줘 => win_go 메모장 | edit save | win_close 메모장
            메모장 닫고 엑셀 열고 저장 => win_close 메모장 | open 엑셀 | edit save
            탭 닫고 저장 => 모름
            메모장 닫고 엔터 치고 저장 => 모름
            노트북 꺼 주세요 => shutdown
            창 닫아 주세요 => win_close
            크롬 종료해 주세요 => win_close 크롬
        """
        /** 노트북에 그런 일이 없는 말: 다른 일로 바꿔 하지 않고 솔직히 말한다. */
        const val CANNOT = """
            다른 탭 다 닫아
            나머지 탭 닫아 줘
            창 다 닫아 줘
            모든 창 닫아
            모든 프로그램 닫아 줘
            창 전부 닫아
            창 싹 다 닫아 줘
        """
        const val ANNOUNCE = """
            시스템을 종료하세요
            창을 닫으세요
            컴퓨터를 다시 시작하세요
            컴퓨터를 종료하십시오
            컴퓨터를 종료해 주십시오
            컴퓨터를 종료합니다
            컴퓨터를 재부팅하세요
            노트북을 끄세요
            메모장을 닫으세요
            이제 컴퓨터 끄자
            컴퓨터 끄자
            이거 끝내자
            창 닫자
            메모장 닫자
            메모장 끝내
            화면을 잠그세요
            숙제 끝내
            숙제 끝내자
            수업 끝내자
            게임 끝내
            게임 끝내자
            경기 종료
            통화 종료
            통화 종료해
            수업 종료
            더블 클릭하세요
            오른쪽 버튼을 클릭하세요
            마우스 오른쪽 버튼을 누르세요
            탭 다 닫자
            탭을 모두 닫으세요
            모든 탭 닫기
            탭 다 닫지 마
            프로그램 종료
            프로그램을 종료하세요
        """
        const val CHAINS = """
            구글 열어서 유튜브 검색 => search_on 구글/유튜브
            구글 열어서 유튜브 검색해 줘 => search_on 구글/유튜브
            구글 열고 유튜브 검색해 => search_on 구글/유튜브
            구글 켜서 유튜브 검색 => search_on 구글/유튜브
            구글 들어가서 유튜브 검색해 줘 => search_on 구글/유튜브
            구글에 들어가서 유튜브 검색해 줘 => search_on 구글/유튜브
            구글 열어 유튜브 검색해 => search_on 구글/유튜브
            구글을 연 다음에 유튜브를 검색해 줘 => search_on 구글/유튜브
            구글 열어 줘 그리고 유튜브 검색해 줘 => search_on 구글/유튜브
            유튜브 열고 아이유 검색해서 첫 번째 거 눌러 줘 => search_on 유튜브/아이유 | click_n #1
            유튜브 열고 아이유 검색해서 첫번째 영상 틀어 줘 => search_on 유튜브/아이유 | click_n #1
            유튜브 열고 아이유 검색해서 틀어 줘 => search_on 유튜브/아이유 | click_n #1
            유튜브 열어서 아이유 밤편지 검색하고 두 번째 영상 눌러 => search_on 유튜브/아이유 밤편지 | click_n #2
            유튜브 들어가서 침착맨 검색해 줘 => search_on 유튜브/침착맨
            유튜브에서 아이유 검색하고 전체 화면 => search_on 유튜브/아이유 | fullscreen
            크롬 앞으로 가져와서 새 탭 열고 네이버 들어가 => win_go 크롬 | open 네이버
            크롬 열고 유튜브 열고 아이유 검색해 => open 크롬 | search_on 유튜브/아이유
            크롬 열어서 아이유 검색 => open 크롬 | search 아이유
            메모장 열어서 안녕하세요라고 써 줘 => open 메모장 | type 안녕하세요
            메모장 열고 안녕하세요 써 줘 => open 메모장 | type 안녕하세요
            메모장 켜서 오늘 할 일이라고 적어 줘 => open 메모장 | type 오늘 할 일
            메모장에 안녕이라고 써 줘 => open 메모장 | type 안녕
            메모장 열어서 안녕이라고 쓰고 엔터 => open 메모장 | type 안녕 | key enter
            메모장 열고 안녕이라고 쓴 다음 엔터 두 번 => open 메모장 | type 안녕 | key enter #2
            소리 줄이고 전체 화면 => vol down | fullscreen
            소리 줄이고 전체화면 해 줘 => vol down | fullscreen
            소리 줄여 전체 화면 => vol down | fullscreen
            전체 화면 하고 소리 키워 => fullscreen | vol up
            저장하고 창 닫아 줘 => edit save | win_close
            저장한 다음 창 닫아 => edit save | win_close
            전체 선택하고 복사해 => edit all | edit copy
            전체 선택해서 복사한 다음 메모장에 붙여 넣어 => edit all | edit copy | open 메모장 | edit paste
            복사하고 메모장 열어서 붙여넣기 => edit copy | open 메모장 | edit paste
            새 탭 열고 네이버 들어가 => open 네이버
            새 탭 열어서 날씨 검색 => search 날씨
            새 탭 열고 메모장 열어 => tab_new | open 메모장
            새 탭에서 유튜브 열어 => open 유튜브
            새 탭에 네이버 열어 줘 => open 네이버
            유튜브 새 탭으로 열어 => open 유튜브
            네이버 열고 아래로 내려 => open 네이버 | scroll down
            네이버 들어가서 로그인 눌러 줘 => open 네이버 | click 로그인
            유튜브 열고 소리 삼십으로 맞춰 => open 유튜브 | vol set #30
            유튜브 닫고 메모장 열어 => tab_go 유튜브 | tab_close | open 메모장
            탭 닫고 소리 꺼 => tab_close | vol mute
            다음 탭 가서 새로고침 => tab_next | reload
            다음 탭으로 넘기고 새로고침해 => tab_next | reload
            영상 멈추고 화면 잠가 => media pause | lock
            영상 멈추고 노트북 꺼 줘 => media pause | shutdown
            캡처하고 그림판 열어서 붙여 넣어 줘 => screenshot | open 그림판 | edit paste
            네이버 지도에서 강남역 검색하고 확대해 => search_on 네이버 지도/강남역 | zoom in
            구글에서 파이썬 검색해서 두 번째 링크 열어 => search_on 구글/파이썬 | click_n #2
            유튜브 열어 줘 그다음에 소리 줄여 줘 => open 유튜브 | vol down
            유튜브 열고 그리고 소리 줄여 => open 유튜브 | vol down
            소리 줄여. 전체 화면. => vol down | fullscreen
            크롬 왼쪽으로 보내고 메모장 오른쪽으로 보내 => win_left 크롬 | win_right 메모장
            크롬에서 새 탭 열어 => open 크롬 | tab_new
            크롬에서 유튜브 열어 줘 => open 크롬 | open 유튜브
            크롬에서 뒤로 가 => win_go 크롬 | back
            유튜브에서 첫 번째 영상 눌러 => tab_go 유튜브 | click_n #1
            뒤로 가서 두 번째 거 눌러 => back | click_n #2
            유튜브 열고 닫아 => open 유튜브 | tab_close
            넷플릭스 열고 오징어 게임 검색해 => search_on 넷플릭스/오징어 게임
            자 이제 유튜브 열어서 노래 검색해 줘 => search_on 유튜브/노래
            검색창에 아이유라고 쓰고 엔터 => click 검색창 | type 아이유 | key enter
            크롬이랑 메모장 열어 줘 => open 크롬 | open 메모장
            크롬 열고 최대화해 => open 크롬 | win_max
            바탕화면 보여 주고 메모장 열어 => desktop | open 메모장
            구글에서 유튜브 검색해서 들어가 => search_on 구글/유튜브 | click_n #1
            유튜브 켜서 아이유 노래 틀어 줘 => search_on 유튜브/아이유 노래 | click_n #1
            유튜브 열고 아이유 틀어 줘 => search_on 유튜브/아이유 | click_n #1
            유튜브 켜서 노래 틀어 줘 => open 유튜브 | media play
            네이버에서 증권 열어 => open 네이버 증권
            크롬 열어 줘 네이버도 열어 줘 => open 크롬 | open 네이버
            구글 열어서 유튜브 검색 그 다음 첫 번째 거 눌러 줘 => search_on 구글/유튜브 | click_n #1
            유튜브 열고 검색창 눌러서 아이유라고 쓰고 엔터 눌러 => open 유튜브 | click 검색창 | type 아이유 | key enter
            탭 두 개 닫고 새 탭 열어서 유튜브 들어가 줘 => tab_close #2 | open 유튜브
            크롬 닫고 메모장 닫고 노트북 꺼 줘 => win_close 크롬 | win_close 메모장 | shutdown
            제목이라고 쓰고 줄 바꾸고 내용이라고 써 줘 => type 제목 | key enter | type 내용
        """
        const val OPEN = """
            유튜브 열어 => open 유튜브
            유튜브 열어 줘 => open 유튜브
            유튜브 좀 열어 줘 => open 유튜브
            유튜브를 열어 주세요 => open 유튜브
            유튜브 열어 줄래 => open 유튜브
            유튜브 열어 줄래? => open 유튜브
            유튜브 열어 줄 수 있어? => open 유튜브
            유투브 열어줘 => open 유튜브
            youtube 열어 => open 유튜브
            유튜브 여러 줘 => open 유튜브
            유튜브 켜 줘 => open 유튜브
            유튜브 틀어 => open 유튜브
            유튜브 들어가 => open 유튜브
            유튜브로 들어가 줘 => open 유튜브
            유튜브로 가 => open 유튜브
            유튜브로 이동해 줘 => open 유튜브
            유튜브 접속해 => open 유튜브
            유튜브 띄워 줘 => open 유튜브
            유튜브 보여 줘 => open 유튜브
            유튜브 실행 => open 유튜브
            유튜브 닷컴 들어가 => url https://youtube.com
            네이버 열어 봐 => open 네이버
            naver 열어 => open 네이버
            다음 열어 => open 다음
            카톡 켜 줘 => open 카카오톡
            카카오톡 실행해 줘 => open 카카오톡
            크롬 실행시켜 줘 => open 크롬
            계산기 열어 => open 계산기
            메모장 부탁해 => 모름
            피피티 열어 줘 => open 파워포인트
            브이에스코드 켜 => open 비주얼 스튜디오 코드
            비주얼 스튜디오 코드 열어 => open 비주얼 스튜디오 코드
            줌 열어 => open 줌
            카스온라인 켜 줘 => open 카스온라인
            내 문서 열어 => open 문서
            다운로드 폴더 열어 => open 다운로드
            다운로드 열어 줘 => open 다운로드
            과제 폴더 열어 => open 과제 폴더
            휴지통 열어 => open 휴지통
            블루투스 설정 열어 => open 블루투스
            블루투스 켜 줘 => open 블루투스
            와이파이 설정 열어 줘 => open 와이파이
            설정 열어 => open 설정
            구글 지도 열어 => open 구글 지도
            지메일 열어 줘 => open 지메일
            파일 탐색기 열어 => open 파일 탐색기
            작업 관리자 띄워 => open 작업 관리자
            example.com 열어 => url https://example.com
            example 점 com 들어가 => url https://example.com
            유튜브에서 아이유 검색 => search_on 유튜브/아이유
            유튜브에서 아이유 찾아 줘 => search_on 유튜브/아이유
            유튜브에서 아이유 틀어 줘 => search_on 유튜브/아이유 | click_n #1
            유튜브에서 아이유 노래 재생해 줘 => search_on 유튜브/아이유 노래 | click_n #1
            유튜브에 아이유 쳐 줘 => search_on 유튜브/아이유
            유튜브 아이유 검색 => search_on 유튜브/아이유
            네이버에서 내일 날씨 검색해 줘 => search_on 네이버/내일 날씨
            네이버 날씨 검색 => search_on 네이버/날씨
            구글에 파이썬 설치 방법 검색해 줘 => search_on 구글/파이썬 설치 방법
            쿠팡에서 무선 마우스 찾아 줘 => search_on 쿠팡/무선 마우스
            나무위키에서 세종대왕 검색 => search_on 나무위키/세종대왕
            넷플릭스에서 오징어 게임 찾아 줘 => search_on 넷플릭스/오징어 게임
            아이유 노래 틀어 줘 => search_on 유튜브/아이유 노래 | click_n #1
            날씨 검색 => search 날씨
            오늘 날씨 알려 줘 => search 오늘 날씨
            유튜브 검색 => search 유튜브
            떡볶이 만드는 법 검색해 줘 => search 떡볶이 만드는 법
            아이유를 검색해 줘 => search 아이유
            가을 검색 => search 가을
            아이유라고 검색해 줘 => search 아이유
            맛집 찾아 줘 => search 맛집
            좀비 영화 검색해 줘 => search 좀비 영화
            버스 타고 가는 길 검색 => search 버스 타고 가는 길
            비행기 타고 제주도 검색해 줘 => search 비행기 타고 제주도
            이 페이지에서 가격 찾아 줘 => find 가격
            페이지에서 환불 검색 => find 환불
            네이버에서 메일 열어 => open 네이버 메일
            아이유 유튜브에서 틀어 줘 => search_on 유튜브/아이유 | click_n #1
            파이썬 정렬 구글에서 찾아 줘 => search_on 구글/파이썬 정렬
            아이유 틀어 줘 => search_on 유튜브/아이유 | click_n #1
        """
        const val TABS = """
            새 탭 => tab_new
            새 탭 열어 => tab_new
            새 텝 열어 줘 => tab_new
            새 태브 열어 => tab_new
            새탭 하나 열어 줘 => tab_new
            새 탭 세 개 열어 => tab_new #3
            탭 하나 더 열어 => tab_new
            탭 추가 => tab_new
            탭 추가해 줘 => tab_new
            탭 열어 => tab_new
            컨트롤 티 => tab_new
            탭 닫아 줘 => tab_close
            이 탭 닫아 => tab_close
            지금 탭 닫아 => tab_close
            탭 닫기 => tab_close
            탭 좀 닫아 줄래 => tab_close
            탭 두 개 닫아 => tab_close #2
            탭 달아 => tab_close
            탭 꺼 => tab_close
            이 페이지 닫아 줘 => tab_close
            유튜브 탭 닫아 => tab_go 유튜브 | tab_close
            유튜브 닫아 => tab_go 유튜브 | tab_close
            다음 탭 닫아 => tab_next | tab_close
            세 번째 탭 닫아 줘 => tab_n #3 | tab_close
            닫은 탭 다시 열어 => tab_reopen
            방금 닫은 탭 다시 열어 줘 => tab_reopen
            닫은 거 다시 열어 => tab_reopen
            닫은 탭 복구해 줘 => tab_reopen
            닫은 탭 불러와 => tab_reopen
            탭 불러와 => tab_reopen
            탭 불러오기 => tab_reopen
            탭 불러와 줘 => tab_reopen
            탭 가져와 => tab_reopen
            탭 하나 불러와 => tab_reopen
            탭 되살려 줘 => tab_reopen
            탭 다시 열어 => tab_reopen
            다음 탭 => tab_next
            다음 탭으로 => tab_next
            다음 탭으로 넘겨 줘 => tab_next
            다음 탭 두 번 => tab_next #2
            다음 탭 2번 => tab_next #2
            탭 두 번 넘겨 => tab_next #2
            옆 탭 => tab_next
            오른쪽 탭으로 가 => tab_next
            탭 넘겨 => tab_next
            이전 탭 => tab_prev
            왼쪽 탭으로 => tab_prev
            이전 탭으로 가 줘 => tab_prev
            마지막 탭 => tab_last
            맨 끝 탭으로 가 => tab_last
            세 번째 탭 => tab_n #3
            세번째 탭으로 가 => tab_n #3
            3번째 탭 => tab_n #3
            셋째 탭 => tab_n #3
            3번 탭 => tab_n #3
            탭 3번 => tab_n #3
            첫 번째 탭으로 => tab_n #1
            첫 탭 => tab_n #1
            유튜브 탭으로 가 => tab_go 유튜브
            유튜브 탭 불러와 => tab_go 유튜브
            유튜브 탭 보여 줘 => tab_go 유튜브
            네이버 메일 탭 => tab_go 네이버 메일
            유튜브로 바꿔 => tab_go 유튜브
            유튜브 켜져 있는 탭 => tab_go 유튜브
            첫 번째 탭으로 돌아가 => tab_n #1
            크롬 앞으로 가져와 => win_go 크롬
            크롬 좀 앞으로 가져와 줄래 => win_go 크롬
            크롬 맨 앞으로 가져와 줘 => win_go 크롬
            크롬을 앞으로 => win_go 크롬
            메모장 앞으로 보내 => win_go 메모장
            크롬 창으로 가 => win_go 크롬
            크롬 창 띄워 줘 => win_go 크롬
            크롬으로 전환해 => win_go 크롬
            크롬 가져와 => open 크롬
            창 닫아 => win_close
            이 창 닫아 줘 => win_close
            창 꺼 줘 => win_close
            이거 닫아 => 모름
            닫아 => 모름
            저장하고 닫아 => 모름
            메모장 닫아 => win_close 메모장
            메모장 꺼 => win_close 메모장
            크롬 종료해 줘 => win_close 크롬
            크롬 창 닫아 => win_close 크롬
            알트 에프포 => win_close
            최소화 => win_min
            창 최소화해 줘 => win_min
            창 숨겨 => win_min
            크롬 최소화 => win_min 크롬
            크롬 내려 => win_min 크롬
            최대화 => win_max
            창 크게 해 줘 => win_max
            창 키워 줘 => win_max
            크롬 최대화해 줘 => win_max 크롬
            왼쪽으로 보내 => win_left
            창 왼쪽으로 붙여 => win_left
            창 왼쪽 반으로 => win_left
            창 오른쪽으로 보내 줘 => win_right
            크롬 오른쪽에 붙여 줘 => win_right 크롬
            다른 모니터로 보내 => win_other_mon
            저쪽 모니터로 옮겨 줘 => win_other_mon
            창 왼쪽 모니터로 보내 => win_other_mon
            크롬 다른 모니터로 보내 => win_other_mon 크롬
            다음 창 => win_next
            창 바꿔 => win_next
            다른 창으로 => win_next
            알트 탭 => win_next
            바탕 화면 => desktop
            바탕화면 보여 줘 => desktop
            창 다 내려 => desktop
            모든 창 최소화 => desktop
        """
        const val PAGE = """
            뒤로 => back
            뒤로 가 => back
            뒤로 가기 => back
            뒤로 가기 눌러 줘 => back
            이전 페이지 => back
            돌아가 => back
            뒤로 두 번 => back | back
            앞으로 가기 => forward
            다음 페이지로 => forward
            새로고침 => reload
            새로 고침 해 줘 => reload
            새로 고쳐 줘 => reload
            페이지 다시 불러와 => reload
            에프오 => reload
            전체 화면 => fullscreen
            전체화면으로 해 줘 => fullscreen
            전체 화면으로 바꿔 => fullscreen
            영상 전체 화면으로 => fullscreen
            에프십일 => fullscreen
            에프십일 눌러 => fullscreen
            전체 화면 꺼 => fullscreen
            전체 화면 해제 => fullscreen
            내려 => scroll down
            아래로 => scroll down
            아래로 내려 줘 => scroll down
            스크롤 내려 => scroll down
            화면 내려 줘 => scroll down
            조금만 내려 => scroll down #2
            많이 내려 줘 => scroll down #10
            더 내려 => scroll down
            스크롤 좀 더 내려 줘 => scroll down
            다른 이름으로 저장 눌러 => click 다른 이름으로 저장
            검색창에 아이유 써 줘 => click 검색창 | type 아이유
            다섯 칸 내려 => scroll down #5
            내려 두 번 => scroll down #2
            올려 => scroll up
            위로 => scroll up
            위로 올려 줘 => scroll up
            맨 위로 => scroll top
            맨 위로 올려 => scroll top
            맨 위로 가 줘 => scroll top
            맨 아래로 => scroll bottom
            맨 밑으로 내려 줘 => scroll bottom
            끝까지 내려 => scroll bottom
            확대 => zoom in
            화면 확대해 줘 => zoom in
            화면 키워 줘 => zoom in
            글자 크게 해 줘 => zoom in
            크게 => zoom in
            확대 두 번 => zoom in #2
            축소 => zoom out
            화면 작게 => zoom out
            글자 줄여 => zoom out
            원래 크기로 => zoom reset
            로그인 눌러 줘 => click 로그인
            로그인 버튼 눌러 => click 로그인
            확인 클릭해 줘 => click 확인
            더 보기 눌러 => click 더 보기
            장바구니에 담기 눌러 => click 장바구니에 담기
            다음이라고 써 있는 거 눌러 => click 다음
            좋아요 눌러 => click 좋아요
            광고 건너뛰어 => click 건너뛰기
            첫 번째 거 눌러 => click_n #1
            첫번째 꺼 눌러 줘 => click_n #1
            두 번째 눌러 => click_n #2
            세 번째 링크 열어 => click_n #3
            2번 눌러 => click_n #2
            셋째 거 클릭 => click_n #3
            맨 위에 있는 거 눌러 => click_n #1
            첫 번째 영상 틀어 => click_n #1
            안녕하세요라고 써 줘 => type 안녕하세요
            안녕하세요라고 입력해 줘 => type 안녕하세요
            안녕하세요 입력해 => type 안녕하세요
            오늘 하고 싶은 일이라고 적어 줘 => type 오늘 하고 싶은 일
            문 열고 나갔다라고 써 줘 => type 문 열고 나갔다
            고양이라고 써 => type 고양이
            안녕이라고 써 => type 안녕
            Hello World라고 써 줘 => type Hello World
            엔터 => key enter
            엔터 눌러 => key enter
            엔터 쳐 줘 => key enter
            엔터 두 번 눌러 => key enter #2
            엔터 세 번 => key enter #3
            줄 바꿔 줘 => key enter
            이에스씨 눌러 => key esc
            스페이스 바 눌러 => key space
            탭 키 눌러 => key tab
            아래 화살표 세 번 => key down #3
            왼쪽 화살표 눌러 => key left
            지워 => key backspace
            세 글자 지워 => key backspace #3
            백스페이스 다섯 번 => key backspace #5
            다 지워 => edit all | key backspace
            복사 => edit copy
            이거 복사해 줘 => edit copy
            컨트롤 씨 => edit copy
            붙여 넣어 => edit paste
            붙여넣기 해 줘 => edit paste
            컨트롤 브이 눌러 => edit paste
            잘라내기 => edit cut
            실행 취소 => edit undo
            되돌려 줘 => edit undo
            컨트롤 제트 => edit undo
            되돌려 두 번 => edit undo | edit undo
            다시 실행 => edit redo
            모두 선택 => edit all
            저장 => edit save
            저장해 줘 => edit save
            문서 저장해 => edit save
            인쇄해 줘 => edit print
            글씨 굵게 => edit bold
        """
        const val SOUND = """
            소리 올려 => vol up
            노트북 소리 줄여 => vol down
            볼륨 제로 => vol set #0
            소리 키워 줘 => vol up
            볼륨 높여 => vol up
            소리 크게 => vol up
            소리 좀 더 크게 해 줘 => vol up
            소리 조금만 올려 => vol up #5
            소리 많이 키워 => vol up #20
            소리 10 올려 => vol up #10
            소리 줄여 줘 => vol down
            볼륨 낮춰 줘 => vol down
            소리 작게 해 => vol down
            소리 살짝 줄여 => vol down #5
            소리 20만큼 줄여 => vol down #20
            소리 삼십으로 => vol set #30
            소리 30으로 해 줘 => vol set #30
            볼륨 50 => vol set #50
            소리 오십 퍼센트로 맞춰 줘 => vol set #50
            소리 30%로 줄여 => vol set #30
            소리 이십오로 => vol set #25
            소리 최대로 => vol set #100
            소리 절반으로 => vol set #50
            소리 꺼 => vol mute
            음소거 => vol mute
            음소거해 줘 => vol mute
            조용히 해 => vol mute
            소리 켜 => vol unmute
            음소거 해제 => vol unmute
            음소거 풀어 줘 => vol unmute
            밝기 올려 => bright up
            밝기 줄여 줘 => bright down
            화면 밝게 => bright up
            화면 어둡게 해 줘 => bright down
            밝기 절반 => bright set #50
            밝기 칠십으로 => bright set #70
            화면 밝기 최대로 => bright set #100
            재생 => media play
            재생해 줘 => media play
            영상 재생 => media play
            노래 틀어 => media play
            음악 틀어 줘 => media play
            다시 틀어 => media play
            멈춰 => media pause
            멈춰 줘 => media pause
            일시 정지 => media pause
            영상 멈춰 줘 => media pause
            영상 정지 => media pause
            노래 꺼 => media pause
            재생 버튼 눌러 => media playpause
            다음 곡 => media next
            다음 노래 틀어 줘 => media next
            노래 넘겨 => media next
            다음 영상 => media next
            이전 곡 => media prev
            앞으로 감아 => media seekf
            빨리 감기 => media seekf
            10초 앞으로 => media seekf
            십초 뒤로 => media seekb
            되감기 => media seekb
            음악 종료 => media stop
            화면 잠가 => lock
            잠금 => lock
            노트북 잠가 줘 => lock
            절전 모드 => sleep
            노트북 절전 모드로 해 줘 => sleep
            컴퓨터 재워 => sleep
            화면 캡처 => screenshot
            스크린샷 찍어 줘 => screenshot
            캡쳐해 => screenshot
            노트북 꺼 => shutdown
            컴퓨터 꺼 줘 => shutdown
            시스템 종료 => shutdown
            노트북 다시 시작해 줘 => restart
            재부팅해 => restart
            배터리 얼마나 남았어 => info battery
            배터리 얼마나 남았어? => info battery
            배터리 몇 퍼센트야 => info battery
            지금 몇 시야 => info time
            몇 시야? => info time
            와이파이 뭐야 => info wifi
            와이파이 연결됐어? => info wifi
            지금 무슨 창이야 => info window
        """
        const val PAIRS = """
            닫은 탭 열어 => tab_reopen
            탭 닫아 => tab_close
            내려 => scroll down
            창 내려 => win_min
            소리 내려 => vol down
            밝기 내려 => bright down
            올려 => scroll up
            소리 올려 => vol up
            앞으로 => forward
            앞 탭 => tab_prev
            앞으로 가져와 => 모름
            메모장 앞으로 가져와 => win_go 메모장
            유튜브 탭 => tab_go 유튜브
            유튜브 창 => win_go 유튜브
            유튜브 열어 => open 유튜브
            유튜브 창 닫아 => win_close 유튜브
            "탭 닫아"라고 써 => type 탭 닫아
            탭 닫아라고 써 줘 => type 탭 닫아
            유튜브 열어라고 써 줘 => type 유튜브 열어
            저장하고 닫아라고 써 => type 저장하고 닫아
            메모장 열고 탭 닫아라고 써 => open 메모장 | type 탭 닫아
            닫아 검색해 => search 닫아
            다음 => 무시
            다음 탭 => tab_next
            다음 창 => win_next
            다음 곡 => media next
            다음 열어 => open 다음
            다음에서 날씨 검색 => search_on 다음/날씨
            전체 화면 => fullscreen
            전체 선택 => edit all
            화면 키워 => zoom in
            창 키워 => win_max
            소리 키워 => vol up
            화면 꺼 => screen_off
            소리 꺼 => vol mute
            음악 꺼 => media pause
            크롬 꺼 => win_close 크롬
            노트북 꺼 => shutdown
            꺼 => 모름
            줌 열어 => open 줌
            줌 인 => zoom in
            설정 닫아 => win_close 설정
            탭 눌러 => key tab
            탭 두 번 넘겨 => tab_next #2
            두 번째 탭 => tab_n #2
            붙여 넣어 => edit paste
            왼쪽에 붙여 => win_left
            실행 취소 => edit undo
            취소 => 취소
            검색창 눌러 => click 검색창
        """
        const val CONTROL = """
            취소해 줘 => 취소
            아니 취소 => 취소
            그만 => 취소
            이제 그만 => 취소
            됐어 => 취소
            종료 취소 => 취소
            노트북 끄기 취소 => 취소
            재시작 취소해 => 취소
            말로 조작 꺼 => 그만듣기
            말로 조작 꺼 줘 => 그만듣기
            말로 하기 그만 => 그만듣기
            그만 들어 => 그만듣기
            이제 그만 들어 => 그만듣기
            듣지 마 => 그만듣기
            마이크 꺼 => 그만듣기
            듣기 종료 => 그만듣기
        """
        const val NOTHING = """
            탭 닫지 마
            창 닫지 마세요
            유튜브 열지 마
            노트북 끄지 마
            노트북 끄지 말고 놔둬
            탭 닫지 말아 줘
            소리 줄이지 마
            안 닫아
            탭 안 닫아도 돼
            닫으면 안 돼
            유튜브 열지 말고 네이버 검색해
            탭 닫을까
            이거 닫아?
            유튜브 열어?
            노트북 꺼?
            노트북 껐어
            창을 왜 닫아
            소리 어떻게 줄여
            탭 어떻게 닫아
            유튜브 열었어
            유튜브가 뭐야
            크롬이 왜 안 열려
            다른 탭 다 닫아
            창 전부 닫아
            파일 지워 줘
            이 파일 삭제해
            사진 다 지워
            문 닫아
            문 좀 닫아 줘
            창문 열어
            창문 닫아 줘
            마음을 열어
            불 꺼
            불 켜 줘
            에어컨 켜 줘
            에어컨 꺼
            티비 꺼
            고개를 틀어 주세요
            선풍기 틀어 줘
            전부 닫아
            비밀번호 입력해
            입 닫아
            눈 감아
            피자 시켜
            이거 내 꺼
            차에서 내려
            짐 좀 내려 줘
            학교에 가
            빨리 가자
            같이 밥 먹자
            전화 끊어
            엄마가 문 열어 줬어
            구독과 좋아요 눌러 주세요
            좋아요와 구독 부탁드립니다
            구독 좋아요 알림 설정까지 부탁드려요
            좋아요 한번 눌러 주세요
            버튼을 눌러 주세요
            오늘은 새로운 영상을 가져왔습니다
            그래서 제가 문을 열어서 봤더니
            그래서 제가 어제 유튜브를 검색해 봤거든요
            제가 어제 검색해
            자 그럼 시작해 볼게요
            여러분 안녕하세요 오늘은 크롬에 대해서 알아보겠습니다
            지금부터 영상을 재생하겠습니다
            화면을 보시면 여기 버튼이 있죠
            소리가 너무 커
            소리가 안 들려
            노래 좋다
            영상 재밌다
            컴퓨터가 느려
            노트북 새로 사고 싶다
            내일 뭐 하지
            아 배고프다
            네 알겠습니다
            감사합니다
            안녕하세요
            음
            유튜브
            크롬
            탭
            소리
            화면
            유튜브 열고 싶어
            검색해
            검색해 줘
            이거 검색해
            뭐 검색해
            눌러
            꾹 눌러
            두 번 눌러
            뭐라고 써
            이거라고 써
            열어 줘
            켜 줘
            탭 백 번 닫아
            소리 이백으로
            서른 번째 탭
            크롬 아이콘 색깔 바꿔 줘
            유튜브 열고 하늘을 날아
            탭 닫고 짜장면 시켜 줘
            컴퓨터 끄고 자
            컴퓨터 끄고 나와
            노트북 끄고
            노트북 끄고 밥 먹어
            이렇게 탭을 닫아 주시면 됩니다
            그 사람이 창을 닫고 나갔어요
            크롬을 열어서 확장 프로그램을 설치합니다
            네이버에 검색하면 나와요
            노래를 틀어 놓고 잤어
            문 열고 들어가
            가게 문 닫아
            히터 틀어 줘
            여기를 눌러 보세요
            답을 골라 보세요
            열려 있는 탭 보여 줘
            다음
            확인
            시작해
            소리 줄이고 어쩌고저쩌고
        """
        const val SILENT = """
            안녕하세요
            오늘은 새로운 영상을 가져왔습니다
            그래서 제가 문을 열어서 봤더니
            자 그럼 시작해 볼게요
            지금부터 영상을 재생하겠습니다
            감사합니다
            탭 닫지 마
            유튜브 열어?
            문 닫아
            불 켜 줘
            구독과 좋아요 눌러 주세요
            내일 뭐 하지
            컴퓨터가 느려
            유튜브 열었어
        """
        const val UNKNOWN = """
            다른 탭 다 닫아
            앞으로 가져와
            크롬 아이콘 바꿔 줘
            소리 이백으로
            유튜브 뒤집어 열어 다
            탭 이상하게 해 줘
        """
    }

    @Test
    fun examplesNeverRepeat() {
        for (now in listOf(emptyList(), VoiceIntent.examplesFor(null), VoiceIntent.examplesFor("날씨 - Chrome chrome.exe"))) {
            val (top, rest) = VoiceIntent.exampleLayout(now)
            assertEquals(now.ifEmpty { VoiceIntent.EXAMPLES[0].items }, top)
            val all = top + rest.flatMap { it.items }
            assertEquals(all.size, all.toSet().size); assertEquals((now + VoiceIntent.EXAMPLES.flatMap { it.items }).toSet(), all.toSet())
        }
    }
}
