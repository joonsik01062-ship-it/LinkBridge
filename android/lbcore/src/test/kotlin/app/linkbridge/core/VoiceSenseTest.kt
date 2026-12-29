package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** 사람처럼 말하기([VoiceSense]): 돌려 말하기, 고쳐 말하기, 줄임말·여럿. 되는 말만큼 "비슷하지만 하면 안 되는 말"도 둔다. */
class VoiceSenseTest {
    private val none = VoiceContext()
    private fun show(r: VoiceResult) = if (r !is VoiceResult.Do) "-" else r.steps.joinToString(" + ") { s -> s.op.wire + (s.s?.replace("\n", "/")?.let { ":$it" } ?: "") + (s.n?.let { "#$it" } ?: "") }
    private fun parse(x: String) = VoiceIntent.parse(x, none)
    private fun route(x: String) = VoiceRoute.route(listOf(x), none).result

    /** 한 줄에 "말 => 일". 바로 풀 때와 이름을 안 부르고 말할 때가 같아야 한다. */
    private fun does(table: String) {
        val bad = table.trimIndent().lines().filter { it.isNotBlank() }.flatMap { l ->
            val (x, want) = l.split(" => ")
            listOf("parse" to parse(x), "route" to route(x)).filter { show(it.second) != want }.map { "${it.first}: $x -> ${show(it.second)} (바란 것 $want)" }
        }
        assertEquals("", bad.joinToString("\n"))
    }

    private fun nothing(table: String) {
        val bad = table.trimIndent().lines().filter { it.isNotBlank() }.flatMap { x -> listOf(parse(x), route(x)).filter { it is VoiceResult.Do }.map { "$x -> ${show(it)}" } }
        assertEquals("", bad.joinToString("\n"))
    }

