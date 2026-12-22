package app.linkbridge.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import app.linkbridge.core.PcmQueue
import app.linkbridge.link.AudioCastPlayer
import app.linkbridge.link.AudioCastPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ScreenSource
import app.linkbridge.link.ScreenSourcePrefs
import app.linkbridge.link.UniInput
import app.linkbridge.link.UniInputPrefs
import app.linkbridge.link.UrlReaderService

/**
 * 링 동작 연결의 안드로이드 쪽 공통 부분(소리·통합 입력·내 폰 보여 주기). 화면별 항목(마우스·키보드 등)은 각 화면이 덮어쓴다.
 * 입력 처리(마우스·키 전송)는 여기에 없다.
 */
open class AndroidRingHost(protected val ctx: Context, protected val device: String?) : RingHost {
    override fun audioReason(): String? {
        val d = device ?: return DialModel.WHY_NO_LINK
        val f = LinkRuntime.peerFeatures(d) ?: return DialModel.WHY_NO_LINK
        return if (AudioCastPlayer.supported(d) && AudioCastPlayer.direct(d)) null
        else if (app.linkbridge.core.AudioCastMessages.FEATURE in f) DialModel.WHY_NO_LINK else DialModel.WHY_NOT_ALLOWED
    }
    override fun audioRunning() = AudioCastPlayer.isRunning()
    override fun audioPaused() = AudioCastPlayer.ui.phase == AudioCastPlayer.Phase.PAUSED
    override fun audioResume() { AudioCastPlayer.userResume(); watchAudio() }
    override fun toggleAudio() {
        if (AudioCastPlayer.isRunning()) { AudioCastPlayer.stop(); return }
        device?.let { AudioCastPlayer.start(ctx.applicationContext, it); watchAudio() }
    }

    /** 링에서는 소리 카드가 안 보이므로, 시작 실패·끊김 이유를 토스트로 한 번씩 보인다(상태만 관찰; 플레이어 내부는 건드리지 않는다). */
    private fun watchAudio() {
        // 이미 지켜보는 중이면 새로 만들지 않는다(켤 때마다·다시 재생할 때마다 관찰기가 쌓이지 않게 하나만 둔다).
        if (!AudioWatch.begin()) return
        val gate = app.linkbridge.core.AudioToastGate("")
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        var ticks = 0
        val app = ctx.applicationContext
        h.post(object : Runnable {
            override fun run() {
                val u = AudioCastPlayer.ui
                val msg = gate.observe(u.phase.name, u.message)
                if (msg != null) android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show()
                // 끝났거나(IDLE) 너무 오래(2시간) 지나면 관찰을 멈춘다. 켜기 시작 직후 IDLE(아직 start 가 상태를 못 바꿨을 수 있음)은 한 번 넘긴다.
                if (!gate.finished && ++ticks < 14_400) h.postDelayed(this, 500) else AudioWatch.end()
            }
        })
    }
    override fun volumeStep(delta: Int) {
        val max = AudioCastPlayer.maxVolume(ctx).coerceAtLeast(1)
        val v = AudioCastPlayer.setVolume(ctx, (AudioCastPlayer.volume(ctx) + delta).coerceIn(0, max))
        android.widget.Toast.makeText(ctx.applicationContext, "폰 음량 $v / $max", android.widget.Toast.LENGTH_SHORT).show()
    }
    private val limits = intArrayOf(PcmQueue.MIN_LIMIT_MS, 150, 250, 400).distinct().sorted()
    override fun latencyLabel() = AudioCastPrefs.limitMs(ctx).toString() + "ms"
    override fun cycleLatency() {
        val cur = AudioCastPrefs.limitMs(ctx)
        AudioCastPlayer.setLimit(ctx, limits.firstOrNull { it > cur } ?: limits.first())
    }
    override fun nightOn() = AudioCastPrefs.nightOn(ctx)
    override fun toggleNight() {
        AudioCastPrefs.setNightOn(ctx, !AudioCastPrefs.nightOn(ctx))
        AudioCastPlayer.setVolume(ctx, AudioCastPlayer.volume(ctx))
    }

