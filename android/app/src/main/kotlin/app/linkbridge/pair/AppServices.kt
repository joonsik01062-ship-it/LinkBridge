package app.linkbridge.pair

import android.content.Context
import android.os.Build
import android.provider.Settings
import app.linkbridge.core.EncryptedFileStore
import app.linkbridge.core.PairStore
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

    /** 상대 화면에 보일 이 폰의 이름(64자까지). 설정의 기기 이름을 우선하고 없으면 모델명. */
    fun deviceName(ctx: Context): String {
        val n = runCatching { Settings.Global.getString(ctx.contentResolver, "device_name") }.getOrNull()
        val name = if (!n.isNullOrBlank()) n else Build.MODEL ?: "Android"
        return name.trim().take(64)
    }
}