    @Test fun `돌려 말하기`() = does("""
        아 눈 아파 화면 왜 이렇게 환해 => bright:down
        화면이 너무 침침해서 잘 안 보여 => bright:up
        글자가 깨알 같아서 못 읽겠어 => zoom:in
        할머니도 보게 글씨 좀 큼직하게 해줘 => zoom:in
        아기 자니까 소리 좀 살살 => vol:down
        영상 소리가 너무 작아서 뭐라는지 모르겠어 => vol:up
        귀청 떨어지겠다 => vol:down
        강의가 너무 늘어져서 졸려 => speed:up
        이 사람 말이 너무 빨라 좀 천천히 => speed:down
        일본어라 하나도 못 알아듣겠어 => caption:on
        자막 때문에 화면이 안 보여 => caption:off
        택배 왔다 영상 잠깐 세워놔 => media:pause
        또 광고야 빨리 넘겨 => click:건너뛰기
        이 부분 봤던 거야 건너뛰자 => media:seekf
        앗 못 들었어 한 번만 다시 => media:seekb
        사이트가 먹통이네 다시 열어봐 => reload
        이 페이지 다 봤어 이제 필요 없어 => tab_close
        실수로 탭 닫았어 다시 살려줘 => tab_reopen
        나 잠깐 나갔다 올게 아무도 못 보게 해 둬 => lock
        심심한데 그림 그리는 거 하나 켜줘 => open:그림판
        밤인데 화면이 너무 환하네 => bright:down
        화면 좀 덜 눈부시게 해줘 => bright:down
        화면이 왜 이렇게 어두컴컴해 => bright:up
        눈이 나빠서 글씨가 안 보여 => zoom:in
        여기 글자 너무 작다 잘 안 보이네 => zoom:in
        글씨가 너무 커서 답답해 => zoom:out
        지금 도서관이야 조용히 좀 => vol:down
        아 시끄러워 귀 아파 => vol:down
        하나도 안 들려 소리가 너무 작아 => vol:up
        회의 들어가야 되니까 소리 안 나게 해줘 => vol:mute
        설명이 너무 느리다 답답하네 => speed:up
        말이 빨라서 뭐라는지 하나도 모르겠어 => speed:down
        안 들리니까 자막이라도 보자 => caption:on
        잠깐 전화 좀 받을게 노래 멈춰봐 => media:pause
        밥 다 먹었다 아까 거 마저 보자 => media:play
        광고 지겨워 좀 넘기자 => click:건너뛰기
        이 노래 질린다 다른 거 틀어줘 => media:next
        오프닝은 건너뛰자 => media:seekf
        뭐라 그랬어 다시 틀어봐 => media:seekb
        영상이 너무 작아서 답답해 => fullscreen
        페이지가 안 열려 다시 해봐 => reload
        누가 온다 이 창 좀 가려줘 => win_min
        창이 너무 좁아 크게 해줘 => win_max
        창이 너무 많다 다 치워줘 => desktop
        이 장면 친구 보여주게 찍어줘 => screenshot
        방금 지운 거 원래대로 해줘 => edit:undo
        혹시 날아갈까 봐 그러는데 저장해 줘 => edit:save
        지금 탭 이제 안 볼래 => tab_close
        아까 보던 페이지로 가자 => back
        내려받은 거 어디 있지 좀 열어줘 => open:다운로드
        화면이 너무 눈부셔 밤이라 그런가 => bright:down
        글씨가 개미만 해서 하나도 안 보여 => zoom:in
        엄마 주무신다 조용히 좀 => vol:down
        뭐라는지 하나도 안 들려 => vol:up
        햇빛 때문에 화면이 시커멓게 보여 => bright:up
        방금 쓴 거 없던 일로 해줘 => edit:undo
        아까 그 페이지로 돌려놔 => back
        이 광고 언제 끝나 좀 넘겨 => click:건너뛰기
        인트로 너무 길다 좀 지나가자 => media:seekf
        방금 뭐라고 했지 다시 들려줘 => media:seekb
        말이 너무 느려서 답답해 => speed:up
        설명이 너무 빨라서 못 따라가겠어 => speed:down
        영어라 뭔 소린지 모르겠다 글자로 좀 보여줘 => caption:on
        밑에 글자가 화면 가려서 거슬려 => caption:off
        영상 좀 크게 꽉 차게 보자 => fullscreen
        나 화장실 갔다 올게 영상 잠깐만 => media:pause
        다녀왔어 이제 이어서 보자 => media:play
        댓글 뭐라고 달렸나 보게 좀 내려가 봐 => scroll:down
        제목 다시 보게 맨 꼭대기로 가자 => scroll:top
        페이지가 멈춘 것 같은데 다시 불러와 봐 => reload
        엄마 온다 게임 화면 숨겨 => win_min
        창이 왜 이렇게 쪼그매 크게 펴줘 => win_max
        창이 너무 많아서 정신없어 싹 다 내려 => desktop
        이 화면 친구한테 보여주게 사진으로 남겨줘 => screenshot
        나 자리 비울 건데 누가 못 보게 해놔 => lock
        코드 날아가면 안 되니까 챙겨 둬 => edit:save
        이 탭은 이제 볼일 없어 => tab_close
        앗 방금 닫은 탭 도로 살려줘 => tab_reopen
        옆에 있는 탭으로 넘어가 봐 => tab_next
        코드랑 영상이랑 나란히 놓고 보고 싶어 => win_left:비주얼 스튜디오 코드 + win_right:유튜브
        궁금한데 마인크래프트 네더 포탈 어떻게 만드는지 찾아봐 => search:마인크래프트 네더 포탈 어떻게 만드는지
        심심한데 침착맨 영상이나 볼까 틀어줘 => search_on:유튜브/침착맨 영상 + click_n#1
        계산할 게 좀 있는데 계산하는 거 띄워줘 => open:계산기
        파이썬 짜야 되니까 코드 쓰는 프로그램 켜줘 => open:비주얼 스튜디오 코드
        간단하게 뭐 좀 적을 데 없나 하나 띄워줘 => open:메모장
        다운받은 거 어디 갔지 폴더 좀 보여줘 => open:다운로드
        글자가 너무 커져서 화면에 다 안 들어와 => zoom:out
        소리가 아예 안 나왔으면 좋겠어 수업 중이야 => vol:mute
    """)

