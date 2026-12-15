package app.linkbridge.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.MsgType
import app.linkbridge.core.Wake
import app.linkbridge.core.WakeMachine
import app.linkbridge.core.link.LinkSnapshot
import app.linkbridge.core.link.LinkState
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * 필요할 때만 켜기: 사용자가 [연결]을 눌렀을 때만 노트북을 부른다(자동 반복 없음).
 * 1) 직접 연결을 지금 다시 건다(노트북은 대기 모드여도 포트를 열어 두고 받는다). 2) 8초 안에 안 되고 노트북 MAC을 알면 Wake-on-LAN 마법 패킷을
 * 같은 Wi-Fi 브로드캐스트로 보내고 최대 60초 기다린다. MAC은 노트북이 연결됐을 때 STANDBY_STATE로 알려 준 값을 이 폰에만 저장한다.
 * WOL이 실제로 깨우는지는 노트북 설정·하드웨어에 달려 있고 보장되지 않는다(실기기에서 확인하지 못했다).
 */
object WakeRuntime {
    /** 기기 ID(소문자) -> 화면에 보일 한 줄(진행 중·실패 이유). 없으면 보일 것이 없다. */
    var texts by mutableStateOf<Map<String, String>>(emptyMap())
        private set

    private val machines = ConcurrentHashMap<String, WakeMachine>()
    private val queried = ConcurrentHashMap.newKeySet<String>()

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("lb_wake", Context.MODE_PRIVATE)

    fun macOf(c: Context, deviceId: String): ByteArray? = sp(c).getString("mac_" + deviceId.lowercase(), null)?.let { Wake.parseMac(it) }

    fun forget(c: Context, deviceId: String) { sp(c).edit().remove("mac_" + deviceId.lowercase()).apply() }

    private fun setText(id: String, t: String?) { texts = if (t.isNullOrEmpty()) texts - id else texts + (id to t) }

    /** 노트북의 STANDBY_STATE를 받았다: 깨우기용 MAC을 저장한다(형식을 통과한 것만). */
    fun onState(c: Context, deviceId: String, body: ByteArray) {
        val st = Wake.parseState(body) ?: return
        val mac = st.mac ?: return
        sp(c).edit().putString("mac_" + deviceId.lowercase(), Wake.formatMac(mac)).apply()
    }

    /** 연결 상태가 바뀔 때마다 부른다: 새로 연결된 노트북이 `standby` 기능을 알리면 상태·MAC을 한 번 묻는다. */
    fun onSnapshot(snapshot: LinkSnapshot) {
        val connected = snapshot.peers.filter { it.state == LinkState.CONNECTED }.map { it.deviceId.lowercase() }.toSet()
        queried.retainAll(connected)
        for (id in connected) {
            if (!queried.add(id)) continue
            val t = Thread({
                val f = LinkRuntime.peerFeatures(id)
                if (f == null) queried.remove(id) // 아직 DEVICE_INFO 전: 다음 변화 때 다시
                else if (Wake.FEATURE in f) LinkRuntime.sendScreenFrame(id, MsgType.STANDBY_CMD, Wake.queryBody())
            }, "lb-standby-query")
            t.isDaemon = true; t.start()
        }
    }

    private val looping: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** [연결] 버튼. 이미 진행 중이면 무시한다. */
    fun wake(c: Context, deviceId: String) {
        val app = c.applicationContext
        val id = deviceId.lowercase()
        val m = machines.getOrPut(id) { WakeMachine() }
        val mac = macOf(app, id)
        val now = android.os.SystemClock.elapsedRealtime()
        val first = synchronized(m) { m.start(now, wifiAvailable(app), mac != null) }
        setText(id, m.text())
        if (!m.active) return
        if (!looping.add(id)) return // 이미 이 기기의 연결 루프가 돌고 있다: 스레드를 또 만들지 않는다
        LinkRuntime.ensureStarted(app) // 서비스가 꺼져 있으면 켠다
        val t = Thread({ try { loop(app, id, m, first) } finally { looping.remove(id) } }, "lb-wake")
        t.isDaemon = true; t.start()
    }

    fun cancel(deviceId: String) {
        val id = deviceId.lowercase()
        machines[id]?.let { synchronized(it) { it.cancel() } }
    }

    private fun act(app: Context, id: String, actions: List<WakeMachine.Action>) {
        for (a in actions) when (a) {
            WakeMachine.Action.ReconnectNow -> LinkRuntime.retryNow(id)
            WakeMachine.Action.SendWol -> macOf(app, id)?.let { sendWol(app, it) }
        }
    }

    private fun loop(app: Context, id: String, m: WakeMachine, first: List<WakeMachine.Action>) {
        act(app, id, first)
        while (true) {
            Thread.sleep(500)
            val connected = LinkRuntime.snapshot.peers.any { it.deviceId.equals(id, true) && it.state == LinkState.CONNECTED }
            val acts = synchronized(m) { m.tick(android.os.SystemClock.elapsedRealtime(), connected, wifiAvailable(app)) }
            act(app, id, acts)
            setText(id, m.text())
            if (!m.active) break
        }
        if (m.phase == WakeMachine.Phase.CONNECTED) { Thread.sleep(2_500); setText(id, null) }
        synchronized(m) { if (!m.active) m.reset() }
    }

    private fun wifiNetworks(app: Context): List<Network> {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return cm.allNetworks.filter {
            val cap = cm.getNetworkCapabilities(it)
            cap != null && cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    private fun wifiAvailable(app: Context) = wifiNetworks(app).isNotEmpty()

    /** 마법 패킷을 Wi-Fi 브로드캐스트(255.255.255.255와 그 망의 방향 브로드캐스트)의 UDP 9·7번으로 세 번 보낸다. 반환: 보낸 곳이 있었는가. */
    private fun sendWol(app: Context, mac: ByteArray): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val pkt = Wake.magicPacket(mac)
        var sent = false
        for (n in wifiNetworks(app)) {
            val targets = ArrayList<InetAddress>()
            targets.add(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)))
            for (la in cm.getLinkProperties(n)?.linkAddresses.orEmpty()) {
                val a = la.address
                if (a is Inet4Address) Wake.directedBroadcast(a.address, la.prefixLength)?.let { targets.add(InetAddress.getByAddress(it)) }
            }
            runCatching {
                DatagramSocket().use { s ->
                    n.bindSocket(s); s.broadcast = true
                    for (t in targets) for (port in intArrayOf(Wake.WOL_PORT, 7)) repeat(3) {
                        runCatching { s.send(DatagramPacket(pkt, pkt.size, t, port)); sent = true }
                    }
                }
            }
        }
        return sent
    }
}
