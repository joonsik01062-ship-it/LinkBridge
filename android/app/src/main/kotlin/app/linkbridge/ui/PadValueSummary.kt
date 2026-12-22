package app.linkbridge.ui

import app.linkbridge.core.PadMotion

/** 설정 화면에 보이는 핸드폰 마우스(마우스 쪽)·미래 쪽 현재 값 요약(순수 계산, 시험 대상). 바꾸는 곳은 핸드폰 마우스 화면의 링이다. */
object PadValueSummary {
    private fun speed(idx: Int) = "×" + "%.1f".format(PadMotion.SPEEDS[idx.coerceIn(0, PadMotion.SPEEDS.size - 1)])

    /** 마우스: 손가락 커서 속도·클릭 진동·버튼 위치. */
    fun mouse(speedIdx: Int?, haptic: Boolean, lefty: Boolean): String =
        "커서 속도 ${"×" + "%.1f".format(PadMotion.gainFor(speedIdx))} · 클릭 진동 ${if (haptic) "켜짐" else "꺼짐"} · 버튼 위치 ${if (lefty) "오른쪽(왼손용)" else "왼쪽"}"

    /** 미래: 공중 감도(센서)와 미래 민감도(미래 터치·지휘봉·카메라 손짓), 기울기·세 손가락·흔들기. */
    fun future(airSpeedIdx: Int, sens: Int, tilt: String, swipe: String, shake: String): String =
        "공중 감도 ${speed(airSpeedIdx)} · 미래 민감도 ${sens.coerceIn(1, 5)} · 기울기 $tilt · 세 손가락 $swipe · 흔들기 $shake"
}
