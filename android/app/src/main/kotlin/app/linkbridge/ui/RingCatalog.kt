package app.linkbridge.ui

/**
 * 링(도넛 다이얼)이 쓰는 화면별 동작 연결부. 모든 메서드에 기본 구현이 있어 시험에서는 빈 객체로 링 구조만 만들어 볼 수 있다.
 * 핸드폰 마우스·화면 보기 두 화면과 [AndroidRingHost] 가 필요한 것만 덮어쓴다.
 */
interface RingHost {
    // 두 화면 공통
    fun kbOn(): Boolean = false
    fun toggleKb() {}
    fun scrollOn(): Boolean = false
    fun toggleScroll() {}
    /** 화면 보기 화질 단계의 이름(빠르게·균형·선명하게). 다음 화면 보기를 시작할 때부터 적용된다. */
    fun qualityLabel(): String = ""
    fun cycleQuality() {}
    // 마우스(핸드폰 마우스 전용): 손가락으로 만지는 포인터 조종
    /** 터치 커서 속도(손가락 이동 배율). 공중 마우스 감도와는 별개 값이다. */
    fun speedLabel(): String = "1.0"
    fun cycleSpeed() {}
    fun centerCursor() {}
    fun hapticOn(): Boolean = false
    fun toggleHaptic() {}
    fun rotate() {}
    fun leftyOn(): Boolean = false
    fun toggleLefty() {}
    // 미래 · 제스처·센서(핸드폰 마우스 화면 위): 공중 마우스(기울여 커서 이동)와 미래 터치
    fun airOn(): Boolean = false
    fun toggleAir() {}
    /** 공중 마우스 감도(터치 속도와 별개로 저장). */
    fun airSpeedLabel(): String = "1.0"
    fun cycleAirSpeed() {}
    fun airInvertOn(): Boolean = false
    fun toggleAirInvert() {}
    fun futureOn(): Boolean = true
    fun toggleFuture() {}
    fun sensLabel(): String = "3"
    fun cycleSens() {}
    fun hasAccel(): Boolean = true
    fun tiltLabel(): String = "끔"
    fun tiltOn(): Boolean = false
    fun cycleTilt() {}
    fun calibrate() {}
    fun showFutureLegend() {}
    // 미래 · 허공·카메라: 폰으로 가리키기·카메라 손짓. 쓸 수 없으면 한 단어 이유, 쓸 수 있으면 null.
    fun wandReason(): String? = null
    fun wandOn(): Boolean = false
    fun toggleWand() {}
    fun wandModeLabel(): String = "지휘봉"
    fun cycleWandMode() {}
    /** 발표 시작 한 번에: 미래 터치가 꺼져 있으면 켜고, 모드를 발표로 하고, 지휘봉을 켠다(잠금은 직접 풀어야 한다). */
    fun startPresent() {}
    fun wandCalibrate() {}
    fun wandAxisLabel(): String = "윗변"
    fun cycleWandAxis() {}
    /** 말로 조작(앱 전체에서 하나). */
    fun jarvisReason(): String? = null
    fun jarvisOn(): Boolean = false
    fun toggleJarvis() {}
    fun cameraSupported(): Boolean = true
    fun cameraOn(): Boolean = false
    fun toggleCamera() {}
    /** 허공 포인터(카메라 손짓) 설정·보정 창을 연다(감도·집게·영역·끌기 고정·자동 일시정지). */
    fun showAirSettings() {}
    // 소리 넘겨받기
    /** 쓸 수 없으면 한 단어 이유, 쓸 수 있으면 null. */
    fun audioReason(): String? = null
    fun audioRunning(): Boolean = false
    fun toggleAudio() {}
    /** 소리가 켜져 있지만 멈춘 상태(전화·이어폰 빠짐 등). */
    fun audioPaused(): Boolean = false
    fun audioResume() {}
    fun volumeStep(delta: Int) {}
    // 통합 입력(노트북 키보드·마우스로 폰 조종)과 내 폰 보여 주기
    fun uniActive(): Boolean = false
    fun uniStop() {}
    fun uniConsentPending(): Boolean = false
    fun uniConsent(allow: Boolean) {}
    fun shareActive(): Boolean = false
    fun shareStop() {}
    /** 세부 설정 화면(슬라이더)을 연다: "future". */
    fun openCards(page: String) {}
    // 화면 보기에서 미래로: 핸드폰 마우스 화면을 미래를 켠 채로 연다. 쓸 수 없으면 한 단어 이유.
    fun padReason(): String? = null
    fun openFuture() {}
    /** 화면 보기를 끝낸다(노트북 화면을 가리지 않게 다이얼 안에 둔다). */
    fun exitScreen() {}
}

