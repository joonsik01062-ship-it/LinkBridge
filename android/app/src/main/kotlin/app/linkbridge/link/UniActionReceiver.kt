package app.linkbridge.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 통합 입력 알림의 단추(허용·항상 허용·거절·중단). 앱 안에서만 보내는 명시적 방송이다. */
class UniActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            UniInput.ACT_ALLOW, UniInput.ACT_ALWAYS, UniInput.ACT_DENY -> UniInput.consent(app, intent.action!!)
            UniInput.ACT_STOP -> UniInput.userStop(app)
        }
    }
}
