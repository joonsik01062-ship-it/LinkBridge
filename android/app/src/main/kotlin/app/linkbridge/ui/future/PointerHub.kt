package app.linkbridge.ui.future

import android.content.Context
import android.widget.Toast
import app.linkbridge.core.PointerKind
import app.linkbridge.core.PointerOwnerModel

/**
 * 핸드폰 마우스 화면 하나가 가진 '커서 소유자' 연결부. 판단은 lbcore [PointerOwnerModel] 이 하고, 여기서는
 * ① 새로 켜진 기능이 [claim] 하면 ② 먼저 켜져 있던 기능의 끄기 동작을 부르고 ③ 이유를 토스트로 알린다.
 * 각 기능은 켜는 곳에서 [claim], 끄는 곳에서 [release] 를 부르고, 자기를 끄는 동작은 [offHandlers] 에 등록한다(TouchpadActivity 가 등록).
 */
class PointerHub(private val ctx: Context) {
    private val model = PointerOwnerModel()
    val owner: PointerKind get() = model.owner
    /** 다른 기능이 커서를 가져갈 때 불리는 '내 기능 끄기'. 끄는 코드가 [release] 를 불러도 이미 소유가 넘어간 뒤라 아무 일도 없다. */
    val offHandlers = HashMap<PointerKind, () -> Unit>()

    fun claim(kind: PointerKind) {
        val c = model.claim(kind)
        val d = c.displaced ?: return
        runCatching { offHandlers[d]?.invoke() }
        c.reason?.let { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() }
    }

    fun release(kind: PointerKind) = model.release(kind)
}
