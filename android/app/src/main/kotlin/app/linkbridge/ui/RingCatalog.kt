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
    fun quit() {}
    fun showLegend() {}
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
    fun showHint() {}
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
    fun swipeLabel(): String = ""
    fun cycleSwipe() {}
    fun shakeLabel(): String = ""
    fun cycleShake() {}
    fun showFutureLegend() {}
    // 미래 · 허공·카메라·음성: 허공 지휘봉·자비스 음성·카메라 손짓. 쓸 수 없으면 한 단어 이유, 쓸 수 있으면 null.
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
    fun latencyLabel(): String = "120ms"
    fun cycleLatency() {}
    fun nightOn(): Boolean = false
    fun toggleNight() {}
    // 통합 입력(노트북 키보드·마우스로 폰 조종)과 내 폰 보여 주기
    fun uniAllowOn(): Boolean = false
    fun toggleUniAllow() {}
    fun uniActive(): Boolean = false
    fun uniStop() {}
    fun uniConsentPending(): Boolean = false
    fun uniConsent(allow: Boolean) {}
    fun shareAllowOn(): Boolean = false
    fun toggleShareAllow() {}
    fun shareActive(): Boolean = false
    fun shareStop() {}
    fun a11yMissing(): Boolean = false
    /** 세부 설정 화면(슬라이더·허용 카드)을 연다: "audio" / "remote" / "future". */
    fun openCards(page: String) {}
    /** 미래 도구 화면(자비스 HUD·자동 전환·휙 보내기·허공 그리기·박수·자리 지킴이)을 연다: "hud"·"auto"·"fling"·"pen"·"clap"·"presence"·"hub". */
    fun openFx(page: String) {}
    fun openA11y() {}
    /** 도구 탭을 연다(화면 보기 세션은 그대로 둔다). 화면 보기 링에서만 쓴다. */
    fun openTools() {}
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

    /** 편집 단축키(허용되는 조합만; 막힌 조합은 [DialModel.resolve] 가 다시 거른다). */
    fun editKeys(): List<DialAction> {
        fun keys(id: String, label: String, desc: String, k: KeySpec) = DialAction.Keys(id, label, desc, listOf(k))
        return listOf(
            keys("copy", "복사", "복사 (Ctrl+C)", KeySpec("c", listOf("ctrl"))),
            keys("paste", "붙여\n넣기", "붙여넣기 (Ctrl+V)", KeySpec("v", listOf("ctrl"))),
            keys("cut", "잘라\n내기", "잘라내기 (Ctrl+X)", KeySpec("x", listOf("ctrl"))),
            keys("undo", "실행\n취소", "실행 취소 (Ctrl+Z)", KeySpec("z", listOf("ctrl"))),
            keys("all", "전체\n선택", "전체 선택 (Ctrl+A)", KeySpec("a", listOf("ctrl"))),
            keys("esc", "Esc", "뒤로·취소 (Esc 키)", KeySpec("Escape")),
        )
    }

    fun build(mode: RingMode, h: RingHost): List<DialAction> {
        val pad = mode == RingMode.PAD
        // 마우스 = 손가락으로 만져 하는 포인터 조종만. 기울이기·센서·카메라 항목은 [미래 제스처]·[미래 허공·음성] 묶음에 있다([RingKinds]).
        val mouse = DialAction.Group("g_mouse", "마우스", "손가락으로 만지는 포인터 조종: 스크롤·커서 속도·가운데로·클릭 진동") {
            buildList {
                add(DialAction.Toggle("scroll", { "스크롤\n모드" }, "스크롤 모드: 한 손가락으로 끌면 스크롤", h::scrollOn, h::toggleScroll))
                if (pad) {
                    add(DialAction.Toggle("speed", { "커서 속도\n×" + h.speedLabel() }, "손가락으로 움직이는 커서 속도 바꾸기(공중 마우스 감도는 미래 제스처 묶음에서 따로 정해요)", { false }, h::cycleSpeed))
                    add(DialAction.Run("center", "커서\n가운데", "커서를 노트북 화면 가운데로 옮기고 포인터 상태 초기화", h::centerCursor))
                    add(DialAction.Toggle("haptic", { "클릭\n진동" }, "클릭할 때 진동", h::hapticOn, h::toggleHaptic))
                } else {
                    add(DialAction.Open("touchpad", "핸드폰\n마우스", "핸드폰 마우스(터치패드)로 이동 — 커서 속도·클릭 진동은 거기서. 공중 마우스·미래 터치는 링 > [미래 제스처]에서", CLS_PAD))
                }
            }
        }
        val keys = DialAction.Group("g_keys", "키보드\n·단축키", "키보드 패널과 복사·붙여넣기 등 단축키") {
            listOf<DialAction>(DialAction.Toggle("kb", { "키보드" }, "키보드·글자 입력 패널", h::kbOn, h::toggleKb, keepOpen = false)) + editKeys()
        }
        // 창·화면 열기와 웹·글 같은 평범한 조작(손으로 고르는 것). 센서·카메라로 다루는 홀로그램 창은 [미래 도구].
        val window = DialAction.Group("g_window", "창·화면\n웹·글", "창 나누기·창 목록·노트북 화면 보기·웹 조작·글과 명령") {
            buildList {
                add(DialAction.Open("layout", "화면\n나누기", "화면 나누기로 이동", CLS_LAYOUT))
                add(DialAction.Open("windows", "창\n목록", "열린 창을 앞으로 가져오기·최소화", CLS_WINDOWS))
                if (pad) add(DialAction.Open("view", "노트북\n화면", "노트북 화면 보기로 이동", CLS_VIEW))
                add(DialAction.Open("web", "웹\n조작", "웹 조작으로 이동", CLS_WEB))
                add(DialAction.Open("cmd", "글·명령", "글과 명령 실행으로 이동", CLS_CMD))
            }
        }
        // 미래 = 센서·카메라·마이크·제스처. 묶음 셋: 제스처·센서 / 허공·카메라·음성 / 도구. 보기 링에서는 미래 터치로 가는 이동 항목 하나와 도구 묶음이다.
        val futureTouch: DialAction = if (pad) DialAction.Group("g_future", "미래\n제스처", "미래 · 제스처·센서: 미래 터치(여러 손가락·기울기·흔들기)와 공중 마우스(폰을 기울여 커서 이동)") { futureItems(h) + airItems(h) }
        else DialAction.Open("future", "미래\n터치", "미래 터치·공중 마우스·허공 지휘봉·카메라 손짓은 핸드폰 마우스 화면에서 켜요. 누르면 그리로 가요", CLS_PAD)
        val futureAir: DialAction? = if (pad) DialAction.Group("g_future_air", "미래\n허공·음성", "미래 · 허공·카메라·음성: 허공 지휘봉·카메라 손짓(허공 포인터)·말로 명령") { airVoiceItems(h) } else null
        val futureTools = DialAction.Group("g_future_tools", "미래\n도구", "미래 · 도구: 자비스 HUD·자동 전환·휙 보내기·허공 그리기·박수·자리 지킴이·홀로그램 창") { fxItems(h) }
        val sound = DialAction.Group("g_sound", "소리", "노트북 소리를 폰으로 받기·음량·지연") {
            listOf(
                audioToggle(h),
                DialAction.Toggle("audio_vol_up", { "음량\n+" }, "폰 음량 올리기", { false }, { h.volumeStep(+1) }),
                DialAction.Toggle("audio_vol_down", { "음량\n−" }, "폰 음량 내리기", { false }, { h.volumeStep(-1) }),
                DialAction.Toggle("audio_latency", { "지연\n" + h.latencyLabel() }, "지연 한도 바꾸기(작을수록 빠르지만 끊길 수 있어요)", { false }, h::cycleLatency),
                DialAction.Toggle("audio_night", { "밤 음량\n제한" }, "밤에 음량이 너무 커지지 않게 제한", h::nightOn, h::toggleNight),
                DialAction.Run("audio_more", "세부\n설정", "음량 슬라이더·지연·밤 음량 %를 자세히 정하기") { h.openCards("audio") },
            )
        }
        val remote = DialAction.Group("g_remote", "폰\n이동", "노트북 키보드·마우스로 이 폰 조종(통합 입력), 내 폰 보여 주기") {
            buildList {
                add(DialAction.Toggle("uni_allow", { "통합 입력\n허용" }, "노트북 키보드·마우스로 이 폰을 조작하도록 허용(시작은 노트북 앱에서)", h::uniAllowOn, h::toggleUniAllow))
                if (h.uniConsentPending()) {
                    add(DialAction.Run("uni_yes", "넘기기\n허용", "노트북이 이 폰을 조작하려고 해요: 허용") { h.uniConsent(true) })
                    add(DialAction.Run("uni_no", "넘기기\n거절", "노트북이 이 폰을 조작하려고 해요: 거절") { h.uniConsent(false) })
                }
                add(DialAction.Toggle("uni_stop", { "조작\n중단" }, "노트북이 폰을 조작 중이면 끝내기(켜져 있으면 조작 중)", h::uniActive, h::uniStop))
                add(DialAction.Toggle("share_allow", { "내 폰\n보여주기" }, "노트북이 내 폰 화면을 보고 조작해도 되게 허용", h::shareAllowOn, h::toggleShareAllow))
                add(DialAction.Toggle("share_stop", { "보여주기\n끝내기" }, "내 폰 화면을 노트북에 보여 주는 중이면 끝내기(켜져 있으면 보여 주는 중)", h::shareActive, h::shareStop))
                add(DialAction.Run("remote_more", "허용\n세부", "항상 허용 목록·접근성·안 되는 것 등 자세한 설정") { h.openCards("remote") })
                if (h.a11yMissing()) add(DialAction.Run("a11y", "접근성\n설정", "폰 조작에 필요한 접근성 서비스(LinkBridge)를 켜러 가기") { h.openA11y() })
            }
        }
        val settings = DialAction.Group("g_settings", "보기\n·설정", "화면 돌리기·사용법·링 안내") {
            buildList {
                if (pad) {
                    add(DialAction.Toggle("rotate", { "화면\n돌리기" }, "화면 가로·세로 바꾸기", { false }, h::rotate, keepOpen = false))
                    add(DialAction.Toggle("lefty", { "버튼\n위치" }, "버튼 위치: 켜면 [기능] 버튼이 오른쪽(왼손용), 끄면 왼쪽", h::leftyOn, h::toggleLefty, keepOpen = true))
                    add(DialAction.Run("help", "사용법", "사용법 안내 다시 보기") { h.showHint() })
                }
                if (!pad) add(DialAction.Toggle("quality", { "화질\n" + h.qualityLabel() }, "화면 보기 화질 바꾸기(빠르게→균형→선명하게). 다음에 화면 보기를 시작할 때부터 적용돼요", { false }, h::cycleQuality))
                if (!pad) add(DialAction.Run("tools", "도구\n탭", "도구 탭 열기: 화면 보기는 그대로 두고, 도구 탭 첫 화면 위 배너로 돌아와요") { h.openTools() })
                add(DialAction.Run("legend", "링\n안내", "링의 색과 묶음 설명 다시 보기") { h.showLegend() })
            }
        }
        return listOf(
            mouse, keys, window,
            futureTouch,
        ) + listOfNotNull(futureAir) + listOf(
            futureTools, sound, remote, settings,
            DialAction.Run("quit", "화면 보기\n종료", "화면 보기 종료 (노트북과의 연결은 그대로예요)") { h.quit() },
        )
    }

    private fun audioToggle(h: RingHost): DialAction {
        val why = h.audioReason()
        // 켜져 있는 동안에는 연결 판정이 잠깐 흔들려도 '끄기'가 회색으로 바뀌지 않는다(끄는 길은 늘 열려 있어야 한다).
        if (why != null && !h.audioRunning()) return DialAction.Disabled("audio", "소리\n받기", "노트북 소리를 폰으로 받기", why)
        return DialAction.Toggle("audio", { app.linkbridge.core.AudioRingLogic.label(h.audioRunning(), h.audioPaused()) }, app.linkbridge.core.AudioRingLogic.desc(h.audioRunning(), h.audioPaused()), { h.audioRunning() && !h.audioPaused() }, { if (h.audioRunning() && h.audioPaused()) h.audioResume() else h.toggleAudio() })
    }

    /**
     * 미래 · 도구 묶음(센서·카메라·마이크·제스처 계열; 손가락으로 만지는 마우스 항목이 아니다). 자비스 HUD·자동 전환·휙 보내기·허공 그리기·박수·자리 지킴이와 홀로그램 창.
     * 도구 여섯은 누르면 미래 도구 화면이 열려 해당 기능의 켜기 안내를 보인다. 센서가 없는 기기·연결 없음은 그 화면 안에서 이유를 알려 준다(링에서는 항상 보인다).
     */
    fun fxItems(h: RingHost): List<DialAction> = listOf(
        DialAction.Run("fx_hud", "자비스\nHUD", "노트북 배터리·CPU·연결을 아이언맨 계기판처럼 보기(가로로 돌리면 전체 화면)") { h.openFx("hud") },
        DialAction.Run("fx_auto", "자동\n전환", "폰을 놓고·세우고·들고·주머니에 넣는 자세를 알아봐 알아서 바꾸기(주머니면 잠금)") { h.openFx("auto") },
        DialAction.Run("fx_fling", "휙\n보내기", "폰을 노트북 쪽으로 휙 밀면 클립보드를 보내고, 당기면 노트북 현재 탭을 가져오기") { h.openFx("fling") },
        DialAction.Run("fx_pen", "허공\n그리기", "허공에 ✓ ✗ ○ 와 선을 그어 단축키 실행(허용된 것만)") { h.openFx("pen") },
        DialAction.Run("fx_clap", "박수\n두 번", "박수 두 번으로 노트북 음소거 또는 잠금(마이크 크기만 쓰고 저장 안 함)") { h.openFx("clap") },
        DialAction.Run("fx_presence", "자리\n지킴이", "앞 카메라로 얼굴 있음/없음만 보고 자리를 비우면 노트북 잠금을 제안") { h.openFx("presence") },
        DialAction.Open("holo", "홀로그램\n창", "창을 3D 카드로 펼쳐 위로 던지면 앞으로·아래로 던지면 최소화·두 손가락 벌리면 확대 스캔", CLS_HOLO),
    )

    /**
     * 미래 터치 항목: [미래 터치] 켜기·끄기는 늘 보인다. 꺼져 있으면 나머지도 사라지지 않고 '미래터치꺼짐' 이유와 함께 회색으로 남는다
     * (어디서 켜는지 알 수 있게). 세부 설정은 꺼져 있어도 열 수 있다.
     */
    fun futureItems(h: RingHost): List<DialAction> = buildList {
        add(DialAction.Toggle("future", { "미래\n터치" }, "미래 터치 모드: 여러 손가락 제스처·기울기·흔들기. 켜면 잠금 상태로 시작해요", h::futureOn, h::toggleFuture, keepOpen = true))
        if (h.futureOn()) {
            add(DialAction.Toggle("ft_sens", { "미래 민감도\n" + h.sensLabel() }, "미래 민감도 바꾸기 (1~5): 미래 터치·허공 지휘봉·카메라 손짓에 적용(커서 속도와는 별개)", { false }, h::cycleSens))
            if (h.hasAccel()) {
                add(DialAction.Toggle("ft_tilt", { "기울기\n" + h.tiltLabel() }, "기울기로 스크롤 또는 커서 (끔·스크롤·커서 순서로 바뀜)", h::tiltOn, h::cycleTilt))
                if (h.tiltOn()) add(DialAction.Run("ft_cal", "기울기\n맞추기", "지금 폰 자세를 기울기의 기준으로 맞추기") { h.calibrate() })
                add(DialAction.Toggle("ft_shake", { "흔들기\n" + h.shakeLabel() }, "폰 흔들기 동작 바꾸기", { false }, h::cycleShake))
            }
            add(DialAction.Toggle("ft_swipe", { "세 손가락\n" + h.swipeLabel() }, "세 손가락 좌우 밀기 동작 바꾸기", { false }, h::cycleSwipe))
            add(DialAction.Run("ft_legend", "제스처\n도움말", "미래 터치 제스처 목록 보기") { h.showFutureLegend() })
        } else {
            val how = ". 위의 [미래 터치]를 먼저 켜세요"
            add(DialAction.Disabled("ft_sens", "미래 민감도", "미래 민감도 바꾸기 (1~5)$how", WHY_FUTURE_OFF))
            if (h.hasAccel()) {
                add(DialAction.Disabled("ft_tilt", "기울기", "기울기로 스크롤 또는 커서$how", WHY_FUTURE_OFF))
                add(DialAction.Disabled("ft_shake", "흔들기", "폰 흔들기 동작 바꾸기$how", WHY_FUTURE_OFF))
            }
            add(DialAction.Disabled("ft_swipe", "세 손가락", "세 손가락 좌우 밀기 동작 바꾸기$how", WHY_FUTURE_OFF))
            add(DialAction.Disabled("ft_legend", "제스처\n도움말", "미래 터치 제스처 목록 보기$how", WHY_FUTURE_OFF))
        }
        add(DialAction.Run("ft_more", "세부\n설정", "미래 민감도·기울기·세 손가락·흔들기 값을 한 화면에서 정하기(미래 터치가 꺼져 있어도 열려요)") { h.openCards("future") })
    }

    /** 공중 마우스(센서: 폰을 기울여 커서 이동). 미래 터치가 꺼져 있어도 켤 수 있다(켜면 미래 터치 잠금 규칙을 따른다). 감도는 터치 커서 속도와 따로 저장한다. */
    fun airItems(h: RingHost): List<DialAction> = listOf(
        DialAction.Toggle(DialModel.ID_AIR, { "공중\n마우스" }, "공중 마우스: 켜면 아래에 기울이기 영역이 생겨요. 누른 채 폰을 기울이면 커서가 움직여요", h::airOn, h::toggleAir),
        DialAction.Toggle("air_speed", { "공중 감도\n×" + h.airSpeedLabel() }, "공중 마우스 감도 바꾸기(손가락 커서 속도와는 따로 저장돼요)", { false }, h::cycleAirSpeed),
        DialAction.Toggle("air_inv", { "공중 상하\n반전" }, "공중 마우스 위아래 방향 뒤집기(가로로 쓸 때 반대로 움직이면 켜세요)", h::airInvertOn, h::toggleAirInvert),
    )

    /**
     * 미래 · 허공·카메라·음성 묶음: 허공 지휘봉·자비스 말로 명령·카메라 손짓. 모두 미래 터치 잠금이 풀려야 움직이므로,
     * 미래 터치가 꺼져 있으면 사라지지 않고 '미래터치꺼짐' 이유와 함께 회색으로 남는다.
     */
    fun airVoiceItems(h: RingHost): List<DialAction> = buildList {
        addPresentShortcut(h)
        if (!h.futureOn()) {
            add(DialAction.Disabled("ft_wand", "허공\n지휘봉", "폰을 허공의 지휘봉·레이저 포인터처럼 쓰기. 미래 제스처 묶음에서 [미래 터치]를 먼저 켜세요", WHY_FUTURE_OFF))
            add(DialAction.Disabled("ft_voice", "말로\n명령", "자비스식 말로 명령. 미래 제스처 묶음에서 [미래 터치]를 먼저 켜세요", WHY_FUTURE_OFF))
            add(DialAction.Disabled("ft_cam", "카메라\n손짓", "허공 포인터(손가락으로 노트북 조종). 미래 제스처 묶음에서 [미래 터치]를 먼저 켜세요", WHY_FUTURE_OFF))
            if (h.cameraSupported()) addAirSettings(h)
            return@buildList
        }
        addWandItems(h)
        if (h.cameraSupported()) add(DialAction.Toggle("ft_cam", { "카메라\n손짓" }, "허공 포인터(손가락으로 노트북 조종, 영상 저장 안 함): 켜면 안내가 나와요", h::cameraOn, h::toggleCamera, keepOpen = true))
        if (h.cameraSupported()) addAirSettings(h)
    }

    const val WHY_FUTURE_OFF = "미래터치꺼짐"
    const val WHY_WAND_OFF = "지휘봉꺼짐"
}

