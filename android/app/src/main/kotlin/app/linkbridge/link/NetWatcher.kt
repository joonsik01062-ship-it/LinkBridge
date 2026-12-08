package app.linkbridge.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.net.Socket

/**
 * Wi-Fi 연결 변화를 지켜본다. IP가 바뀌었거나 다른 Wi-Fi로 옮겼거나 끊겼을 때만(네트워크 핸들·IPv4 주소가 달라졌을 때)
 * [onChange]를 부른다. 짧은 시간에 여러 번 와도 한 번으로 묶는다(1초).
 *
 * - **첫 평가는 변화가 아니다**: 처음 읽은 상태가 "Wi-Fi 있음"이면 아무것도 부르지 않는다(관리자는 처음부터 "있음"으로 시작한다).
 *   처음부터 Wi-Fi가 없을 때만 `onChange(false)`를 부른다. (이전에는 첫 평가가 변화로 불려 막 찾은 주소를 버렸다.)
 * - Wi-Fi 전송 + `NOT_VPN` 능력만 본다(VPN 네트워크는 거른다).
 * - 소켓은 [bind]로 이 Wi-Fi 네트워크에 묶는다. **Wi-Fi가 없으면 [IOException]으로 실패**한다(모바일 데이터로 새지 않게).
 *   등록(페어링) 경로는 [PairViewModel]이 프로세스 전체를 Wi-Fi에 묶는 `bindProcessToNetwork`를 쓰고, 상시 연결은 프로세스의 다른
 *   통신(알림·스토어 등)에 영향을 주지 않도록 소켓마다 `Network.bindSocket`을 쓴다. 두 방식의 차이는 이것뿐이고 둘 다 같은 Wi-Fi를 고른다.
 * 실기기 미검증: 콜백이 오는 순서, 절전 중 전달 지연.
 */
class NetWatcher(ctx: Context, private val onChange: (available: Boolean) -> Unit) {
    private val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val props = HashMap<Network, LinkProperties>()
    @Volatile private var current: Network? = null
    private var lastSig: String? = null
    private var initialized = false
    private var started = false
    private val eval = Runnable { evaluate() }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { main.post { if (current == null) current = network; schedule() } }
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            main.post { props[network] = lp; if (current == null) current = network; schedule() }
        }
        override fun onLost(network: Network) {
            main.post {
                props.remove(network)
                if (current == network) current = props.keys.firstOrNull()
                schedule()
            }
        }
    }

    fun start() {
        main.post {
            if (started) return@post
            started = true
            initialized = false
            lastSig = null
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            runCatching { cm.registerNetworkCallback(req, callback) }
            schedule()
        }
    }

    fun stop() {
        main.post {
            if (!started) return@post
            started = false
            main.removeCallbacks(eval)
            runCatching { cm.unregisterNetworkCallback(callback) }
            props.clear(); current = null
        }
    }

    private fun schedule() { main.removeCallbacks(eval); main.postDelayed(eval, 1_000) }

    private fun evaluate() {
        if (!started) return
        val n = current
        val ips = n?.let { props[it] }?.linkAddresses
            ?.mapNotNull { it.address as? java.net.Inet4Address }?.map { it.hostAddress }?.sorted().orEmpty()
        val available = n != null && ips.isNotEmpty()
        val sig = if (available) "${n.hashCode()}|${ips.joinToString(",")}" else null
        if (!initialized) {
            // 첫 평가: 처음부터 Wi-Fi가 없을 때만 알린다. 있으면 변화가 아니다.
            initialized = true
            lastSig = sig
            if (!available) onChange(false)
            return
        }
        if (sig == lastSig) return
        lastSig = sig
        onChange(available)
    }

    /** 소켓을 지금 Wi-Fi에 묶는다(연결 전에 불린다). Wi-Fi가 없으면 [IOException]: 모바일 데이터로 새지 않게 연결을 시도하지 않는다. */
    fun bind(s: Socket) {
        val n = current ?: throw IOException("Wi-Fi 네트워크가 없음")
        n.bindSocket(s)
    }
}
