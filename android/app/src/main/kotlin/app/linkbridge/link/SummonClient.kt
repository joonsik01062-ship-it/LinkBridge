package app.linkbridge.link

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import app.linkbridge.core.MsgType
import app.linkbridge.core.Summon
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 잊은 파일 소환(규격 2.35)의 폰 쪽 흐름. 같은 Wi-Fi 직접 연결이 없으면 인터넷 중계로 보낸다(SUMMON_REQ/RES만 중계 허용).
 * 요청 하나 = begin(도전값 받기) -> 지문 서명 -> finish(결과). 파일은 2 MB 이하만 24 KB 조각으로 받아 크기·해시를 확인한 뒤 저장한다.
 */
object SummonClient {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-summon-io").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val seq = AtomicLong(System.currentTimeMillis() % 1_000_000)
    private const val WAIT_MS = 25_000L

    private fun req() = Summon.newReq(seq.incrementAndGet())

    private fun call(deviceId: String, req: String, body: ByteArray): Summon.Reply? =
        FinClient.callBlocking(deviceId, MsgType.SUMMON_REQ, req, body, WAIT_MS, viaRelay = true)?.let { Summon.parse(it) }

    /** 연결이 되는가(직접 또는 중계). */
    fun reachable(deviceId: String): Boolean = LinkRuntime.reachable().any { it.deviceId.equals(deviceId, ignoreCase = true) }

    fun status(deviceId: String, done: (Summon.Reply?) -> Unit) {
        io.execute { val r = req(); val rep = call(deviceId, r, Summon.status(r)); main.post { done(rep) } }
    }

    /** 새 키를 만들어 공개 키를 노트북에 등록한다(노트북 앱에서 등록 창을 연 뒤 2분 안에). */
    fun enroll(deviceId: String, name: String, done: (String) -> Unit) {
        io.execute {
            val spki = SummonKey.create()
            if (spki == null) { main.post { done("no_key") }; return@execute }
            val r = req()
            val rep = call(deviceId, r, Summon.enroll(r, spki, name))
            if (rep?.status != "ok") SummonKey.delete()
            main.post { done(rep?.status ?: "no_answer") }
        }
    }

    /** begin -> 지문 -> finish. [then]은 최종 답(상태가 ok가 아니면 이유)을 메인 스레드에서 받는다. */
    fun authed(a: Activity, deviceId: String, action: String, target: String, detail: String, then: (Summon.Reply?, String) -> Unit) {
        io.execute {
            val r = req()
            val begin = Summon.begin(r, action, target)
            if (begin == null) { main.post { then(null, "invalid") }; return@execute }
            val ch = call(deviceId, r, begin)
            if (ch == null) { main.post { then(null, "no_answer") }; return@execute }
            val nonce = Summon.nonceOf(ch)
            if (ch.status != "challenge" || nonce == null) { main.post { then(ch, ch.status) }; return@execute }
            val msg = Summon.signedMessage(r, action, target, nonce)
            main.post {
                SummonKey.signWithBiometric(a, if (action == "search") "파일 찾기 승인" else "파일 받기 승인", detail, msg) { sig, why ->
                    if (sig == null) { then(null, why ?: "cancelled"); return@signWithBiometric }
                    io.execute {
                        val fin = call(deviceId, r, Summon.finish(r, sig))
                        main.post { then(fin, fin?.status ?: "no_answer") }
                    }
                }
            }
        }
    }

    /** finish가 준 [info]대로 조각을 받아 모은다. 진행은 [progress](받은 조각, 전체). */
    fun download(deviceId: String, info: Summon.Fetch, progress: (Int, Int) -> Unit, then: (ByteArray?, String) -> Unit) {
        io.execute {
            val parts = ArrayList<ByteArray>()
            for (i in 0 until info.chunks) {
                val r = req()
                val rep = call(deviceId, r, Summon.chunk(r, info.xfer, i))
                val d = rep?.let { Summon.chunkData(it, i) }
                if (d == null) { main.post { then(null, rep?.status ?: "no_answer") }; return@execute }
                parts.add(d)
                main.post { progress(i + 1, info.chunks) }
            }
            val all = Summon.assemble(info, parts)
            main.post { then(all, if (all == null) "bad_hash" else "ok") }
        }
    }

    /** 다운로드\LinkBridge에 새 파일로 저장한다. 같은 이름이 있으면 시스템이 번호를 붙인다. */
    fun save(ctx: Context, name: String, data: ByteArray): Boolean {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, Summon.safeName(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/LinkBridge")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return false
        return try {
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(data) }
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            true
        } catch (e: Exception) { ctx.contentResolver.delete(uri, null, null); false }
    }
}
