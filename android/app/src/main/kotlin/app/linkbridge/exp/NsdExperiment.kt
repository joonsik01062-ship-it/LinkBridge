package app.linkbridge.exp

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.linkbridge.core.Pairing
import app.linkbridge.core.Txt

/** 찾은 기기 한 줄. TXT 값은 평문이며 민감정보를 넣지 않는다(규격 3.2). */
data class PeerRow(val name: String, val host: String?, val port: Int, val txt: Map<String, String>, val self: Boolean)

/**
 * 실험 (c): NSD(`_linkbridge._tcp`)로 광고·탐색. MulticastLock을 탐색 동안 잡는다.
 *
 * 실기기 미검증: 에뮬레이터는 멀티캐스트가 제한돼 의미 있는 결과를 못 낸다. 확인할 것:
 * - 서비스 타입 끝 점(`_linkbridge._tcp.`) 필요 여부(onServiceFound의 serviceType 값을 기록에 남김)
 * - NEARBY_WIFI_DEVICES·MulticastLock 필요 여부, 맥(Bonjour)과의 상호 발견, TXT 값 수신
 * - 동시 resolve가 안 되는 기기가 있어 하나씩 순서대로 resolve한다.
 */
class NsdExperiment(
    context: Context,
    private val log: (String) -> Unit,
    private val onPeers: (List<PeerRow>) -> Unit,
) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val main = Handler(Looper.getMainLooper())
    private var lock: WifiManager.MulticastLock? = null
    private var reg: NsdManager.RegistrationListener? = null
    private var disc: NsdManager.DiscoveryListener? = null
    private var myName: String? = null
    private val peers = LinkedHashMap<String, PeerRow>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var running = false

    companion object {
        const val TYPE = "_linkbridge._tcp."

        /**
         * 실험용 device_id: 앱 실행(프로세스) 때 한 번 만든 무작위 UUID v4를 메모리에만 둔다(저장하지 않음, 규격 3.1).
         * `id`와 인스턴스 이름은 이 값의 앞 8자이고 지문 앞 8자가 아니다(3.2). 실제 앱은 영속 device_id를 쓴다.
         */
        private val experimentDeviceId: String by lazy { java.util.UUID.randomUUID().toString() }
    }

    /** [advertise]가 false면 광고 없이 탐색만 한다(기기 등록 화면: 내가 남에게 보일 필요가 없다). */
    fun start(fp16: String?, deviceName: String, port: Int, advertise: Boolean = true) {
        if (running) return
        running = true
        lock = wifi.createMulticastLock("lb-nsd").apply { setReferenceCounted(false); acquire() }
        log("MulticastLock 획득")
        if (advertise) register(fp16, deviceName, port)
        startDiscovery()
    }

    private fun register(fp16: String?, deviceName: String, port: Int) {
        val id8 = Txt.idPrefix(experimentDeviceId)!!
        val info = NsdServiceInfo().apply {
            serviceName = Txt.instanceName(experimentDeviceId)!!
            serviceType = TYPE
            this.port = port
            setAttribute("v", "1")
            setAttribute("id", id8)
            if (fp16 != null) setAttribute("fp", fp16)
            setAttribute("p", "android")
            setAttribute("m", "ready")
            setAttribute("n", Pairing.truncateTxtName(deviceName))
        }
        reg = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { myName = i.serviceName; post { log("광고 등록됨: ${i.serviceName} (포트 $port)") } }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) = post { log("광고 실패: 코드 $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) = post { log("광고 해제됨") }
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) = post { log("광고 해제 실패: 코드 $code") }
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg)
    }

    private fun startDiscovery() {
        disc = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) = post { log("탐색 시작: $t") }
            override fun onStartDiscoveryFailed(t: String, code: Int) = post { log("탐색 시작 실패: 코드 $code") }
            override fun onStopDiscoveryFailed(t: String, code: Int) = post { log("탐색 중지 실패: 코드 $code") }
            override fun onDiscoveryStopped(t: String) = post { log("탐색 중지됨") }
            override fun onServiceFound(i: NsdServiceInfo) = post {
                log("발견: ${i.serviceName} (타입 문자열 '${i.serviceType}')")
                queue.addLast(i); resolveNext()
            }
            override fun onServiceLost(i: NsdServiceInfo) = post {
                peers.remove(i.serviceName); publish(); log("사라짐: ${i.serviceName}")
            }
        }
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, disc)
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val next = queue.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) = post {
                log("resolve 실패 ${i.serviceName}: 코드 $code"); resolving = false; resolveNext()
            }
            override fun onServiceResolved(i: NsdServiceInfo) = post {
                // 같은 Wi-Fi에서 접속하기 쉬운 IPv4를 우선한다(fe80: 같은 IPv6 링크로컬 주소는 접속이 잘 안 된다).
                val host = if (Build.VERSION.SDK_INT >= 34) {
                    val all = i.hostAddresses
                    (all.firstOrNull { a -> a is java.net.Inet4Address } ?: all.firstOrNull())?.hostAddress
                } else i.host?.hostAddress
                val txt = i.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
                peers[i.serviceName] = PeerRow(i.serviceName, host, i.port, txt, i.serviceName == myName)
                publish(); resolving = false; resolveNext()
            }
        })
    }

    private fun publish() = onPeers(peers.values.toList())

    fun stop() {
        if (!running) return
        running = false
        runCatching { disc?.let { nsd.stopServiceDiscovery(it) } }
        runCatching { reg?.let { nsd.unregisterService(it) } }
        disc = null; reg = null
        queue.clear(); resolving = false; peers.clear(); publish()
        runCatching { lock?.release() }; lock = null
        log("MulticastLock 해제")
    }

    private fun post(r: () -> Unit) { main.post(r) }
}