/** 링을 어느 화면에서 그리는가. */
enum class RingMode { PAD, VIEWER }

/**
 * 링 구조(순수 계산): 가운데 → 1단계 → (묶음이면) 2단계. 못 쓰는 항목 처리는 [DialModel.resolve] 가 한다.
 * 조종 기능은 전부 여기에 있어야 하고, [ControlFeatures] 가 그 목록이다(시험이 둘을 맞춰 본다).
 */
object RingCatalog {
    const val CLS_LAYOUT = "app.linkbridge.LayoutActivity"
    const val CLS_WEB = "app.linkbridge.WebControlActivity"
    const val CLS_CMD = "app.linkbridge.CmdActivity"
    const val CLS_PAD = "app.linkbridge.TouchpadActivity"
    const val CLS_VIEW = "app.linkbridge.ScreenViewerActivity"
    const val CLS_WINDOWS = "app.linkbridge.WindowsActivity"
    const val CLS_HOLO = "app.linkbridge.HoloActivity"
    const val CLS_VOICE = "app.linkbridge.VoiceActivity"

    /** 편집 단축키(허용되는 조합만; 막힌 조합은 [DialModel.resolve] 가 다시 거른다). */
    fun editKeys(): List<DialAction> {
        fun keys(id: String, label: String, desc: String, k: KeySpec) = DialAction.Keys(id, label, desc, listOf(k))
        return listOf(
            keys("copy", "복사", "복사 (Ctrl+C)", KeySpec("c", listOf("ctrl"))),
            keys("paste", "붙여\n넣기", "붙여넣기 (Ctrl+V)", KeySpec("v", listOf("ctrl"))),
            keys("cut", "잘라\n내기", "잘라내기 (Ctrl+X)", KeySpec("x", listOf("ctrl"))),
            keys("undo", "되돌\n리기", "되돌리기 (Ctrl+Z)", KeySpec("z", listOf("ctrl"))),
            keys("all", "전체\n선택", "전체 선택 (Ctrl+A)", KeySpec("a", listOf("ctrl"))),
            keys("esc", "취소\nEsc", "뒤로·취소 (Esc 키)", KeySpec("Escape")),
        )
    }

