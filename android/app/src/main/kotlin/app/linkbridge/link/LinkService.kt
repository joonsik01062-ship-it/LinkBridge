package app.linkbridge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.linkbridge.MainActivity
import app.linkbridge.R
import app.linkbridge.core.link.LinkSnapshot
import app.linkbridge.core.link.LinkState

/**
 * 상시 연결 포그라운드 서비스(유형 connectedDevice). 알림은 1개이고 연결 상태를 보여주며 '끄기' 버튼이 있다.
 * 알림을 허용하지 않아도 서비스는 돈다(알림만 안 보인다). 실기기 미검증: 서비스가 오래 살아남는지, 제조사 절전 정책.
 */
class LinkService : Service() {
    private var lastText: String? = null
    @Volatile private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.link_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.link_channel_desc)
                setShowBadge(false)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 사용자가 알림의 '끄기'를 눌렀다: 설정도 꺼 둔다(다시 켜기 전에는 부팅·앱 시작에도 켜지지 않는다).
            LinkRuntime.setAlwaysOn(this, false)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val text = statusText(LinkRuntime.snapshot)
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, build(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            // 시스템이 지금은 포그라운드로 못 올리게 했다. 앱을 열면 다시 켠다.
            stopSelf()
            return START_NOT_STICKY
        }
        lastText = text
        LinkRuntime.snapshotHook = { s -> update(statusText(s)) }
        val app = application
        Thread({
            if (!LinkRuntime.startEngine(app)) stopSelf()
            else if (destroyed) LinkRuntime.stopEngine("shutdown") // 시작 도중 서비스가 끝난 경우
        }, "lb-link-start").start()
        return START_STICKY
    }

    private fun update(text: String) {
        if (text == lastText) return
        lastText = text
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(text)) }
    }

    private fun statusText(s: LinkSnapshot): String {
        val connected = s.peers.filter { it.state == LinkState.CONNECTED }
        return when {
            connected.size == 1 -> getString(R.string.link_notif_connected, connected[0].name)
            connected.size > 1 -> getString(R.string.link_notif_connected_n, connected.size)
            s.running && !s.networkAvailable -> getString(R.string.link_notif_no_wifi)
            else -> getString(R.string.link_notif_searching)
        }
    }

    private fun build(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, LinkService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle(getString(R.string.link_notif_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.link_notif_stop), stop)
            .build()
    }

    override fun onDestroy() {
        destroyed = true
        LinkRuntime.snapshotHook = null
        LinkRuntime.stopEngine("shutdown")
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "link_status"
        const val NOTIF_ID = 1
        const val ACTION_STOP = "app.linkbridge.action.STOP"
    }
}
