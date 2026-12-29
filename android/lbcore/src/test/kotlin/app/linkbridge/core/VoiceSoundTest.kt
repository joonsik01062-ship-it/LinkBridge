package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 음성 인식기가 갈라 적거나 소리대로 적은 말([VoiceSound])과 자주 쓰는 짧은 말투. */
class VoiceSoundTest {
    private val none = VoiceContext()
    private fun show(r: VoiceResult) = if (r !is VoiceResult.Do) "-" else r.steps.joinToString(" + ") { s -> s.op.wire + (s.s?.replace("\n", "/")?.let { ":$it" } ?: "") + (s.n?.let { "#$it" } ?: "") }
    private fun results(x: String) = listOf(VoiceIntent.parse(x, none), VoiceRoute.route(listOf(x), none).result, VoiceRoute.route(listOf("이지스야 $x"), none).result)
    private fun does(table: String) = assertEquals("", table.trimIndent().lines().filter { it.isNotBlank() }.flatMap { l -> val (x, want) = l.split(" => "); results(x).map(::show).filter { it != want }.map { "$x -> $it (바란 것 $want)" } }.joinToString("\n"))

    @Test fun `갈라지거나 소리대로 적힌 말을 알아듣는다`() = does("""
        유 튜부 열어 줘 => open:유튜브
        유투 브 켜 줘 => open:유튜브
        메모 짱 켜 줘 => open:메모장
        매모장 열어 줘 => open:메모장
        계산 기 열어 줘 => open:계산기
        개산기 켜 줘 => open:계산기
        내이 버 열어 줘 => open:네이버
        크 롬 켜 줘 => open:크롬
        디스 코드 열어 줘 => open:디스코드
        카카오 톡 켜 줘 => open:카카오톡
        넷 플릭스 틀어 줘 => open:넷플릭스
        파워 포인트 열어 줘 => open:파워포인트
        그림 판 열어 줘 => open:그림판
        볼 륨 올려 줘 => vol:up
        볼륨 올려조 => vol:up
        볼름 줄여 줘 => vol:down
        소리 주려 줘 => vol:down
        소리 키 워 줘 => vol:up
        음 소거 해 줘 => vol:mute
        볼륨 오 십으로 해 줘 => vol:set#50
        밝 기 올려 줘 => bright:up
        발기 낮춰 줘 => bright:down
        화면 밝게 해 조 => bright:up
        화면 캡 처 해 줘 => screenshot
        화면 켑처해 줘 => screenshot
        스크린 샷 찌거 줘 => screenshot
        전채 화면으로 해 줘 => fullscreen
        전체 화 면 해 줘 => fullscreen
        새로 고 침 해 줘 => reload
        세로 고침 해 줘 => reload
        새 탭 여러 줘 => tab_new
        세 탭 열어 줘 => tab_new
        이 텝 닫아 줘 => tab_close
        다음 탭 으로 가 줘 => tab_next
        닫은 탭 다시 여러 줘 => tab_reopen
        아래 로 내려 줘 => scroll:down
        스크 롤 내려 줘 => scroll:down
        위로 올려 조 => scroll:up
        맨 미트로 내려 줘 => scroll:bottom
        멘 위로 올려 줘 => scroll:top
        뒤 로 가기 => back
        뒤로 가 기 해 줘 => back
        앞으 로 가기 => forward
        붙여 넣 기 해 줘 => edit:paste
        붙혀넣기 해 줘 => edit:paste
        복 사 해 줘 => edit:copy
        되 돌리기 해 줘 => edit:undo
        대돌리기 해 줘 => edit:undo
        저 장해 줘 => edit:save
        전체 선 택 해 줘 => edit:all
        영상 멈 춰 줘 => media:pause
        영상 멈처 줘 => media:pause
        영상 재 생해 줘 => media:play
        다음 영상 트러 줘 => media:next
        자 막 켜 줘 => caption:on
        일 점 오 배속으로 해 줘 => speed_set#150
        배속 올려조 => speed:up
        화면 확 대해 줘 => zoom:in
        화면 축 소해 줘 => zoom:out
        창 최소 화해 줘 => win_min
        창 최대와 해 줘 => win_max
        창 왼 쪽으로 보내 줘 => win_left
        창 오른 쪽에 붙여 줘 => win_right
        바탕 화 면 보여 줘 => desktop
        확인 눌러조 => click:확인
        로그 인 눌러 줘 => click:로그인
        세 번 째 거 눌러 줘 => click_n#3
        오늘 날씨 검 색해 줘 => search:오늘 날씨
        유 튜브에서 고양이 영상 검색해 줘 => search_on:유튜브/고양이 영상
        네이 버에서 환율 검색해 줘 => search_on:네이버/환율
        엔 터 쳐 줘 => key:enter
        유투부 켜고 볼 륨 올려 줘 => open:유튜브 + vol:up
        유 튜브 열어 줘 => open:유튜브
        유투부 켜 줘 => open:유튜브
        유투 부 여러 줘 => open:유튜브
        메모 장 열어 줘 => open:메모장
        네 이버 켜 줘 => open:네이버
        인스타 그램 열어 줘 => open:인스타그램
        구 글 열어 줘 => open:구글
        그림빤 켜 줘 => open:그림판
        엑 셀 열어 줘 => open:엑셀
        볼 륨 키워 줘 => vol:up
        볼름 낮춰 줘 => vol:down
        소리 줄 여 줘 => vol:down
        소 리 줄여 줘 => vol:down
        음소 거 해 줘 => vol:mute
        화면 발께 해 줘 => bright:up
        밝 기 줄여 줘 => bright:down
        화면 캡쳐 해 줘 => screenshot
        캡 쳐 해 줘 => screenshot
        전체화 면으로 해 줘 => fullscreen
        새 로고침 해 줘 => reload
        새로고 침해 줘 => reload
        새 텝 열어 줘 => tab_new
        새 탭 열 어 줘 => tab_new
        이 탭 다다 줘 => tab_close
        이전 텝으로 가 줘 => tab_prev
        스 크롤 내려 줘 => scroll:down
        아래로 내려조 => scroll:down
        뒤로 가 줘 => back
        뒤로 도라가 줘 => back
        부쳐 넣기 해 줘 => edit:paste
        복싸해 줘 => edit:copy
        되돌 리기 해 줘 => edit:undo
        저 장 해 => edit:save
        영상 정 지해 줘 => media:pause
        동영 상 멈춰 줘 => media:pause
        제생해 줘 => media:play
        이전 영상 트러 줘 => media:prev
        자 막 꺼 줘 => caption:off
        이 배 속으로 해 줘 => speed_set#200
        일 점 이 오 배속으로 해 줘 => speed_set#125
        확 대 해 줘 => zoom:in
        창 최소와 해 줘 => win_min
        최 대화해 줘 => win_max
        창 왼쪼그로 보내 줘 => win_left
        취 소 눌러 줘 => click:취소
        두 번째 거 늘러 줘 => click_n#2
        다섯 번 째 거 눌러 줘 => click_n#5
        파이썬 검 색해 줘 => search:파이썬
        유투 브에서 게임 검색해 줘 => search_on:유튜브/게임
        네이 버에서 오늘 날씨 차자 줘 => search_on:네이버/오늘 날씨
        아래로 쭉 내려 조 => scroll:down#10
        소리 삼 십으로 맞춰 줘 => vol:set#30
        크 롬 켜고 새 텝 열어 줘 => open:크롬 + tab_new
        인스 타 켜 줘 => open:인스타그램
        지 메일 열어 줘 => open:지메일
        네이 버 드러가 줘 => open:네이버
        계산기 여러조 => open:계산기
        워 드 켜 줘 => open:워드
        설 정 열어 줘 => open:설정
        줌 여러 줘 => open:줌
        카 톡 열어 줘 => open:카카오톡
        티 스토리 열어 줘 => open:티스토리
        소리 올 려 줘 => vol:up
        소리 크 게 해 줘 => vol:up
        볼 륨 좀 낮 춰 줘 => vol:down
        화면 발 께 해 줘 => bright:up
        밝끼 올려 줘 => bright:up
        스크 로 내려 줘 => scroll:down
        스크롤 올 려 줘 => scroll:up
        맨 위 로 가 줘 => scroll:top
        맨 아래 로 가 줘 => scroll:bottom
        전 체 화면 켜 줘 => fullscreen
        전체 화 면 꺼 줘 => fullscreen
        이 전 탭으로 가 줘 => tab_prev
        텝 닫 아 줘 => tab_close
        새 창 여러 줘 => win_new
        다음 창 으로 가 줘 => win_next
        다 음 곡 틀어 줘 => media:next
        노래 멈 처 줘 => media:pause
        일시 정 지 해 줘 => media:pause
        다시 실 행 해 줘 => edit:redo
        잘라 내기 해 줘 => edit:cut
        인 쇄 해 줘 => edit:print
        검 색창 눌러 줘 => click:검색창
        다음 버 튼 눌러 줘 => click:다음
        첫 번 째 영상 눌러 줘 => click_n#1
        이 에스 씨 눌러 줘 => key:esc
        스페 이스 눌러 줘 => key:space
        글 씨 크게 해 줘 => zoom:in
        글씨 크 게 해 줘 => zoom:in
        속 도 올려 줘 => speed:up
        십 초 아프로 가 줘 => media:seekf
        십 초 뒤 로 가 줘 => media:seekb
        바 탕화면 보여 줘 => desktop
    """)

