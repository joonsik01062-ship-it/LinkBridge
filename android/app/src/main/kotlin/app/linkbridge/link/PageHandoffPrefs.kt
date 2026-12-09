package app.linkbridge.link

import android.content.Context
import app.linkbridge.core.link.HandoffOutcome

/**
 * 웹 페이지 넘기기 설정과 지난 기록. 비밀이 아니라 평문 SharedPreferences에 둔다(암호화 저장소를 열지 않고도 공유 창이 읽는다).
 * 기록에는 **주소 전체가 아니라 호스트(사이트 이름)만** 남긴다: 경로·질의에 개인 정보가 들어 있을 수 있다.
 */
object PageHandoffPrefs {
    private const val FILE = "lb_page_handoff"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HISTORY = "history"
    const val HISTORY_MAX = 5

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 기본값 켜짐(10차 결정). 끄면 공유 메뉴·전송 탭에서 보내지 않는다. */
    fun enabled(c: Context): Boolean = sp(c).getBoolean(KEY_ENABLED, true)
    fun setEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean(KEY_ENABLED, on).apply()

    /** [id]: 보낸 요청의 handoff_id(늦은 ACK가 같은 줄을 찾는 열쇠). 옛 기록에는 없다. */
    class Entry(val atMs: Long, val outcome: HandoffOutcome, val host: String, val id: String? = null)

    /** 최근 순(가장 새로운 것이 앞). 못 읽는 줄은 건너뛴다. */
    fun history(c: Context): List<Entry> = parse(sp(c).getString(KEY_HISTORY, "") ?: "")

    @Synchronized
    fun addHistory(c: Context, atMs: Long, outcome: HandoffOutcome, host: String, id: String? = null) {
        val next = listOf(Entry(atMs, outcome, host, id)) + history(c)
        sp(c).edit().putString(KEY_HISTORY, encode(next.take(HISTORY_MAX))).apply()
    }

    /**
     * "확인 대기"나 "확인 못 함"으로 남은 기록을 최종 결과로 바꾼다(두 번째 ACK·늦은 ACK). [id]가 같은 줄을 고치고, id가 없는 옛 줄은 같은 사이트의
     * 가장 최근 줄을 고친다. 없으면 아무것도 안 한다.
     */
    @Synchronized
    fun resolvePending(c: Context, host: String, outcome: HandoffOutcome, id: String? = null) {
        val next = resolveIn(history(c), host, id, outcome) ?: return
        sp(c).edit().putString(KEY_HISTORY, encode(next)).apply()
    }

    /** 바꿀 줄이 없으면 null. */
    internal fun resolveIn(list: List<Entry>, host: String, id: String?, outcome: HandoffOutcome): List<Entry>? {
        fun open(e: Entry) = e.outcome == HandoffOutcome.CONFIRM_PENDING || e.outcome == HandoffOutcome.SENT_NO_ACK
        var i = if (id != null) list.indexOfFirst { it.id == id && open(it) } else -1
        if (i < 0) i = list.indexOfFirst { it.id == null && open(it) && it.host == host }
        if (i < 0) return null
        return list.toMutableList().also { it[i] = Entry(it[i].atMs, outcome, it[i].host, it[i].id) }
    }

    fun clearHistory(c: Context) = sp(c).edit().remove(KEY_HISTORY).apply()

    internal fun encode(list: List<Entry>): String =
        list.joinToString("\n") {
            val base = "${it.atMs}|${it.outcome.name}|${it.host.replace('|', '_').replace('\n', ' ')}"
            if (it.id == null) base else base + "|" + it.id.replace('|', '_').replace('\n', ' ')
        }

    internal fun parse(s: String): List<Entry> = s.lineSequence().mapNotNull { line ->
        val p = line.split('|', limit = 4)
        if (p.size < 3) return@mapNotNull null
        val t = p[0].toLongOrNull() ?: return@mapNotNull null
        val o = runCatching { HandoffOutcome.valueOf(p[1]) }.getOrNull() ?: return@mapNotNull null
        Entry(t, o, p[2], p.getOrNull(3)?.takeIf { it.isNotEmpty() })
    }.toList()
}