    /**
     * 다이얼에는 **노트북을 만지는 동안 바로 누르는 것만** 둔다(사용자가 정함). 다른 화면을 여는 도구(창 카드·웹 페이지·글과 명령·미래 도구)와
     * 설정(소리·폰 쓰기)은 도구 탭의 '조종' 구역이 맡는다([ControlFeatures] 의 [ControlFeatures.Feature.modes] 가 빈 것).
     * 화면 보기에서는 안에 하나둘뿐인 큰 기능을 만들지 않고 1단계에 바로 꺼내 둔다.
     */
    fun build(mode: RingMode, h: RingHost): List<DialAction> {
        val pad = mode == RingMode.PAD
        val window = DialAction.Group("g_window", "🖥\n화면·창", "노트북 화면·창 목록·화면 나누기") {
            listOf(
                if (pad) DialAction.Open("view", "노트북\n화면", "노트북 화면을 폰에서 보기", CLS_VIEW)
                else DialAction.Toggle("quality", { "화질\n" + h.qualityLabel() }, "화면 보기 화질 바꾸기(빠르게→균형→선명하게). 다음에 화면 보기를 시작할 때부터 적용돼요", { false }, h::cycleQuality),
                DialAction.Open("windows", "창\n목록", "열린 창을 앞으로 가져오기·작게 내리기", CLS_WINDOWS),
                DialAction.Open("layout", "화면\n나누기", "노트북 창을 나눠서 놓기", CLS_LAYOUT),
            )
        }
        val keys = DialAction.Group("g_keys", "⌨\n글자·\n복사", "키보드·복사·붙여넣기·되돌리기") {
            listOf(DialAction.Toggle("kb", { "키보드\n열기" }, "폰 키보드로 노트북에 글 쓰기", h::kbOn, h::toggleKb, keepOpen = false)) + editKeys()
        }
        val sound = DialAction.Group("g_sound", "🔊\n소리", "노트북 소리를 폰으로 듣기·소리 크기") {
            listOf(
                audioToggle(h),
                DialAction.Toggle("audio_vol_up", { "소리\n크게" }, "폰 소리 크게", { false }, { h.volumeStep(+1) }),
                DialAction.Toggle("audio_vol_down", { "소리\n작게" }, "폰 소리 작게", { false }, { h.volumeStep(-1) }),
            )
        }
        val now = urgent(h)
        if (!pad) return now + listOfNotNull(
            window, keys, scrollItem(h),
            // 급한 칸이 둘 생기면(조종 허용·거절) 잠깐 비켜 아홉 칸을 지킨다.
            voiceItem(h).takeIf { now.size < 2 },
            DialAction.Open("touchpad", "핸드폰\n마우스", "핸드폰을 마우스로 쓰는 화면으로 가기", CLS_PAD),
            h.padReason().let { why ->
                val desc = "카메라 손짓·폰으로 가리키기·기울기·공중 마우스. 누르면 핸드폰 마우스 화면으로 가서 바로 골라요"
                if (why != null) DialAction.Disabled("future", "✨\n미래", desc, why) else DialAction.Run("future", "✨\n미래", desc) { h.openFuture() }
            },
            DialAction.Run("exit", "나가기", "노트북 화면 보기 끝내기", h::exitScreen),
            sound,
        )
        val mouse = DialAction.Group("g_mouse", "🖱\n마우스", "스크롤·커서 빠르기·가운데·진동·단추 위치·화면 돌리기") {
            listOf(
                scrollItem(h),
                DialAction.Run("center", "커서\n가운데", "커서를 노트북 화면 가운데로 옮기기", h::centerCursor),
                DialAction.Toggle("speed", { "빠르기\n×" + h.speedLabel() }, "손가락으로 움직이는 커서 빠르기 바꾸기", { false }, h::cycleSpeed),
                DialAction.Toggle("haptic", { "누를 때\n진동" }, "클릭할 때 진동", h::hapticOn, h::toggleHaptic),
                DialAction.Toggle("lefty", { "왼손\n모드" }, "켜면 [기능] 단추와 링이 오른쪽(왼손용), 끄면 왼쪽", h::leftyOn, h::toggleLefty, keepOpen = true),
                DialAction.Toggle("rotate", { "화면\n돌리기" }, "화면 가로·세로 바꾸기", { false }, h::rotate, keepOpen = false),
            )
        }
        val future = DialAction.Group("g_fut", "✨\n미래", "손짓·카메라, 기울기·흔들기, 공중 마우스, 말로 조작") {
            listOf(
                DialAction.Group("g_future_air", "손짓·\n카메라", "발표·카메라 손짓·폰으로 가리키기") { handItems(h) },
                DialAction.Group("g_future", "기울기·\n흔들기", "미래 터치: 여러 손가락·기울기·흔들기") { futureItems(h) },
            ) + airItems(h) + voiceItem(h)
        }
        return now + listOf(window, keys, mouse, future, sound)
    }

    /** 노트북이 이 폰을 조종하거나 보려고 할 때만 맨 앞에 잠깐 생긴다. 바로 멈출 수 있어야 안전하다. 평소의 허용 켜기·끄기는 도구 탭이 맡는다. */
    private fun urgent(h: RingHost): List<DialAction> = buildList {
        if (h.uniConsentPending()) {
            add(DialAction.Run("uni_yes", "조종\n허용", "노트북이 이 폰을 조종하려고 해요: 허용") { h.uniConsent(true) })
            add(DialAction.Run("uni_no", "조종\n거절", "노트북이 이 폰을 조종하려고 해요: 거절") { h.uniConsent(false) })
        }
        if (h.uniActive()) add(DialAction.Run("uni_stop", "조종\n끝내기", "지금 노트북이 이 폰을 조종하고 있어요. 누르면 끝내요", h::uniStop))
        if (h.shareActive()) add(DialAction.Run("share_stop", "보여주기\n끝내기", "지금 내 폰 화면을 노트북에 보여 주고 있어요. 누르면 끝내요", h::shareStop))
    }

    private fun scrollItem(h: RingHost) = DialAction.Toggle("scroll", { "스크롤\n모드" }, "스크롤 모드: 한 손가락으로 끌면 스크롤", h::scrollOn, h::toggleScroll)

