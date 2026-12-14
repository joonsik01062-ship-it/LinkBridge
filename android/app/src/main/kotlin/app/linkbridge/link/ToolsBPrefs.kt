package app.linkbridge.link

import android.content.Context
import app.linkbridge.core.Json
import app.linkbridge.core.PowerRules
import app.linkbridge.core.ToolsBMessages
import java.io.File
import java.time.LocalDate

/**
 * 노트북 지킴이·상태(제작팀 B)의 폰 쪽 로컬 저장. 비밀은 없다. 배터리 구조대로 받은 클립보드·주소는 **이 폰의 앱 전용 폴더에만** 두고
 * 인터넷 중계로 보내지 않는다(최근 [MAX_RESCUE]개만 유지).
 */
object ToolsBPrefs {
    private const val FILE = "tools_b"
    const val MAX_RESCUE = 10

    private fun sp(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // ── 지킴이 기본값 ──
    data class GuardOpts(val mouse: Boolean, val power: Boolean, val lock: Boolean, val sens: Int)

    fun guardOpts(c: Context): GuardOpts = sp(c).let { GuardOpts(it.getBoolean("g_mouse", true), it.getBoolean("g_power", true), it.getBoolean("g_lock", true), it.getInt("g_sens", 2).coerceIn(1, 3)) }
    fun setGuardOpts(c: Context, o: GuardOpts) = sp(c).edit().putBoolean("g_mouse", o.mouse).putBoolean("g_power", o.power).putBoolean("g_lock", o.lock).putInt("g_sens", o.sens.coerceIn(1, 3)).apply()

    // ── 조건 예약 ──
    fun rules(c: Context): List<PowerRules.Rule> = runCatching {
        val a = Json.parse((sp(c).getString("rules", "[]") ?: "[]").toByteArray()) as Json.Arr
        a.items.mapNotNull { x ->
            val o = x as? Json.Obj ?: return@mapNotNull null
            val kind = (o["kind"] as? Json.Str)?.v?.let { k -> PowerRules.Kind.entries.firstOrNull { it.name == k } } ?: return@mapNotNull null
            val r = PowerRules.Rule(
                (o["id"] as? Json.Str)?.v ?: return@mapNotNull null, kind,
                (o["value"] as? Json.Num)?.text?.toIntOrNull() ?: 0, (o["enabled"] as? Json.Bool)?.v ?: true,
            )
            r.takeIf { PowerRules.valid(it) }
        }.take(PowerRules.MAX_RULES)
    }.getOrDefault(emptyList())

    fun setRules(c: Context, rules: List<PowerRules.Rule>) {
        val arr = Json.Arr(rules.take(PowerRules.MAX_RULES).map {
            Json.Obj(linkedMapOf("id" to Json.Str(it.id), "kind" to Json.Str(it.kind.name), "value" to Json.Num(it.value.toString()), "enabled" to Json.Bool(it.enabled)))
        })
        sp(c).edit().putString("rules", arr.toString()).apply()
    }

    // ── 구조대·집중 ──
    fun rescueOn(c: Context) = sp(c).getBoolean("rescue_on", false)
    fun setRescueOn(c: Context, on: Boolean) = sp(c).edit().putBoolean("rescue_on", on).apply()
    fun flipArmed(c: Context) = sp(c).getBoolean("flip_armed", false)
    fun setFlipArmed(c: Context, on: Boolean) = sp(c).edit().putBoolean("flip_armed", on).apply()

    /** 오늘 집중한 시간(초). 날짜가 바뀌면 0부터. */
    fun focusToday(c: Context): Long = sp(c).let { if (it.getString("focus_day", "") == LocalDate.now().toString()) it.getLong("focus_secs", 0) else 0 }
    fun addFocus(c: Context, secs: Long): Long {
        val total = focusToday(c) + secs.coerceAtLeast(0)
        sp(c).edit().putString("focus_day", LocalDate.now().toString()).putLong("focus_secs", total).apply()
        return total
    }

    // ── 구조대 저장본 ──
    private fun dir(c: Context) = File(c.filesDir, "tools_b_rescue").also { it.mkdirs() }

    /** 받은 구조대 본문을 저장한다. 형식이 올바른 것만(번호는 안전한 글자뿐). 오래된 것은 지운다. */
    fun saveRescue(c: Context, body: ByteArray): ToolsBMessages.Rescue? {
        val r = ToolsBMessages.parseRescue(body) ?: return null
        val d = dir(c)
        runCatching {
            File(d, "${r.id}.json").writeBytes(body)
            d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(MAX_RESCUE)?.forEach { it.delete() }
        }
        return r
    }

    fun rescueList(c: Context): List<ToolsBMessages.Rescue> =
        dir(c).listFiles()?.sortedByDescending { it.lastModified() }?.mapNotNull { f -> runCatching { ToolsBMessages.parseRescue(f.readBytes()) }.getOrNull() } ?: emptyList()

    fun deleteRescue(c: Context, id: String) {
        if (id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) File(dir(c), "$id.json").delete()
    }
}
