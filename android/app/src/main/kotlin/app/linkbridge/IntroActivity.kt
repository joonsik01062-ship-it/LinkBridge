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

/** 켤 때 인트로를 자동으로 틀지. 기본은 켤 때마다 튼다(누르면 건너뜀). 화면 시험에서만 끈다. */
object IntroPrefs {
    private fun prefs(c: Context) = c.getSharedPreferences("lb_intro", Context.MODE_PRIVATE)
    fun autoPlay(c: Context): Boolean = prefs(c).getBoolean("auto", true)
    fun setAutoPlay(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto", on).apply()

    /** 처음 보여 줄 인트로(사진·파일·손글씨가 오가는 영상)를 이미 틀었는지. 그다음부터는 로고만 오가는 영상. */
    fun firstShown(c: Context): Boolean = prefs(c).getBoolean("first_shown", false)
    fun setFirstShown(c: Context) = prefs(c).edit().putBoolean("first_shown", true).apply()
}

/**
 * 인트로(1440×3120, 11.4초)를 세로 화면 전체로 튼다. 잘라내지 않고 비율 그대로 맞춘다.
 * 설치(또는 이 버전으로 업데이트)하고 처음 한 번은 intro_first, 그다음부터는 intro.
 * 화면을 누르면 건너뛰고, 끝나거나 재생에 실패하면 바로 닫힌다. 벨소리가 무음·진동이면 소리 없이, 듣던 음악은 끊지 않는다.
 */
class IntroActivity : ComponentActivity() {
    private var video: VideoView? = null
    private var position = 0
    private var first = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        first = savedInstanceState?.getBoolean(FIRST)
            ?: if (intent.hasExtra(FIRST)) intent.getBooleanExtra(FIRST, false) else !IntroPrefs.firstShown(this)
        val silent = getSystemService(AudioManager::class.java)?.ringerMode != AudioManager.RINGER_MODE_NORMAL
        val v = VideoView(this).apply {
            setAudioFocusRequest(AudioManager.AUDIOFOCUS_NONE)
            setVideoURI(Uri.parse("android.resource://$packageName/${if (first) R.raw.intro_first else R.raw.intro}"))
            setOnPreparedListener { mp -> if (silent) mp.setVolume(0f, 0f); if (first) IntroPrefs.setFirstShown(this@IntroActivity); start() }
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(FIRST, first)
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
        private const val FIRST = "first"

        /** 켤 때: 처음 한 번은 첫 인트로, 그다음부터는 기본 인트로. */
        fun start(c: Context) = c.startActivity(Intent(c, IntroActivity::class.java))

        /** 설정에서 골라 다시 보기. */
        fun replay(c: Context, first: Boolean) =
            c.startActivity(Intent(c, IntroActivity::class.java).putExtra(FIRST, first))
    }
}
