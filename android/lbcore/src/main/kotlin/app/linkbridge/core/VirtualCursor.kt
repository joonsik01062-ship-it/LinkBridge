package app.linkbridge.core

/**
 * 폰 화면 위 가상 커서의 위치 계산(순수). 노트북 쪽 변([exitEdge])을 [PUSH_OUT_PX] 이상 밀면 돌아가기를 요청한다.
 * 이동량은 노트북 픽셀 × [gain] = 폰 픽셀(실기기에서 조정 필요).
 */
class VirtualCursor(val width: Int, val height: Int, private val exitEdge: String, private val gain: Float = 2f) {
    var x = 0f
        private set
    var y = 0f
        private set
    private var over = 0f

    /** 노트북이 가장자리를 넘어 들어왔다: [edge]는 폰에서 들어온 변, [pos]는 그 변을 따른 위치(0~10000). */
    fun enter(edge: String, pos: Int) {
        val p = pos.coerceIn(0, 10000) / 10000f
        when (edge) {
            "left" -> { x = INSET; y = p * (height - 1) }
            "right" -> { x = width - 1 - INSET; y = p * (height - 1) }
            "top" -> { x = p * (width - 1); y = INSET }
            else -> { x = p * (width - 1); y = height - 1 - INSET }
        }
        over = 0f
    }

    /** 상대 이동. 돌아가기를 요청할 만큼 밀었으면 변을 따른 위치(0~10000), 아니면 null. */
    fun move(dx: Int, dy: Int): Int? {
        val nx = x + dx * gain
        val ny = y + dy * gain
        val pushed = when (exitEdge) {
            "left" -> -nx
            "right" -> nx - (width - 1)
            "top" -> -ny
            else -> ny - (height - 1)
        }
        over = if (pushed > 0) over + pushed else 0f
        x = nx.coerceIn(0f, (width - 1).toFloat())
        y = ny.coerceIn(0f, (height - 1).toFloat())
        if (over < PUSH_OUT_PX) return null
        over = 0f
        return alongExit()
    }

    private fun alongExit(): Int = when (exitEdge) {
        "left", "right" -> (y / (height - 1).coerceAtLeast(1) * 10000).toInt()
        else -> (x / (width - 1).coerceAtLeast(1) * 10000).toInt()
    }.coerceIn(0, 10000)

    /** 0~10000 정규화 좌표(RemoteInput 규격). */
    fun normX(): Int = (x / width.coerceAtLeast(1) * 10000).toInt().coerceIn(0, 10000)
    fun normY(): Int = (y / height.coerceAtLeast(1) * 10000).toInt().coerceIn(0, 10000)

    companion object {
        const val INSET = 8f
        const val PUSH_OUT_PX = 48f
    }
}
