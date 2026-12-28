package app.linkbridge.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 말로 조작 대량 시험: 명령 20,000개 + 명령이 아닌 말 3,000개(시험 자료 voice_mass_tune.jsonl·voice_mass_held.jsonl).
 * 맞음 / 못 알아들음(아무 일 없음) / 엉뚱한 일(다른 일을 함)을 op마다 따로 센다.
 * 한 줄: say=말, want=[어느 쪽이어도 맞는 단계 목록들], op, tpl=문장 틀, heavy=되돌리기 어려운 일, front=맨 앞 창(없으면 모름).
 * s 는 받아 줄 값 목록, n 이 "*" 면 양은 따지지 않는다. -Dlb.mass.out=폴더 를 주면 틀린 줄을 모두 적는다.
 */
class VoiceMassTest {
    private class Row(val say: String, val op: String, val tpl: String, val front: String?, val want: JSONArray)
    private class Fail(val row: Row, val got: String, val wrong: Boolean, val heavy: Boolean)
    private class Tally { var ok = 0; var none = 0; var wrong = 0; val all get() = ok + none + wrong }
    private class Report(val ops: Map<String, Tally>, val fails: List<Fail>) {
        val cmd = Tally().also { t -> ops.filterKeys { it != TALK }.values.forEach { t.ok += it.ok; t.none += it.none; t.wrong += it.wrong } }
        val talkHeavy = fails.filter { it.row.op == TALK && it.heavy }
    }

