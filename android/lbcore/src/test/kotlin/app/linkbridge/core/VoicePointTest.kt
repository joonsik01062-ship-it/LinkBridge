package app.linkbridge.core

import app.linkbridge.core.VoiceListen.Act
import app.linkbridge.core.VoiceMessages.St
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 가리키는 말, 짧은 기억, 까닭이 붙은 말, 받아쓸 글 지키기. */
class VoicePointTest {
    private fun show(r: VoiceResult) = when (r) {
        is VoiceResult.Do -> r.steps.joinToString(" + ") { s -> s.op.wire + (s.s?.let { ":" + it.replace("\n", "/") } ?: "") + (s.n?.let { "#$it" } ?: "") }
        is VoiceResult.Unknown -> if (r.say != null) "못함" else "모름"
        is VoiceResult.Ignore -> "무시"
        is VoiceResult.Cancel -> "취소"
        is VoiceResult.StopListening -> "그만듣기"
    }
    private fun all(vararg rows: Pair<String, String>, ctx: VoiceContext = VoiceContext()) =
        assertEquals(rows.joinToString("\n") { "${it.first} => ${it.second}" }, rows.joinToString("\n") { "${it.first} => ${show(VoiceRoute.route(listOf(it.first), ctx).result)}" })

    @Test fun `가리킨 자리 누르기`() = all(
        "이 버튼 눌러 줘" to "mouse:left", "그 링크 열어 줘" to "mouse:left", "이거 클릭해" to "mouse:left", "이 메뉴 눌러" to "mouse:left",
        "이 아이콘 두 번 눌러" to "mouse:double", "이거 오른쪽 클릭해" to "mouse:right", "이 버튼 누르고 새로고침해" to "mouse:left + reload",
        // 이름이나 자리를 말하면 마우스 자리로 짐작하지 않는다.
        "메뉴 눌러 줘" to "click:메뉴", "오른쪽 위에 있는 버튼 눌러" to "모름", "이거 복사해 줘" to "edit:copy", "이거 저장해" to "edit:save",
    )

    @Test fun `이거 닫아는 맨 앞 것`() {
        all("이거 닫아" to "tab_close", "이거 꺼 줘" to "tab_close", "이 창 닫아" to "win_close", ctx = VoiceContext(front = "네이버 - Chrome chrome.exe"))
        all("이거 닫아" to "win_close", "이거 꺼 줘" to "win_close", "이 탭 닫아" to "tab_close", ctx = VoiceContext(front = "제목 없음 - 메모장 notepad.exe"))
        all("이거 닫아" to "못함", "이거 꺼 줘" to "못함")
    }

    @Test fun `색으로는 못 찾는다고 말한다`() {
        for (t in listOf("파란색 버튼 눌러줘", "빨간 버튼 눌러", "네이버 열고 초록색 버튼 눌러")) assertEquals(VoicePoint.COLOR, (VoiceIntent.parse(t) as VoiceResult.Unknown).say, t)
    }

    @Test fun `이어지는 긴 말`() = all(
        "네이버 메일 들어가서 제일 위에 있는 메일 열어줘" to "open:네이버 메일 + click_n#1",
        "이 글 전체 복사해서 메모장에 붙여줘" to "edit:all + edit:copy + open:메모장 + edit:paste",
        "소리 너무 크니까 반으로 줄이고 영상 전체화면으로" to "vol:set#50 + fullscreen",
        "맨 아래로 내렸다가 다음 누르고 새로고침" to "scroll:bottom + click:다음 + reload",
    )

    // ── 기억 ──
    private var now = 1_000L
    private var turn = -1
    private val v = VoiceListen()
    private fun ran(a: List<Act>): List<Act> { a.filterIsInstance<Act.Listen>().lastOrNull()?.let { turn = it.turn }; return a }
    private fun say(s: String, c: VoiceContext = VoiceContext()): String {
        val a = ran(v.heard(turn, c, now) { VoiceRoute.route(listOf(s), it).result })
        v.running?.let { ran(v.state(VoiceMessages.State(it, 0, St.DONE, null, emptyList()), now)) }
        return a.filterIsInstance<Act.Run>().singleOrNull()?.let { show(VoiceResult.Do(it.steps, it.labels, "")) } ?: a.filterIsInstance<Act.Show>().firstOrNull()?.text ?: ""
    }

    @Test fun `다시 해 줘`() {
        ran(v.turnOn(now))
        say("소리 5 올려"); assertEquals("vol:up#5", say("다시 해 줘"))
        say("안녕하세요라고 써 줘"); assertEquals(VoicePoint.NOT_TYPING, say("다시 해 줘"))
        say("창 닫아"); assertEquals(VoicePoint.NOT_HEAVY, say("한 번 더"))
        say("새로고침"); now += VoiceListen.MEMORY_MS; assertTrue(say("다시 해 줘").startsWith("다시 할 일이 없어요"))
    }