    private fun audioToggle(h: RingHost): DialAction {
        val why = h.audioReason()
        // 켜져 있는 동안에는 연결 판정이 잠깐 흔들려도 '끄기'가 회색으로 바뀌지 않는다(끄는 길은 늘 열려 있어야 한다).
        if (why != null && !h.audioRunning()) return DialAction.Disabled("audio", "소리\n받기", "노트북 소리를 폰으로 받기", why)
        return DialAction.Toggle("audio", { app.linkbridge.core.AudioRingLogic.label(h.audioRunning(), h.audioPaused()) }, app.linkbridge.core.AudioRingLogic.desc(h.audioRunning(), h.audioPaused()), { h.audioRunning() && !h.audioPaused() }, { if (h.audioRunning() && h.audioPaused()) h.audioResume() else h.toggleAudio() })
    }

    /**
     * 미래 터치 항목: [미래 터치] 켜기·끄기는 늘 보인다. 꺼져 있으면 나머지도 사라지지 않고 '미래터치꺼짐' 이유와 함께 회색으로 남는다
     * (어디서 켜는지 알 수 있게). 세부 설정은 꺼져 있어도 열 수 있다.
     */
    fun futureItems(h: RingHost): List<DialAction> = buildList {
        add(DialAction.Toggle("future", { "미래\n터치" }, "미래 터치 모드: 여러 손가락 제스처·기울기·흔들기. 켜면 바로 쓸 수 있어요", h::futureOn, h::toggleFuture, keepOpen = true))
        // 미래 터치가 꺼져 있어도 회색으로 잠그지 않는다: 값은 바로 바꿀 수 있고, 기울기처럼 켜져 있어야 하는 것은 누르면 켜진다.
        add(DialAction.Toggle("ft_sens", { "예민함\n" + h.sensLabel() }, "예민함 바꾸기 (1~5): 미래 터치·폰으로 가리키기·카메라 손짓에 적용(커서 속도와는 별개)", { false }, h::cycleSens))
        if (h.hasAccel()) {
            add(DialAction.Toggle("ft_tilt", { "기울기\n" + h.tiltLabel() }, "폰을 기울여 스크롤 또는 커서 이동(끔·스크롤·커서 순서). 누르면 미래 터치도 켜져요", h::tiltOn, h::cycleTilt))
            if (h.tiltOn()) add(DialAction.Run("ft_cal", "기울기\n맞추기", "지금 폰 자세를 기울기의 기준으로 맞추기") { h.calibrate() })
        }
        add(DialAction.Run("ft_legend", "동작\n도움말", "미래 터치 제스처 목록 보기") { h.showFutureLegend() })
        add(DialAction.Run("ft_more", "자세한\n설정", "미래 민감도·기울기·세 손가락·흔들기 값을 한 화면에서 정하기(미래 터치가 꺼져 있어도 열려요)") { h.openCards("future") })
    }

    /** 공중 마우스(센서: 폰을 기울여 커서 이동). 미래 터치가 꺼져 있어도 켤 수 있다(켜면 미래 터치 잠금 규칙을 따른다). 감도는 터치 커서 속도와 따로 저장한다. */
    fun airItems(h: RingHost): List<DialAction> = listOf(
        DialAction.Toggle(DialModel.ID_AIR, { "공중\n마우스" }, "공중 마우스: 켜면 아래에 기울이기 영역이 생겨요. 누른 채 폰을 기울이면 커서가 움직여요", h::airOn, h::toggleAir),
        DialAction.Toggle("air_speed", { "공중빠르기\n×" + h.airSpeedLabel() }, "공중 마우스 빠르기 바꾸기(손가락 커서 속도와는 따로 저장돼요)", { false }, h::cycleAirSpeed),
        DialAction.Toggle("air_inv", { "위아래\n뒤집기" }, "공중 마우스 위아래 방향 뒤집기(가로로 쓸 때 반대로 움직이면 켜세요)", h::airInvertOn, h::toggleAirInvert),
    )

    /**
     * [손짓·카메라]: 발표·카메라 손짓·폰으로 가리키기. 미래 터치가 꺼져 있어도 누를 수 있다(화면 쪽이 켜고 잠금을 푼다).
     */
    fun handItems(h: RingHost): List<DialAction> = buildList {
        addPresentShortcut(h)
        if (h.cameraSupported()) add(DialAction.Toggle("ft_cam", { "카메라\n손짓" }, "켜면 앞 카메라 앞에서 손가락으로 커서를 움직이고 집어서 클릭해요(영상 저장 안 함)", h::cameraOn, h::toggleCamera, keepOpen = true))
        addWandItems(h)
        if (h.cameraSupported()) addAirSettings(h)
    }

