package app.linkbridge.link

import android.content.Context
import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState

/**
 * 볼륨 버튼을 "다음 슬라이드" 표시로 쓴다. 활성 MediaSession에 원격 볼륨을 걸면 화면이 켜져 있고 앱이 앞에 있는 동안
 * 시스템이 볼륨 키를 이 세션으로 보낸다(소리 크기는 바뀌지 않는다). 폰 제조사·버전에 따라 안 될 수 있어(실기기 미확인) 화면의 큰 버튼이 기본이다.
 * 쓰는 동안만 켜고 반드시 [stop]으로 끈다.
 */
class VolumeKeyPad(private val ctx: Context, private val onKey: (up: Boolean) -> Unit) {
    private var session: MediaSession? = null

    fun start(): Boolean {
        if (session != null) return true
        return runCatching {
            val s = MediaSession(ctx, "lb-coach-keys")
            val vp = object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) { if (direction != 0) onKey(direction > 0) }
            }
            s.setPlaybackToRemote(vp)
            s.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_PLAYING, 0, 1f).build())
            s.isActive = true
            session = s
            true
        }.getOrDefault(false)
    }

    fun stop() {
        session?.let { runCatching { it.isActive = false; it.release() } }
        session = null
    }

    @Suppress("unused") private val audio: AudioManager? get() = ctx.getSystemService(AudioManager::class.java)
}
