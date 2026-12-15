package app.linkbridge.core

/**
 * 필요할 때만 켜기(제작팀 N): 폰이 노트북을 "깨우는" 쪽의 순수 로직(안드로이드 API 없이 시험한다).
 * - Wake-on-LAN 마법 패킷(102바이트)과 MAC 읽기·쓰기, 같은 Wi-Fi 브로드캐스트 주소 계산
 * - STANDBY_CMD(0x0E02)·STANDBY_STATE(0x0E01) 본문
 * - 깨우기 상태기계 [WakeMachine]: 직접 연결 재시도 -> (MAC을 알면) WOL 신호 -> 대기 -> 성공/실패(이유)
 * 깨우기가 실제로 되는지는 노트북 하드웨어·BIOS·Windows 설정·유선/무선에 달렸고 보장되지 않는다(실기기에서 확인하지 못했다).
 */
object Wake {
    const val FEATURE = "standby"
    const val WOL_PORT = 9

    fun parseMac(s: String): ByteArray? {
        val t = s.trim()
        val hex = when {
            t.length == 17 && (t[2] == ':' || t[2] == '-') -> {
                val sep = t[2]
                if (t.indices.any { (it % 3 == 2) != (t[it] == sep) }) return null
                t.filter { it != ':' && it != '-' }
            }
            t.length == 12 -> t
            else -> return null
        }
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        val b = ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        if (b.all { it == 0.toByte() } || b.all { it == 0xFF.toByte() }) return null
        return b
    }

    fun formatMac(b: ByteArray): String = b.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    /** 0xFF 6개 + MAC 16번 = 102바이트. */
    fun magicPacket(mac: ByteArray): ByteArray {
        require(mac.size == 6)
        val p = ByteArray(102) { 0xFF.toByte() }
        for (i in 0 until 16) System.arraycopy(mac, 0, p, 6 + i * 6, 6)
        return p
    }

    /** IPv4 주소와 접두 길이로 그 망의 브로드캐스트 주소(예: 192.168.0.255). 접두가 0~30이 아니면 null. */
    fun directedBroadcast(ip: ByteArray, prefix: Int): ByteArray? {
        if (ip.size != 4 || prefix !in 1..30) return null
        val v = ((ip[0].toLong() and 0xFF) shl 24) or ((ip[1].toLong() and 0xFF) shl 16) or ((ip[2].toLong() and 0xFF) shl 8) or (ip[3].toLong() and 0xFF)
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val b = (v and mask) or (mask.inv() and 0xFFFFFFFFL)
        return byteArrayOf((b shr 24).toByte(), (b shr 16).toByte(), (b shr 8).toByte(), b.toByte())
    }

    fun queryBody(): ByteArray = Json.Obj(linkedMapOf("cmd" to Json.Str("query"))).toBytes()

    /** 노트북이 알려 준 대기 모드 상태. [mac]은 형식을 통과한 것만. */
    class State(val standby: Boolean, val mode: String, val mac: ByteArray?)

    fun parseState(body: ByteArray): State? = runCatching {
        val o = Json.parseObject(body)
        val standby = (o["standby"] as? Json.Bool)?.v ?: return null
        val mode = (o["mode"] as? Json.Str)?.v ?: return null
        if (mode !in setOf("off", "standby", "awake")) return null
        State(standby, mode, (o["wol_mac"] as? Json.Str)?.v?.let { parseMac(it) })
    }.getOrNull()
}

/** 깨우기 진행 상태기계. 시간은 호출하는 쪽이 넣는다(시험에서 가짜 시계). 스레드 안전하지 않다(한 스레드에서만 쓴다). */
class WakeMachine(private val cfg: Config = Config()) {
    /** [directMs]: 직접 연결만 다시 시도하는 시간. [wolWaitMs]: WOL을 보낸 뒤 기다리는 최대 시간. [retryMs]: 연결 재시도 간격. [wolResendMs]: WOL을 보낸 시각(WOL 시작 기준)들. */
    class Config(
        val directMs: Long = 8_000, val wolWaitMs: Long = 60_000, val retryMs: Long = 4_000,
        val wolResendMs: List<Long> = listOf(5_000, 15_000),
    )

