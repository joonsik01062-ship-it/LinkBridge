package app.linkbridge.core

import java.util.concurrent.atomic.AtomicLong

/**
 * 노트북 지킴이·상태(제작팀 B, 규격 2.20, 0x0A01~0x0A53)의 만들기·읽기와 쉬운 말 변환. 화면·네트워크 없이 시험한다.
 * 모두 같은 Wi-Fi 직접 연결에서만 오간다. 모르는 필드는 무시하고, 모양이 틀리면 null을 돌려준다.
 */
object ToolsBMessages {
    const val F_GUARD = "guard"
    const val F_WATCH = "watch"
    const val F_PERF = "perf"
    const val F_POWER = "power"
    const val F_FOCUS = "focus"
    const val F_APPROVE = "approve"
    const val F_SCHED = "sched"

    private val counter = AtomicLong(System.currentTimeMillis() % 1_000_000)
    private fun n(v: Number) = Json.Num(v.toString())
    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))
    private fun s(v: String) = Json.Str(v)

    /** 요청 번호(영문·숫자, 64자 이하). */
    fun newReq(): String = "t${counter.incrementAndGet()}"

    // ───────── 만들기 ─────────

    fun guardArm(req: String, mouse: Boolean, power: Boolean, lock: Boolean, sens: Int): ByteArray = obj(
        "req" to s(req), "cmd" to s("arm"), "mouse" to Json.Bool(mouse), "power" to Json.Bool(power), "lock" to Json.Bool(lock), "sens" to n(sens.coerceIn(1, 3)),
    ).toBytes()

    /** [cmd]: disarm·cancel·status. */
    fun guardCmd(req: String, cmd: String): ByteArray = obj("req" to s(req), "cmd" to s(cmd)).toBytes()

    fun watchList(req: String) = watch(req, "list")
    fun watchStatus(req: String) = watch(req, "status")
    fun watchAddDownloads(req: String) = watch(req, "add_downloads")
    fun watchAddProc(req: String, name: String) = watch(req, "add_proc", "name" to s(name.take(60)))
    fun watchRemove(req: String, id: Int) = watch(req, "remove", "id" to n(id))
    private fun watch(req: String, cmd: String, vararg extra: Pair<String, Json>): ByteArray =
        obj("req" to s(req), "cmd" to s(cmd), *extra).toBytes()

    fun perfList(req: String): ByteArray = obj("req" to s(req), "cmd" to s("list")).toBytes()

    /** [force]가 거짓이면 창에 "닫기"를 요청하고, 참이면 강제로 끝낸다. */
    fun perfKill(req: String, name: String, force: Boolean): ByteArray =
        obj("req" to s(req), "cmd" to s("kill"), "name" to s(name.take(60)), "force" to Json.Bool(force)).toBytes()

    fun powerGet(req: String): ByteArray = obj("req" to s(req), "cmd" to s("get")).toBytes()
    fun powerUnsub(req: String): ByteArray = obj("req" to s(req), "cmd" to s("unsub")).toBytes()
    fun powerSub(req: String, push: Boolean, rescue: Boolean): ByteArray =
        obj("req" to s(req), "cmd" to s("sub"), "push" to Json.Bool(push), "rescue" to Json.Bool(rescue)).toBytes()

    fun focusState(active: Boolean, elapsedS: Long): ByteArray =
        obj("active" to Json.Bool(active), "elapsed_s" to n(elapsedS.coerceAtLeast(0))).toBytes()

    fun approvalDecision(id: String, approve: Boolean): ByteArray =
        obj("id" to s(id), "decision" to s(if (approve) "approve" else "deny")).toBytes()

    // ───────── 읽기 ─────────

    private fun int(o: Json.Obj, k: String): Int? = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toInt()
    private fun long(o: Json.Obj, k: String): Long? = (o[k] as? Json.Num)?.text?.toDoubleOrNull()?.toLong()
    private fun str(o: Json.Obj, k: String): String? = (o[k] as? Json.Str)?.v
    private fun boolOrNull(o: Json.Obj, k: String): Boolean? = (o[k] as? Json.Bool)?.v
    private fun bool(o: Json.Obj, k: String): Boolean = boolOrNull(o, k) ?: false
    private fun parse(body: ByteArray): Json.Obj? = runCatching { Json.parseObject(body) }.getOrNull()

    data class GuardAlarm(val kind: String, val locked: Boolean, val lockInMs: Long?)
    data class GuardState(
        val req: String?, val ok: Boolean, val error: String?, val armed: Boolean, val mouse: Boolean, val power: Boolean,
        val lock: Boolean, val sens: Int, val powerWatch: Boolean, val alarms: Int, val alarm: GuardAlarm?,
    )

    fun parseGuard(body: ByteArray): GuardState? {
        val o = parse(body) ?: return null
        val ok = boolOrNull(o, "ok") ?: return null
        if (!ok) return GuardState(str(o, "req"), false, str(o, "error") ?: "unknown", false, false, false, false, 2, false, 0, null)
        val a = (o["alarm"] as? Json.Obj)?.let { GuardAlarm(str(it, "kind") ?: "mouse", bool(it, "locked"), long(it, "lock_in_ms")) }
        return GuardState(
            str(o, "req"), true, null, boolOrNull(o, "armed") ?: return null, bool(o, "mouse"), bool(o, "power"), bool(o, "lock"),
            int(o, "sens") ?: 2, bool(o, "power_watch"), int(o, "alarms") ?: 0, a,
        )
    }

    data class WatchItem(val id: Int, val kind: String, val name: String, val secs: Long)
    data class WatchProc(val name: String, val count: Int, val memMb: Long)
    data class WatchEvent(val id: Int, val kind: String, val name: String, val secs: Long, val size: Long)
    data class WatchState(
        val req: String?, val ok: Boolean, val error: String?, val watches: List<WatchItem>, val procs: List<WatchProc>?, val event: WatchEvent?,
    )

    fun parseWatch(body: ByteArray): WatchState? {
        val o = parse(body) ?: return null
        val ok = boolOrNull(o, "ok") ?: return null
        if (!ok) return WatchState(str(o, "req"), false, str(o, "error") ?: "unknown", emptyList(), null, null)
        val items = (o["watches"] as? Json.Arr)?.items?.mapNotNull { w ->
            (w as? Json.Obj)?.let { x -> WatchItem(int(x, "id") ?: return@mapNotNull null, str(x, "kind") ?: "", str(x, "name") ?: "", long(x, "secs") ?: 0) }
        } ?: emptyList()
        val procs = (o["procs"] as? Json.Arr)?.items?.mapNotNull { p ->
            (p as? Json.Obj)?.let { x -> WatchProc(str(x, "name") ?: return@mapNotNull null, int(x, "count") ?: 1, long(x, "mem_mb") ?: 0) }
        }
        val ev = (o["event"] as? Json.Obj)?.let { x ->
            WatchEvent(int(x, "id") ?: 0, str(x, "kind") ?: return null, str(x, "name") ?: "", long(x, "secs") ?: 0, long(x, "size") ?: -1)
        }
        return WatchState(str(o, "req"), true, null, items, procs, ev)
    }

    data class PerfProc(val name: String, val count: Int, val cpu: Int, val memMb: Long, val protected: Boolean)
    data class PerfState(
        val req: String?, val ok: Boolean, val error: String?, val cmd: String, val load: Int, val memTotalMb: Long, val procs: List<PerfProc>,
        val canKill: Boolean, val name: String?, val mode: String?, val requested: Int, val noWindow: Int, val failed: Int,
    )

    fun parsePerf(body: ByteArray): PerfState? {
        val o = parse(body) ?: return null
        val ok = boolOrNull(o, "ok") ?: return null
        val cmd = str(o, "cmd") ?: "list"
        if (!ok) return PerfState(str(o, "req"), false, str(o, "error") ?: "unknown", cmd, 0, 0, emptyList(), false, null, null, 0, 0, 0)
        val procs = (o["procs"] as? Json.Arr)?.items?.mapNotNull { p ->
            (p as? Json.Obj)?.let { x ->
                PerfProc(str(x, "name") ?: return@mapNotNull null, int(x, "count") ?: 1, int(x, "cpu") ?: 0, long(x, "mem_mb") ?: 0, bool(x, "protected"))
            }
        } ?: emptyList()
        return PerfState(
            str(o, "req"), true, null, cmd, int(o, "load") ?: 0, long(o, "mem_total_mb") ?: 0, procs, bool(o, "can_kill"),
            str(o, "name"), str(o, "mode"), int(o, "requested") ?: 0, int(o, "no_window") ?: 0, int(o, "failed") ?: 0,
        )
    }

    data class PowerState(
        val req: String?, val ok: Boolean, val error: String?, val percent: Int?, val ac: Boolean?, val charging: Boolean,
        val battery: Boolean, val rescueAllowed: Boolean, val rescue: Boolean,
    )

    fun parsePower(body: ByteArray): PowerState? {
        val o = parse(body) ?: return null
        val ok = boolOrNull(o, "ok") ?: return null
        if (!ok) return PowerState(str(o, "req"), false, str(o, "error") ?: "unknown", null, null, false, false, false, false)
        return PowerState(
            str(o, "req"), true, null, int(o, "percent")?.coerceIn(0, 100), boolOrNull(o, "ac"), bool(o, "charging"),
            bool(o, "battery"), bool(o, "rescue_allowed"), bool(o, "rescue"),
        )
    }

    /** 배터리 구조대로 받은 내용. 폰에만 저장하고 중계로 보내지 않는다. */
    data class Rescue(val id: String, val atMs: Long, val percent: Int?, val clipboard: String?, val tabs: List<Pair<String, String>>, val windows: List<String>)

    fun parseRescue(body: ByteArray): Rescue? {
        val o = parse(body) ?: return null
        val id = str(o, "id")?.takeIf { it.length in 1..40 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } } ?: return null
        val tabs = (o["tabs"] as? Json.Arr)?.items?.mapNotNull { t ->
            (t as? Json.Obj)?.let { x -> (str(x, "title") ?: "") to (str(x, "url") ?: "") }
        } ?: emptyList()
        val wins = (o["windows"] as? Json.Arr)?.items?.mapNotNull { (it as? Json.Str)?.v } ?: emptyList()
        return Rescue(id, long(o, "at_ms") ?: 0, int(o, "percent"), str(o, "clipboard"), tabs.take(30), wins.take(20))
    }

    /** 노트북이 보낸 집중 모드 신호: `ack`(성공·거절 이유) 또는 `end`(노트북에서 끝냄). */
    data class FocusCtl(val cmd: String, val ok: Boolean, val error: String?)

    fun parseFocusCtl(body: ByteArray): FocusCtl? {
        val o = parse(body) ?: return null
        val cmd = str(o, "cmd") ?: return null
        return FocusCtl(cmd, boolOrNull(o, "ok") ?: true, str(o, "error"))
    }

    /** 노트북이 보낸 승인 요청. [expiresS]는 최대 30초로 줄여 받는다. */
    data class ApprovalReq(
        val id: String, val kind: String, val title: String, val detail: String, val expiresS: Int,
        /** 어떤 위험 동작인지(`kill`·`vault_restore`·`uni_start`·`quick_receive`·`guard_off`·`test`; 모르면 빈 값). */
        val action: String = "",
    )

    fun parseApprovalRequest(body: ByteArray): ApprovalReq? {
        val o = parse(body) ?: return null
        val id = str(o, "id")?.takeIf { it.length in 1..40 } ?: return null
        val title = (str(o, "title") ?: return null).take(60)
        val exp = (int(o, "expires_s") ?: 30).coerceIn(1, APPROVAL_SECS)
        return ApprovalReq(id, str(o, "kind") ?: "linkbridge", title, (str(o, "detail") ?: "").take(200), exp, (str(o, "action") ?: "").take(30))
    }

    const val APPROVAL_SECS = 30

    /** 승인 요청 취소(노트북이 거둠·만료): (요청 번호, 이유). */
    fun parseApprovalCancel(body: ByteArray): Pair<String, String>? {
        val o = parse(body) ?: return null
        return (str(o, "id") ?: return null) to (str(o, "reason") ?: "cancelled")
    }

    // ───────── 쉬운 말 ─────────

    /** 노트북이 돌려준 오류 코드를 사용자 말로. */
    fun errorText(code: String?): String = when (code) {
        "disabled" -> "노트북에서 이 기능의 허용 스위치가 꺼져 있어요. 노트북 앱 [도구 허용] 화면의 '폰 도구 허용'에서 켜 주세요."
        "unsupported" -> "이 노트북은 이 기능을 지원하지 않아요(Windows 노트북만 돼요)."
        "rate_limited" -> "요청이 너무 잦아요. 잠시 뒤 다시 해 주세요."
        "invalid" -> "요청이 올바르지 않아요."
        "not_running" -> "그 프로그램은 이미 꺼져 있어요."
        "protected" -> "시스템 핵심 프로그램이라 건드릴 수 없어요."
        "already" -> "이미 지정돼 있어요."
        "too_many" -> "한 번에 5개까지만 지정할 수 있어요."
        "no_folder" -> "노트북에서 다운로드 폴더를 찾지 못했어요."
        "list_first" -> "목록을 먼저 새로 불러와 주세요."
        "kill_disabled" -> "노트북에서 '프로그램 닫기·종료 허용'이 꺼져 있어요."
        else -> approvalText(code) ?: "노트북이 요청을 처리하지 못했어요($code)."
    }

    /** 지문 승인 때문에 실행되지 않은 이유(노트북이 돌려준 코드). 해당 코드가 아니면 null. */
    fun approvalText(code: String?): String? = when (code) {
        "denied" -> "폰에서 거절해서 실행하지 않았어요."
        "approval_expired" -> "30초 안에 지문 승인이 오지 않아 실행하지 않았어요."
        "approval_cancelled" -> "노트북에서 승인 요청을 취소해 실행하지 않았어요."
        "approval_no_phone" -> "승인을 받을 폰이 연결돼 있지 않아 실행하지 않았어요."
        "approval_off" -> "노트북의 '지문으로 승인' 허용이 꺼져 있어 실행하지 않았어요. 노트북 앱에서 켜 주세요."
        "approval_busy" -> "다른 지문 승인을 기다리는 중이라 실행하지 않았어요. 잠시 뒤 다시 해 주세요."
        else -> null
    }

    /** 지킴이 경보 종류의 쉬운 말. */
    fun alarmText(kind: String): String = if (kind == "power") "노트북의 충전선이 빠졌어요!" else "노트북의 마우스가 움직였어요!"
}