    @Test fun `그 다음 거와 아니 두 번째 거`() {
        ran(v.turnOn(now))
        assertEquals(VoicePoint.NO_COUNT, say("그 다음 거"))
        say("첫 번째 거 눌러"); assertEquals("click_n#2", say("그 다음 거 눌러 줘")); assertEquals("click_n#3", say("다음 거 눌러"))
        assertEquals("click_n#2", say("아니 두 번째 거")); assertEquals("click_n#4", say("아니 그거 말고 네 번째 거"))
        assertEquals("media:next", say("다음 거 틀어 줘"))
        ran(v.turnOff()); ran(v.turnOn(now)); assertEquals(VoicePoint.NO_COUNT, say("그 다음 거 눌러"))
    }

    @Test fun `방금 연 거 닫아`() {
        val web = VoiceContext(front = "YouTube - Chrome chrome.exe")
        ran(v.turnOn(now))
        assertEquals(VoicePoint.NO_OPENED, say("방금 연 거 닫아"))
        say("메모장 열어"); assertEquals("win_close:메모장", say("방금 연 거 닫아 줘"))
        say("유튜브 열어"); assertEquals("tab_close", say("방금 연 거 닫아 줘", web))
        say("유튜브 열어"); assertEquals(VoicePoint.NO_OPENED, say("방금 연 거 닫아 줘"))
    }

    @Test fun `이거 해 줘는 묻고 할 일만 받는다`() {
        ran(v.turnOn(now))
        assertEquals("", say("눌러 줘").takeIf { it.startsWith("mouse") }.orEmpty())
        assertEquals(VoicePoint.ASK, say("이거 해 줘")); assertEquals("mouse:left", say("눌러 줘"))
        assertEquals(VoicePoint.ASK, say("이거 해 줘")); now += VoiceListen.ASK_MS; assertTrue(say("눌러 줘") != "mouse:left")
    }

    // ── 자연스러운 말 ──
    @Test fun `까닭과 군말과 사투리`() = all(
        "나 왓챠 볼 거야 켜 줘" to "open:왓챠", "슬랙 쓸 거니까 켜" to "open:슬랙", "업로드 버튼 어디 있어 눌러 줘" to "click:업로드", "말이 너무 빨라 속도 줄여" to "speed:down",
        "소리 쪼매 줄여 주이소" to "vol:down#5", "크롬 왼쪽으로 치워 놔" to "win_left:크롬", "아까 멈춘 데서 재생해 줘" to "media:play", "이 페이지에 환불이라고 하는 말 있나 찾아 줘" to "find:환불",
        "가만있어 봐 거시기 나무위키 열어 주쇼" to "open:나무위키", "최저임금 좀 알아봐 줘" to "search:최저임금", "스티커 메모 켜 줘" to "open:스티커 메모", "나 쿠팡플레이 볼 거야 켜 줘" to "open:쿠팡플레이",
    )

    @Test fun `받아쓸 글과 찾을 말은 그대로`() = all(
        "그 남자 그 여자라고 써 줘" to "type:그 남자 그 여자", "종로 맛집 검색해 줘" to "search:종로 맛집", "저 하늘의 별이라고 적어 줘" to "type:저 하늘의 별",
        "숙제 끝내고 나서 할 일이라고 써 줘" to "type:숙제 끝내고 나서 할 일", "유튜브에서 하나의 사랑 틀어 줘" to "search_on:유튜브/하나의 사랑 + click_n#1",
        "나 이제 갈 거니까 기다려라고 써 줘" to "type:나 이제 갈 거니까 기다려",
    )

    @Test fun `못 하는 말과 시킨 것이 아닌 말`() {
        all("오토캐드 관리자 권한으로 실행" to "못함", "도커 정보 실행" to "못함", "깃 상태 보여 줘" to "못함", "메모장 강제 종료해" to "못함", "10분 뒤에 컴퓨터 꺼" to "못함", "작업 관리자 켜 줘" to "open:작업 관리자")
        for (t in listOf("검색해 봤는데 안 나와", "검색해 볼까 말까", "별표를 눌러 주십시오", "메뉴 맨 끝에 있는 아이콘을 누르면 돼", "컴퓨터 끌까 말까", "창 닫았는데 또 떠"))
            assertTrue(VoiceIntent.parse(t) !is VoiceResult.Do, t)
    }

    @Test fun `잘못 들은 말을 고쳐 읽어서는 무거운 일을 하지 않는다`() {
        for (t in listOf("컴퓨더 거", "노트북 꺼내", "컴퓨터 껌", "창문 닫아", "탑 다 닫아")) assertNull((VoiceIntent.parse(t) as? VoiceResult.Do)?.steps?.firstOrNull(VoiceIntent::heavy), t)
    }
}
