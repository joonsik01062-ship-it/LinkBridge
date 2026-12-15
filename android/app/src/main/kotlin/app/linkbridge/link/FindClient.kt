package app.linkbridge.link

import android.os.Handler
import android.os.Looper
import app.linkbridge.core.BlobAssembler
import app.linkbridge.core.BlobInfo
import app.linkbridge.core.BlobMessages
import app.linkbridge.core.FindMessages
import app.linkbridge.core.MsgType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 내 자료 찾기·질문·화면 조준(규격 2.25)의 폰 쪽 창구. 요청마다 콜백이 **정확히 한 번**(결과·노트북 거절·연결 없음·보내기 실패·무응답), 메인 스레드에서 불린다.
 * 같은 Wi-Fi 직접 연결에서만 동작한다(중계 금지). 검색어·결과·파일 내용은 로그에 남기지 않는다.
 * 덩어리(파일·사진) 받기는 한 조각씩 달라고 해서 순서·크기·SHA-256을 확인한다([BlobAssembler]).
 */
object FindClient {
    const val TIMEOUT_MS = 12_000L
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "lb-find-io").apply { isDaemon = true } }

    private class Pending(val deviceId: String, val done: (FindMessages.Result) -> Unit) { @Volatile var timer: Runnable? = null }
    private val pending = ConcurrentHashMap<String, Pending>()
    private val blobWait = ConcurrentHashMap<String, Pair<String, (BlobMessages.Chunk) -> Unit>>()

    fun direct(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) && !it.viaRelay }

    /** 노트북이 이 기능을 광고하는가(직접 연결일 때만 알 수 있다). */
    fun supports(deviceId: String, feature: String): Boolean = LinkRuntime.peerFeatures(deviceId)?.contains(feature) == true

    /** [type]은 FIND_REQ 또는 SNAP_REQ. [body]는 [FindMessages]·[app.linkbridge.core.SnapMessages]가 만든 본문. */
    fun send(deviceId: String, type: MsgType, req: String, body: ByteArray?, timeoutMs: Long = TIMEOUT_MS, done: (FindMessages.Result) -> Unit) {
        fun fail(status: String) = FindMessages.Result(req, status, null)
        if (body == null) { main.post { done(fail("invalid")) }; return }
        if (!direct(deviceId)) { main.post { done(fail("no_link")) }; return }
        val p = Pending(deviceId, done)
        pending[req] = p
        val t = Runnable { pending.remove(req)?.let { it.done(fail("no_answer")) } }
        p.timer = t
        main.postDelayed(t, timeoutMs)
        io.execute {
            val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, type, body) }.getOrDefault(false)
            if (!ok) main.post { pending.remove(req)?.let { q -> q.timer?.let(main::removeCallbacks); q.done(fail("send_failed")) } }
        }
    }

    /** 노트북이 보낸 FIND_RES·SNAP_RES·BLOB_RES(연결 스레드). 요청하지 않은 번호나 다른 기기의 응답은 버린다. */
    fun onFrame(deviceId: String, type: MsgType, body: ByteArray) {
        when (type) {
            MsgType.FIND_RES, MsgType.SNAP_RES -> {
                val r = FindMessages.parse(body) ?: return
                val p = pending[r.req]?.takeIf { it.deviceId.equals(deviceId, ignoreCase = true) } ?: return
                if (pending.remove(r.req, p)) { p.timer?.let(main::removeCallbacks); main.post { p.done(r) } }
            }
            MsgType.BLOB_RES -> {
                val c = BlobMessages.parseChunk(body) ?: return
                val w = blobWait[c.req]?.takeIf { it.first.equals(deviceId, ignoreCase = true) } ?: return
                if (blobWait.remove(c.req, w)) w.second(c)
            }
            else -> {}
        }
    }

    /** 블로킹 한 조각 요청(메인 스레드 금지). 시간 초과·보내기 실패는 null. */
    private fun pullOne(deviceId: String, blob: String, off: Int): BlobMessages.Chunk? {
        val req = FindMessages.newReq()
        val latch = CountDownLatch(1)
        var out: BlobMessages.Chunk? = null
        blobWait[req] = Pair(deviceId) { c -> out = c; latch.countDown() }
        val ok = runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.BLOB_REQ, BlobMessages.pull(req, blob, off)) }.getOrDefault(false)
        if (!ok) { blobWait.remove(req); return null }
        latch.await(8, TimeUnit.SECONDS)
        blobWait.remove(req)
        return out
    }

    /**
     * [info]의 덩어리를 받아 온다(백그라운드 스레드에서 실행하고 결과는 메인 스레드로). 진행 상황(받은 바이트)을 [onProgress]로 알린다.
     * 조각마다 한 번 다시 시도하고, 실패하면 오류 글과 함께 끝낸다. 끝나면 노트북 창고에서 덩어리를 지워 달라고 알린다.
     */
    fun download(deviceId: String, info: BlobInfo, cancelled: () -> Boolean, onProgress: (Int) -> Unit, done: (ByteArray?, String?) -> Unit) {
        io.execute {
            val asm = BlobAssembler(info)
            var bytes: ByteArray? = null
            var err: String? = null
            while (bytes == null && err == null) {
                if (cancelled()) { err = "취소했어요."; break }
                var c = pullOne(deviceId, info.id, asm.nextOffset())
                if (c == null) c = pullOne(deviceId, info.id, asm.nextOffset())
                if (c == null) { err = "노트북이 답하지 않아요. 연결을 확인해 주세요."; break }
                when (val s = asm.accept(c)) {
                    is BlobAssembler.Step.More -> main.post { onProgress(asm.received) }
                    is BlobAssembler.Step.Complete -> bytes = s.bytes
                    is BlobAssembler.Step.Fail -> err = s.why
                }
            }
            runCatching { LinkRuntime.sendScreenFrame(deviceId, MsgType.BLOB_REQ, BlobMessages.drop(FindMessages.newReq(), info.id)) }
            main.post { done(bytes, err) }
        }
    }
}
