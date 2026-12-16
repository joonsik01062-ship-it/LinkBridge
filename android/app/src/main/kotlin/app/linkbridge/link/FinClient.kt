package app.linkbridge.link

import android.content.Context
import app.linkbridge.core.BigTransfer
import app.linkbridge.core.MsgType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 완성 라운드(규격 2.30~2.35)의 폰 쪽 공통 창구. 요청마다 `req`로 답을 맞춘다(블로킹, 메인 스레드 금지).
 * 노트북이 "지문 승인을 기다려요"(`approval_wait`)라고 알리면 승인 시간만큼 더 기다린다. 큰 파일 제안(BIG_PUSH)은 [pushOffers]에 쌓는다.
 */
object FinClient {
    private class Waiter(val deviceId: String) { val q = LinkedBlockingQueue<ByteArray>() }
    private val waiters = ConcurrentHashMap<String, Waiter>()
    private const val APPROVAL_WAIT_MS = 40_000L

    /** 노트북이 먼저 보내자고 한 파일(수락 대기). 화면은 [pushVersion]을 읽어 다시 그린다. */
    private val offers = java.util.concurrent.CopyOnWriteArrayList<Pair<String, BigTransfer.Offer>>()
    private val pushVer = androidx.compose.runtime.mutableIntStateOf(0)
    val pushVersion: Int get() = pushVer.intValue
    private fun bump() { pushVer.intValue = pushVer.intValue + 1 }

    fun pushOffers(): List<Pair<String, BigTransfer.Offer>> = offers.toList()
    fun removeOffer(id: String) { offers.removeAll { it.second.id == id }; bump() }

    fun direct(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) && !it.viaRelay }

    /** 노트북이 이 기능을 광고하는가(직접 연결일 때만 안다). */
    fun supports(deviceId: String, feature: String): Boolean = LinkRuntime.peerFeatures(deviceId)?.contains(feature) == true

    /**
     * [body]를 보내고 같은 `req`의 답을 기다린다. 시간 초과·연결 없음·보내기 실패는 null. [viaRelay]가 true면 중계로도 보낸다(허용된 유형만).
     */
    fun callBlocking(deviceId: String, type: MsgType, req: String, body: ByteArray, timeoutMs: Long = 12_000L, viaRelay: Boolean = false): ByteArray? {
        val w = Waiter(deviceId)
        waiters[req] = w
        try {
            val sent = runCatching { LinkRuntime.sendSmallTo(deviceId, type, body, viaRelay) }.getOrDefault(false)
            if (!sent) return null
            var deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return null
                val b = w.q.poll(left, TimeUnit.MILLISECONDS) ?: return null
                val st = runCatching { (app.linkbridge.core.Json.parseObject(b)["status"] as? app.linkbridge.core.Json.Str)?.v }.getOrNull()
                if (st == "approval_wait") { deadline = System.currentTimeMillis() + APPROVAL_WAIT_MS; continue }
                return b
            }
        } finally { waiters.remove(req) }
    }

    /** 연결 스레드에서 받은 BIG_RES·BIG_PUSH·VAULT_ADMIN_RES·MACRO_STATE·SUMMON_RES. */
    fun onFrame(ctx: Context, deviceId: String, type: MsgType, body: ByteArray) {
        if (type == MsgType.BIG_PUSH) {
            val o = BigTransfer.parseOffer(body) ?: return
            if (offers.none { it.second.id == o.id }) {
                while (offers.size >= 8) offers.removeAt(0)
                offers.add(deviceId to o)
                bump()
                BigFiles.notifyOffer(ctx, o)
            }
            return
        }
        val req = runCatching { (app.linkbridge.core.Json.parseObject(body)["req"] as? app.linkbridge.core.Json.Str)?.v }.getOrNull()
        if (req == null) { unsolicited(type, body); return }
        val w = waiters[req]?.takeIf { it.deviceId.equals(deviceId, ignoreCase = true) } ?: run { unsolicited(type, body); return }
        w.q.offer(body)
    }

    /** req 없이 오는 상태 알림(동작 묶음 진행 등)을 받는 쪽. */
    @Volatile var stateListener: ((MsgType, ByteArray) -> Unit)? = null
    private fun unsolicited(type: MsgType, body: ByteArray) { stateListener?.invoke(type, body) }
}
