package app.linkbridge

import android.app.Application
import app.linkbridge.core.tls.LbConscrypt

/** 앱 시작 시 번들 Conscrypt를 최우선 프로바이더로 설치한다(TLS 1.3 exporter 용, 규격 4.4). 실기기 미검증. */
class LinkBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LbConscrypt.install()
        AppVisibility.install(this)
        app.linkbridge.ui.DialReturn.install(this)
        app.linkbridge.ui.future.FxRuntime.install(this)
        app.linkbridge.ui.voice.VoiceControl.install(this)
    }
}
