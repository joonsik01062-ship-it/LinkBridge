package app.linkbridge.pair

import android.content.Context
import android.os.Build
import app.linkbridge.core.EncryptedFileStore
import app.linkbridge.core.PairStore
import app.linkbridge.core.PeerName
import app.linkbridge.core.relay.EncryptedRelayStore
import java.io.File

/** 앱 하나에 하나씩 쓰는 저장소·기기 정보(느리게 만든다). 저장 파일은 앱 전용 폴더이고 OS 백업에서 제외된다. */
object AppServices {
    @Volatile private var store: EncryptedFileStore? = null

    /** 키·파일 접근이 있으므로 백그라운드 스레드에서 처음 부를 것. */
    @Synchronized
    fun store(ctx: Context): EncryptedFileStore {
        store?.let { return it }
        return EncryptedFileStore(File(ctx.applicationContext.filesDir, "lb_state.bin"), KeystoreSecretBox()).also { store = it }
    }

    fun pairStore(ctx: Context): PairStore = store(ctx)

    @Volatile private var relay: EncryptedRelayStore? = null

    /** 인터넷 중계(Firebase) 접속 정보·설정·재전송 기록. 비밀번호와 Web API Key가 들어 있어 Keystore로 통째 암호화한다. 백그라운드 스레드에서 처음 부를 것. */
    @Synchronized
    fun relayStore(ctx: Context): EncryptedRelayStore {
        relay?.let { return it }
        return EncryptedRelayStore(File(ctx.applicationContext.filesDir, "lb_relay.bin"), KeystoreSecretBox()).also { relay = it }
    }

    /**
     * 상대 화면에 보일 이 폰의 이름. 설정의 기기 이름(본명이 들어갈 수 있다)은 읽지 않고 제조사·모델명으로 만든 일반 이름을 쓴다
     * (64바이트, 문자 경계로 자름).
     */
    fun deviceName(@Suppress("UNUSED_PARAMETER") ctx: Context): String = PeerName.phoneGenericName(Build.MANUFACTURER, Build.MODEL)
}