/** 프로그램 이름의 쉬운 설명(느린 노트북 진단용). 모르면 null. */
object ProcExplain {
    private val table = mapOf(
        "chrome.exe" to "Chrome 브라우저예요. 탭이 많을수록 메모리를 많이 써요. 안 보는 탭을 닫아 보세요.",
        "msedge.exe" to "Edge 브라우저예요. 탭이 많을수록 메모리를 많이 써요. 안 보는 탭을 닫아 보세요.",
        "firefox.exe" to "Firefox 브라우저예요. 탭이 많을수록 메모리를 많이 써요.",
        "whale.exe" to "웨일 브라우저예요. 탭이 많을수록 메모리를 많이 써요.",
        "code.exe" to "VS Code 편집기예요. 확장 프로그램이 많으면 느려질 수 있어요.",
        "teams.exe" to "Teams 메신저예요. 켜 둔 채로 두면 메모리를 꽤 써요.",
        "slack.exe" to "Slack 메신저예요.",
        "discord.exe" to "Discord 메신저예요.",
        "kakaotalk.exe" to "카카오톡이에요.",
        "spotify.exe" to "Spotify 음악 앱이에요.",
        "onedrive.exe" to "OneDrive 동기화 프로그램이에요. 파일을 올리는 중이면 잠시 많이 써요.",
        "zoom.exe" to "Zoom 화상 회의 프로그램이에요.",
        "excel.exe" to "Excel이에요. 큰 표를 열면 느려져요.",
        "winword.exe" to "Word예요.",
        "powerpnt.exe" to "PowerPoint예요.",
        "photoshop.exe" to "Photoshop이에요. 큰 그림을 열면 메모리를 많이 써요.",
        "node.exe" to "Node.js로 돌아가는 프로그램(개발 서버 등)이에요.",
        "python.exe" to "Python으로 돌아가는 프로그램이에요.",
        "java.exe" to "Java로 돌아가는 프로그램이에요.",
        "cargo.exe" to "Rust 빌드 중일 수 있어요.",
        "rustc.exe" to "Rust 컴파일러예요. 빌드 중에는 CPU를 많이 써요.",
        "steam.exe" to "Steam 게임 앱이에요.",
    )

