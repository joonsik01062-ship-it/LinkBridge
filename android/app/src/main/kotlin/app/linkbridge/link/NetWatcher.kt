package app.linkbridge.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import java.net.Socket

/**
 * Wi-Fi 연결 변화를 지켜본다. IP가 바뀌었거나 다른 Wi-Fi로 옮겼거나 끊겼을 때만(네트워크 핸들·IPv4 주소가 달라졌을 때)
 * [onChange]를 부른다. 짧은 시간에 여러 번 와도 한 번으로 묶는다(1초). 소켓은 이 Wi-Fi 네트워크에 묶는다([bind]).
 * 실기기 미검증: 콜백이 오는 순서, 절전 중 전달 지연.
 */
class NetWatcher(ctx: Context, private val onChange: (available: Boolean) -> Unit) {
    private val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val props = HashMap<Network, LinkProperties>()
    @Volatile private var current: Network? = null
    private var lastSig: String? = "<none>"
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
            lastSig = "<none>"
            val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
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
        if (sig == lastSig) return
        lastSig = sig
        onChange(available)
    }

    /** 소켓을 지금 Wi-Fi에 묶는다(연결 전에 불린다). Wi-Fi가 없으면 아무것도 하지 않는다. */
    fun bind(s: Socket) { current?.bindSocket(s) }
}