/** 허공 포인터 설정·보정(도움말 창 안에만 있던 것을 링에서 바로 연다). 카메라가 없는 폰에서는 쓸 곳이 없어 넣지 않는다. */
private fun MutableList<DialAction>.addAirSettings(h: RingHost) {
    add(DialAction.Run("ft_air_set", "허공 포인터\n설정", "카메라 손짓(허공 포인터) 설정·보정: 감도·집게 세기·인식 영역·끌기 고정·자동 일시정지, 첫 사용 보정을 다시 하기") { h.showAirSettings() })
}

/** 발표 모드 한 번에 시작(묶음 맨 앞). 센서가 없으면 이유와 함께 회색. 미래 터치가 꺼져 있어도 이 항목이 켜 준다. */
private fun MutableList<DialAction>.addPresentShortcut(h: RingHost) {
    val wr = h.wandReason()
    val desc = "발표 모드를 한 번에 시작: 미래 터치를 켜고(꺼져 있으면) 허공 지휘봉을 발표 모드로 켜요. 폰으로 가리키면 레이저, 휘두르면 다음·이전 슬라이드. 움직이려면 위쪽 빨간 줄을 길게 눌러 잠금을 풀어요"
    if (wr != null) add(DialAction.Disabled("ft_present", "발표\n시작", desc, wr))
    else add(DialAction.Run("ft_present", "발표\n시작", desc) { h.startPresent() })
}

