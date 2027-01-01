package app.linkbridge.link

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import app.linkbridge.core.ClipPush

/** 노트북에서 복사한 글을 폰 클립보드에 넣는다. 민감 표시를 붙여 미리보기에 내용이 안 뜨게 하고, 기록하지 않는다. */
object ClipReceiver {
    private val main = Handler(Looper.getMainLooper())

    fun onFrame(ctx: Context, body: ByteArray) {
        val text = ClipPush.parse(body) ?: return
        val app = ctx.applicationContext
        main.post {
            val cm = app.getSystemService(ClipboardManager::class.java) ?: return@post
            val clip = ClipData.newPlainText("LinkBridge", text)
            if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            // 받았는지 눈으로 알 수 있게(내용은 보이지 않는다).
            val got = runCatching { cm.setPrimaryClip(clip) }.isSuccess
            runCatching { Toast.makeText(app, if (got) "노트북에서 복사한 글을 받았어요." else "노트북 글을 받았지만 클립보드에 넣지 못했어요.", Toast.LENGTH_SHORT).show() }
        }
    }
}