    /** 말로 조작: 핸드폰 마우스에서는 [미래] 안에, 화면 보기에서는 1단계에 한 칸. */
    fun voiceItem(h: RingHost): DialAction {
        val jr = h.jarvisReason()
        val desc = "켜면 끌 때까지 계속 들어요 → \"구글 열어서 유튜브 검색\"처럼 말하면 바로 해요. 폰으로 창을 가리키며 \"이거 닫아\"도 돼요(Windows 노트북)"
        return if (jr != null) DialAction.Disabled("ft_voice", "말로\n조작", desc, jr)
        else DialAction.Toggle("ft_voice", { "말로\n조작" }, desc, h::jarvisOn, h::toggleJarvis, keepOpen = false)
    }

    const val WHY_FUTURE_OFF = "미래터치꺼짐"
    const val WHY_WAND_OFF = "지휘봉꺼짐"
}

/** 손짓(허공 포인터) 설정·보정. 카메라가 없는 폰에서는 쓸 곳이 없어 넣지 않는다. */
private fun MutableList<DialAction>.addAirSettings(h: RingHost) {
    add(DialAction.Run("ft_air_set", "손짓\n설정", "카메라 손짓 설정·보정: 빠르기·집게 세기·인식 영역·끌기 고정·자동 일시정지, 첫 사용 보정 다시 하기") { h.showAirSettings() })
}

/** 발표 모드 한 번에 시작(묶음 맨 앞). 센서가 없으면 이유와 함께 회색. 미래 터치가 꺼져 있어도 이 항목이 켜 준다. */
private fun MutableList<DialAction>.addPresentShortcut(h: RingHost) {
    val wr = h.wandReason()
    val desc = "누르면 바로 → 폰으로 가리키면 레이저, 휘두르면 다음·이전 슬라이드"
    if (wr != null) add(DialAction.Disabled("ft_present", "발표\n시작", desc, wr))
    else add(DialAction.Run("ft_present", "발표\n시작", desc) { h.startPresent() })
}

/** 폰으로 가리키기 항목. 센서가 없으면 사라지지 않고 이유와 함께 회색으로 남는다. */
private fun MutableList<DialAction>.addWandItems(h: RingHost) {
    val wr = h.wandReason()
    val wandDesc = "켜면 → 폰으로 겨눈 곳에 노트북 커서가 따라오고, 손목을 휙 휘두르면 창을 던지거나 슬라이드를 넘겨요"
    if (wr != null) add(DialAction.Disabled("ft_wand", "폰으로\n가리키기", wandDesc, wr))
    else add(DialAction.Toggle("ft_wand", { "폰으로\n가리키기" }, wandDesc, h::wandOn, h::toggleWand, keepOpen = false))
    add(DialAction.Toggle("ft_wand_mode", { "가리키기\n" + h.wandModeLabel() }, "가리키기 방식 바꾸기: 지휘봉(창 던지기) ↔ 발표(다음·이전 슬라이드, 레이저 강조)", { false }, h::cycleWandMode))
    if (wr != null) add(DialAction.Disabled("ft_wand_cal", "가운데\n맞추기", "지금 겨눈 곳을 화면 가운데로 맞추기", wr))
    else add(DialAction.Run("ft_wand_cal", "가운데\n맞추기", "지금 겨눈 곳을 화면 가운데로 다시 맞추기(3초 뒤). 가리키기가 꺼져 있으면 켜요") { if (h.wandOn()) h.wandCalibrate() else h.toggleWand() })
    add(DialAction.Toggle("ft_wand_axis", { "겨누는 쪽\n" + h.wandAxisLabel() }, "가리키는 쪽 바꾸기: 폰 윗변 ↔ 뒷면(카메라 쪽)", { false }, h::cycleWandAxis))
}

/**
 * 조종 기능 목록(링에 있어야 하는 것). 새 조종 기능을 만들면 여기와 [RingCatalog]·[RingKinds](마우스/미래/공통 분류) 셋 다에 넣어야 하고, 시험이 어긋남을 잡는다.
 * [modes] 는 그 기능이 있어야 하는 링. 비어 있으면 다이얼에 늘 있지는 않고 도구 탭 '조종' 줄([ControlTools])이 맡는다(시험이 줄이 있는지 본다). [absorbedBy] 가 있으면 링에 따로 칸이 없고 그 항목이 맡는다(작은 것을 큰 것이 흡수).
 */