    override fun uniAllowOn() = UniInputPrefs.enabled(ctx)
    override fun toggleUniAllow() {
        val on = !UniInputPrefs.enabled(ctx)
        UniInputPrefs.setEnabled(ctx, on)
        if (!on) UniInput.userStop(ctx)
    }
    override fun uniActive() = UniInput.ui.phase == UniInput.Phase.ACTIVE
    override fun uniStop() {
        if (UniInput.ui.phase != UniInput.Phase.ACTIVE) { android.widget.Toast.makeText(ctx, "지금은 노트북이 이 폰을 조작하고 있지 않아요.", android.widget.Toast.LENGTH_SHORT).show(); return }
        UniInput.userStop(ctx)
    }
    override fun uniConsentPending() = UniInput.ui.phase == UniInput.Phase.CONSENT
    override fun uniConsent(allow: Boolean) { UniInput.consent(ctx, if (allow) UniInput.ACT_ALLOW else UniInput.ACT_DENY) }

    override fun shareAllowOn() = ScreenSourcePrefs.enabled(ctx)
    override fun toggleShareAllow() {
        val on = !ScreenSourcePrefs.enabled(ctx)
        ScreenSourcePrefs.setEnabled(ctx, on)
        if (!on) ScreenSource.userStop()
    }
    override fun shareActive() = ScreenSource.active
    override fun shareStop() {
        if (!ScreenSource.active) { android.widget.Toast.makeText(ctx, "지금은 내 폰 화면을 보여 주고 있지 않아요.", android.widget.Toast.LENGTH_SHORT).show(); return }
        ScreenSource.userStop()
    }

    override fun a11yMissing() = (UniInputPrefs.enabled(ctx) || ScreenSourcePrefs.enabled(ctx)) && !UrlReaderService.isEnabled(ctx)
    override fun openFx(page: String) {
        val d = device ?: return
        ctx.startActivity(app.linkbridge.ui.future.FxActivity.intent(ctx, d, page))
    }
    override fun openA11y() { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** 소리 토스트 관찰기가 동시에 하나만 돌게 하는 표시(프로세스 전체에서 하나). */
internal object AudioWatch {
    private var running = false
    @Synchronized fun begin(): Boolean { if (running) return false; running = true; return true }
    @Synchronized fun end() { running = false }
}

/** 링 항목 중 다른 화면으로 가는 것을 못 쓰는 이유(한 단어)와 판정 환경. */
object RingEnvs {
    private fun featureOf(className: String): String? = when {
        className.endsWith("LayoutActivity") || className.endsWith("WindowsActivity") || className.endsWith("HoloActivity") -> "layout"
        className.endsWith("WebControlActivity") -> "web"
        className.endsWith("CmdActivity") -> "cmd"
        className.endsWith("TouchpadActivity") -> "remote_control"
        className.endsWith("ScreenViewerActivity") -> "screen_view"
        else -> null
    }

    fun openReason(ctx: Context, device: String?, className: String): String? {
        if (!DialMenuView.canOpen(ctx, className)) return DialModel.WHY_UNSUPPORTED
        val need = featureOf(className) ?: return null
        val d = device ?: return DialModel.WHY_NO_LINK
        val f = LinkRuntime.peerFeatures(d) ?: return DialModel.WHY_NO_LINK
        if (need in f) return null
        return if (need == "layout" && LinkRuntime.peerPlatform(d) == app.linkbridge.core.Platform.MACOS) DialModel.WHY_WINDOWS_ONLY else DialModel.WHY_NOT_ALLOWED
    }

    fun env(ctx: Context, device: String?, hasGyro: Boolean) = DialModel.Env({ openReason(ctx, device, it) }, hasGyro)
}
