package app.linkbridge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.linkbridge.MainActivity
import app.linkbridge.R

/**
 * 소리를 듣는 동안만 도는 포그라운드 서비스(mediaPlayback): 화면이 꺼져도 앱 프로세스가 살아 있게 하고, 알림에 [끝내기]를 둔다.
 * 재생 자체는 [AudioCastPlayer]가 한다(서비스는 알림만 맡는다).
 */
class AudioCastService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AudioCastPlayer.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        // 소리가 이미 끝난 뒤 늦게 켜진 경우(드물다)에는 알림 없이 바로 끝낸다.
        ServiceCompat.startForeground(this, NOTIF, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        if (!AudioCastPlayer.isRunning()) { stopSelf(); return START_NOT_STICKY }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.audio_notif_channel), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 5, Intent(this, AudioCastService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(getString(R.string.audio_notif_title))
            .setContentText(getString(R.string.audio_notif_text))
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.audio_notif_stop), stop)
            .build()
    }

    companion object {
        const val ACTION_STOP = "app.linkbridge.AUDIO_CAST_STOP"
        private const val CHANNEL = "audio_cast"
        private const val NOTIF = 7305

        fun start(c: Context) { runCatching { ContextCompat.startForegroundService(c, Intent(c, AudioCastService::class.java)) } }
        fun stop(c: Context) { runCatching { c.stopService(Intent(c, AudioCastService::class.java)) } }
    }
}