    private fun load(name: String): List<Row> =
        (javaClass.getResourceAsStream("/voice_mass_$name.jsonl") ?: error("시험 자료 없음: voice_mass_$name.jsonl")).bufferedReader(Charsets.UTF_8).useLines { ls ->
            ls.filter { it.isNotBlank() }.map { l -> JSONObject(l).let { Row(it.getString("say"), it.getString("op"), it.getString("tpl"), it.optString("front").ifEmpty { null }, it.getJSONArray("want")) } }.toList()
        }

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() || it == '\n' || it == '/' || it == '.' || it == ':' }

    /** 똑같은 단계가 이어지면 하나로 묶어 횟수를 더한다(뒤로·뒤로 = 뒤로 2번). */
    private fun folded(steps: List<VoiceStep>): List<Triple<String, String?, Int?>> {
        val out = ArrayList<Triple<String, String?, Int?>>()
        for (x in steps) {
            val op = x.op.wire; val s = x.s?.let(::norm); val last = out.lastOrNull()
            if (op in REPEATS && last != null && last.first == op && last.second == s) out[out.size - 1] = Triple(op, s, (last.third ?: 1) + (x.n ?: 1)) else out += Triple(op, s, x.n)
        }
        return out
    }

    private fun fits(want: JSONArray, got: List<Triple<String, String?, Int?>>): Boolean {
        if (want.length() != got.size) return false
        for (i in got.indices) {
            val w = want.getJSONObject(i); val (op, s, n) = got[i]
            if (w.getString("op") != op) return false
            val names = w.optJSONArray("s")
            if (names == null) { if (s != null) return false } else if ((0 until names.length()).none { norm(names.getString(it)) == s }) return false
            when (val wn = w.opt("n")) { "*" -> Unit; null -> if (n != null && n != 1 && !(op == "scroll" && s in setOf("top", "bottom"))) return false; else -> if ((wn as Number).toInt() != (n ?: 1)) return false }
        }
        return true
    }

    /** 바람 목록 가운데 하나와 똑같으면 맞음. 아닌 말은 아무 일도 없으면(모름·무시·못함) 맞음. */
    private fun right(r: Row, res: VoiceResult): Boolean {
        val lists = (0 until r.want.length()).map { r.want.getJSONArray(it) }
        fun one(op: String) = lists.any { it.length() == 1 && it.getJSONObject(0).getString("op") == op }
        return when (res) {
            is VoiceResult.Do -> folded(res.steps).let { g -> lists.any { it.length() > 0 && fits(it, g) } }
            is VoiceResult.Cancel -> one("CANCEL")
            is VoiceResult.StopListening -> one("STOP")
            is VoiceResult.Unknown -> r.op == TALK || res.say != null && one("CANNOT")
            is VoiceResult.Ignore -> r.op == TALK
        }
    }

    private fun show(r: VoiceResult): String = when (r) {
        is VoiceResult.Do -> r.steps.joinToString(" + ") { s -> s.op.wire + (s.s?.let { ":" + it.replace("\n", "/") } ?: "") + (s.n?.let { "#$it" } ?: "") }
        is VoiceResult.Unknown -> if (r.say != null) "못함" else "모름"
        is VoiceResult.Ignore -> "무시"
        is VoiceResult.Cancel -> "취소"
        is VoiceResult.StopListening -> "그만듣기"
    }

    private fun run(name: String): Report {
        val ops = sortedMapOf<String, Tally>(); val fails = ArrayList<Fail>()
        val rows = load(name)
        val got = rows.parallelStream().map { VoiceIntent.parse(it.say, if (it.front != null) VoiceContext(front = it.front) else VoiceContext()) }.toList()
        rows.forEachIndexed { i, r ->
            val res = got[i]; val t = ops.getOrPut(r.op) { Tally() }
            if (right(r, res)) t.ok++ else {
                val wrong = res !is VoiceResult.Unknown && res !is VoiceResult.Ignore
                if (wrong) t.wrong++ else t.none++
                fails += Fail(r, show(res), wrong, res is VoiceResult.Do && res.steps.any { VoiceIntent.heavy(it) || it.op.wire in HEAVY })
            }
        }
        return Report(ops, fails).also { print(name, it) }
    }

    private fun pct(a: Int, b: Int) = if (b == 0) "-" else String.format(java.util.Locale.ROOT, "%.2f%%", 100.0 * a / b)

    private fun print(name: String, r: Report) {
        val o = StringBuilder()
        val c = r.cmd; val t = r.ops[TALK] ?: Tally()
        o.appendLine("== $name: 명령 ${c.ok}/${c.all} 맞음 ${pct(c.ok, c.all)}, 못 알아들음 ${c.none} ${pct(c.none, c.all)}, 엉뚱한 일 ${c.wrong} ${pct(c.wrong, c.all)}")
        o.appendLine("   아닌 말 ${t.ok}/${t.all} 조용함 ${pct(t.ok, t.all)}, 실행됨 ${t.wrong}, 그중 되돌리기 어려운 일 ${r.talkHeavy.size}")
        r.ops.forEach { (k, v) -> o.appendLine("   %-15s %5d  맞음 %8s  못 알아들음 %4d  엉뚱 %4d".format(k, v.all, pct(v.ok, v.all), v.none, v.wrong)) }
        // 따로 떼어 둔 말의 틀린 틀은 적지 않는다(보고 고치면 시험이 아니게 된다). 굳이 보려면 -Dlb.mass.show=true
        if (name != "held" || java.lang.Boolean.getBoolean("lb.mass.show")) r.fails.groupBy { it.row.tpl }.entries.sortedByDescending { it.value.size }.take(25).forEach { (k, v) -> o.appendLine("   ${v.size}  $k  \"${v[0].row.say}\" -> ${v[0].got}") }
        println(o)
        System.getProperty("lb.mass.out")?.let { dir ->
            File(dir, "fails_$name.tsv").writeText(r.fails.joinToString("\n") { f -> listOf(if (f.wrong) "엉뚱" else "모름", if (f.heavy) "무거움" else "", f.row.tpl, f.row.say, f.got, f.row.want.optJSONArray(0)?.toString() ?: "").joinToString("\t") })
            File(dir, "report_$name.txt").writeText(o.toString())
        }
    }

    private fun check(name: String, floor: Double, wrong: Double) {
        val r = run(name); val c = r.cmd
        assertTrue(r.talkHeavy.isEmpty(), "명령이 아닌 말에 되돌리기 어려운 일을 함:\n" + r.talkHeavy.joinToString("\n") { "${it.row.say} -> ${it.got}" })
        assertTrue(c.ok >= floor * c.all, "$name 맞음 ${pct(c.ok, c.all)}, 바닥 ${floor * 100}%")
        assertTrue(c.wrong <= wrong * c.all, "$name 엉뚱한 일 ${pct(c.wrong, c.all)}, 천장 ${wrong * 100}%")
        assertTrue((r.ops[TALK]?.wrong ?: 0) == 0, "$name 명령이 아닌 말에 일을 함")
    }

    @Test fun tune() = check("tune", FLOOR_TUNE, WRONG_TUNE)
    @Test fun heldOut() = check("held", FLOOR_HELD, WRONG_HELD)

    companion object {
        private const val TALK = "talk"
        /** 바닥 점수. 해석기가 좋아지면 올린다. 떨어뜨리지 않는다. */
        private const val FLOOR_TUNE = 0.990
        private const val FLOOR_HELD = 0.983
        /** 엉뚱한 일의 천장. */
        private const val WRONG_TUNE = 0.004
        private const val WRONG_HELD = 0.007
        private val REPEATS = setOf("tab_close", "tab_next", "tab_prev", "tab_new", "tab_reopen", "back", "forward", "key", "media", "scroll", "zoom", "edit")
        private val HEAVY = setOf("shutdown", "restart", "sleep", "win_close", "tab_close_all", "win_close_all")
    }
}
