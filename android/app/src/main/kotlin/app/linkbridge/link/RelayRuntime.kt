package app.linkbridge.link

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.relay.FirebaseAuth
import app.linkbridge.core.relay.LoginFailure
import app.linkbridge.core.relay.RelayCredentials
import app.linkbridge.core.relay.RelayEndpoints
import app.linkbridge.core.relay.RelayEngine
import app.linkbridge.core.relay.RelayInputCheck
import app.linkbridge.core.relay.RelaySettings
import app.linkbridge.core.relay.RelayStatus
import app.linkbridge.core.relay.UrlConnectionHttp
import app.linkbridge.pair.AppServices
import java.util.concurrent.Executors

/**
 * 인터넷 중계(Firebase) 설정 화면과 엔진 사이의 창구. 화면은 여기서 **비밀이 없는 요약**([Summary])과 상태([status])만 읽는다.
 * 비밀번호·웹 API 키는 입력한 순간 암호화 저장소로만 가고(로그인 확인 성공 시), 이 객체의 상태·로그·오류 문자열에는 남지 않는다.
 *
 * 스레드: 저장소(Keystore)와 네트워크는 모두 [io] 스레드에서만 만진다. 화면(메인 스레드)은 상태만 읽는다.
 */
object RelayRuntime {
    /** 화면용 요약(비밀 없음). [apiKeyHint]는 끝 4글자만. */
    data class Summary(
        val configured: Boolean,
        val email: String,
        val hasPassword: Boolean,
        val apiKeyHint: String,
        val verified: Boolean,
        val needsRelogin: Boolean,
        val enabled: Boolean,
        val usageMonth: String?,
        val usageCount: Long,
        val usageBytes: Long,
    )

    /** 로그인 확인의 진행·결과. */
    sealed interface Verify {
        data object Idle : Verify
        data object Working : Verify
        data object Ok : Verify
        data class Invalid(val problems: List<RelayInputCheck.Problem>) : Verify
        data class Failed(val reason: LoginFailure) : Verify
        data object StoreError : Verify
    }

    var status by mutableStateOf(RelayStatus.OFF)
        internal set
    var summary by mutableStateOf<Summary?>(null)
        private set
    var verify by mutableStateOf<Verify>(Verify.Idle)
        private set

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-relay-io").apply { isDaemon = true } }
    @Volatile internal var engine: RelayEngine? = null

    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        io.execute { summary = runCatching { toSummary(AppServices.relayStore(app).load()) }.getOrNull() }
    }

    private fun toSummary(s: RelaySettings) = Summary(
        configured = s.configured, email = s.email, hasPassword = s.password.isNotEmpty(),
        apiKeyHint = if (s.apiKey.length >= 4) "••••" + s.apiKey.takeLast(4) else "",
        verified = s.verifiedAtMs != null, needsRelogin = s.needsRelogin, enabled = s.effectiveEnabled,
        usageMonth = s.usageMonth, usageCount = s.usageCount, usageBytes = s.usageBytes,
    )

    /**
     * [확인하고 저장]. 입력을 검사하고, 서버에 로그인해 보고, 성공하면 암호화 저장소에 저장한다. 비밀번호·키를 비워 두면 저장된 값을 쓴다.
     * 실패하면 아무것도 저장하지 않는다(이전 설정은 그대로).
     */
    fun verifyAndSave(ctx: Context, emailIn: String, passwordIn: String, apiKeyIn: String) {
        val app = ctx.applicationContext
        if (verify == Verify.Working) return
        verify = Verify.Working
        io.execute {
            try {
                val store = AppServices.relayStore(app)
                val old = store.load()
                val email = RelayInputCheck.cleanEmail(emailIn).ifEmpty { old.email }
                val password = passwordIn.ifEmpty { old.password }
                val key = RelayInputCheck.cleanKey(apiKeyIn).ifEmpty { old.apiKey }
                val problems = listOfNotNull(RelayInputCheck.email(email), RelayInputCheck.password(password), RelayInputCheck.apiKey(key))
                if (problems.isNotEmpty()) { verify = Verify.Invalid(problems); return@execute }
                val res = FirebaseAuth(UrlConnectionHttp(), RelayEndpoints()).signIn(RelayCredentials(email, password, key))
                if (!res.ok) { verify = Verify.Failed(res.failure ?: LoginFailure.OTHER); return@execute }
                // 필드 단위 update: 그 사이 엔진이 쓴 사용량 같은 값을 옛 값으로 되돌리지 않는다(A6).
                store.update { cur ->
                    cur.copy(
                        email = email, password = password, apiKey = key, verifiedAtMs = System.currentTimeMillis(), needsRelogin = false,
                        enabled = cur.enabled ?: true, // 설정이 끝나면 기본 켜짐
                    )
                }
                summary = toSummary(store.load())
                verify = Verify.Ok
                engine?.onConfigChanged()
            } catch (e: Exception) {
                verify = Verify.StoreError
            }
        }
    }

    fun clearVerify() { if (verify != Verify.Working) verify = Verify.Idle }

    fun setEnabled(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        io.execute {
            runCatching {
                val st = AppServices.relayStore(app)
                st.update { it.copy(enabled = on) }
                summary = toSummary(st.load())
                engine?.onConfigChanged()
            }
        }
    }

    /** 저장된 접속 정보를 지운다(이 폰에서만. Firebase 계정은 그대로). */
    fun forget(ctx: Context) {
        val app = ctx.applicationContext
        io.execute {
            runCatching {
                val st = AppServices.relayStore(app)
                st.update { RelaySettings() }
                summary = toSummary(st.load())
                verify = Verify.Idle
                engine?.onConfigChanged()
            }
        }
    }

    /**
     * 인터넷(기본 네트워크) 변화 감시. Wi-Fi↔모바일 데이터 전환·끊김·복구에서 중계 수신 연결을 다시 연다.
     * 실기기 미검증: 절전(Doze) 중 콜백 전달 지연, 삼성 절전 정책.
     */
    class InternetWatcher(app: Application, private val onChange: () -> Unit) {
        private val cm = app.getSystemService(ConnectivityManager::class.java)
        private val main = Handler(Looper.getMainLooper())
        @Volatile var available: Boolean = true
            private set
        private var started = false
        private val fire = Runnable { onChange() }
        private val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { update(true) }
            override fun onLost(network: Network) { update(cm.activeNetwork != null && cm.activeNetwork != network) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { update(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) }
        }

        private fun update(av: Boolean) {
            available = av
            main.removeCallbacks(fire); main.postDelayed(fire, 1_000) // 짧은 시간의 여러 변화는 한 번으로
        }

        fun start() {
            if (started) return
            started = true
            val n = cm.activeNetwork
            available = n != null && cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }

        fun stop() {
            if (!started) return
            started = false
            main.removeCallbacks(fire)
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }
}
