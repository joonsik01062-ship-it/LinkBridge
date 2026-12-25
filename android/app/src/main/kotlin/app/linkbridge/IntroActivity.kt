package app.linkbridge

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.VideoView
import androidx.activity.ComponentActivity

/** 첫 실행 인트로(긴 영상)를 이미 봤는지. 값 하나만 저장한다. */
object IntroPrefs {
    private fun prefs(c: Context) = c.getSharedPreferences("lb_intro", Context.MODE_PRIVATE)
    fun seen(c: Context): Boolean = prefs(c).getBoolean("seen", false)
    fun markSeen(c: Context) = prefs(c).edit().putBoolean("seen", true).apply()
}

/**
 * 긴 인트로(16:9, 18초)를 가로 화면 전체로 한 번 튼다. 잘라내지 않고 비율 그대로 맞춘다.
 * 화면을 누르면 건너뛰고, 끝나거나 재생에 실패하면 바로 닫힌다. 벨소리가 무음·진동이면 소리 없이, 듣던 음악은 끊지 않는다.
 */
class IntroActivity : ComponentActivity() {
    private var video: VideoView? = null
    private var position = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IntroPrefs.markSeen(this) // 재생 도중 문제가 생겨도 켤 때마다 되풀이하지 않는다(설정에서 다시 볼 수 있다)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val silent = getSystemService(AudioManager::class.java)?.ringerMode != AudioManager.RINGER_MODE_NORMAL
        val v = VideoView(this).apply {
            setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
            setVideoURI(Uri.parse("android.resource://$packageName/${R.raw.intro}"))
            setOnPreparedListener { mp -> if (silent) mp.setVolume(0f, 0f); start() }
            setOnCompletionListener { finish() }
            setOnErrorListener { _, _, _ -> finish(); true }
            contentDescription = "LinkBridge 인트로. 화면을 누르면 건너뜁니다."
        }
        video = v
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF01030C.toInt())
            addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            setOnClickListener { finish() }
        }
        setContentView(root)
        hideBars()
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        }
    }

    override fun onPause() {
        position = video?.currentPosition ?: 0
        video?.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (position > 0) video?.run { seekTo(position); start() }
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    companion object {
        fun start(c: Context) = c.startActivity(Intent(c, IntroActivity::class.java))
    }
}