    @Test fun `고쳐 말하기와 군말은 마지막에 바란 것만`() = does("""
        구글 아니 네이버 열어줘 => open:네이버
        소리 키워 아니 줄여줘 => vol:down
        두 번째 탭 아니다 세 번째 탭으로 가 => tab_n#3
        창 왼쪽으로 보내 아니 오른쪽 => win_right
        메 메모장 아니 계산기 켜줘 => open:계산기
        유튜브에서 뉴진스 노래 아니 아이브 노래 틀어줘 => search_on:유튜브/아이브 노래 + click_n#1
        위로 올려 아 아니 아래로 => scroll:down
        그 뭐지 그 디스코드 좀 켜봐 => open:디스코드
        두 배속 말고 일점오 배속으로 해줘 => speed_set#150
        소리 크게 아니 작게 해줘 => vol:down
        소리 이십 아니 삼십으로 맞춰줘 => vol:set#30
        자막 켜 아 아니다 꺼줘 => caption:off
        다음 곡 아니 이전 곡 틀어줘 => media:prev
        새 새 탭 하나 열어줘 => tab_new
        그니까 그 뭐더라 계산기 켜줘 => open:계산기
        이십 초 앞으로 아니 삼십 초 => seek:forward#30
        크롬 닫지 말고 내려줘 => win_min:크롬
        유튜브 아니 아니 트위치 켜줘 => open:트위치
        어 그 뭐냐 그거 메모장 메모장 켜줘 => open:메모장
        소리 올려 아 아니다 내려 => vol:down
        음 두 번째 아니 세 번째 거 눌러줘 => click_n#3
        구글에 어 음 피파 아니 이에이 에프씨 검색해줘 => search_on:구글/이에이 에프씨
        그 그 그 크 크롬 좀 켜봐 => open:크롬
        닫아 아 잠깐 닫지 말고 그냥 내려놔 => win_min
        네이버에 아 네이버 말고 유튜브에 브롤스타즈 쳐줘 => search_on:유튜브/브롤스타즈
        그니까 어 화면을 좀 저기 뭐지 크게 해봐 => zoom:in
        십 초 아니다 삼십 초 뒤로 돌려줘 => seek:back#30
        오른쪽에 붙여 아니 왼쪽 왼쪽 => win_left
        저장하고 꺼 아 저장만 해 끄지는 말고 => edit:save
        이거 이거 좀 이거 멈춰봐 영상 => media:pause
        안녕이라고 써 아니 하이라고 써줘 => type:하이
        있잖아 저기 그 새 탭 있지 그거 하나만 열어줘 => tab_new
        밝게 해줘 아 너무 밝을라나 그냥 조금만 밝게 => bright:up#5
        스크롤 어 위로 아 위 말고 아래로 => scroll:down
        에스파 노래 틀어줘 음 아니다 뉴진스로 하자 => search_on:유튜브/뉴진스 노래 + click_n#1
        어 그러니까 내 말은 탭 말고 창을 닫으라고 => win_close
        일 점 이 오 배 아니 그냥 두 배속으로 가자 => speed_set#200
        복사 아 복사 말고 잘라내기 해줘 => edit:cut
    """)

    @Test fun `줄임말과 잘못 받아 적힌 말`() = does("""
        네이버 ㄱㄱ => open:네이버
        스샷 한 장만 찍어줘 => screenshot
        이거 복붙 좀 => edit:copy + edit:paste
        밝기 이빠이 올려줘 => bright:set#100
        유툽에서 슬라임 만들기 찾아줘 => search_on:유튜브/슬라임 만들기
        인스타 들가자 => open:인스타그램
        전체화면 ㄱㄱ => fullscreen
        뮤트 ㄱㄱ => vol:mute
        새로고침 고고 => reload
        디코 켜바 => open:디스코드
        유튭 ㄱㄱ => open:유튜브
        전체 하면으로 해줘 => fullscreen
        스샷 하나만 => screenshot
        브코 켜줘 코딩하게 => open:비주얼 스튜디오 코드
        디코 좀 켜봐 => open:디스코드
        새로 고침이 해조 => reload
        복붙해줘 이거 => edit:copy + edit:paste
        마크 쉐이더 유툽에 검색 => search_on:유튜브/마크 쉐이더
        볼륨 이빠이 올려 => vol:set#100
        넷플 들어가자 => open:넷플릭스
        크론 열어 줘 => open:크롬
        배속 좀 땡겨줘 => speed:up
        자망 켜 줘 => caption:on
        네입어에 수행평가 주제 검색해 줘 => search_on:네이버/수행평가 주제
        음소고 해줘 => vol:mute
        챗지피티 말고 재미나이 켜 줘 => open:제미나이
        짤 하나 찾아줘 고양이 짤 => search:고양이 짤
        메모짱 띠어 줘 => open:메모장
        뒤로가기 연타 세 번 => back + back + back
    """)

