package app.linkbridge

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import app.linkbridge.link.LinkRuntime
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 이 앱의 화면이 하나라도 보이는지(앱이 앞에 있는지). 화면 사이를 옮겨 갈 때의 짧은 빈틈은 0.7초 기다려 무시한다.
 * 화면 보기 세션이 '앱 안의 다른 화면'으로 가서 길게 기다리다가, 앱 전체가 뒤로 가면(홈) 유예를 60초로 줄이는 데 쓴다.
 */
object AppVisibility {
    @Volatile var visible = true; private set
    private var started = 0
    private var shownOnce = false
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val hideCheck = Runnable {
        if (started <= 0) { visible = false; listeners.forEach { runCatching { it() } } }
    }

    fun addOnHidden(l: () -> Unit) { listeners.add(l) }
    fun removeOnHidden(l: () -> Unit) { listeners.remove(l) }

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                // 처음 뜨거나 뒤에 있다가 앞으로 온 때(화면 사이 이동·회전은 아니다).
                val opened = !shownOnce || !visible
                shownOnce = true
                started++; main.removeCallbacks(hideCheck); visible = true
                if (opened) runCatching { LinkRuntime.appOpened() }
            }
            override fun onActivityStopped(activity: Activity) { started--; if (started <= 0) main.postDelayed(hideCheck, 700) }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
