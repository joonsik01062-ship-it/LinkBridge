package app.linkbridge.link

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import app.linkbridge.R
import app.linkbridge.core.ReviewQuiz

/**
 * 복습 퀴즈의 1·3·7일 알림. 정확한 알람 권한 없이 쓰는 대략적인 알람(`setAndAllowWhileIdle`)이라 몇 분~수십 분 늦을 수 있고,
 * 폰을 껐다 켜면 사라지므로 도구 탭을 열 때마다 다시 걸어 둔다([schedule]). 알림 글에는 묶음 이름만 넣는다(문제 내용 제외).
 */
class QuizReminderReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val name = i.getStringExtra("name") ?: return
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "복습 퀴즈", NotificationManager.IMPORTANCE_DEFAULT))
        val n = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat_link)
            .setContentTitle("복습할 시간이에요").setContentText("'$name' 퀴즈를 다시 풀어 볼까요? 도구 탭 > 공부·발표에서 풀 수 있어요.").setAutoCancel(true).build()
        runCatching { nm.notify(9100 + (i.getLongExtra("id", 0L) % 800).toInt(), n) }
    }

    companion object {
        private const val CHANNEL = "quiz_review"

        /** 묶음마다 다음 복습 시각(지역 시각 ms)에 알람을 건다. [offsetMs]는 지역 시각 - UTC. 이미 지났으면 곧(1분 뒤) 울린다. */
        fun schedule(c: Context, decks: List<ReviewQuiz.Deck>, offsetMs: Long) {
            val am = c.getSystemService(AlarmManager::class.java) ?: return
            for (d in decks) {
                val pi = PendingIntent.getBroadcast(
                    c, (d.id % 100000).toInt(), Intent(c, QuizReminderReceiver::class.java).putExtra("name", d.name).putExtra("id", d.id),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val due = ReviewQuiz.dueAt(d)
                if (due == null) { am.cancel(pi); continue }
                val at = maxOf(due - offsetMs, System.currentTimeMillis() + 60_000)
                runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC, at, pi) }
            }
        }
    }
}
