package app.linkbridge.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 재부팅(잠금 해제 뒤)과 앱 업데이트 직후(MY_PACKAGE_REPLACED: 업데이트하면 시스템이 서비스를 멈추므로) 상시 연결을 다시 켠다. 저장소는 열지 않고 평문 설정값만 본다.
 * 실기기 미검증: connectedDevice 유형이 부팅 수신기에서 시작 가능한지(Android 14·15 제한 목록에는 없지만 실제 확인 못 함),
 * 삼성 기기의 '자동 시작 제한'.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        LinkRuntime.ensureStarted(context)
    }
}
