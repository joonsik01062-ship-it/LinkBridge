package app.linkbridge.link

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import app.linkbridge.core.MsgType
import app.linkbridge.core.NotificationMirror

/**
 * 폰에 알림이 뜨면 규칙([NotificationMirror])에 따라 연결된 노트북으로 보낸다. 시스템 설정의 "알림 접근"을 사용자가 허용해야 동작한다.
 * 인증번호·금융 앱 알림은 보내지 않고 건수만 센다. 보낼 노트북이 없으면 아무것도 하지 않는다(쌓아 두지 않는다).
 */
class NotificationMirrorService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val c = applicationContext
        if (!NotificationMirrorPrefs.enabled(c)) return
        val n = sbn.notification ?: return
        val ex = n.extras
        val pm = c.packageManager
        val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault(sbn.packageName)
        val raw = NotificationMirror.Raw(
            key = sbn.key ?: "${sbn.packageName}:${sbn.id}", pkg = sbn.packageName, appName = name,
            title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
            postedAt = sbn.postTime,
            ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 || (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            groupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0, category = n.category,
        )
        val rules = NotificationMirror.Rules(NotificationMirrorPrefs.disabledApps(c), NotificationMirrorPrefs.messengerBody(c), c.packageName)
        when (NotificationMirror.decide(raw, rules)) {
            NotificationMirror.Verdict.SKIP -> {}
            NotificationMirror.Verdict.BLOCKED -> NotificationMirrorPrefs.addBlocked(c)
            NotificationMirror.Verdict.SEND, NotificationMirror.Verdict.SEND_APP_ONLY -> {
                val appOnly = NotificationMirror.isMessenger(raw.pkg) && !rules.messengerBody
                NotificationMirrorPrefs.markSeen(c, raw.pkg, name)
                val sent = Thread({ if (LinkRuntime.sendSmallToAll(MsgType.NOTIFICATION, NotificationMirror.body(raw, appOnly)) > 0) NotificationMirrorPrefs.addSent(c) }, "lb-notif-send")
                sent.isDaemon = true; sent.start()
            }
        }
    }

    companion object {
        /** 시스템에서 이 앱의 알림 접근이 허용됐는가. */
        fun accessGranted(c: Context): Boolean {
            val flat = Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners") ?: return false
            return flat.split(':').any { ComponentName.unflattenFromString(it)?.packageName == c.packageName }
        }

        /** 접근을 허용했는데 서비스가 멈춰 있으면 다시 붙게 한다. */
        fun rebind(c: Context) {
            if (accessGranted(c)) requestRebind(ComponentName(c, NotificationMirrorService::class.java))
        }
    }
}
