package app.linkbridge.link

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.view.View
import app.linkbridge.core.DisplayModeInfo
import app.linkbridge.core.GuardedLock
import app.linkbridge.core.RefreshPick
import app.linkbridge.core.SimpleLock

/**
 * 노트북 화면을 보며 조종하는 동안(화면 보기·터치패드)만 와이파이 절전을 막는 잠금.
 * SDK 29+ 는 저지연 모드, 그 아래는 고성능 모드. 참조 카운트 없음 → [acquire] 를 여러 번 불러도 한 번 잡고,
 * [release] 는 어디서(onStop/onDestroy) 몇 번 불러도 안전하다([GuardedLock]). 권한(WAKE_LOCK·ACCESS_WIFI_STATE)은 매니페스트에 있다.
 * 효과(지연·튐 감소)는 실기기 측정 전까지는 추측이다.
 */
class LinkWifiLock(context: Context, tag: String) {
    private val real = object : SimpleLock {
        // 와이파이 서비스가 없거나 만들기가 실패해도 화면은 계속 열린다(잠금만 없이).
        private val lock: WifiManager.WifiLock? = runCatching {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createWifiLock(
                if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, tag,
            ).apply { setReferenceCounted(false) }
        }.getOrNull()
        override fun acquire() { runCatching { lock?.acquire() } }
        override fun release() { runCatching { lock?.takeIf { it.isHeld }?.release() } }
    }
    private val guard = GuardedLock(real)

    fun acquire() = guard.acquire()
    fun release() = guard.release()
    val held: Boolean get() = guard.held
}

/** 화면 주사율 요청: 같은 해상도에서 가장 빠른 모드를 창에 부탁한다. 이 두 화면에서만 켜고, 창이 사라지면 시스템이 원래대로 돌린다. */
object RefreshRequest {
    fun apply(act: Activity) {
        runCatching {
            @Suppress("DEPRECATION")
            val d = if (Build.VERSION.SDK_INT >= 30) act.display ?: return@runCatching else act.windowManager.defaultDisplay
            val modes = d.supportedModes.map { DisplayModeInfo(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
            val pick = RefreshPick.best(modes, d.mode.modeId)
            val lp = act.window.attributes
            if (pick != null && lp.preferredDisplayModeId != pick) {
                lp.preferredDisplayModeId = pick
                act.window.attributes = lp
            }
        }
        if (Build.VERSION.SDK_INT >= 35) runCatching {
            act.window.decorView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH)
        }
    }

    /** 이 화면을 떠날 때 요청을 거둔다(창이 살아 있어도 다음 화면에 영향이 없게). */
    fun clear(act: Activity) {
        runCatching {
            val lp = act.window.attributes
            if (lp.preferredDisplayModeId != 0) { lp.preferredDisplayModeId = 0; act.window.attributes = lp }
        }
        if (Build.VERSION.SDK_INT >= 35) runCatching { act.window.decorView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT) }
    }
}
