package app.linkbridge.ui

/**
 * 폰 안내문이 "노트북 앱에서 ○○을 켜 주세요"라고 말하는 스위치 이름과 탭 이름의 단일 출처.
 * 글자는 노트북 앱(desktop/ui 폴더의 html·js 파일)에 실제로 있는 라벨과 **글자 그대로** 같아야 한다.
 * 어긋나면 `LaptopLabelsTest`가 desktop/ui 파일을 읽어 잡아낸다. 라벨을 바꾸면 여기와 노트북 UI를 함께 고친다.
 */
object LaptopLabels {
    // 노트북 앱 탭 이름(index.html 의 메뉴 글자)
    const val TAB_DEVICES = "연결·기기"
    const val TAB_CONTROL = "조종 허용"
    const val TAB_TOOLS = "도구 허용"

    // [조종 허용] 탭
    const val SCREEN = "폰이 화면 보기·조작 허용"
    const val WEB = "폰이 웹 페이지 조작 허용"
    const val CMD = "폰이 보낸 명령 실행 허용"
    const val UNI = "폰을 키보드·마우스로 조작 허용"
    const val AUDIO = "폰의 소리 넘겨받기 허용"
    const val VOICE = "말로 조작 허용"

    // [도구 허용] 탭
    const val QUICK = "폰이 보낸 글·그림 받기"
    const val QUICK_PASTE = "폰이 붙여넣기(Ctrl+V)까지 누르도록 허용"
    const val HANDOFF = "폰에서 넘긴 페이지 받기"
    const val CAPSULE = "폰이 창 제목·사이트 주소를 읽고 저장하도록 허용"
    const val FIND = "폰이 이 폴더들을 검색·질문하도록 허용"
    const val SNAP = "폰이 창·화면 사진을 가져가도록 허용"
    const val VAULT = "폰이 이 폴더의 버전을 보관·복원하도록 허용"
    const val MACRO = "폰이 동작 묶음을 실행하도록 허용"
    const val SUMMON = "잊은 파일 소환 허용"
    const val GUARD = "노트북 지킴이"
    const val WATCH = "끝나면 알림"
    const val PERF = "느린 노트북 진단"
    const val RESCUE = "배터리 구조대"
    const val FOCUS = "집중 모드"
    const val APPROVE = "지문으로 승인"
    const val SCHED = "조건 예약"

    val TABS = listOf(TAB_DEVICES, TAB_CONTROL, TAB_TOOLS)
    val SWITCHES = listOf(
        SCREEN, WEB, CMD, UNI, AUDIO, VOICE, QUICK, QUICK_PASTE, HANDOFF, CAPSULE, FIND, SNAP, VAULT, MACRO, SUMMON,
        GUARD, WATCH, PERF, RESCUE, FOCUS, APPROVE, SCHED,
    )
}
