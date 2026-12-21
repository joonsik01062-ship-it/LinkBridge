package app.linkbridge.ui

/**
 * 링 항목·묶음이 '마우스' 쪽인지 '미래' 쪽인지 정하는 분류표(한 곳). 기준(사용자가 확정):
 *  - 마우스 = 화면을 손가락으로 만져 하는 포인터 조종과 평범한 조작(이동·클릭·스크롤·속도·클릭 진동·버튼 위치·키보드·단축키·창/화면 열기·웹·글과 명령).
 *  - 미래 = 센서·카메라·마이크·제스처 계열(기울기·공중 마우스·흔들기·근접·카메라 손짓·허공 지휘봉·홀로그램 창·말로 명령·여러 손가락 제스처·미래 도구 6종).
 *  - 공통 = 어느 쪽도 아닌 것(소리·폰 이동·보기 설정·링 안내·화면 보기 종료).
 * 새 링 항목을 만들면 여기에도 적어야 하고, [RingKindsTest] 가 빠진 것과 섞인 것을 잡는다.
 * 마우스 묶음([MOUSE_GROUPS])에는 MOUSE 항목만, 미래 묶음([FUTURE_GROUPS])에는 FUTURE 항목만 둔다.
 */
object RingKinds {
    enum class Side { MOUSE, FUTURE, COMMON }

    /** 1단계 묶음 아이디 → 소속. 마우스 묶음 */
    val MOUSE_GROUPS: Set<String> = setOf("g_mouse", "g_keys", "g_window")
    /** 미래 묶음: 제스처·센서 / 허공·카메라·음성 / 미래 도구. */
    val FUTURE_GROUPS: Set<String> = setOf("g_future", "g_future_air", "g_future_tools")

    private val FUTURE_IDS: Set<String> = setOf(
        // 제스처·센서
        "future", "ft_sens", "ft_tilt", "ft_cal", "ft_shake", "ft_swipe", "ft_legend", "ft_more",
        DialModel.ID_AIR, "air_speed", "air_inv",
        // 허공·카메라·음성
        "ft_wand", "ft_present", "ft_wand_mode", "ft_wand_cal", "ft_wand_axis", "ft_voice", "ft_cam", "ft_air_set",
        // 미래 도구(홀로그램 창 포함)
        "fx_hud", "fx_auto", "fx_fling", "fx_pen", "fx_clap", "fx_presence", "holo",
    )

    private val COMMON_IDS: Set<String> = setOf(
        "audio", "audio_vol_up", "audio_vol_down", "audio_latency", "audio_night", "audio_more",
        "uni_allow", "uni_yes", "uni_no", "uni_stop", "share_allow", "share_stop", "remote_more", "a11y",
        "rotate", "help", "legend", "quality", "tools", "quit",
        "g_sound", "g_remote", "g_settings",
    )

    /** 마우스 쪽 항목(만지는 포인터 조종과 평범한 조작). */
    private val MOUSE_IDS: Set<String> = setOf(
        "scroll", "speed", "center", "haptic", "lefty", "touchpad",
        "kb", "copy", "paste", "cut", "undo", "all", "esc",
        "layout", "windows", "view", "web", "cmd",
    ) + MOUSE_GROUPS

    fun sideOf(id: String): Side? = when (id) {
        in FUTURE_IDS, in FUTURE_GROUPS -> Side.FUTURE
        in MOUSE_IDS -> Side.MOUSE
        in COMMON_IDS -> Side.COMMON
        else -> null
    }

    fun knownIds(): Set<String> = FUTURE_IDS + MOUSE_IDS + COMMON_IDS + FUTURE_GROUPS
}