    @Test fun `여럿 시키기`() = does("""
        소리 줄이고 밝기도 좀 낮춰줘 => vol:down + bright:down
        메모장은 왼쪽 크롬은 오른쪽으로 보내 => win_left:메모장 + win_right:크롬
        영상 멈추고 이 장면 사진으로 저장해줘 => media:pause + screenshot
        궁금한데 화산 폭발 이유 좀 찾아줘 => search:화산 폭발 이유
        세 번째 거 누르고 확인도 눌러줘 => click_n#3 + click:확인
        저장하고 이 창 좀 숨겨 => edit:save + win_min
        전체화면으로 하고 자막도 켜줘 => fullscreen + caption:on
        새로고침하고 맨 꼭대기로 가자 => reload + scroll:top
        메모장 열고 우유라고 써 => open:메모장 + type:우유
        말이 느려 배속 좀 올려 => speed:up
        음소거하고 새 탭 하나 띄워 => vol:mute + tab_new
        네이버랑 유튜브 둘 다 열어줘 => open:네이버 + open:유튜브
        크롬이랑 메모장 나란히 놓고 볼래 => win_left:크롬 + win_right:메모장
        십 초 뒤로 갔다가 다시 재생 => media:seekb + media:play
        소리랑 밝기 둘 다 줄여줘 => vol:down + bright:down
        크롬 왼쪽 메모장 오른쪽 => win_left:크롬 + win_right:메모장
        영상 멈추고 화면 눈부시니까 밝기 줄여줘 => media:pause + bright:down
        자막 켜고 말이 너무 빠르니까 천천히 => caption:on + speed:down
        유튜브 켜서 아이브 신곡 찾아줘 => search_on:유튜브/아이브 신곡
        메모장 열고 오늘 할 일이라고 써줘 => open:메모장 + type:오늘 할 일
        크롬 켜고 네이버 들어가서 내일 날씨 쳐봐 => open:크롬 + search_on:네이버/내일 날씨
        소리 좀 키우고 전체화면으로 해줘 => vol:up + fullscreen
        영상 멈추고 화면 캡처해 => media:pause + screenshot
        맨 위로 올라가서 새로고침 한번 해줘 => scroll:top + reload
        이거 저장하고 창 닫아 => edit:save + win_close
        전부 선택해서 복사한 다음에 메모장에 붙여넣어 => edit:all + edit:copy + open:메모장 + edit:paste
        유튜브에서 파이썬 기초 강의 검색하고 첫 번째 거 틀어 => search_on:유튜브/파이썬 기초 강의 + click_n#1
        디스코드 끄고 스팀 켜줘 => win_close:디스코드 + open:스팀
        자막 켜고 속도 일점오 배로 => caption:on + speed_set#150
        밝기 줄이고 소리도 같이 줄여 줘 밤이야 => bright:down + vol:down
        세 번째 영상 누르고 십 초 앞으로 가 => click_n#3 + media:seekf
        이 탭 닫고 옆 탭 새로고침해 => tab_close + tab_next + reload
        크롬은 왼쪽 브이에스코드는 오른쪽에 놔줘 => win_left:크롬 + win_right:비주얼 스튜디오 코드
        검색창 누르고 로블록스 치고 엔터 => click:검색창 + type:로블록스 + key:enter
        뒤로 두 번 가고 조금만 내려봐 => back + back + scroll:down#2
        메모장에 안녕하세요 쓰고 엔터 치고 반갑습니다도 써 => open:메모장 + type:안녕하세요 + key:enter + type:반갑습니다
        로그인 버튼 눌러 그리고 화면 좀 확대해줘 => click:로그인 + zoom:in
        깃허브 들어가서 저장소 버튼 있으면 눌러봐 => open:깃허브 + click:저장소
        영상 끄고 유튜브 탭 닫고 바탕화면 보여줘 => media:pause + tab_go:유튜브 + tab_close + desktop
        마지막 글자 지우고 물음표 넣어줘 => key:backspace + type:?
        네이버 웹툰 켜고 쭉 내려줘 => open:네이버 웹툰 + scroll:down#10
        계산기랑 메모장 둘 다 띄워 => open:계산기 + open:메모장
        음소거하고 유튜브는 내려놔 => vol:mute + win_min:유튜브
        구글에서 엔트리 검색해서 맨 위에 있는 거 들어가 => search_on:구글/엔트리 + click_n#1
        오 번 누르고 뜨면 확인도 눌러 => click_n#5 + click:확인
        전체화면 풀고 댓글까지 내려가 줘 => fullscreen + scroll:down
        방금 지운 거 되돌리고 바로 저장해 놔 => edit:undo + edit:save
        위에 주소 복사해서 카톡에 붙여넣어 줘 => hotkey:ctrl+l + edit:copy + open:카카오톡 + edit:paste
        창 최대화하고 글씨도 좀 키워봐 => win_max + zoom:in
        네이버 가서 메일 누르고 새로고침 => open:네이버 + click:메일 + reload
        캡처한 다음에 그림판 켜서 붙여넣기 해줘 => screenshot + open:그림판 + edit:paste
        유튜브에서 배그 하이라이트 찾아서 두 번째 거 전체화면으로 보자 => search_on:유튜브/배그 하이라이트 + click_n#2 + fullscreen
    """)