    @Test fun `자주 쓰는 짧은 말투`() = does("""
        소리 좀만 줄여 => vol:down#5
        맨 처음으로 가 => scroll:top
        탭 닫아 줘 이거 => tab_close
        전체 화면 나가 줘 => fullscreen
        스크롤 천천히 내려 줘 => scroll:down
        소리 완전 꺼 줘 => vol:mute
        유튜브 홈으로 가 줘 => open:유튜브
        화살표 아래로 눌러 => key:down
        영상 두 배로 틀어 줘 => speed_set#200
        좀 더 크게 볼래 => zoom:in
        새로 고침 좀 때려 줘 => reload
    """)

    @Test fun `비슷해 보여도 시킨 일이 아니면 하지 않는다`() {
        val bad = """
            컴퓨터 꺼내 줘
            노트 북 꺼내 놨어
            저장 안 하고 꺼진 거 있지
            전원 꺼진 줄 알았어
            모두 다 다쳤대
            매일 보내 달래
            문자 보냈어
            다 지워졌어
            지우 개 어디 있어
            지우가 다 했어
            보 내지 마
            컴퓨터 끄 지 마
            컴 퓨터 껐다 켰다 했어
            다시 시작하는 마음으로
            창문 다 다다 줘
            꺼 내 줘 이거
            크롬 도금 해 줘
            세 탭이나 켜 놨네
            컴퓨터 꺼 지는 줄
            여러 개 줘
            복사기 어디 있어
            저장고 문 열어 줘
            전채 요리 줘
            밥 다 먹었어
            볼 살 빼고 싶어
            확인 했어
            그림 판매 하는 곳
            크로마키 하고 싶어
            이 전화기 새로 산 거야
            소 리지르지 마
            복 싸 들고 와
            창 밖에 눈 와
            지 우 개 좀 줘
            보 내 줘 나 좀
            꺼 져
            불 꺼 조
            다 다쳤어
            조 금만 기다려
            전 화 받아 줘
            새로 산 옷 어때
            영 상 의 학과 어디야
            여러 분 안녕하세요
            다시 시 작해 줘
            모든 탭 다 다다 줘
            크롬 다다 줘
        """.trimIndent().lines().flatMap { x -> results(x).filter { it is VoiceResult.Do }.map { "$x -> ${show(it)}" } }
        assertEquals("", bad.joinToString("\n"))
    }