object ControlFeatures {
    class Feature(val id: String, val title: String, val modes: Set<RingMode> = setOf(RingMode.PAD, RingMode.VIEWER), val absorbedBy: String? = null)

    private val PAD = setOf(RingMode.PAD)
    private val TOOLS = emptySet<RingMode>()

    val ALL: List<Feature> = listOf(
        Feature("scroll", "스크롤 모드"),
        Feature("kb", "키보드"),
        Feature("copy", "복사"), Feature("paste", "붙여넣기"), Feature("cut", "잘라내기"),
        Feature("undo", "실행 취소"), Feature("all", "전체 선택"), Feature("esc", "Esc"),
        Feature("layout", "화면 나누기"),
        Feature("windows", "창 목록(앞으로·최소화)"),
        Feature("holo", "미래 · 창 카드 보기(던지기·확대·겹쳐 보기)", TOOLS),
        Feature("web", "웹 조작", TOOLS),
        Feature("cmd", "글과 명령", TOOLS),
        Feature("audio", "소리 넘겨받기 시작/끄기"),
        Feature("audio_vol_up", "소리 음량 올리기"), Feature("audio_vol_down", "소리 음량 내리기"),
        Feature("audio_latency", "소리 지연 한도", TOOLS), Feature("audio_night", "소리 밤 음량 제한", TOOLS),
        Feature("uni_allow", "통합 입력 허용", TOOLS), Feature("uni_stop", "통합 입력 조작 중단", TOOLS),
        Feature("share_allow", "내 폰 보여 주기 허용", TOOLS), Feature("share_stop", "내 폰 보여 주기 끝내기", TOOLS),
        Feature("audio_more", "소리 세부 설정(슬라이더)", TOOLS), Feature("remote_more", "폰 이동·내 폰 보여 주기 세부 설정", TOOLS),

        Feature("quality", "화면 보기 화질 순환", setOf(RingMode.VIEWER)),
        Feature("exit", "화면 보기 나가기", setOf(RingMode.VIEWER)),
        Feature("future", "미래 · 미래 터치(보기 링에서는 핸드폰 마우스로 이동)"),
        Feature("touchpad", "핸드폰 마우스로 이동", setOf(RingMode.VIEWER)),
        Feature("view", "노트북 화면 보기", PAD),
        Feature(DialModel.ID_AIR, "미래 · 공중 마우스", PAD), Feature("air_speed", "미래 · 공중 마우스 감도", PAD), Feature("speed", "마우스 · 커서 속도(손가락)", PAD), Feature("haptic", "마우스 · 클릭 진동", PAD),
        Feature("center", "마우스 · 커서 가운데로", PAD), Feature("air_inv", "미래 · 공중 상하 반전", PAD),
        Feature("ft_sens", "미래 민감도", PAD), Feature("ft_tilt", "미래 터치 기울기", PAD), Feature("ft_cal", "기울기 맞추기", PAD),
        Feature("ft_shake", "미래 터치 흔들기", PAD, absorbedBy = "ft_more"), Feature("ft_swipe", "미래 터치 세 손가락", PAD, absorbedBy = "ft_more"),
        Feature("ft_wand", "미래 · 폰으로 가리키기", PAD), Feature("ft_wand_mode", "지휘봉 모드(지휘봉·발표)", PAD), Feature("ft_present", "발표 모드 한 번에 시작", PAD), Feature("ft_wand_cal", "지휘봉 기준 맞추기", PAD),
        Feature("ft_wand_axis", "지휘봉 가리키는 쪽", PAD), Feature("ft_voice", "말로 조작"),
        Feature("ft_legend", "미래 터치 제스처 도움말", PAD), Feature("ft_cam", "미래 · 카메라 손짓", PAD), Feature("ft_air_set", "허공 포인터 설정·보정", PAD), Feature("ft_more", "미래 터치 세부 설정", PAD),
        Feature("fx_hud", "노트북 상태판", TOOLS), Feature("fx_auto", "눕히면 마우스", TOOLS), Feature("fx_fling", "던져서 보내기·가져오기", TOOLS),
        Feature("fx_pen", "허공에 그려 명령", TOOLS), Feature("fx_clap", "박수 명령", TOOLS), Feature("fx_presence", "자리 비우면 잠금", TOOLS),
        Feature("rotate", "화면 돌리기", PAD), Feature("lefty", "마우스 · 버튼 위치(왼손)", PAD),
    )
}