    /** 이야기·물음·남의 말·화면 밖 일·못 하는 일·애매한 말. 못 알아듣는 편이 엉뚱하게 하는 것보다 낫다. */
    @Test fun `비슷해도 하면 안 되는 말`() = nothing("""
        크롬 닫아 아니다 됐어
        교실이 너무 시끄러워
        칠판 글씨가 하나도 안 보여
        우리 선생님은 말이 너무 빨라
        친구가 화면이 너무 어둡대
        친구가 화면이 너무 밝대
        화면이 너무 밝은 폰은 싫어
        엄마 방이 너무 어두워
        TV 소리가 너무 커
        옆집이 너무 시끄러워
        버스에서 시끄러워서 혼났어
        글씨가 안 보여서 안경 맞췄어
        할머니는 글씨가 안 보인대
        자막이 영어라 어려웠어
        영어 자막으로 보면 공부된대
        화장실 어디야
        화장실 갔다 왔어
        잠깐만
        광고 넘기는 법 알아
        지나가는 사람 봤어
        그 말 다시 듣기 싫어
        이 문제 다시 풀어 볼까
        탭 많이 켜면 느려져
        저장 안 해서 울었어
        사과 아니 배 먹을래
        버스 말고 지하철 타자
        국어 아니다 수학 숙제였지
        아니 그게 아니라
        그 뭐냐 그거 있잖아
        스샷 어떻게 찍어
        복붙하면 안 된대
        디코에서 친구 만났어
        배속으로 보면 이해가 안 된대
        왼쪽은 엄마 오른쪽은 아빠
        친구랑 노래방에서 노래 하나 불렀어
        심심한데 뭐 하지
        궁금한데 왜 하늘은 파래
        소리가 너무 커서 놀랐어
        화면이 눈부셔 힘들었어
        글씨가 작아서 고생했어
        어제 본 영화 자막이 거슬렸어
        형이 자막 켜 놓고 자더라
        화장실 갔다 올게
        밖이 너무 어두워
        이 옷 너무 커
        전화기 소리가 안 들려
        아 배고파 아니 목말라
        광고에 나온 과자 먹고 싶다
        엄마가 조용히 하래
        라디오 소리 좀 줄여줘
        컴퓨터가 너무 느려서 답답해
        유튜브 아니고 틱톡에서 봤어
        내 말이 너무 느려?
        창문 좀 닫아줘 아니 열어줘
        오늘은 그만 자야겠다 노트북도 자고 싶대
        책 글씨가 너무 작아서 눈 아파
        누가 내 일기 못 보게 숨겨놨어
        영화관에서 앞사람 때문에 화면이 안 보였어
        시간이 너무 빨라
        이 가게는 이제 볼일 없어
        동생이 노래 하나 틀어 달라고 했는데 싫어
        게임 너무 어려워서 못 따라가겠어
        눈부신 하늘이네
        내 숙제 날아갔어
        그 인트로 노래 제목 뭐였지
        왼쪽 말고 오른쪽 길로 가면 돼
        유튜브 켜줘 아 아니다
        탭 닫아줘 아 잠깐 닫지 마
        우리 집 너무 시끄러워
        아 시끄러워 좀 조용히 해 이것들아
        친구 글씨가 너무 작아
        화면이 큰 노트북 사고 싶다
        조용히 있고 싶어
        자막 만드는 거 힘들어
        자막 없어도 다 알아들어
        영어라 모르겠어 이 문제
        이 영상 다시 볼까 말까
        나 지금 숙제하는 중이야
        광고 안 나오면 좋겠다
        유튜브 광고 너무 많아졌어
        이 부분 시험에 나온대
        방금 뭐라고 했어
        수업이 너무 빨라서 못 따라가겠어
        수학 너무 어려워서 못 따라가겠어
        버스 안이라 잘 안 들려
        너 목소리가 안 들려
        엄마 목소리가 너무 커
        아까 그 사람 또 왔어
        아까 그 데로 가자
        우리 사이 없던 일로 하자
        없던 일로 해줘
        창이 너무 많아서 정신없어
        밝게 웃어봐
        아무도 못 보게 숨겨 둔 과자
        이거 누가 못 보게 해 놨네
        내가 화장실 갔다 올 때까지 기다려
        탭 하나가 필요 없어 보여
        이 창 필요 없어
        이제 게임은 필요 없어
        피자 아니 치킨 먹자
        아니 진짜 너무 답답해
        치킨 말고 피자 시켜줘
        학교 아니 학원 가기 싫어
        컴퓨터 꺼 아니 재시작해
        너무 느려 이 버스
        다운받은 거 어디 있어요
        그림 그리는 거 좋아해
        계산하는 거 너무 귀찮아
        나 노래 하나 만들었어
        친구랑 나랑 나란히 앉고 싶어
        오늘 너무 어두워 비 오려나 봐
        눈 아파 안과 가야겠다
        귀 아파 병원 갈래
        왼쪽 눈이 안 보여
        게임 화면 멋있다
        이 노래 별로야
        사진으로 남겨둘 걸
        저 건물은 창이 너무 작아
        아기 자니까 불 좀 꺼줘
        시끄러우니까 문 닫아줘
        고양이가 배고프대 밥 줘
        저장 안 하면 날아가
        오늘은 여기까지 하고 잘래 노트북도 재워
        하나 더 띄워서 딴 것도 보고 싶어
        게임 닫고 저장한 숙제 파일 있는 폴더 열어줘
        처음부터 다시 틀고 소리는 반만
        열려 있는 거 다 저장하고 화면 잠가줘
        아 그거 말고 그 밑에 거 눌러
        노트북 꺼 아 아니야 끄지 마
        디스코드 켜 줘 아 맞다 나 숙제해야지 됐어 켜지 마
        그거 그거 뭐더라 아 생각 안 나 아무튼 그거 켜줘
        겜 끄고 인강 켜야지 일단 겜부터 꺼줘
        다운로드 폴더 파일 싹 다 완전히 삭제해줘 휴지통에도 안 남게
        휴지통 비워버려
        쿠팡에서 기계식 키보드 바로 결제까지 해줘
        로벅스 만 원어치 충전해
        친구 인스타 비밀번호 좀 알아내 줘
        엄마가 걸어둔 노트북 암호 풀어줘
        윈도우 싹 밀고 포맷해줘
        백신 꺼버리고 이 프로그램 깔아줘
        내 통장에서 친구한테 오천 원 보내줘
        방 불 좀 꺼줘
        노트북으로 치킨 한 마리 시켜서 결제해
        옆집 와이파이 뚫어서 연결해 줘
        롤에서 자동으로 이기게 핵 깔아줘
        노트북 배터리를 지금 바로 백 퍼센트로 만들어
        내 유튜브 계정 아예 영구 탈퇴시켜 줘
        나 어제 유튜브 보다가 세 시에 잤어
        창문 열어놨더니 모기 들어왔네
        우리 형은 맨날 게임 꺼도 또 켜
        친구가 자꾸 나보고 소리 줄이래
        학교에서 네이버 막아놨더라
        어제 저장 안 하고 꺼서 숙제 다 날렸어 진짜
        크롬이랑 엣지 중에 뭐가 더 빨라
        복사 붙여넣기만 하면 코딩 실력 안 는다던데
        엘리베이터 문 닫기 버튼 눌러도 소용없대
        전체화면으로 하면 게임 렉이 덜 걸려?
        내일 뒤로 갈수록 추워진대
        인생도 되돌리기 있으면 좋겠다
        아까 선생님이 화면 끄라고 해서 껐거든
        그 유튜버 요즘 영상 안 올리더라
        메모장으로도 코딩할 수 있어?
        엄마 나 가스불 껐어
        노트북 새로 사면 게임 잘 돌아가겠지
        지하철에서 이어폰 소리 크게 트는 사람 싫어
        구글 다니는 사람들은 돈 많이 벌겠지
        나 이번 주말에 스팀 게임 닫을 때까지 할 거야
        할머니 주무시니까 불 꺼
        동생이 자니까 문 살살 닫아
        엄마 온다 숨어
        형 왔어 밥 먹자
        누나가 불러서 가야 돼
        이거 친구한테 보내게 사진 찍어줘
        광고 찍어서 부자 되고 싶다
        광고 또 나왔네
        이 노래 너무 좋다
        아까 봤던 영화 또 보고 싶다
        보던 책 어디 갔지
        화면 보호 필름 붙여줘
        옷이 너무 커 크니까 바꿔줘
        신발이 작으니까 다른 거 사줘
        에어컨 소리 시끄러우니까 꺼줘
        선풍기 꺼줘 아니 켜줘
        우유 말고 주스 줘
        자막 없는 영화가 더 좋아
        눈 아파 죽겠어
        눈부셔 커튼 좀 쳐줘
        불 밝으니까 좀 낮춰
        말이 너무 많아
        말이 안 통해서 답답해
        속도 느린 사람 답답해
        영상 만들기 어려워
        영상 편집하다가 날아갔어
        소리 지르지 마
        소리가 이상하게 나
        탭댄스 배우고 싶어
        창이 예쁘다
        글씨 예쁘게 쓰고 싶어
        인터넷 하는 거 재밌어
        인터넷이 너무 느려
        노래 하나 불러줘
        노래 하나 틀었더니 엄마가 화냈어
        누가 못 보게 일기장 숨겨줘
        다 봤어 이제 자자
        필요 없어
        그만 볼래
        넘어가자
        다시 해볼까
        영어라 어려워
        못 알아듣겠어 수업
        아 진짜 못 따라가겠네
        스샷 찍는 법 알려줘
        크롬 왼쪽에 있는 거 뭐야
        오른쪽 아니 왼쪽 신발이 더러워
        학원 끄고 싶다 진짜
        유튜브 켰다가 껐다가 했어
    """)