    @Test fun `짐작으로는 끄거나 닫거나 지우지 않는다`() {
        for (x in listOf("크롬 다다 줘", "모든 탭 다 다다 줘", "컴 퓨타 꺼 조", "한 글 짜 지 워 조", "크 롬 다다 조")) for (r in results(x))
            assertEquals(false, r is VoiceResult.Do && r.steps.any { VoiceIntent.heavy(it) || it.op == VoiceOp.KEY }, "$x -> ${show(r)}")
    }

    @Test fun `화면의 단추 이름과 찾을 말은 고치지 않는다`() = does("""
        블로그 클릭해 줘 => click:블로그
        더 보기 눌러 줘 => click:더 보기
        날씨 탭으로 돌아가 => tab_go:날씨
        전채 요리 검색해 줘 => search:전채 요리
        유 튜브에서 볼 륨 검색해 줘 => search_on:유튜브/볼 륨
    """)

    @Test fun `소리가 같으면 같은 꼴`() {
        for ((a, b) in listOf("틀어" to "트러", "열어" to "여러", "닫아" to "다다", "찍어" to "찌거", "밑으로" to "미트로", "밝기" to "발끼", "붙여" to "부쳐", "밝게" to "발께", "캡처" to "캡쳐")) assertEquals(VoiceSound.of(a), VoiceSound.of(b), "$a $b")
        for (x in listOf("번호 지웠어", "크롬 열어 줘", "이전 탭으로 가 줘", "오늘 뭐 먹지", "")) assertNull(VoiceSound.mend(x), x)
    }
}
