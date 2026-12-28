package app.linkbridge.ui

/**
 * 도구 탭 맨 위 '조종 도구' 묶음의 목록과, 화면 열기(노트북 화면 보기)가 켜져 있을 때 각 줄의 상태 판정(순수 계산, 시험 대상).
 *
 * 같이 못 쓰는 것은 코드로 확인한 것만 적는다:
 *  - 화면 열기와 핸드폰 마우스(미래 터치 포함)는 같은 화면 세션(ScreenViewer)을 쓰는데 세션은 한 번에 하나뿐이다.
 *  - 통합 입력(폰 이동)·내 폰 보여 주기는 노트북이 폰을 조작하거나 폰 화면을 가져가는 세션이고, 화면 열기가 켜져 있으면 폰이 'busy'로 거절한다(UniInput·ScreenSource).
 *  - 미래 도구(센서·카메라·마이크)는 화면 세션과 무관하다. 키를 보내는 기능(허공 그리기)은 이미 열린 세션이 있으면 그것을 쓰고, 없으면 영상 없는 입력 세션을 직접 열었다 닫는다(화면 열기와 함께 쓸 수 있다).
 *  - 화면 나누기·창 목록·웹 조작·글과 명령·소리 받기는 화면 세션과 별도 통로라 같이 쓸 수 있다(카메라·마이크를 쓰지도 않는다. 카메라는 미래 터치의 카메라 손짓뿐이고 그건 핸드폰 마우스 안에서만 켠다).
 */
object ControlTools {
    /** 줄이 마우스(만지는 조종)·공통·미래(센서·카메라·마이크·제스처) 중 어디인가: 줄이 맡은 링 항목의 분류([RingKinds])로 정하고, 미래 줄의 이름은 '미래 ·' 로 시작한다. */
    fun sideOf(t: Tool): RingKinds.Side? = t.ringIds.map { RingKinds.sideOf(it) }.toSet().singleOrNull()

    /** 줄을 눌렀을 때 가는 곳. */
    enum class Via { ACTIVITY, CARDS, RING }

    class Tool(
        val id: String,
        val title: String,
        val purpose: String,
        val via: Via,
        /** ACTIVITY 면 화면 클래스 이름, CARDS 면 [app.linkbridge.ControlCardsActivity] 쪽 이름, RING 이면 빈 값. */
        val target: String,
        /** 이 줄이 대신하는 링 항목 아이디들([ControlFeatures]). */
        val ringIds: List<String>,
        /** 화면 열기가 켜져 있으면 같이 못 쓰는 이유(한 문장). 같이 쓸 수 있으면 null. */
        val conflictWithViewer: String? = null,
        /** 노트북이 알려야 하는 기능 이름(없으면 연결만 본다). */
        val features: List<String> = emptyList(),
        val laptopSwitch: String = "",
        val laptopWhere: String = LaptopLabels.TAB_CONTROL,
        /** 찾기 상자에서 이 말로도 찾힌다. */
        val keywords: String = "",
    )

    const val CONFLICT_PAD = "함께 쓸 수 없음: 화면 열기와 핸드폰 마우스는 한 번에 하나만 열려요. 화면 열기를 끝내면 쓸 수 있어요."
    /** 창 카드 보기 줄이 화면 열기 중에 보이는 안내(확대 스캔만 막힌다). */
    const val HOLO_ZOOM_NOTE = "여기서 바로 가기 · 창 던지기는 돼요. 확대 보기는 화면 열기를 끝낸 뒤에만 돼요"
    const val CONFLICT_REMOTE = "함께 쓸 수 없음: 화면 열기 중에는 노트북이 이 폰을 조작하거나 폰 화면을 볼 수 없어요(화면 세션은 한 번에 하나)."