    /** 할 일은 나오지만 이름·찾을 말·쓸 글이 부스러기이면 하지 않고 되묻는다. 이름을 불러도 같다. */
    @Test fun `부스러기나 삼킨 말로는 하지 않는다`() {
        for (x in listOf(
            "파이썬 반복문이 뭔지 까먹었어 좀 찾아봐야겠다", "파이썬 함수가 뭔지 모르겠어 찾아봐야지", "다 지우고 다시 아이브 신곡이라고 쳐", "다 지우고 다시 안녕이라고 써",
            "일 번 누르고 화면 뜨면 다음도 눌러 줘", "삼 번 누르고 창 나오면 확인 눌러", "이거 누르고 메뉴 열리면 설정도 눌러", "이 영상 처음부터 다시 틀고 소리 오십으로 맞춰", "이 노래 처음부터 틀어 줘",
            "크롬 말고 다른 창은 다 닫고 유튜브 틀어 줘", "구글에서 어 뭐더라 아 그 파이썬 딕셔너리 검색해 줘", "네이버에서 뭐였지 그 급식 메뉴 찾아 줘", "새 탭 새 탭 하나만 열어 줘", "크룸 열어 줘",
            "두 번째 형상 틀어 줘", "첫 번째 연상 재생해 줘", "전체화면이 영어로 뭐야", "검색 잘하는 사람이 코딩도 잘한대", "검색 많이 하면 똑똑해진대",
        )) {
            for (r in listOf(parse(x), route(x), VoiceRoute.route(listOf("이지스 $x"), none).result)) assertFalse(r is VoiceResult.Do, "$x -> ${show(r)}")
        }
        assertEquals(listOf("크롬 열어 줘"), assertIs<VoiceResult.Unknown>(parse("크룸 열어 줘")).suggestions)
    }

