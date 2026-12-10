package app.linkbridge

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import app.linkbridge.core.PageHandoff

/**
 * 브라우저가 아닌 앱에서 손잡이를 당겼을 때: 주소를 읽을 수 없으므로, 앱의 [공유]·[링크 복사]로 클립보드에 둔 링크가 있으면 그것을 노트북으로 보낸다.
 * 클립보드는 화면에 떠 있는 동안에만 읽을 수 있어서 투명 화면으로 잠깐 띄운다.
 */
class ClipboardSendActivity : Activity() {
    private var done = false

    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState) }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val text = getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = text?.let { PageHandoff.extractFirstUrl(it) }
        if (url != null) {
            startActivity(Intent(this, ShareReceiverActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url))
        } else {
            Toast.makeText(this, "이 앱은 주소를 읽을 수 없어요. 앱의 [공유]에서 LinkBridge를 고르거나, 링크를 복사한 뒤 다시 당겨 주세요.", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
