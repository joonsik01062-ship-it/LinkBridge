package app.linkbridge.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle

/**
 * 링으로 다른 화면(화면 나누기·창 목록·웹 조작·글과 명령·세부 설정)에 갔다가 뒤로 나오면, 떠나기 전의 핸드폰 마우스·노트북 화면을
 * 같은 노트북으로 다시 연다. 화면 세션은 한 번에 하나라 가는 동안 세션을 끝내므로, 돌아올 때 새 세션이 필요하다.
 * 돌아오는 화면은 새로 만든 Intent 라 되돌아옴 표시가 없다(끝없이 오가지 않는다). 실기기 미검증.
 */
object DialReturn {
    const val EXTRA_CLASS = "dial_return_class"
    const val EXTRA_DEVICE = "dial_return_device"
    /** 링 이동에서 돌아와 새로 열린 화면이라는 표시(미래 터치가 꺼진 것을 한 줄로 알리는 데 쓴다). */
    const val EXTRA_RETURNED = "dial_returned"
    /** 떠나기 전 마지막으로 알려진 미래 터치 켜짐(새 화면은 항상 꺼진 채 시작한다). */
    @Volatile var futureWasOn = false

    /** 돌아와서 연 핸드폰 마우스에서, 떠나기 전에 켜 둔 미래 터치가 꺼졌다고 알릴지. 한 번 쓰면 지운다. */
    fun futureOffNotice(returned: Boolean, nowOn: Boolean): Boolean {
        val show = returned && futureWasOn && !nowOn
        if (returned) futureWasOn = false
        return show
    }

    /** 화면 보기 세션을 쓰는 화면으로 가는 경우는 돌아오지 않는다(오가기 방지). */
    fun comeBackAfter(destClass: String): Boolean =
        destClass != RingCatalog.CLS_PAD && destClass != RingCatalog.CLS_VIEW && destClass != RingCatalog.CLS_HOLO

    /** 돌아갈 화면 이름만 있으면 돌아간다: 끝나는 중(뒤로 가기·finish)이고 표시가 있을 때만. 회전 같은 재생성은 제외. */
    fun shouldReturn(finishing: Boolean, returnClass: String?, returnDevice: String?): Boolean =
        finishing && !returnClass.isNullOrEmpty() && !returnDevice.isNullOrEmpty()

    fun mark(intent: Intent, originClass: String, device: String?) {
        if (device.isNullOrEmpty()) return
        intent.putExtra(EXTRA_CLASS, originClass).putExtra(EXTRA_DEVICE, device)
    }

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // 끝나는 중일 때 onPause 에서 시작한다(아직 앞 화면이라 백그라운드 시작 제한에 걸리지 않는다).
            override fun onActivityPaused(activity: Activity) {
                val i = activity.intent ?: return
                val cls = i.getStringExtra(EXTRA_CLASS); val dev = i.getStringExtra(EXTRA_DEVICE)
                if (!shouldReturn(activity.isFinishing, cls, dev)) return
                // 한 번만: 표시를 지운다.
                i.removeExtra(EXTRA_CLASS); i.removeExtra(EXTRA_DEVICE)
                val back = DialMenuView.build(activity, cls!!, dev!!)?.putExtra(EXTRA_RETURNED, true) ?: return
                runCatching { activity.startActivity(back) }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
