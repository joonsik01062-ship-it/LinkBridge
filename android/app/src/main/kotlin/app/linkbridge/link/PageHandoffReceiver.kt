package app.linkbridge.link

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.linkbridge.R
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.PageHandoffAck
import app.linkbridge.core.PageHandoffMsg

/**
 * 노트북이 보낸 페이지(PAGE_HANDOFF)를 폰이 받는다(10차 결정 5): **화면이 켜져 있으면 바로 열고, 꺼져 있거나 잠겨 있으면 알림**(탭하면 열기).
 * 바로 열기는 백그라운드에서 화면을 띄우므로 "다른 앱 위에 표시" 허용이 필요하다(없거나 막히면 알림으로 바꾼다).
 * 주소는 http/https만(규격 검사 [PageHandoff.validateUrl]); 같은 handoff_id가 다시 오면 열지 않고 이전 ACK를 되풀이한다.
 */
object PageHandoffReceiver {
    private const val CHANNEL = "page_incoming"
    private val seen = object : LinkedHashMap<String, PageHandoffAck>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, PageHandoffAck>?) = size > 64
    }
    private var notifId = 2000

    /** [sendAck]은 받은 길(직접/중계)로 ACK 본문을 돌려보낸다. */
    fun onFrame(app: Context, body: ByteArray, sendAck: (ByteArray) -> Unit) {
        val msg = runCatching { PageHandoffMsg.parse(body) }.getOrNull() ?: return
        val prior = synchronized(seen) { seen[msg.handoffId] }
        if (prior != null) { sendAck(prior.toBytes()); return }
        val ack = decide(app, msg)
        synchronized(seen) { seen[msg.handoffId] = ack }
        sendAck(ack.toBytes())
    }

    private fun decide(app: Context, m: PageHandoffMsg): PageHandoffAck {
        fun ack(shown: Boolean, state: String) = PageHandoffAck(m.handoffId, shown, null, state)
        if (!PageHandoffPrefs.enabled(app)) return ack(false, "disabled")
        if (PageHandoff.validateUrl(m.url).problem != null) return ack(false, "rejected")
        if (screenOnAndUnlocked(app) && HandleOverlay.canDraw(app) && tryOpen(app, m.url)) return ack(true, "opened")
        return if (notify(app, m)) ack(false, "asked") else ack(false, "rejected")
    }

    private fun screenOnAndUnlocked(c: Context): Boolean {
        val pm = c.getSystemService(PowerManager::class.java)
        val km = c.getSystemService(KeyguardManager::class.java)
        return pm?.isInteractive == true && km?.isKeyguardLocked == false
    }

    private fun viewIntent(url: String) = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun tryOpen(c: Context, url: String): Boolean = runCatching { c.startActivity(viewIntent(url)); true }.getOrDefault(false)

    private fun notify(c: Context, m: PageHandoffMsg): Boolean {
        val nm = NotificationManagerCompat.from(c)
        if (!nm.areNotificationsEnabled()) return false
        c.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, c.getString(R.string.incoming_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        val host = PageHandoff.validateUrl(m.url).valid?.host.orEmpty()
        val pi = PendingIntent.getActivity(c, m.handoffId.hashCode(), viewIntent(m.url), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(c.getString(R.string.incoming_title))
            .setContentText(m.title?.takeIf { it.isNotBlank() } ?: host)
            .setSubText(host)
            .setContentIntent(pi).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        return runCatching { nm.notify(synchronized(this) { notifId++ }, n); true }.getOrDefault(false)
    }
}