/** 허공 지휘봉·자비스 항목(미래 허공·음성 묶음). 센서·음성 인식이 없으면 사라지지 않고 이유와 함께 회색으로 남는다. */
private fun MutableList<DialAction>.addWandItems(h: RingHost) {
    val wr = h.wandReason()
    if (wr != null) add(DialAction.Disabled("ft_wand", "허공\n지휘봉", "폰을 허공의 지휘봉·레이저 포인터처럼 쓰기", wr))
    else add(DialAction.Toggle("ft_wand", { "허공\n지휘봉" }, "허공 지휘봉: 폰으로 노트북 화면을 가리키면 커서가 따라오고, 손목을 휙 휘두르면 창을 던지거나 슬라이드를 넘겨요. 미래 터치 잠금이 풀려야 움직여요", h::wandOn, h::toggleWand, keepOpen = false))
    add(DialAction.Toggle("ft_wand_mode", { "모드\n" + h.wandModeLabel() }, "지휘봉 모드 바꾸기: 지휘봉(창 던지기) ↔ 발표(다음·이전 슬라이드, 레이저 강조)", { false }, h::cycleWandMode))
    if (wr != null || !h.wandOn()) add(DialAction.Disabled("ft_wand_cal", "지휘봉\n기준", "지금 겨눈 곳을 화면 가운데로 맞추기", if (wr != null) wr else RingCatalog.WHY_WAND_OFF))
    else add(DialAction.Run("ft_wand_cal", "지휘봉\n기준", "지금 겨눈 곳을 화면 가운데로 다시 맞추기(3초 뒤)") { h.wandCalibrate() })
    add(DialAction.Toggle("ft_wand_axis", { "가리킴\n" + h.wandAxisLabel() }, "가리키는 쪽 바꾸기: 폰 윗변 ↔ 뒷면(카메라 쪽)", { false }, h::cycleWandAxis))
    val jr = h.jarvisReason()
    if (jr != null) add(DialAction.Disabled("ft_voice", "말로\n명령", "가리킨 창에 말로 명령하기(이거 닫아·모니터로 보내·확대·복사)", jr))
    else add(DialAction.Toggle("ft_voice", { "말로\n명령" }, "자비스식 말로 명령: 지휘봉으로 창을 가리키고 마이크를 눌러 말해요. 마이크는 듣는 동안만 켜지고 저장·전송하지 않아요", h::jarvisOn, h::toggleJarvis, keepOpen = false))
}