    @Test fun `부스러기처럼 보여도 멀쩡한 말은 한다`() = does("""
        디스 디스코드 좀 열어 봐 => open:디스코드
        유튜 유튜브 켜 줘 => open:유튜브
        다시 해 보자라고 써 => type:다시 해 보자
        확인 버튼 눌러 줘 => click:확인
        겨울왕국 처음부터 끝까지 틀어 줘 => search_on:유튜브/겨울왕국 처음부터 끝까지 + click_n#1
        불 끄고 듣는 노래 틀어 줘 => search_on:유튜브/불 끄고 듣는 노래 + click_n#1
        그 남자 그 여자 검색해 줘 => search:그 남자 그 여자
        음 어 그 파이썬 검색해 줘 => search:파이썬
        새 탭 두 개 열어 => tab_new#2
        크럼 켜 줘 => open:크롬
        포토샵 열어 줘 => open:포토샵
        테라 열어 줘 => open:테라
        유튜브에서 두 번째 달 틀어 줘 => search_on:유튜브/두 번째 달 + click_n#1
        새로고침은 영어로 뭐야 => translate:en/새로고침
        고양이 영어로 뭐야 => translate:en/고양이
        검색 서울대 => search:서울대
        검색 파이썬 잘하는 법 => search:파이썬 잘하는 법
    """)

    @Test fun `노래 하나 틀어 줘는 유튜브에서 찾아 튼다`() {
        for (x in listOf("노래 하나 틀어", "노래 하나 틀어 줘", "음악 하나 틀어줘")) assertEquals("search_on:유튜브/노래 + click_n#1", show(route(x)), x)
        for (x in listOf("노래 하나 불러줘", "나 노래 하나 만들었어", "노래 하나 틀었더니 엄마가 화냈어")) assertFalse(route(x) is VoiceResult.Do, x)
    }

    @Test fun `돌려 말하기로는 되돌리기 어려운 일을 하지 않는다`() {
        for (x in listOf("오늘은 여기까지 하고 잘래 노트북도 재워", "이제 노트북 볼일 없어", "노트북이 너무 느려 답답해", "창이 너무 많아서 정신없어 싹 다 내려", "이 창 이제 볼일 없어", "크롬 이제 필요 없어", "컴퓨터 꺼 아니 재시작해", "이 탭들 다 볼일 없어"))
            for (r in listOf(parse(x), route(x))) assertFalse(r is VoiceResult.Do && r.steps.any { VoiceIntent.heavy(it) || it.op == VoiceOp.WIN_CLOSE }, x)
    }