    fun explain(name: String): String? = table[name.lowercase()]

    /** 목록 맨 위 프로그램과 전체 부하로 한마디 조언. */
    fun advice(load: Int, top: ToolsBMessages.PerfProc?): String = when {
        top == null -> "많이 쓰는 프로그램을 찾지 못했어요."
        load >= 80 -> "컴퓨터가 많이 바빠요. 맨 위의 ${top.name}이(가) 가장 큰 원인일 수 있어요. 저장을 마친 뒤 닫아 보세요."
        top.memMb >= 2048 -> "${top.name}이(가) 메모리를 ${top.memMb / 1024}GB 넘게 쓰고 있어요."
        else -> "지금은 크게 느릴 이유가 보이지 않아요. 그래도 느리면 저장 공간이 부족하거나 오래 켜 둔 상태일 수 있어요. 재시작도 해 보세요."
    }
}

/** 뒤집기 집중 모드(⑥): 폰이 엎어진 채 [holdMs] 이상 유지되면 시작, 다시 들면 끝. 가속도계 z축(화면 쪽이 +)을 먹인다. */
class FlipDetector(
    private val holdMs: Long = 3000,
    private val downBelow: Float = -7.5f,
    private val upAbove: Float = -5.5f,
    private val releaseMs: Long = 500,
) {
    enum class Event { STARTED, ENDED }

    private var downSince: Long = -1
    private var upSince: Long = -1
    var active = false
        private set

    /** 한 번 읽은 값. 시작·끝이 되는 순간에만 이벤트를 돌려준다. */
    fun onSample(z: Float, tMs: Long): Event? {
        if (!active) {
            if (z < downBelow) {
                if (downSince < 0) downSince = tMs
                if (tMs - downSince >= holdMs) {
                    active = true
                    upSince = -1
                    return Event.STARTED
                }
            } else {
                downSince = -1
            }
            return null
        }
        if (z > upAbove) {
            if (upSince < 0) upSince = tMs
            if (tMs - upSince >= releaseMs) {
                active = false
                downSince = -1
                upSince = -1
                return Event.ENDED
            }
        } else {
            upSince = -1
        }
        return null
    }

    /** 연결 끊김 등으로 강제로 풀 때. */
    fun reset() {
        active = false
        downSince = -1
        upSince = -1
    }
}
