package app.linkbridge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.linkbridge.core.BigTransfer
import app.linkbridge.core.MsgType
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.TransferRate
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * 큰 파일 전송(규격 2.30)의 폰 쪽 실행기. 폰 -> 노트북 보내기([startUpload], 이어보내기·취소·진행률)와
 * 노트북 -> 폰 받기([accept], 수락한 파일만 다운로드\LinkBridge에 MediaStore로 저장). 한 번에 하나씩만 한다.
 * 순수 규칙은 [BigTransfer](JVM 시험), 여기는 파일·연결·알림 같은 안드로이드 일이다.
 */
object BigFiles {
    class Progress(val title: String, val done: Long, val total: Long, val running: Boolean, val message: String?, val resumable: Boolean = false, val rate: String? = null)

    var up by mutableStateOf<Progress?>(null)
        private set
    var down by mutableStateOf<Progress?>(null)
        private set

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-big-io").apply { isDaemon = true } }
    @Volatile private var upCancel = false
    @Volatile private var downCancel = false
    private var lastUp: UpArgs? = null

    /** 한 파일이 끝났을 때 한 번 알림: [status]는 `ok`·`cancelled`·`no_answer`·`disabled`·`failed` 등. 어느 스레드인지는 정해져 있지 않다. */
    fun interface Done { fun done(ok: Boolean, status: String, message: String) }

    private class UpArgs(val deviceId: String, val uri: Uri, val name: String, val size: Long, val xfer: String, val onDone: Done? = null)

    fun cancelUpload() { upCancel = true }
    fun cancelDownload() { downCancel = true }

