package app.linkbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.core.link.HandoffResult
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs

/**
 * 공유 메뉴([공유] -> LinkBridge)로 받은 글에서 웹 주소를 뽑아 노트북으로 보낸다. 투명하고 곧 끝나는 창이다.
 *
 * - 주소 찾기: 공유한 글에서 앞뒤 글자가 있어도 **첫 http/https 주소**를 쓴다. 없으면 "주소가 없어요".
 * - 노트북 고르기: 지금 연결된(같은 Wi-Fi 또는 인터넷) 노트북이 1대면 바로 보내고, 2대 이상이면 고르는 목록을 보인다.
 * - **연결을 기다리지 않는다**: 연결된 노트북이 없으면 곧바로 "노트북과 연결되어 있지 않아요"라고 알린다.
 * - 결과(열었어요 / 확인하면 열려요 / 못 열었어요 / 보냈어요)는 토스트로 알린다. 보내는 일은 앱 프로세스의 백그라운드 스레드가 하므로
 *   이 창이 먼저 끝나도 이어진다(연결 서비스가 돌고 있는 동안에만 보낼 수 있다).
 */
class ShareReceiverActivity : Activity() {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkRuntime.init(this)
        val text = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        val title = (intent?.getCharSequenceExtra(Intent.EXTRA_SUBJECT) ?: intent?.getCharSequenceExtra(Intent.EXTRA_TITLE))?.toString()
        val url = PageHandoff.extractFirstUrl(text)
        if (url == null) { toastAndFinish(R.string.share_no_url); return }
        val problem = PageHandoff.validateUrl(url).problem
        if (problem != null) { toastAndFinish(HandoffMessages.res(HandoffOutcome.INVALID_URL, problem)); return }
        if (!PageHandoffPrefs.enabled(this)) { toastAndFinish(R.string.handoff_disabled); return }
        // 서비스가 꺼져 있었다면 켜 둔다(다음에는 연결돼 있을 수 있다). 이번에는 기다리지 않는다.
        LinkRuntime.ensureStarted(this)
        val reach = LinkRuntime.reachable()
        when {
            reach.isEmpty() -> toastAndFinish(if (LinkRuntime.connecting(this)) R.string.handoff_connecting else R.string.handoff_not_connected)
            reach.size == 1 -> send(reach[0].deviceId, url, title)
            else -> {
                val names = reach.map { if (it.viaRelay) getString(R.string.share_via_internet, it.name) else it.name }.toTypedArray()
                dialog = AlertDialog.Builder(this)
                    .setTitle(R.string.share_pick_title)
                    .setItems(names) { _, i -> send(reach[i].deviceId, url, title) }
                    .setOnCancelListener { finish() }
                    .show()
            }
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun send(deviceId: String, url: String, title: String?) {
        val app = applicationContext
        toast(app, app.getString(R.string.share_sending), Toast.LENGTH_SHORT)
        LinkRuntime.sendPageHandoffAsync(deviceId, url, title) { r -> toast(app, resultText(app, r)) }
        finish()
    }

    private fun toastAndFinish(res: Int) {
        toast(applicationContext, getString(res))
        finish()
    }

    private companion object {
        private fun resultText(c: Context, r: HandoffResult) = HandoffMessages.text(c, r)

        /** 어느 스레드에서 불려도 메인 스레드에서 토스트를 띄운다. */
        private fun toast(c: Context, msg: String, length: Int = Toast.LENGTH_LONG) {
            Handler(Looper.getMainLooper()).post { Toast.makeText(c, msg, length).show() }
        }
    }
}
