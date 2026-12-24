package app.linkbridge.core

/** 손가락 터치를 탭·끌기로 가르는 순수 규칙(시간 ms, 거리 px; [slop] 은 시스템 터치 흔들림 허용치). */
object TouchRules {
    /** 터치패드: 이만큼 누르고 있으면 끌기(왼쪽 버튼 누름). */
    const val PAD_LONG_PRESS_MS = 380L
    /** 화면 보기: 누른 지 이 시간 안의 작은 미끄러짐은 아직 끌기가 아니다. */
    const val DRAG_SETTLE_MS = 120L
    /** 화면 보기: 빨라도 이 배수의 [slop] 을 넘으면 바로 끌기다. */
    const val DRAG_SURE_SLOPS = 3f

    /** 터치패드에서 손을 뗐을 때 클릭인가. 길게 누름이 되기 전까지는 모두 탭이다(그 사이에 '아무 일도 없는' 시간이 없게). */
    fun isPadTap(elapsedMs: Long, dist: Float, slop: Float) = elapsedMs < PAD_LONG_PRESS_MS && dist <= slop

    /** 화면 보기(손가락 = 그 자리)에서 지금 끌기를 시작할까. */
    fun startsDrag(elapsedMs: Long, dist: Float, slop: Float) =
        dist > slop && (elapsedMs >= DRAG_SETTLE_MS || dist > slop * DRAG_SURE_SLOPS)
}