    fun meta(ctx: Context, uri: Uri): Triple<String, Long, Long>? {
        var name: String? = null; var size = -1L; var stamp = 0L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0); if (!c.isNull(1)) size = c.getLong(1)
                    if (c.columnCount > 2 && !c.isNull(2)) stamp = c.getLong(2)
                }
            }
        }
        return name?.let { Triple(it, size, stamp) }
    }

    /** 노트북이 `quick_big`을 광고할 때만 쓴다(아니면 안내). 같은 파일을 다시 고르면 같은 번호라 이어 보내진다. */
    fun startUpload(ctx: Context, deviceId: String, uri: Uri, name: String, size: Long, stamp: Long, onDone: Done? = null) {
        if (up?.running == true) { up = Progress(name, 0, size, true, "다른 파일을 보내는 중이에요."); onDone?.done(false, "busy", "다른 파일을 보내는 중이에요."); return }
        val p = BigTransfer.problem(name, size)
        if (p != null) { up = Progress(name, 0, size, false, p); onDone?.done(false, "invalid", p); return }
        if (!FinClient.supports(deviceId, BigTransfer.FEATURE)) {
            up = Progress(name, 0, size, false, "노트북 앱이 큰 파일을 아직 못 받아요(앱을 최신으로 바꿔 주세요). 20 MB 이하만 예전 방식으로 보낼 수 있어요.")
            onDone?.done(false, "unsupported", "노트북 앱이 큰 파일을 아직 못 받아요(앱을 최신으로 바꿔 주세요).")
            return
        }
        runUpload(ctx.applicationContext, UpArgs(deviceId, uri, name, size, BigTransfer.xferId(name, size, stamp, uri.toString()), onDone))
    }

    fun resumeUpload(ctx: Context) { lastUp?.let { if (up?.running != true) runUpload(ctx.applicationContext, it) } }

    private fun runUpload(app: Context, a: UpArgs) {
        lastUp = a
        upCancel = false
        up = Progress(a.name, 0, a.size, true, "보내는 중…")
        val rate = TransferRate()
        io.execute {
            val pfd = runCatching { app.contentResolver.openFileDescriptor(a.uri, "r") }.getOrNull()
            if (pfd == null) { up = Progress(a.name, 0, a.size, false, "파일을 열지 못했어요."); a.onDone?.done(false, "failed", "파일을 열지 못했어요."); return@execute }
            // 읽는 중 파일이 사라지거나 되감기가 안 되는 저장소면 예외가 난다: 앱이 꺼지지 않게 문구로 알린다.
            runCatching { pfd.use {
                val ch = java.io.FileInputStream(it.fileDescriptor).channel
                val source = BigTransfer.Source { off, len ->
                    val bb = java.nio.ByteBuffer.allocate(len)
                    var pos = off
                    while (bb.hasRemaining()) { val n = ch.read(bb, pos); if (n <= 0) break; pos += n }
                    bb.array().copyOf(bb.position())
                }
                val r = BigTransfer.upload(
                    a.name, a.size, a.xfer, source,
                    send = { body, req -> FinClient.callBlocking(a.deviceId, MsgType.BIG_REQ, req, body, 15_000L)?.let(BigTransfer::parseRes) },
                    progress = { d, t -> rate.add(android.os.SystemClock.elapsedRealtime(), d); up = Progress(a.name, d, t, true, null, rate = rate.describe(d, t)) },
                    cancelled = { upCancel },
                )
                val end = when {
                    r.ok -> Progress(a.name, a.size, a.size, false, "노트북에 보냈어요(다운로드\\LinkBridge/${r.savedAs ?: a.name}).")
                    r.status == "cancelled" -> Progress(a.name, 0, a.size, false, "취소했어요.")
                    r.status == "no_answer" -> Progress(a.name, up?.done ?: 0, a.size, false, "연결이 끊겼어요. [이어 보내기]를 누르면 받은 곳부터 이어 가요.", resumable = true)
                    else -> Progress(a.name, 0, a.size, false, r.message ?: QuickMessages.easy(r.status))
                }
                up = end
                a.onDone?.done(r.ok, r.status, end.message.orEmpty())
            } }.onFailure {
                val m = "파일을 읽지 못해 보내기를 멈췄어요. 파일을 다시 골라 주세요."
                up = Progress(a.name, 0, a.size, false, m)
                a.onDone?.done(false, "failed", m)
            }
        }
    }

    // ── 노트북이 먼저 보내자고 한 파일 받기 ──

    fun decline(deviceId: String, offer: BigTransfer.Offer) {
        FinClient.removeOffer(offer.id)
        io.execute { val rq = QuickMessages.newReq(); FinClient.callBlocking(deviceId, MsgType.BIG_REQ, rq, BigTransfer.pushReply(rq, offer.id, false), 5_000L) }
    }

    fun accept(ctx: Context, deviceId: String, offer: BigTransfer.Offer) {
        val app = ctx.applicationContext
        if (down?.running == true) { down = Progress(offer.name, 0, offer.size, true, "다른 파일을 받는 중이에요."); return }
        val free = StatFs(app.cacheDir.path).availableBytes
        if (free < offer.size * 2 + 64L * 1024 * 1024) { down = Progress(offer.name, 0, offer.size, false, "폰 저장 공간이 부족해요(파일 크기의 2배쯤 필요해요)."); return }
        downCancel = false
        down = Progress(offer.name, 0, offer.size, true, "받는 중…")
        val rate = TransferRate()
        io.execute {
            val part = File(app.cacheDir, "bigpush").apply { mkdirs() }.let { File(it, offer.id + ".part") }
            val raf = runCatching { RandomAccessFile(part, "rw") }.getOrNull()
            if (raf == null) { down = Progress(offer.name, 0, offer.size, false, "폰에 임시 파일을 만들지 못했어요."); return@execute }
            val sink = object : BigTransfer.Sink {
                override val written: Long get() = raf.length()
                override fun write(data: ByteArray) { raf.seek(raf.length()); raf.write(data) }
                override fun readBack(upTo: Long, into: MessageDigest) {
                    raf.seek(0); val buf = ByteArray(256 * 1024); var left = upTo
                    while (left > 0) { val n = raf.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (n <= 0) break; into.update(buf, 0, n); left -= n }
                }
            }
            val r = runCatching {
                BigTransfer.download(
                    offer, sink,
                    send = { body, req -> FinClient.callBlocking(deviceId, MsgType.BIG_REQ, req, body, 12_000L)?.let(BigTransfer::parseRes) },
                    progress = { d, t -> rate.add(android.os.SystemClock.elapsedRealtime(), d); down = Progress(offer.name, d, t, true, null, rate = rate.describe(d, t)) },
                    cancelled = { downCancel },
                )
            }.getOrElse { BigTransfer.Res("", "failed", message = "받지 못했어요.") }
            raf.close()
            when {
                r.ok -> {
                    val saved = runCatching { saveToDownloads(app, part, offer.name) }.getOrNull()
                    part.delete()
                    FinClient.removeOffer(offer.id)
                    // 같은 이름이 이미 있으면 MediaStore가 이름을 바꾼다: 실제 저장된 이름을 알려 준다.
                    val renamed = saved != null && saved != offer.name
                    down = Progress(offer.name, offer.size, offer.size, false, if (saved != null) "받았어요(다운로드/LinkBridge/$saved)." + (if (renamed) " 같은 이름이 있어 '$saved'(으)로 저장했어요." else "") else "저장하지 못했어요.")
                }
                r.status == "no_answer" -> down = Progress(offer.name, part.length(), offer.size, false, "연결이 끊겼어요. 노트북에서 다시 보내 주세요(받은 곳부터 이어 받아요).")
                else -> { part.delete(); FinClient.removeOffer(offer.id); down = Progress(offer.name, 0, offer.size, false, r.message ?: "받지 못했어요(${r.status}).") }
            }
        }
    }

    /** 저장하고 실제 저장된 파일 이름을 돌려준다(같은 이름이 있으면 MediaStore가 바꾼다). 실패하면 null. */
    private fun saveToDownloads(app: Context, src: File, name: String): String? {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/LinkBridge")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return null
        return try {
            app.contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out, 256 * 1024) } }
            app.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val actual = runCatching {
                app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            actual ?: name
        } catch (e: Exception) { app.contentResolver.delete(uri, null, null); null }
    }

    fun notifyOffer(ctx: Context, o: BigTransfer.Offer) {
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("lb_big", "노트북이 보내는 파일", NotificationManager.IMPORTANCE_DEFAULT))
            // 도구 탭 > 보내기에서 '노트북에서 받은 파일' 줄을 펼쳐 연다(AppNav.openTools). 알림마다 요청 번호를 달리해 인텐트가 섞이지 않게 한다.
            val open = android.content.Intent(ctx, app.linkbridge.MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                .putExtra(app.linkbridge.MainActivity.EXTRA_TAB, app.linkbridge.MainActivity.TAB_TOOLS)
                .putExtra(app.linkbridge.MainActivity.EXTRA_TOOL, "pushinbox")
            val pi = android.app.PendingIntent.getActivity(ctx, o.id.hashCode(), open, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(ctx, "lb_big").setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("노트북이 파일을 보내려 해요").setContentText("${o.name} (${o.size / 1024 / 1024} MB) — 앱의 도구 탭 > 보내기에서 받기/거절").setContentIntent(pi).setAutoCancel(true).build()
            nm.notify(o.id.hashCode(), n)
        }
    }
}
