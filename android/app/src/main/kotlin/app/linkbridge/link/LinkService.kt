package app.linkbridge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.linkbridge.MainActivity
import app.linkbridge.R
import app.linkbridge.core.link.LinkSnapshot
import app.linkbridge.core.link.LinkState
import app.linkbridge.ui.future.FxRuntime

/**
 * 상시 연결 포그라운드 서비스(유형 connectedDevice). 알림은 1개이고 연결 상태를 보여주며 '끄기' 버튼이 있다.
 * 알림을 허용하지 않아도 서비스는 돈다(알림만 안 보인다). 실기기 미검증: 서비스가 오래 살아남는지, 제조사 절전 정책.
 *
 * 메인 스레드 규칙: 엔진을 만들고 끄는 일(키·포트·소켓·BYE)은 [LinkRuntime]의 작업 스레드에서 한다. 이 서비스는 시작·끝 요청만 넘기고
 * 알림을 다룬다. 서비스 인스턴스마다 세대 번호([gen])를 받아, 옛 인스턴스의 늦은 작업이 새 엔진을 끄거나 상태 훅을 덮어쓰지 못하게 한다.
 */
class LinkService : Service() {
    private var lastText: String? = null
    @Volatile private var gen = -1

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
            // BYE를 보내고 소켓을 닫는 정리는 작업 스레드에서 하고, 정리가 끝난 뒤 이 서비스를 멈춘다(메인 스레드를 막지 않는다).
            LinkRuntime.setAlwaysOn(this, false)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_FX_OFF) {
            FxRuntime.allOff()
            return START_STICKY
        }
        // 시스템이 서비스를 다시 만들며 intent 없이 부른 경우(START_STICKY)에도 같은 경로로 시작한다.
        val text = getString(R.string.link_notif_starting)
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, build(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            // 시스템이 지금은 포그라운드로 못 올리게 했다(부팅 직후·백그라운드). 앱을 열면 [다시 시도]로 켠다.
            LinkRuntime.reportForegroundFailed()
            stopSelf()
            return START_NOT_STICKY
        }
        lastText = text
        FxRuntime.onLabelsChanged = { lastText?.let { runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(it)) } } }
        FxRuntime.serviceRunning(true)
        HandleOverlay.sync(this)
        val g = LinkRuntime.newGeneration()
        gen = g
        LinkRuntime.setHook(g) { s -> update(statusText(s)) }
        LinkRuntime.startEngineAsync(application, g) {
            // 몇 번 다시 시도해도 시작하지 못했다: 알림을 걷고 서비스를 끝낸다(화면에 '시작하지 못했어요' 카드가 뜬다).
            Handler(Looper.getMainLooper()).post {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    /**
     * 사용자가 최근 앱에서 앱을 밀어 끝냈다. '앱을 닫으면 연결도 끄기'(기본 켜짐)이면 BYE `user_quit`로 정상 종료하고 서비스를 멈춘다
     * ([LinkRuntime.stopAll]: 소켓은 작업 스레드, 서비스는 정리 뒤 멈춤). 꺼져 있으면 아무것도 안 한다. 상시 연결 스위치는 바꾸지 않는다(다음에 앱을 열면 다시 연결).
     * 실기기 미확인: 최근 앱 밀기에서 이 콜백이 실제로 불리는지(제조사별 차이).
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val action = LinkLifecyclePolicy.decide(
            LifecycleEvent.TASK_REMOVED, LinkPrefs.alwaysOn(this), LinkPrefs.hasPeers(this), LinkPrefs.stopOnTaskRemoved(this),
        )
        if (action == LifecycleAction.STOP_ENGINE) {
            LinkRuntime.stopAll(this, "user_quit")
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun update(text: String) {
        if (text == lastText) return
        lastText = text
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(text)) }
    }

    private fun statusText(s: LinkSnapshot): String {
        val connected = s.peers.filter { it.state == LinkState.CONNECTED }
        // 같은 Wi-Fi 직접이 없고 인터넷(중계)으로 이어진 기기
        val viaInternet = s.peers.filter { p ->
            p.state != LinkState.CONNECTED &&
                RelayRuntime.status.peers[p.deviceId.lowercase()]?.state == app.linkbridge.core.relay.RelayPeerState.CONNECTED
        }
        return when {
            !s.running -> getString(R.string.link_notif_starting)
            connected.isEmpty() && viaInternet.size == 1 -> getString(R.string.link_notif_connected_relay, viaInternet[0].name)
            connected.isEmpty() && viaInternet.size > 1 -> getString(R.string.link_notif_connected_n, viaInternet.size)
            connected.size == 1 -> getString(R.string.link_notif_connected, connected[0].name)
            connected.size > 1 -> getString(R.string.link_notif_connected_n, connected.size)
            s.peers.isEmpty() && s.pending.isNotEmpty() -> getString(R.string.link_notif_delivering)
            s.peers.isEmpty() -> getString(R.string.link_notif_no_peers) // 등록된 노트북이 없다(찾는 중이 아니다)
            !s.networkAvailable -> getString(R.string.link_notif_no_wifi)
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
        val fx = FxRuntime.labels()
        val fxLine = if (fx.isEmpty()) "" else "\n켜 둔 폰 동작: " + fx.joinToString("·") + " (화면이 꺼지면 쉬고, 박수·자리 지킴이는 앱 화면에서만)"
        val fxOff = PendingIntent.getService(
            this, 2, Intent(this, LinkService::class.java).setAction(ACTION_FX_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle(getString(R.string.link_notif_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text + fxLine + "\n" + getString(R.string.link_notif_stop_hint)))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.link_notif_stop), stop)
            .apply { if (fx.isNotEmpty()) addAction(0, "폰 동작 끄기", fxOff) }
            .build()
    }

    override fun onDestroy() {
        FxRuntime.onLabelsChanged = null
        FxRuntime.serviceRunning(false)
        HandleOverlay.stop(this)
        // 소켓·BYE 정리는 작업 스레드가 한다. 이 인스턴스가 아직 최신 세대일 때만 엔진을 끈다.
        val g = gen
        if (g >= 0) {
            LinkRuntime.clearHook(g)
            LinkRuntime.onServiceDestroyed(g)
        }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "link_status"
        const val NOTIF_ID = 1
        const val ACTION_STOP = "app.linkbridge.action.STOP"
        const val ACTION_FX_OFF = "app.linkbridge.action.FX_OFF"
    }
}
