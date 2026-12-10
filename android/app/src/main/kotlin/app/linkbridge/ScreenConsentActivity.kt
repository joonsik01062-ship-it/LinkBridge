package app.linkbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import app.linkbridge.link.ScreenSource

/** 안드로이드의 화면 공유 허용 창을 띄우는 투명 화면(노트북이 화면 보기를 요청했을 때). 결과는 [ScreenSource]로 넘긴다. */
class ScreenConsentActivity : Activity() {
    private var answered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sid = intent.getStringExtra(EXTRA_SESSION)
        if (sid == null || !ScreenSource.isPending(sid)) { finish(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        runCatching { startActivityForResult(mpm.createScreenCaptureIntent(), 1) }.onFailure { answer(false, 0, null) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        answer(resultCode == RESULT_OK && data != null, resultCode, data)
    }

    private fun answer(ok: Boolean, code: Int, data: Intent?) {
        if (answered) return
        answered = true
        val sid = intent.getStringExtra(EXTRA_SESSION).orEmpty()
        if (ok) ScreenSource.onConsent(this, sid, code, data!!) else ScreenSource.onDeclined(sid)
        finish()
    }

    override fun onDestroy() {
        // 창을 그냥 닫은(뒤로 가기 등) 경우도 거절로 처리한다.
        if (!answered) { answered = true; ScreenSource.onDeclined(intent.getStringExtra(EXTRA_SESSION).orEmpty()) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION = "session"
        fun intent(c: Context, sid: String) = Intent(c, ScreenConsentActivity::class.java).putExtra(EXTRA_SESSION, sid).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
