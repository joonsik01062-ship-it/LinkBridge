package app.linkbridge.link

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import app.linkbridge.core.Pairing
import app.linkbridge.core.PrivateAddr
import app.linkbridge.core.Txt
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 상시 연결용 NSD(`_linkbridge._tcp.`): 내 서비스를 계속 알리고(m=ready), 찾는 일은 [setDiscovering]으로 켜고 끈다.
 * 연결된 동안은 찾기를 멈추고, 끊기면 다시 찾는다. MulticastLock은 실행하는 동안 잡는다.
 * 찾은 서비스는 하나씩 해석해 TXT `id`·`fp`와 주소를 [onEndpoint]로 넘긴다(신뢰 판단은 TLS 지문 고정이 한다).
 *
 * 모든 상태는 단일 스레드 실행기에서만 만진다. 실기기 미검증: 광고 수신, 서비스 해석 속도, 절전 중 동작, 삼성 기기에서의 동작.
 */
class NsdLink(
    context: Context,
    private val deviceId: String,
    private val fp16: String,
    private val deviceName: String,
    private val port: Int,
    private val onEndpoint: (idPrefix: String, fpPrefix: String?, host: String, port: Int) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val app = context.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val exec: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lb-nsd").apply { isDaemon = true } }

    private var lock: WifiManager.MulticastLock? = null
    private var reg: NsdManager.RegistrationListener? = null
    private var disc: NsdManager.DiscoveryListener? = null
    private var running = false
    private var wantDiscovery = false
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var resolveToken = 0
    private val myId8 = Txt.idPrefix(deviceId)

    fun start() = post { if (running) return@post; running = true; acquireLock(); register(); if (wantDiscovery) startDiscovery() }

    fun setDiscovering(on: Boolean) = post {
        wantDiscovery = on
        if (!running) return@post
        if (on && disc == null) startDiscovery()
        if (!on && disc != null) stopDiscovery()
    }

    /** 광고·탐색을 멈추고 잠금을 풀고 스레드를 끝낸다. */
    fun stop() {
        exec.execute {
            running = false
            stopDiscovery()
            runCatching { reg?.let { nsd.unregisterService(it) } }
            reg = null
            runCatching { lock?.release() }
            lock = null
        }
        exec.shutdown() // 위 작업은 끝까지 실행된다
    }

    private fun post(block: () -> Unit) { runCatching { exec.execute { runCatching(block) } } }

    private fun acquireLock() {
        lock = wifi.createMulticastLock("lb-link").apply { setReferenceCounted(false); acquire() }
    }

    private fun register() {
        val info = NsdServiceInfo().apply {
            serviceName = Txt.instanceName(deviceId) ?: return
            serviceType = TYPE
            port = this@NsdLink.port
            setAttribute("v", "1")
            setAttribute("id", myId8 ?: return)
            setAttribute("fp", fp16)
            setAttribute("n", Pairing.truncateTxtName(deviceName))
            setAttribute("p", "android")
            setAttribute("m", "ready")
            setAttribute("f", Txt.formatF(Txt.featureBits(emptyList(), false)))
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { log("광고 등록됨 ${i.serviceName}") }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { log("광고 실패 $code"); retry { if (running && reg === this) { reg = null; register() } } }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        reg = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { log("광고 예외") }
    }

    private fun retry(r: () -> Unit) { runCatching { exec.schedule({ runCatching(r) }, 10, TimeUnit.SECONDS) } }

    private fun startDiscovery() {
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) {
                log("탐색 시작 실패 $code")
                post { if (disc === this) disc = null }
                retry { if (running && wantDiscovery && disc == null) startDiscovery() }
            }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceFound(i: NsdServiceInfo) = post {
                if (disc !== this || i.serviceName == Txt.instanceName(deviceId)) return@post
                queue.addLast(i); resolveNext()
            }
            override fun onServiceLost(i: NsdServiceInfo) {}
        }
        disc = l
        runCatching { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { disc = null }
    }

    private fun stopDiscovery() {
        val d = disc ?: return
        disc = null
        queue.clear(); resolving = false; resolveToken++
        runCatching { nsd.stopServiceDiscovery(d) }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val i = queue.removeFirstOrNull() ?: return
        resolving = true
        val token = ++resolveToken
        // 해석 콜백이 안 오는 기기가 있어 8초 뒤 다음으로 넘어간다.
        runCatching { exec.schedule({ post { if (resolving && resolveToken == token) { resolving = false; resolveNext() } } }, 8, TimeUnit.SECONDS) }
        val l = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) = post { if (resolveToken == token) { resolving = false; resolveNext() } }
            override fun onServiceResolved(info: NsdServiceInfo) = post {
                if (resolveToken == token) { resolving = false }
                handleResolved(info)
                resolveNext()
            }
        }
        runCatching { nsd.resolveService(i, l) }.onFailure { resolving = false }
    }

    @Suppress("DEPRECATION")
    private fun handleResolved(i: NsdServiceInfo) {
        val txt = i.attributes.mapValues { (_, v) -> v?.toString(Charsets.UTF_8) ?: "" }
        if (txt["v"] != "1") return
        val id = txt["id"]?.lowercase() ?: return
        if (id == myId8) return
        val fp = txt["fp"]?.lowercase()?.takeIf { it.length in 8..16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        val host = if (Build.VERSION.SDK_INT >= 34) {
            val all = i.hostAddresses
            (all.firstOrNull { a -> a is java.net.Inet4Address } ?: all.firstOrNull())?.hostAddress
        } else i.host?.hostAddress
        if (host == null || !PrivateAddr.isPrivateLiteral(host)) return
        if (i.port !in 1..65535) return
        onEndpoint(id, fp, host, i.port)
    }

    companion object {
        const val TYPE = "_linkbridge._tcp."
    }
}
