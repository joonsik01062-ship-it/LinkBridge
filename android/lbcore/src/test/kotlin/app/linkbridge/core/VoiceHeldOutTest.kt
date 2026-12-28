package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 따로 떼어 둔 시험 말: 해석 규칙을 고치기 **전에** 적어 둔 자연스러운 말 100개와, 아무 일도 없어야 하는 말 60개.
 * `|| ` 로 나눈 것은 어느 쪽이어도 맞다. "못함"은 노트북에 없는 일이라고 솔직히 답하는 것.
 */
class VoiceHeldOutTest {
    private fun show(r: VoiceResult): String = when (r) {
        is VoiceResult.Do -> r.steps.joinToString(" | ") { s -> s.op.wire + (s.s?.let { " " + it.replace("\n", "/") } ?: "") + (s.n?.let { " #$it" } ?: "") }
        is VoiceResult.Unknown -> if (r.say != null) "못함" else "모름"
        is VoiceResult.Ignore -> "무시"
        is VoiceResult.Cancel -> "취소"
        is VoiceResult.StopListening -> "그만듣기"
    }

    private fun rows(t: String) = t.trimIndent().lines().filter { it.isNotBlank() }

    private val misses: List<String> get() = rows(SAY).mapNotNull { l ->
        val (say, want) = l.split("=>").map { it.trim() }
        val got = show(VoiceIntent.parse(say, VoiceContext()))
        if (got in want.split("||").map { it.trim() }) null else "$say\n    바람: $want\n    실제: $got"
    }
    private val leaks: List<String> get() = rows(TALK).mapNotNull { s -> show(VoiceIntent.parse(s)).takeIf { it != "무시" && it != "모름" && it != "못함" }?.let { "$s -> $it" } }

    @Test fun commands() { val m = misses; println("떼어 둔 말: ${100 - m.size}/100"); assertTrue(m.isEmpty(), "${m.size}개 틀림\n" + m.joinToString("\n")) }
    @Test fun talk() { val m = leaks; println("떼어 둔 혼잣말·영상 말: ${60 - m.size}/60"); assertTrue(m.isEmpty(), "${m.size}개가 실행됨\n" + m.joinToString("\n")) }
    @Test fun size() { assertEquals(100, rows(SAY).size); assertEquals(60, rows(TALK).size) }

