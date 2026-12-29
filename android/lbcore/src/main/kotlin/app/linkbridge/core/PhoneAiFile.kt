package app.linkbridge.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * AI 파일 받기: 이어받고, 크기와 sha256이 맞을 때만 제 이름을 준다(그 전에는 `.part`). 안드로이드를 모른다.
 * 처음 주소와 그것이 넘겨 주는 곳에만 묻고, 폰이나 사람에 대한 것은 보내지 않는다.
 */
class PhoneAiFile(
    private val dir: File,
    private val url: String = FROM,
    val size: Long = SIZE,
    private val sha256: String = SHA256,
    name: String = NAME,
    /** 이만큼은 남아야 받는다(AI를 켤 때 만드는 임시 파일 몫). */
    private val spare: Long = SPARE,
    private val free: () -> Long = { dir.usableSpace },
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    enum class End { DONE, /** [run]의 go 가 거짓이 되었다. */ STOPPED, NO_SPACE, /** 인터넷이 끊겼거나 서버가 주지 않는다. */ NO_NET, /** 받은 파일이 다르다. 지웠다. */ WRONG }

    private val done = File(dir, name)
    private val part = File(dir, "$name.part")
    /** 켤 때 만드는 임시 파일을 두는 곳. */
    val cache = File(dir, "cache")

    /** 다 받아 확인까지 끝난 파일. 없으면 null. */
    val ready: File? get() = done.takeIf { it.length() == size }
    /** 받다 만 크기. */
    val have: Long get() = if (ready != null) size else part.length()
    val need: Long get() = size - part.length() + spare

    fun delete() { done.delete(); part.delete(); cache.deleteRecursively() }

    /** 끝날 때까지 받는다(긴 일: 뒤 스레드에서). [open]=그 주소로 가는 길, [on]=받은 크기(확인하는 동안에는 [size]와 true). */
    fun run(go: () -> Boolean, open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }, on: (Long, Boolean) -> Unit = { _, _ -> }): End {
        if (ready != null) return End.DONE
        dir.mkdirs(); done.delete()
        if (part.length() > size) part.delete()
        var bad = 0
        while (part.length() < size) {
            if (!go()) return End.STOPPED
            if (free() < need) return End.NO_SPACE
            val was = part.length()
            try { if (!pull(go, open, on)) return End.STOPPED } catch (e: IOException) {
                if (free() < MIN_FREE) return End.NO_SPACE
                bad = if (part.length() > was) 0 else bad + 1
                if (bad >= TRIES) return End.NO_NET
                for (i in 0 until (1 shl bad)) { if (!go()) return End.STOPPED; sleep(1_000) }
            }
        }
        on(size, true)
        val got = hash(go) ?: return End.STOPPED
        if (part.length() != size || !got.equals(sha256, ignoreCase = true)) { part.delete(); return End.WRONG }
        return if (part.renameTo(done)) End.DONE else End.NO_SPACE
    }

    /** 한 번 이어서 받는다. 그만두라고 하면 false. */
    private fun pull(go: () -> Boolean, open: (URL) -> HttpURLConnection, on: (Long, Boolean) -> Unit): Boolean {
        val from = part.length()
        val c = connect(open, from)
        try {
            val code = c.responseCode
            val add = code == HttpURLConnection.HTTP_PARTIAL
            if (add && c.getHeaderField("Content-Range")?.startsWith("bytes $from-") != true || code == 416) { part.delete(); throw IOException("range") }
            if (!add && code != HttpURLConnection.HTTP_OK) throw IOException("http $code")
            // 서버가 처음부터 다시 주면 처음부터 쓴다.
            var got = if (add) from else 0L
            FileOutputStream(part, add).use { o ->
                val b = ByteArray(256 * 1024)
                val s = c.inputStream
                var shown = got
                on(got, false)
                while (true) {
                    if (!go()) return false
                    val n = s.read(b)
                    if (n < 0) break
                    if (got + n > size) { o.close(); part.delete(); throw IOException("too long") }
                    o.write(b, 0, n); got += n
                    if (got - shown >= STEP || got == size) { shown = got; on(got, false) }
                }
                o.fd.sync()
            }
            if (got < size) throw IOException("cut")
            return true
        } finally { c.disconnect() }
    }

    private fun connect(open: (URL) -> HttpURLConnection, from: Long): HttpURLConnection {
        var u = URL(url)
        val scheme = u.protocol
        repeat(MAX_HOPS) {
            val c = open(u)
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000; c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "LinkBridge")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            val code = c.responseCode
            if (code !in 300..399 || code == 304) return c
            val to = c.getHeaderField("Location"); c.disconnect()
            u = URL(u, to ?: throw IOException("redirect"))
            if (u.protocol != scheme) throw IOException("redirect")
        }
        throw IOException("redirect")
    }

    private fun hash(go: () -> Boolean): String? {
        val d = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(part, "r").use { f ->
            val b = ByteArray(1 shl 20)
            while (true) { if (!go()) return null; val n = f.read(b); if (n < 0) break; d.update(b, 0, n) }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val FROM = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm"
        const val SIZE = 2_481_831_936L
        const val SHA256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
        const val NAME = "gemma-4-E2B-it.litertlm"
        const val SPARE = 1_000_000_000L
        private const val MIN_FREE = 50_000_000L
        private const val STEP = 4_000_000L
        private const val TRIES = 4
        private const val MAX_HOPS = 6
    }
}

/**
 * AI를 켜거나 답하다가 앱까지 함께 꺼지면 다음에는 저절로 켜지 않는다. 시작할 때 표시를 남기고 무사히 끝나면 지운다.
 * [died]=그때([since]) 뒤로 앱이 고장으로 꺼졌는가(사용자가 닫은 것이면 false, 모르면 null: 고장으로 본다).
 */
class PhoneAiGuard(private val file: File, died: (since: Long) -> Boolean?, private val now: () -> Long = System::currentTimeMillis) {
    /** 고장으로 꺼진 뒤라 저절로 켜지 않는다. */
    var stopped = false; private set
    /** 그림 부품(GPU)으로 켜다가 꺼졌다: 다음에는 쓰지 않는다. */
    var cpuOnly = false; private set

    init {
        val w = runCatching { file.readText().trim().split(" ") }.getOrDefault(emptyList())
        cpuOnly = "cpu" in w
        stopped = "stopped" in w
        val at = w.getOrNull(w.indexOf("busy") + 1)?.toLongOrNull()
        if ("busy" in w) {
            stopped = stopped || at == null || died(at) != false
            if (stopped) cpuOnly = true
            save()
        }
    }

    fun enter() = save("busy ${now()}")
    fun leave() = save()
    /** 사용자가 다시 켜 보자고 했다. */
    fun again() { stopped = false; save() }
    fun reset() { stopped = false; cpuOnly = false; save() }

    private fun save(busy: String = "") {
        val t = listOf(if (stopped) "stopped" else "", if (cpuOnly) "cpu" else "", busy).filter { it.isNotEmpty() }.joinToString(" ")
        runCatching { if (t.isEmpty()) file.delete() else { file.parentFile?.mkdirs(); FileOutputStream(file).use { it.write(t.toByteArray()); it.fd.sync() } } }
    }
}
