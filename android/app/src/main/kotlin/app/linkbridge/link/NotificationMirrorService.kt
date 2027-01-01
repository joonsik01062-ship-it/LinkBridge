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
import app.linkbridge.core.NotificationSync
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle

/**
 * 폰에 알림이 뜨면 규칙([NotificationMirror])에 따라 연결된 노트북으로 보낸다. 시스템 설정의 "알림 접근"을 사용자가 허용해야 동작한다.
 * 인증번호·금융 앱 알림은 보내지 않고 건수만 센다. 보낼 노트북이 없으면 아무것도 하지 않는다(쌓아 두지 않는다).
 */
class NotificationMirrorService : NotificationListenerService() {
    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { if (instance === this) instance = null }

    /** 폰에서 알림이 사라졌다(사용자가 지움·앱이 지움): 노트북에 보낸 알림이었으면 닫으라고 알린다. 노트북이 시켜서 닫은 것은 되돌려 보내지 않는다. */
    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val key = sbn.key ?: return
        if (!registry.onRemoved(key)) return
        val t = Thread({ LinkRuntime.sendSmallToAll(MsgType.NOTIFICATION_DISMISS, NotificationSync.dismissBody(key)) }, "lb-notif-dismiss")
        t.isDaemon = true; t.start()
    }

    private fun textReplyAction(n: Notification): List<Notification.Action> =
        n.actions.orEmpty().filter { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

    private fun cancelFromLaptop(key: String) {
        if (!NotificationMirrorPrefs.syncDismissFromLaptop(applicationContext)) return
        if (registry.markPeerDismiss(key)) runCatching { cancelNotification(key) }
    }

    /** 반환: null이면 성공, 아니면 실패 이유(노트북에 보인다). */
    private fun replyFromLaptop(r: NotificationSync.Reply): String? {
        val sbn = runCatching { getActiveNotifications(arrayOf(r.id)).firstOrNull { it.key == r.id } }.getOrNull() ?: return "폰에서 이미 사라진 알림이에요"
        val n = sbn.notification ?: return "폰에서 이미 사라진 알림이에요"
        val cands = textReplyAction(n)
        val act = r.actionIndex?.let { n.actions?.getOrNull(it) }?.takeIf { it in cands } ?: cands.firstOrNull() ?: return "이 알림은 답장을 지원하지 않아요"
        val ri = act.remoteInputs.first { it.allowFreeFormInput }
        return try {
            val intent = Intent()
            val results = Bundle().apply { putCharSequence(ri.resultKey, r.text) }
            RemoteInput.addResultsToIntent(act.remoteInputs, intent, results)
            act.actionIntent.send(applicationContext, 0, intent)
            null
        } catch (e: PendingIntent.CanceledException) {
            "앱이 답장을 받지 않아요"
        } catch (e: Exception) {
            "답장을 보내지 못했어요"
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val c = applicationContext
        if (!NotificationMirrorPrefs.enabled(c)) return
        val n = sbn.notification ?: return
        val ex = n.extras
        val pm = c.packageManager
        val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault(sbn.packageName)
        // 걸려 온 전화: 안드로이드 12부터는 통화 알림에 종류(1=걸려 옴)가 적혀 있고, 아니면 화면을 덮는 알림인지로 안다.
        val callType = ex.getInt("android.callType", 0)
        val ringing = n.category == Notification.CATEGORY_CALL && (callType == 1 || callType == 0 && n.fullScreenIntent != null)
        val raw = NotificationMirror.Raw(
            key = sbn.key ?: "${sbn.packageName}:${sbn.id}", pkg = sbn.packageName, appName = if (ringing) "전화가 왔어요" else name,
            title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString(),
            postedAt = sbn.postTime,
            ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 || (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            groupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0, category = n.category,
            canReply = !ringing && NotificationMirrorPrefs.replyFromLaptop(c) && textReplyAction(n).isNotEmpty(), ringing = ringing,
        )
        val rules = NotificationMirror.Rules(NotificationMirrorPrefs.disabledApps(c), NotificationMirrorPrefs.messengerBody(c), c.packageName)
        when (NotificationMirror.decide(raw, rules)) {
            NotificationMirror.Verdict.SKIP -> {}
            NotificationMirror.Verdict.BLOCKED -> NotificationMirrorPrefs.addBlocked(c)
            NotificationMirror.Verdict.SEND, NotificationMirror.Verdict.SEND_APP_ONLY -> {
                val appOnly = (ringing || NotificationMirror.isMessenger(raw.pkg)) && !rules.messengerBody
                // 울리는 동안 알림이 거듭 갱신된다: 한 통에 한 번만 보낸다.
                if (ringing && registry.known(raw.key)) return
                NotificationMirrorPrefs.markSeen(c, raw.pkg, name)
                registry.recordSent(raw.key, raw.canReply && !appOnly)
                val sent = Thread({ if (LinkRuntime.sendSmallToAll(MsgType.NOTIFICATION, NotificationMirror.body(raw, appOnly)) > 0) NotificationMirrorPrefs.addSent(c) }, "lb-notif-send")
                sent.isDaemon = true; sent.start()
            }
        }
    }

    companion object {
        /** 노트북으로 보낸 알림 장부(닫기·답장 대상 확인, 되돌려 보내기 방지). 프로세스 하나에 하나. */
        val registry = NotificationSync.Registry()
        @Volatile private var instance: NotificationMirrorService? = null

        /**
         * 노트북이 보낸 NOTIFICATION_DISMISS·NOTIFICATION_REPLY(직접·중계 공통). [reply]는 답장 결과를 같은 길로 돌려주는 함수.
         * 알림 접근이 꺼져 서비스가 없으면 닫기는 무시하고 답장은 이유와 함께 실패로 답한다.
         */
        fun onPeerFrame(c: Context, type: MsgType, body: ByteArray, reply: (ByteArray) -> Unit) {
            val svc = instance
            when (type) {
                MsgType.NOTIFICATION_DISMISS -> NotificationSync.parseDismiss(body)?.let { k -> svc?.cancelFromLaptop(k) }
                MsgType.NOTIFICATION_REPLY -> {
                    val r = NotificationSync.parseReply(body) ?: return
                    val v = registry.checkReply(r.id, NotificationMirrorPrefs.replyFromLaptop(c), System.currentTimeMillis())
                    val why = if (v != NotificationSync.Verdict.OK) NotificationSync.reasonText(v)
                    else svc?.replyFromLaptop(r) ?: if (svc == null) "폰의 알림 접근이 꺼져 있어요" else null
                    reply(NotificationSync.replyResult(r.id, why == null, why))
                }
                else -> {}
            }
        }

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