    companion object {
        const val SAY = """
            유튜브 틀어 줘 => open 유튜브
            네이버 창 좀 띄워 봐 => open 네이버 || win_go 네이버
            크롬 켜서 네이버 들어가 줘 => open 크롬 | open 네이버
            구글 들어가서 오늘 환율 검색해 줘 => search_on 구글/오늘 환율
            네이버 열어서 내일 서울 날씨 찾아 줘 => search_on 네이버/내일 서울 날씨
            유튜브 가서 뉴진스 노래 틀어 줘 => search_on 유튜브/뉴진스 노래 | click_n #1
            유튜브에서 요리 영상 찾아봐 => search_on 유튜브/요리 영상
            유튜브에 백종원 김치찌개 검색 => search_on 유튜브/백종원 김치찌개
            쿠팡에서 키보드 검색해 봐 => search_on 쿠팡/키보드
            쿠팡 켜서 물티슈 검색해 줘 => search_on 쿠팡/물티슈
            넷플릭스 켜 줘 => open 넷플릭스
            카톡 좀 켜 봐 => open 카카오톡
            엑셀 하나 열어 줘 => open 엑셀
            계산기 좀 띄워 줄래 => open 계산기
            그림판 실행해 봐 => open 그림판
            받은 파일 폴더 좀 열어 줘 => open 다운로드
            사진 폴더 열어 줘 => open 사진
            와이파이 설정 창 열어 줘 => open 와이파이
            블루투스 설정으로 들어가 줘 => open 블루투스
            지도에서 서울역 검색해 줘 => search_on 네이버 지도/서울역
            구글 지도에서 근처 카페 찾아 줘 => search_on 구글 지도/근처 카페
            위키백과에서 이순신 찾아 줘 => search_on 위키백과/이순신
            파이썬 반복문 검색해 줘 => search 파이썬 반복문
            강아지 사진 찾아 줘 => search 강아지 사진
            비 오는 날 듣기 좋은 노래 틀어 줘 => search_on 유튜브/비 오는 날 듣기 좋은 노래 | click_n #1
            새 탭 하나만 열어 줘 => tab_new
            탭 하나 닫아 줘 => tab_close
            보던 탭 닫아 줘 => tab_close
            아까 닫은 탭 다시 열어 줘 => tab_reopen
            방금 닫은 거 다시 켜 줘 => tab_reopen
            옆에 있는 탭으로 가 줘 => tab_next
            다음 탭으로 가 봐 => tab_next
            이전 탭으로 돌아가 줘 => tab_prev
            맨 마지막 탭으로 가 줘 => tab_last
            두 번째 탭으로 옮겨 줘 => tab_n #2
            네 번째 탭 열어 줘 => tab_n #4
            네이버 탭으로 돌아가 => tab_go 네이버
            이 창 좀 내려 줘 => win_min
            창 제일 크게 해 줘 => win_max
            이 창 오른쪽으로 밀어 줘 => win_right
            크롬 왼쪽에 놔 줘 => win_left 크롬
            엑셀 닫아 줘 => win_close 엑셀
            카톡 꺼 줘 => win_close 카카오톡
            지금 창 닫아 줘 => win_close
            다른 창으로 넘어가 줘 => win_next
            바탕 화면으로 가 줘 => desktop
            창 전부 내려 줘 => desktop
            메모장 맨 앞으로 띄워 줘 => win_go 메모장
            뒤로 좀 가 줘 => back
            이전 화면으로 돌아가 줘 => back
            페이지 새로고침해 줘 => reload
            화면 좀 아래로 내려 봐 => scroll down
            조금 더 내려 줘 => scroll down #2
            밑으로 쭉 내려 => scroll down #10
            조금만 위로 올려 줘 => scroll up #2
            페이지 맨 위로 올라가 줘 => scroll top
            글자 좀 더 크게 해 줘 => zoom in
            화면 조금 축소해 줘 => zoom out
            전체 화면으로 봐 줘 => fullscreen
            전체 화면 좀 해 줘 => fullscreen
            전체 화면에서 나가 줘 => fullscreen
            로그인 버튼 좀 눌러 줘 => click 로그인
            확인 눌러 줘 => click 확인
            다음 버튼 눌러 => click 다음
            첫 번째 영상 눌러 줘 => click_n #1
            세 번째 거 틀어 줘 => click_n #3
            맨 위에 있는 거 눌러 줘 => click_n #1
            반갑습니다라고 적어 줘 => type 반갑습니다
            내일 세 시에 만나자고 써 줘 => type 내일 세 시에 만나자
            검색창에 날씨라고 써 줘 => click 검색창 | type 날씨
            엔터 쳐 줘 => key enter
            엔터 한 번 눌러 줘 => key enter
            이거 복사해 줘 => edit copy
            여기에 붙여넣어 줘 => edit paste
            방금 한 거 취소해 줘 => 취소 || edit undo
            다시 되돌려 줘 => edit undo
            파일 저장해 줘 => edit save
            소리 좀 줄여 줘 => vol down
            소리 조금만 키워 줘 => vol up #5
            볼륨 오십으로 해 줘 => vol set #50
            소리 최대로 해 줘 => vol set #100
            소리 좀 꺼 줄래 => vol mute
            화면 좀 밝게 해 줘 => bright up
            밝기 조금만 낮춰 줘 => bright down #5
            영상 잠깐 멈춰 줘 => media pause
            다시 재생해 줘 => media play
            다음 노래로 넘겨 줘 => media next
            이전 노래 틀어 줘 => media prev
            십 초 앞으로 가 줘 => media seekf
            광고 건너뛰어 줘 => click 건너뛰기
            화면 캡처해 줘 => screenshot
            노트북 잠가 줘 => lock
            컴퓨터 좀 꺼 줘 => shutdown
            노트북 다시 시작해 줘 => restart
            배터리 몇 프로야 => info battery
            지금 몇 시야 => info time
            유튜브 열고 소리 좀 키워 줘 => open 유튜브 | vol up
            메모장 켜서 장보기 목록이라고 써 줘 => open 메모장 | type 장보기 목록
            영상 멈추고 소리 끄고 화면 잠가 줘 => media pause | vol mute | lock
            이제 그만 들어 => 그만듣기
        """
        const val TALK = """
            여러분 안녕하세요 오늘은 파이썬을 배워 볼게요
            이제 창을 닫으시면 됩니다
            프로그램을 종료합니다
            잠시 후 시스템이 종료됩니다
            컴퓨터를 껐다가 켜 보세요
            컴퓨터를 종료하십시오
            창을 모두 닫으세요
            작업을 저장하고 프로그램을 종료하세요
            구독과 좋아요 부탁드립니다
            알림 설정까지 꼭 눌러 주세요
            오늘 수업은 여기서 끝내겠습니다
            숙제 다 끝냈어
            수업 끝내자
            회의 종료
            통화 종료할게
            경기 종료되었습니다
            게임 그만하고 자자
            엄마 나 이제 잘게
            밥 먹으러 가자
            문 좀 닫아 줘
            창문 닫아 줘
            불 좀 꺼 줘
            에어컨 꺼 줘
            티비 좀 꺼
            휴대폰 좀 꺼 줘
            냉장고 문 닫아
            책 좀 덮어 줘
            물 좀 가져와 줘
            저기 리모컨 좀 줘
            이거 얼마야
            이거 어떻게 하는 거야
            컴퓨터가 왜 이렇게 느리지
            노트북 배터리가 없네
            유튜브 보다가 잠들었어
            어제 유튜브에서 봤는데 진짜 웃겼어
            크롬이 자꾸 꺼져
            소리가 왜 안 나오지
            화면이 너무 예쁘다
            내가 검색해 볼게
            네이버에 나오더라
            탭이 너무 많네
            탭 닫지 마
            아직 끄지 마
            저장 안 하고 껐어
            컴퓨터 끄고 잘 거야
            컴퓨터 끄고 와
            이따가 컴퓨터 꺼야지
            나중에 노트북 꺼 줘야 해
            컴퓨터 꺼도 돼
            컴퓨터 꺼졌어
            잠깐만 기다려 봐
            전화 왔다 끊어 봐
            문제를 하나 풀어 보겠습니다
            다음 문제로 넘어가겠습니다
            화면을 보시면 버튼이 있죠
            여기를 클릭하시면 창이 열립니다
            이 버튼을 누르면 재생됩니다
            재시작하시겠습니까
            업데이트를 위해 컴퓨터를 다시 시작하십시오
            이만 끝내자 피곤하다
        """
    }
}