/**
 * 조종 기능 목록(링에 있어야 하는 것). 새 조종 기능을 만들면 여기와 [RingCatalog]·[RingKinds](마우스/미래/공통 분류) 셋 다에 넣어야 하고, 시험이 어긋남을 잡는다.
 * [modes] 는 그 기능이 있어야 하는 링.
 */
object ControlFeatures {
    class Feature(val id: String, val title: String, val modes: Set<RingMode> = setOf(RingMode.PAD, RingMode.VIEWER))

    private val PAD = setOf(RingMode.PAD)

    val ALL: List<Feature> = listOf(
        Feature("scroll", "스크롤 모드"),
        Feature("kb", "키보드"),
        Feature("copy", "복사"), Feature("paste", "붙여넣기"), Feature("cut", "잘라내기"),
        Feature("undo", "실행 취소"), Feature("all", "전체 선택"), Feature("esc", "Esc"),
        Feature("layout", "화면 나누기"),
        Feature("windows", "창 목록(앞으로·최소화)"),
        Feature("holo", "미래 · 홀로그램 창(던지기·확대 스캔·겹쳐 보기)"),
        Feature("web", "웹 조작"),
        Feature("cmd", "글과 명령"),
        Feature("audio", "소리 넘겨받기 시작/끄기"),
        Feature("audio_vol_up", "소리 음량 올리기"), Feature("audio_vol_down", "소리 음량 내리기"),
        Feature("audio_latency", "소리 지연 한도"), Feature("audio_night", "소리 밤 음량 제한"),
        Feature("uni_allow", "통합 입력 허용"), Feature("uni_stop", "통합 입력 조작 중단"),
        Feature("share_allow", "내 폰 보여 주기 허용"), Feature("share_stop", "내 폰 보여 주기 끝내기"),
        Feature("audio_more", "소리 세부 설정(슬라이더)"), Feature("remote_more", "폰 이동·내 폰 보여 주기 세부 설정"),
        Feature("legend", "링 안내"),
        Feature("quality", "화면 보기 화질 순환", setOf(RingMode.VIEWER)),
        Feature("quit", "화면 보기 종료"),
        Feature("future", "미래 · 미래 터치(보기 링에서는 핸드폰 마우스로 이동)"),
        Feature("touchpad", "핸드폰 마우스로 이동", setOf(RingMode.VIEWER)),
        Feature("view", "노트북 화면 보기", PAD),
        Feature("tools", "도구 탭 열기(화면 보기 유지)", setOf(RingMode.VIEWER)),
        Feature(DialModel.ID_AIR, "미래 · 공중 마우스", PAD), Feature("air_speed", "미래 · 공중 마우스 감도", PAD), Feature("speed", "마우스 · 커서 속도(손가락)", PAD), Feature("haptic", "마우스 · 클릭 진동", PAD),
        Feature("center", "마우스 · 커서 가운데로", PAD), Feature("air_inv", "미래 · 공중 상하 반전", PAD),
        Feature("ft_sens", "미래 민감도", PAD), Feature("ft_tilt", "미래 터치 기울기", PAD), Feature("ft_cal", "기울기 맞추기", PAD),
        Feature("ft_shake", "미래 터치 흔들기", PAD), Feature("ft_swipe", "미래 터치 세 손가락", PAD),
        Feature("ft_wand", "미래 · 허공 지휘봉", PAD), Feature("ft_wand_mode", "지휘봉 모드(지휘봉·발표)", PAD), Feature("ft_present", "발표 모드 한 번에 시작", PAD), Feature("ft_wand_cal", "지휘봉 기준 맞추기", PAD),
        Feature("ft_wand_axis", "지휘봉 가리키는 쪽", PAD), Feature("ft_voice", "미래 · 자비스 말로 명령", PAD),
        Feature("ft_legend", "미래 터치 제스처 도움말", PAD), Feature("ft_cam", "미래 · 카메라 손짓", PAD), Feature("ft_air_set", "허공 포인터 설정·보정", PAD), Feature("ft_more", "미래 터치 세부 설정", PAD),
        Feature("fx_hud", "자비스 HUD"), Feature("fx_auto", "상황 자동 전환"), Feature("fx_fling", "휙 보내기·당기기"),
        Feature("fx_pen", "허공 그리기"), Feature("fx_clap", "박수 두 번"), Feature("fx_presence", "자리 지킴이"),
        Feature("rotate", "화면 돌리기", PAD), Feature("lefty", "마우스 · 버튼 위치(왼손)", PAD), Feature("help", "사용법", PAD),
    )
}
