package app.linkbridge.core

/** 화면 보기(조종) 세션이 화면을 떠나 있을 때의 유예와, 끝난 이유를 쉬운 말로 바꾸는 순수 규칙(시험 가능). */
object ScreenGrace {
    /** 홈·최근 앱으로 나간 뒤 이만큼 안 돌아오면 세션을 끝낸다. */
    const val GRACE_MS = 60_000L

    /** 링에서 도구·다른 조종 화면으로 간 뒤 이만큼 안 돌아오면 세션을 끝낸다(앱 안에 머무는 동안만). */
    const val KEEP_MS = 10 * 60_000L

    /** 영상(또는 유지 신호)이 이만큼 안 오면 와이파이가 끊긴 것으로 본다. */
    const val FRAME_SILENCE_MS = 15_000L

    /**
     * 화면을 떠났을 때 기다릴 시간. 앱 안의 다른 화면(도구 탭 등)으로 갔으면 [KEEP_MS], 앱 전체가 뒤로 갔거나(홈·다른 앱) 그냥 떠났으면 [GRACE_MS].
     * 도구 탭으로 갔다가 홈으로 나간 경우도 앱이 뒤로 간 순간부터 [GRACE_MS]다.
     */
    fun graceMs(keepInApp: Boolean, appHidden: Boolean): Long = if (keepInApp && !appHidden) KEEP_MS else GRACE_MS

    /** 끝난 이유 코드를 사용자에게 보일 한 줄로. 알려진 이유가 없거나 사용자가 직접 끝낸 것이면 null. */
    fun endText(reason: String?): String? = when (reason) {
        null, "", "user" -> null
        "bg_grace" -> "화면 보기를 끝냈어요(노트북 연결은 그대로). 화면을 떠나 있었어요."
        "wifi_lost" -> "노트북 화면이 15초 넘게 오지 않아 끝냈어요. 와이파이가 끊겼거나, 노트북이 잠금 화면·UAC(관리자 권한 창) 같은 보안 화면이라 잠시 캡처가 막혔을 수 있어요."
        "peer_gone" -> "노트북과의 연결이 끊겨 끝났어요."
        "peer_stop" -> "노트북에서 화면 보기를 끝냈어요(노트북 화면이 꺼졌거나 허용이 꺼졌을 수 있어요)."
        "busy" -> "노트북이 이미 다른 화면 공유 중이에요."
        "disabled" -> "노트북에서 '폰이 화면 보기·조작 허용'이 꺼져 있어요."
        "timeout" -> "노트북이 응답하지 않아요. 노트북 앱이 켜져 있는지 확인하세요."
        "send_failed" -> "요청을 보내지 못했어요. 같은 Wi-Fi로 연결돼 있는지 확인하세요."
        else -> "화면 보기가 끝났어요."
    }
}