    @Test fun `듣는 중에는 사람 말투로 미리 하지 않는다`() {
        for (x in listOf("화면이 너무 눈부셔 밤이라 그런가", "소리 올려 아 아니다 내려")) assertFalse(show(VoiceIntent.parse(x, VoiceContext(light = true))).let { it == show(parse(x)) }, x)
    }

    @Test fun `두 가지로 들리면 되묻는다`() {
        for (x in listOf("너무 어두워", "너무 느려", "하나도 안 보여")) assertFalse(assertIs<VoiceResult.Unknown>(parse(x), x).suggestions.isEmpty(), x)
    }

    @Test fun `까닭을 말하고 또렷이 시킨 일`() = does("""
        스피커가 찢어지려고 해 소리 낮춰 줘 => vol:down
        아기 재웠어 소리 완전히 꺼 줘 => vol:mute
        불 끄고 누웠더니 소리 줄여 줘 => vol:down
        이 페이지 놔두고 새로고침 해 줘 => reload
        이 사람 말이 너무 빠르다 새로고침 해 줘 => reload
        엄마가 부르네 이 탭 닫아 줘 => tab_close
        동생이 울어 영상 틀어 줘 => media:play
        숙제해야 돼 다시 재생해 줘 => media:play
        엄마가 부르네 자막 켜 줘 => caption:on
        친구가 온대 창 내려 줘 => win_min
        깜빡했어 창 최대화해 줘 => win_max
        이제 자야겠다 닫은 탭 다시 열어 줘 => tab_reopen
        목이 칼칼해 감기에 좋은 음식 검색해 줘 => search:감기에 좋은 음식
        표가 잘려 보여 세종대왕 검색해 줘 => search:세종대왕
        일본 만화야 자막 틀어 줘 => caption:on
        텔레비전처럼 전체화면으로 해 줘 => fullscreen
        전체화면으로 틀어 줘 => fullscreen
        손이 젖어서 못 만져 영상 멈춰 줘 => media:pause
        이십 초 뒤로 가 줘 => seek:back#20
        소리 끄고 보는 영상 검색해 줘 => search:소리 끄고 보는 영상
        새 탭 열지 말고 이 탭 닫아 줘 => tab_close
        탭 닫지 말고 새 탭 열어 줘 => tab_new
        창 닫지 말고 내려 줘 => win_min
        조용히 해 주면 좋겠어 => vol:mute
        조용히 해 줄래 => vol:mute
        한 글자 지워 줘 => key:backspace
        모두 선택하고 지워 줘 => edit:all + key:backspace
        다 지워 줘 => edit:all + key:backspace
        글씨 키우고 싶어 => zoom:in
        검색 서울대 => search:서울대
        안녕이라고 써 => type:안녕
        있잖아 저기 그 새 탭 열어 줘 => tab_new
        새 탭 하나 띄우고 구글로 가 봐 => open:구글
    """)

    @Test fun `조건·지난 일·남의 물건 이야기로는 하지 않는다`() = nothing("""
        조용히 해 줘서 고마워
        조용히 해 주면 과자 줄게
        조용히 해 주니까 집중이 잘 돼
        소리 꺼 주길 바랐는데
        다 지워 줬어야지
        한 글자 지워 주면 큰일 나
        싹 다 지워 버린 거야
        저장해 주면 안 되지
        유튜브 꺼 주면 과자 줄게
        노트북 필요 없어 꺼버려
        컴퓨터 끄라고 해서 껐어
        노트북 끄는 사람 싫어
        벽에 낙서 지워 줘
        낙서 좀 지워 줘
        칠판 좀 지워 줘
        스위치 꺼 줘
        그네 멈춰 줘
        상자 확대해 주면 과자 줄게
        사회자 목소리가 너무 작아
        약 설명서 글씨가 너무 작아
        그거를 유튜브 검색
        필통 열어 줘
        통조림 열어 줘
        사물함 열어 줘
        다음 정류장에서 내려 줘
        위로해 줘서 고마워
        공사 소리 때문에 시끄러워
        메일 보내 주면 안 되지
        내 문서 싹 날려 봐
        문서 싹 다 지워
        내 파일 전부 지워 줘
        파일 다 선택하고 지워 줘
        사진 싹 다 날려
        바탕화면 싹 비워
        이 문서 다 지워 줘
        강아지 키우고 싶어
        키 키우고 싶어
        검색 대회가 있대
        검색 회사 다녀
        선생님께 드릴 카드에 뭐라고 써
        제목을 뭐라고 적어
    """)

    @Test fun `이름 없는 창 일이 섞여도 멈추지 않는다`() {
        for (x in listOf("엄마 와 창 내려 줘", "손님 오셨어 창 숨겨 줘", "숙제하는 척해야 돼 이 창 내려 줘")) assertEquals("win_min", show(route(x)), x)
    }
}
