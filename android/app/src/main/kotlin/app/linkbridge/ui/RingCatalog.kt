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
    // 미래 · 허공·카메라·음성: 폰으로 가리키기·말로 조작·카메라 손짓. 쓸 수 없으면 한 단어 이유, 쓸 수 있으면 null.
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
            keys("undo", "되돌\n리기", "되돌리기 (Ctrl+Z)", KeySpec("z", listOf("ctrl"))),
            keys("all", "전체\n선택", "전체 선택 (Ctrl+A)", KeySpec("a", listOf("ctrl"))),
            keys("esc", "취소\nEsc", "뒤로·취소 (Esc 키)", KeySpec("Escape")),
        )
    }

    /**
     * 1단계 12칸. 위(12시)부터 시계 방향이며 자주 쓰는 것(노트북 화면·창·손짓·기울이기·말)이 위쪽이다. 자리는 두 화면이 같다.
     * 묶음에 항목이 하나뿐인 칸은 묶지 않고 바로 실행한다. 끝내기([exit])는 링 밖 아래의 고정 단추다.
     */
    fun build(mode: RingMode, h: RingHost): List<DialAction> {
        val pad = mode == RingMode.PAD
        // ① 노트북 화면
        val screen: DialAction = if (pad) DialAction.Open("view", "🖥\n노트북\n화면", "노트북 화면을 폰에서 보기", CLS_VIEW)
        else DialAction.Toggle("quality", { "🖥 화질\n" + h.qualityLabel() }, "화면 보기 화질 바꾸기(빠르게→균형→선명하게). 다음에 화면 보기를 시작할 때부터 적용돼요", { false }, h::cycleQuality)
        // ② 창 정리
        val window = DialAction.Group("g_window", "🪟\n창\n정리", "창 목록·화면 나누기·창 카드") {
            listOf(
                DialAction.Open("windows", "창\n목록", "열린 창을 앞으로 가져오기·작게 내리기", CLS_WINDOWS),
                DialAction.Open("layout", "화면\n나누기", "노트북 창을 나눠서 놓기", CLS_LAYOUT),
                DialAction.Open("holo", "창 카드\n보기", "노트북 창이 카드로 떠요 → 위로 휙 = 앞으로, 아래로 휙 = 최소화, 두 손가락 벌리기 = 확대 (Windows 노트북)", CLS_HOLO),
            )
        }
        // ③ 손짓·카메라
        val hand: DialAction = if (pad) DialAction.Group("g_future_air", "✋\n손짓·\n카메라", "카메라 손짓·폰으로 가리키기·발표") { handItems(h) }
        else DialAction.Open("future", "✋\n손짓·\n카메라", "카메라 손짓·폰으로 가리키기는 핸드폰 마우스 화면에서 켜요. 누르면 그리로 가요", CLS_PAD)
        // ④ 기울이기·흔들기
        val tilt: DialAction = if (pad) DialAction.Group("g_future", "📱\n기울기·\n흔들기", "폰을 기울이기·흔들기·여러 손가락(미래 터치)·공중 마우스") { futureItems(h) + airItems(h) }
        else DialAction.Open("touchpad", "📱\n핸드폰\n마우스", "핸드폰을 마우스로 쓰기(기울이기·흔들기·공중 마우스도 거기서)", CLS_PAD)
        // ⑤ 말·자동
        val auto = DialAction.Group("g_future_tools", "🎤\n말·\n자동", "말로 조작·노트북 상태판·눕히면·던지기·허공 그리기·박수·자리 비움") {
            (if (pad) voiceItems(h) else emptyList()) + fxItems(h)
        }
        // ⑥ 소리
        val sound = DialAction.Group("g_sound", "🔊\n소리", "노트북 소리를 폰으로 듣기·소리 크기") {
            listOf(
                audioToggle(h),
                DialAction.Toggle("audio_vol_up", { "소리\n크게" }, "폰 소리 크게", { false }, { h.volumeStep(+1) }),
                DialAction.Toggle("audio_vol_down", { "소리\n작게" }, "폰 소리 작게", { false }, { h.volumeStep(-1) }),
                DialAction.Toggle("audio_latency", { "늦어짐\n" + h.latencyLabel() }, "소리가 늦게 들리는 정도 바꾸기(작을수록 빠르지만 끊길 수 있어요)", { false }, h::cycleLatency),
                DialAction.Toggle("audio_night", { "밤에는\n작게" }, "밤에 소리가 너무 커지지 않게", h::nightOn, h::toggleNight),
                DialAction.Run("audio_more", "소리\n더 보기", "소리 크기 막대·늦어짐·밤 소리를 자세히 정하기") { h.openCards("audio") },
            )
        }
        // ⑦ 글자 쓰기
        val write = DialAction.Group("g_keys", "⌨\n글자\n쓰기", "자판으로 쓰기, 글 보내기·명령") {
            listOf(
                DialAction.Toggle("kb", { "자판\n열기" }, "폰 자판으로 노트북에 글 쓰기", h::kbOn, h::toggleKb, keepOpen = false),
                DialAction.Open("cmd", "글·명령\n보내기", "긴 글 보내기와 명령 실행", CLS_CMD),
            )
        }
        // ⑧ 복사·붙이기
        val edit = DialAction.Group("g_edit", "📋\n복사·\n붙이기", "복사·붙여넣기·잘라내기·되돌리기·전체 선택·취소") { editKeys() }
        // ⑨ 마우스 설정
        val mouse: DialAction = if (pad) DialAction.Group("g_mouse", "🖱\n마우스\n설정", "스크롤·커서 빠르기·가운데·진동·단추 위치·화면 돌리기") {
            listOf(
                scrollItem(h),
                DialAction.Toggle("speed", { "빠르기\n×" + h.speedLabel() }, "손가락으로 움직이는 커서 빠르기 바꾸기", { false }, h::cycleSpeed),
                DialAction.Run("center", "커서\n가운데", "커서를 노트북 화면 가운데로 옮기기", h::centerCursor),
                DialAction.Toggle("haptic", { "누를 때\n진동" }, "클릭할 때 진동", h::hapticOn, h::toggleHaptic),
                DialAction.Toggle("lefty", { "왼손\n모드" }, "켜면 [기능] 단추가 오른쪽(왼손용), 끄면 왼쪽", h::leftyOn, h::toggleLefty, keepOpen = true),
                DialAction.Toggle("rotate", { "화면\n돌리기" }, "화면 가로·세로 바꾸기", { false }, h::rotate, keepOpen = false),
            )
        } else scrollItem(h)
        // ⑩ 웹 페이지
        val web = DialAction.Open("web", "🌐\n웹\n페이지", "노트북에 열린 웹 페이지 조작", CLS_WEB)
        // ⑪ 노트북으로 폰 쓰기
        val remote = DialAction.Group("g_remote", "🤝\n노트북으로\n폰 쓰기", "노트북으로 이 폰 조작하기, 내 폰 화면 보여 주기") {
            buildList {
                add(DialAction.Toggle("uni_allow", { "노트북이\n폰 조작" }, "노트북 키보드·마우스로 이 폰을 조작하도록 허용(시작은 노트북 앱에서)", h::uniAllowOn, h::toggleUniAllow))
                if (h.uniConsentPending()) {
                    add(DialAction.Run("uni_yes", "넘기기\n허용", "노트북이 이 폰을 조작하려고 해요: 허용") { h.uniConsent(true) })
                    add(DialAction.Run("uni_no", "넘기기\n거절", "노트북이 이 폰을 조작하려고 해요: 거절") { h.uniConsent(false) })
                }
                add(DialAction.Toggle("uni_stop", { "조작\n끝내기" }, "노트북이 폰을 조작 중이면 끝내기(켜져 있으면 조작 중)", h::uniActive, h::uniStop))
                add(DialAction.Toggle("share_allow", { "내 폰\n보여주기" }, "노트북이 내 폰 화면을 보고 조작해도 되게 허용", h::shareAllowOn, h::toggleShareAllow))
                add(DialAction.Toggle("share_stop", { "보여주기\n끝내기" }, "내 폰 화면을 노트북에 보여 주는 중이면 끝내기(켜져 있으면 보여 주는 중)", h::shareActive, h::shareStop))
                add(DialAction.Run("remote_more", "자세한\n설정", "항상 허용 목록·접근성·안 되는 것 등 자세한 설정") { h.openCards("remote") })
                if (h.a11yMissing()) add(DialAction.Run("a11y", "접근성\n켜기", "폰 조작에 필요한 접근성 서비스(LinkBridge)를 켜러 가기") { h.openA11y() })
            }
        }
        // ⑫ 도움말
        val help = DialAction.Group("g_settings", "❓\n도움말", "사용법·링 안내·도구 탭") {
            buildList {
                if (pad) add(DialAction.Run("help", "마우스\n사용법", "핸드폰 마우스 사용법 다시 보기") { h.showHint() })
                else add(DialAction.Run("tools", "도구\n탭", "도구 탭 열기: 화면 보기는 그대로 두고, 도구 탭 첫 화면 위 배너로 돌아와요") { h.openTools() })
                add(DialAction.Run("legend", "링\n안내", "링 쓰는 법과 색 설명") { h.showLegend() })
            }
        }
        return listOf(screen, window, hand, tilt, auto, sound, write, edit, mouse, web, remote, help)
    }

    /** 링 밖 아래의 고정 단추(가운데 [닫기]와 헷갈리지 않게 따로 둔다). */
    fun exit(h: RingHost): DialAction.Run = DialAction.Run("quit", ExitLabels.EXIT, "이 화면 끝내기 (노트북과의 연결은 그대로예요)") { h.quit() }

    private fun scrollItem(h: RingHost) = DialAction.Toggle("scroll", { "스크롤\n모드" }, "스크롤 모드: 한 손가락으로 끌면 스크롤", h::scrollOn, h::toggleScroll)

    private fun audioToggle(h: RingHost): DialAction {
        val why = h.audioReason()
        // 켜져 있는 동안에는 연결 판정이 잠깐 흔들려도 '끄기'가 회색으로 바뀌지 않는다(끄는 길은 늘 열려 있어야 한다).
        if (why != null && !h.audioRunning()) return DialAction.Disabled("audio", "소리\n받기", "노트북 소리를 폰으로 받기", why)
        return DialAction.Toggle("audio", { app.linkbridge.core.AudioRingLogic.label(h.audioRunning(), h.audioPaused()) }, app.linkbridge.core.AudioRingLogic.desc(h.audioRunning(), h.audioPaused()), { h.audioRunning() && !h.audioPaused() }, { if (h.audioRunning() && h.audioPaused()) h.audioResume() else h.toggleAudio() })
    }

    /**
     * [말·자동]의 자동 도구: 상태판·눕히면·던지기·허공 그리기·박수·자리 비움.
     * 누르면 미래 도구 화면이 열려 켜기 안내를 보인다. 센서가 없는 기기·연결 없음은 그 화면 안에서 이유를 알려 준다(링에서는 항상 보인다).
     */
    fun fxItems(h: RingHost): List<DialAction> = listOf(
        DialAction.Run("fx_hud", "노트북\n상태판", "누르면 → 노트북 배터리·CPU·연결 상태를 계기판으로 봐요") { h.openFx("hud") },
        DialAction.Run("fx_auto", "눕히면\n마우스", "(실험) 기본 꺼짐. 폰을 눕히면 핸드폰 마우스, 다시 세우면 미래 도구 화면. 주머니면 전송 멈춤") { h.openFx("auto") },
        DialAction.Run("fx_fling", "던져서\n보내기", "휙 밀면 → 복사한 글·주소가 노트북으로, 당기면 노트북 지금 탭이 폰으로") { h.openFx("fling") },
        DialAction.Run("fx_pen", "허공에\n그려 명령", "허공에 ✓ ✗ ○ 나 선을 그리면 → 노트북에서 저장·취소·새로고침·음량") { h.openFx("pen") },
        DialAction.Run("fx_clap", "박수\n명령", "(실험) 박수 두 번 → 노트북 음소거 또는 잠금") { h.openFx("clap") },
        DialAction.Run("fx_presence", "자리 비우면\n잠금", "(실험) 앞 카메라에서 얼굴이 사라지면 → 노트북을 잠글지 물어요") { h.openFx("presence") },
    )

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
            add(DialAction.Toggle("ft_shake", { "흔들기\n" + h.shakeLabel() }, "폰 흔들기 동작 바꾸기", { false }, h::cycleShake))
        }
        add(DialAction.Toggle("ft_swipe", { "세 손가락\n" + h.swipeLabel() }, "세 손가락 좌우 밀기 동작 바꾸기", { false }, h::cycleSwipe))
        add(DialAction.Run("ft_legend", "동작\n도움말", "미래 터치 제스처 목록 보기") { h.showFutureLegend() })
        add(DialAction.Run("ft_more", "자세한\n설정", "미래 민감도·기울기·세 손가락·흔들기 값을 한 화면에서 정하기(미래 터치가 꺼져 있어도 열려요)") { h.openCards("future") })
    }

    /** 공중 마우스(센서: 폰을 기울여 커서 이동). 미래 터치가 꺼져 있어도 켤 수 있다(켜면 미래 터치 잠금 규칙을 따른다). 감도는 터치 커서 속도와 따로 저장한다. */
    fun airItems(h: RingHost): List<DialAction> = listOf(
        DialAction.Toggle(DialModel.ID_AIR, { "공중\n마우스" }, "공중 마우스: 켜면 아래에 기울이기 영역이 생겨요. 누른 채 폰을 기울이면 커서가 움직여요", h::airOn, h::toggleAir),
        DialAction.Toggle("air_speed", { "공중\n빠르기 " + h.airSpeedLabel() }, "공중 마우스 빠르기 바꾸기(손가락 커서 속도와는 따로 저장돼요)", { false }, h::cycleAirSpeed),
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

    /** [말·자동]의 말로 조작(핸드폰 마우스에서만). */
    fun voiceItems(h: RingHost): List<DialAction> {
        val jr = h.jarvisReason()
        val desc = "켜면 → 🎤를 누르고 \"이거 닫아\"처럼 말하면 가리킨 창이 그대로 움직여요(Windows 노트북, 마이크는 듣는 동안만)"
        return listOf(
            if (jr != null) DialAction.Disabled("ft_voice", "말로\n조작", desc, jr)
            else DialAction.Toggle("ft_voice", { "말로\n조작" }, desc, h::jarvisOn, h::toggleJarvis, keepOpen = false),
        )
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

/** 폰으로 가리키기·말로 창 조작 항목. 센서·음성 인식이 없으면 사라지지 않고 이유와 함께 회색으로 남는다. */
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
        Feature("holo", "미래 · 창 카드 보기(던지기·확대·겹쳐 보기)"),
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
        Feature("quit", "나가기(화면 끝내기)"),
        Feature("future", "미래 · 미래 터치(보기 링에서는 핸드폰 마우스로 이동)"),
        Feature("touchpad", "핸드폰 마우스로 이동", setOf(RingMode.VIEWER)),
        Feature("view", "노트북 화면 보기", PAD),
        Feature("tools", "도구 탭 열기(화면 보기 유지)", setOf(RingMode.VIEWER)),
        Feature(DialModel.ID_AIR, "미래 · 공중 마우스", PAD), Feature("air_speed", "미래 · 공중 마우스 감도", PAD), Feature("speed", "마우스 · 커서 속도(손가락)", PAD), Feature("haptic", "마우스 · 클릭 진동", PAD),
        Feature("center", "마우스 · 커서 가운데로", PAD), Feature("air_inv", "미래 · 공중 상하 반전", PAD),
        Feature("ft_sens", "미래 민감도", PAD), Feature("ft_tilt", "미래 터치 기울기", PAD), Feature("ft_cal", "기울기 맞추기", PAD),
        Feature("ft_shake", "미래 터치 흔들기", PAD), Feature("ft_swipe", "미래 터치 세 손가락", PAD),
        Feature("ft_wand", "미래 · 폰으로 가리키기", PAD), Feature("ft_wand_mode", "지휘봉 모드(지휘봉·발표)", PAD), Feature("ft_present", "발표 모드 한 번에 시작", PAD), Feature("ft_wand_cal", "지휘봉 기준 맞추기", PAD),
        Feature("ft_wand_axis", "지휘봉 가리키는 쪽", PAD), Feature("ft_voice", "미래 · 말로 창 조작", PAD),
        Feature("ft_legend", "미래 터치 제스처 도움말", PAD), Feature("ft_cam", "미래 · 카메라 손짓", PAD), Feature("ft_air_set", "허공 포인터 설정·보정", PAD), Feature("ft_more", "미래 터치 세부 설정", PAD),
        Feature("fx_hud", "노트북 상태판"), Feature("fx_auto", "눕히면 마우스"), Feature("fx_fling", "던져서 보내기·가져오기"),
        Feature("fx_pen", "허공에 그려 명령"), Feature("fx_clap", "박수 명령"), Feature("fx_presence", "자리 비우면 잠금"),
        Feature("rotate", "화면 돌리기", PAD), Feature("lefty", "마우스 · 버튼 위치(왼손)", PAD), Feature("help", "사용법", PAD),
    )
}