    enum class Phase { IDLE, CONNECTING, WAKING, CONNECTED, FAILED }
    enum class Reason { NOT_ON_WIFI, NO_MAC, WOL_NO_ANSWER, CANCELLED }

    sealed class Action {
        /** 연결 재시도 간격을 건너뛰고 지금 다시 건다. */
        object ReconnectNow : Action()
        /** 마법 패킷을 보낸다(호출 쪽이 여러 번·여러 주소로 보낸다). */
        object SendWol : Action()
    }

    var phase = Phase.IDLE
        private set
    var reason: Reason? = null
        private set
    private var startedAt = 0L
    private var wolAt = 0L
    private var lastRetry = 0L
    private var wolSent = 0
    private var macKnown = false

    val active: Boolean get() = phase == Phase.CONNECTING || phase == Phase.WAKING

    /** 시작한다. 이미 진행 중이면 무시. */
    fun start(nowMs: Long, wifi: Boolean, macKnown: Boolean): List<Action> {
        if (active) return emptyList()
        reason = null
        this.macKnown = macKnown
        startedAt = nowMs; lastRetry = nowMs; wolSent = 0
        if (!wifi) { phase = Phase.FAILED; reason = Reason.NOT_ON_WIFI; return emptyList() }
        phase = Phase.CONNECTING
        return listOf(Action.ReconnectNow)
    }

    fun cancel() { if (active) { phase = Phase.FAILED; reason = Reason.CANCELLED } }

    /** 주기적으로(0.5초쯤) 부른다. [connected]는 그 노트북과 지금 연결돼 있는가. */
    fun tick(nowMs: Long, connected: Boolean, wifi: Boolean): List<Action> {
        if (!active) return emptyList()
        if (connected) { phase = Phase.CONNECTED; return emptyList() }
        if (!wifi) { phase = Phase.FAILED; reason = Reason.NOT_ON_WIFI; return emptyList() }
        val out = ArrayList<Action>()
        val elapsed = (nowMs - startedAt).coerceAtLeast(0)
        if (phase == Phase.CONNECTING) {
            if (elapsed >= cfg.directMs) {
                if (!macKnown) { phase = Phase.FAILED; reason = Reason.NO_MAC; return emptyList() }
                phase = Phase.WAKING; wolAt = nowMs; wolSent = 1; lastRetry = nowMs
                return listOf(Action.SendWol, Action.ReconnectNow)
            }
        } else { // WAKING
            val since = (nowMs - wolAt).coerceAtLeast(0)
            if (since >= cfg.wolWaitMs) { phase = Phase.FAILED; reason = Reason.WOL_NO_ANSWER; return emptyList() }
            if (wolSent - 1 < cfg.wolResendMs.size && since >= cfg.wolResendMs[wolSent - 1]) { wolSent++; out.add(Action.SendWol) }
        }
        if (nowMs - lastRetry >= cfg.retryMs) { lastRetry = nowMs; out.add(Action.ReconnectNow) }
        return out
    }

    fun reset() { phase = Phase.IDLE; reason = null }

    /** 화면 문구. */
    fun text(): String = when (phase) {
        Phase.IDLE -> ""
        Phase.CONNECTING -> "노트북에 연결하는 중…"
        Phase.WAKING -> "노트북 깨우는 중…"
        Phase.CONNECTED -> "연결됐어요"
        Phase.FAILED -> "깨우지 못했어요 (${reasonText(reason)})"
    }

    companion object {
        fun reasonText(r: Reason?): String = when (r) {
            Reason.NOT_ON_WIFI -> "폰이 와이파이에 연결돼 있지 않아요. 노트북과 같은 와이파이에 연결해 주세요"
            Reason.NO_MAC -> "응답이 없어요. 노트북이 꺼져 있거나 잠들었을 수 있어요. 깨우기 주소를 아직 몰라서 깨우기 신호는 못 보냈어요(노트북이 켜져 연결됐을 때 한 번 저장돼요)"
            Reason.WOL_NO_ANSWER -> "깨우기 신호를 보냈지만 응답이 없어요. 노트북이 꺼져 있거나, 노트북의 BIOS·Windows 설정이 깨우기를 허용하지 않거나, 무선(Wi-Fi)이라 안 될 수 있어요. 직접 켜 주세요"
            Reason.CANCELLED -> "취소했어요"
            null -> "알 수 없어요"
        }
    }
}
