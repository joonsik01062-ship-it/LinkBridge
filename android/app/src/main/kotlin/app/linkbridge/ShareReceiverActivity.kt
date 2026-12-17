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
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs
import app.linkbridge.ui.tools.QuickOpenStore

/**
 * 공유 메뉴([공유] -> LinkBridge)로 받은 글에서 웹 주소를 뽑아 노트북으로 보낸다. 투명하고 곧 끝나는 창이다.
 *
 * - 주소 찾기: 공유한 글에서 앞뒤 글자가 있어도 **첫 http/https 주소**를 쓴다. 없으면 "주소가 없어요".
 * - 노트북 고르기: 지금 연결된(같은 Wi-Fi 또는 인터넷) 노트북이 1대면 바로 보내고, 2대 이상이면 고르는 목록을 보인다.
 * - 연결된 노트북이 없을 때: 등록한 노트북이 없으면 "먼저 노트북을 등록해 주세요", 연결하는 중이면 최대 15초 기다렸다가 연결되면 자동으로 보낸다
 *   (못 하면 "연결하지 못했어요..."), 연결도 시도 중이 아니면 곧바로 "연결되어 있지 않아요".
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
            reach.isEmpty() -> when {
                !LinkPrefs.hasPeers(this) -> toastAndFinish(R.string.handoff_no_peers)
                LinkRuntime.connecting(this) -> waitAndSend(url, title)
                else -> toastAndFinish(R.string.handoff_not_connected)
            }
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
        LinkRuntime.sendPageHandoffAsync(deviceId, url, title) { r ->
            runCatching { QuickOpenStore.recordIfSent(app, url, r.outcome, false) }
            toast(app, resultText(app, r))
        }
        finish()
    }

    /**
     * 연결하는 중이면 최대 15초 기다렸다가 연결되면 자동으로 보낸다. 기다림은 앱 프로세스의 백그라운드 스레드([LinkRuntime.sendWhenConnectedAsync])가
     * 하므로 이 창은 곧바로 끝낸다(투명한 창이 폰 화면을 가리지 않게). 등록된 노트북이 2대 이상 보이면 먼저 어느 쪽인지 고른다.
     */
    private fun waitAndSend(url: String, title: String?) {
        val known = LinkRuntime.registered()
        if (known.size <= 1) { startWaiting(null, url, title); return }
        val names = known.map { it.name }.toTypedArray()
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.share_pick_title)
            .setItems(names) { _, i -> startWaiting(known[i].deviceId, url, title) }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun startWaiting(deviceId: String?, url: String, title: String?) {
        val app = applicationContext
        toast(app, app.getString(R.string.share_connecting_wait), Toast.LENGTH_SHORT)
        // 콜백은 앱 컨텍스트만 잡는다(이 액티비티를 붙들지 않는다).
        LinkRuntime.sendWhenConnectedAsync(deviceId, url, title, onUpdate = { r -> toast(app, resultText(app, r)) }) { r -> toast(app, resultText(app, r)) }
        finish()
    }

    private fun toastAndFinish(res: Int) {
        toast(applicationContext, getString(res))
        finish()
    }

    private companion object {
        /**
         * 공유 메뉴·손잡이로 보낸 주소는 폰 브라우저 탭에서 온 것이다. 노트북이 열었으면 "넘어갔어요" + 폰 탭은 직접 닫으라고 알린다
         * (다른 앱의 탭은 이 앱이 닫을 수 없다: 접근성으로 남의 화면을 눌러 닫는 일은 하지 않는다).
         */
        private fun resultText(c: Context, r: HandoffResult) =
            if (r.outcome == HandoffOutcome.OPENED) c.getString(R.string.handoff_moved) else HandoffMessages.text(c, r)

        /** 어느 스레드에서 불려도 메인 스레드에서 토스트를 띄운다. */
        private fun toast(c: Context, msg: String, length: Int = Toast.LENGTH_LONG) {
            Handler(Looper.getMainLooper()).post { Toast.makeText(c, msg, length).show() }
        }
    }
}
