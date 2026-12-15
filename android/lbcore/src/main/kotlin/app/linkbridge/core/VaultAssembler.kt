package app.linkbridge.core

/**
 * 노트북이 청크로 보낸 큰 파일(`VAULT_DATA`의 idx/count)을 모은다. 한 번에 하나만 모으고, 순서가 어긋나거나 전체 해시·크기가 다르면 버리고
 * [Result.Failed]로 알려 다시 요청하게 한다(이어받기 없음). 오래 멈춘 모음은 [expired]로 찾아 지운다. 순수 JVM이라 시험한다.
 */
class VaultAssembler(private val idleMs: Long = 20_000L) {
    sealed class Result {
        class Done(val data: VaultMessages.Data) : Result()
        object Progress : Result()
        class Failed(val rel: String, val sha: String, val mtimeMs: Long) : Result()
    }

    private class Cur(val rel: String, val sha: String, val size: Long, val mtimeMs: Long, val count: Int) {
        var next = 0
        val buf = java.io.ByteArrayOutputStream()
        var touched = 0L
    }

    private var cur: Cur? = null

    @Synchronized fun accept(p: VaultMessages.Part, nowMs: Long): Result {
        var c = cur
        if (p.idx == 0) {
            c = Cur(p.rel, p.sha, p.size, p.mtimeMs, p.count)
            cur = c
        } else if (c == null || c.rel != p.rel || c.sha != p.sha || c.mtimeMs != p.mtimeMs || c.count != p.count || c.next != p.idx) {
            cur = null
            return Result.Failed(p.rel, p.sha, p.mtimeMs)
        }
        c!!
        if (p.idx != c.next) { cur = null; return Result.Failed(p.rel, p.sha, p.mtimeMs) }
        c.buf.write(p.bytes)
        c.next++
        c.touched = nowMs
        if (c.buf.size() > VaultMessages.MAX_BIG || c.buf.size().toLong() > c.size) { cur = null; return Result.Failed(p.rel, p.sha, p.mtimeMs) }
        if (c.next < c.count) return Result.Progress
        cur = null
        val all = c.buf.toByteArray()
        if (all.size.toLong() != c.size || VaultStore.sha256Hex(all) != c.sha) return Result.Failed(p.rel, p.sha, p.mtimeMs)
        return Result.Done(VaultMessages.Data(c.rel, c.sha, c.size, c.mtimeMs, all))
    }

    /** 오래 멈춘 모음을 지우고 다시 요청해야 할 것을 돌려준다. */
    @Synchronized fun expired(nowMs: Long): VaultMessages.Offer? {
        val c = cur ?: return null
        if (nowMs - c.touched < idleMs) return null
        cur = null
        return VaultMessages.Offer(c.rel, c.sha, c.size, c.mtimeMs)
    }

    @Synchronized fun active(): Boolean = cur != null
}