    val ALL: List<Tool> = listOf(
        Tool("voice", "말로 조작", "폰을 내려놓고 말로 노트북을 다뤄요. 예: 구글 열어서 유튜브 검색.", Via.ACTIVITY, RingCatalog.CLS_VOICE, listOf("ft_voice"), features = listOf("voice"), laptopSwitch = LaptopLabels.VOICE, keywords = "음성 말 말하기 목소리 마이크 명령 책상 핸즈프리 자비스 말로 명령 말로 하기"),
        Tool("web", "웹 조작", "폰에서 노트북 브라우저 탭을 조작해요.", Via.ACTIVITY, RingCatalog.CLS_WEB, listOf("web"), features = listOf("web"), laptopSwitch = LaptopLabels.WEB),
        Tool("cmd", "글과 명령", "노트북에 글을 입력하거나 명령을 실행해요.", Via.ACTIVITY, RingCatalog.CLS_CMD, listOf("cmd"), features = listOf("cmd"), laptopSwitch = LaptopLabels.CMD),
        Tool("layout", "화면 나누기", "노트북 창을 나눠서 배치해요.", Via.ACTIVITY, RingCatalog.CLS_LAYOUT, listOf("layout"), features = listOf("layout"), laptopSwitch = LaptopLabels.SCREEN),
        Tool("windows", "창 목록", "열린 창을 앞으로 가져오거나 최소화해요.", Via.ACTIVITY, RingCatalog.CLS_WINDOWS, listOf("windows"), features = listOf("layout"), laptopSwitch = LaptopLabels.SCREEN),
        Tool("touchpad", "핸드폰 마우스", "폰 화면을 터치패드로 써요(이동·클릭·스크롤). 커서 속도·클릭 진동·버튼 위치도 여기서 정해요.", Via.ACTIVITY, RingCatalog.CLS_PAD, listOf("touchpad", "speed", "haptic", "center", "lefty"), conflictWithViewer = CONFLICT_PAD, features = listOf("remote_control"), laptopSwitch = LaptopLabels.SCREEN, keywords = "터치패드 커서 책상 눕히기 눕히면 마우스"),
        Tool("keys", "키보드·단축키", "화면을 보면서 글자·복사·붙여넣기 등을 보내요(화면 열기 안의 링에서 써요).", Via.RING, "", listOf("kb", "copy", "paste", "cut", "undo", "all", "esc"), features = listOf("screen_view", "remote_control"), laptopSwitch = LaptopLabels.SCREEN),
        Tool("audio", "소리 받기", "노트북 소리를 폰으로 받고 음량·지연을 정해요.", Via.CARDS, "audio", listOf("audio", "audio_vol_up", "audio_vol_down", "audio_latency", "audio_night", "audio_more"), features = listOf("audio_cast"), laptopSwitch = LaptopLabels.AUDIO),
        Tool("remote", "노트북으로 폰 쓰기 · 내 폰 보여 주기", "노트북 키보드·마우스로 이 폰을 조종하고 폰 화면을 노트북에 보여 줘요.", Via.CARDS, "remote", listOf("uni_allow", "uni_stop", "share_allow", "share_stop", "remote_more"), conflictWithViewer = CONFLICT_REMOTE),
        // ── 미래(센서·카메라·마이크·제스처): 마우스 줄과 섞지 않고 아래에 따로 모은다. 줄 이름은 모두 '미래 ·' 로 시작한다.
        Tool("holo", "미래 · 창 카드 보기", "노트북 창이 카드로 떠요. 위로 휙 = 앞으로, 아래로 휙 = 최소화, 두 손가락 벌리기 = 확대. Windows 노트북만 돼요.", Via.ACTIVITY, RingCatalog.CLS_HOLO, listOf("holo"), features = listOf("layout"), laptopSwitch = LaptopLabels.SCREEN),
        Tool("future", "미래 · 손짓·기울기", "카메라 손짓·폰으로 가리키기(발표)·기울기·흔들기·공중 마우스. 누르면 핸드폰 마우스 화면이 미래 터치를 켠 채로 열리고 [미래] 링이 펼쳐져요.", Via.ACTIVITY, RingCatalog.CLS_PAD, listOf("future", "ft_sens", "ft_tilt", "ft_cal", "ft_shake", "ft_swipe", "ft_legend", "ft_more", DialModel.ID_AIR, "air_speed", "air_inv", "ft_wand", "ft_present", "ft_wand_mode", "ft_wand_cal", "ft_wand_axis", "ft_cam", "ft_air_set"), conflictWithViewer = CONFLICT_PAD, features = listOf("remote_control"), laptopSwitch = LaptopLabels.SCREEN),
        Tool("fx", "미래 · 도구", "폰 센서·카메라·마이크로 노트북에 명령해요: 노트북 상태판·던져서 보내기·허공에 그려 명령 등.", Via.ACTIVITY, "app.linkbridge.ui.future.FxActivity", listOf("fx_hud", "fx_auto", "fx_fling", "fx_pen", "fx_clap", "fx_presence"), keywords = "눕히면 마우스 눕히기 책상 센서 박수 상태판"),
    )

    /** 줄로 만들지 않은 링 항목: 화면 안에서만 의미가 있는 것(보기 설정·종료·이동). */
    val RING_ONLY: Set<String> = setOf("scroll", "rotate", "view", "quality", "exit")

    sealed class Status {
        /** 화면 열기가 꺼져 있어 평소처럼 쓴다(연결·허용 상태는 별도 줄). */
        object Normal : Status()
        /** 화면 열기 중이고 같이 쓸 수 있다: 누르면 화면 보기는 그대로 둔 채 바로 간다. */
        class GoHere(val label: String) : Status()
        /** 화면 열기 중이라 같이 못 쓴다. */
        class Conflict(val reason: String) : Status()
    }

    /** [노트북 화면] 버튼을 '누른 시점'의 세션 상태로 정하는 동작. 합성 때 읽은 낡은 값으로 정하면 세션이 이미 끝났는데 돌아가기를 보내 첫 클릭이 먹통이 된다. */
    enum class ScreenAction { RESUME, START_VIEWER, NONE }

    fun screenAction(activeNow: Boolean, hasViewer: Boolean): ScreenAction = when {
        activeNow -> ScreenAction.RESUME
        hasViewer -> ScreenAction.START_VIEWER
        else -> ScreenAction.NONE
    }

    /** 버튼 글자: 세션이 켜져 있으면 돌아가기, 아니면 노트북 화면. */
    fun screenButtonLabel(active: Boolean) = if (active) "노트북 화면으로 돌아가기" else "노트북 화면"

    /** 버튼을 누를 수 있는가: 열 수 있는 노트북이 있거나 이미 켜진 세션이 있다. */
    fun screenButtonEnabled(active: Boolean, hasTarget: Boolean) = active || hasTarget

    fun status(t: Tool, viewerActive: Boolean): Status {
        if (!viewerActive) return Status.Normal
        t.conflictWithViewer?.let { return Status.Conflict(it) }
        // 홀로그램 창은 열 수 있지만 두 손가락 확대 스캔은 화면 세션이 하나 더 필요해 화면 열기 중에는 막힌다: 미리 이유를 보인다.
        if (t.id == "holo") return Status.GoHere(HOLO_ZOOM_NOTE)
        return Status.GoHere(if (t.via == Via.RING) "여기서 바로 가기 (화면 보기로 돌아가요)" else "여기서 바로 가기")
    }
}
