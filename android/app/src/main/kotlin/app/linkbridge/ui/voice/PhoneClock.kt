package app.linkbridge.ui.voice

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import app.linkbridge.AppVisibility
import app.linkbridge.core.PhoneAlarm
import java.time.LocalDateTime

/**
 * 폰의 시계 앱에 알람을 맡긴다. 우리 앱이 앞에 없으면 안드로이드가 아무 말 없이 막으므로 맡기지 않고 [VoiceClock.Did.BEHIND]로 알린다.
 * DONE은 시계 앱이 열렸다는 뜻이다. 시계 앱은 되었는지 답해 주지 않는다.
 */
class PhoneClock(private val ctx: Context) : VoiceClock {
    override fun now(): LocalDateTime = LocalDateTime.now()

    override fun set(alarm: PhoneAlarm): VoiceClock.Did {
        if (!AppVisibility.visible) return VoiceClock.Did.BEHIND
        val i = if (alarm.seconds > 0) Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, alarm.seconds)
        else Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, alarm.hour).putExtra(AlarmClock.EXTRA_MINUTES, alarm.minute)
        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (alarm.label.isNotEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, alarm.label)
        return if (runCatching { ctx.startActivity(i) }.isSuccess) VoiceClock.Did.DONE else VoiceClock.Did.NONE
    }
}
