package app.linkbridge.core

import app.linkbridge.core.link.LinkFrames
import app.linkbridge.core.relay.RelayRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolsBTest {
    private fun j(s: String) = s.toByteArray(Charsets.UTF_8)
    private fun obj(b: ByteArray) = Json.parseObject(b)

    @Test
    fun msgTypesAreInBandAndLanOnly() {
        val all = listOf(
            MsgType.GUARD_CMD to 0x0A01, MsgType.GUARD_STATE to 0x0A02, MsgType.WATCH_CMD to 0x0A11, MsgType.WATCH_STATE to 0x0A12,
            MsgType.PERF_CMD to 0x0A21, MsgType.PERF_STATE to 0x0A22, MsgType.POWER_CMD to 0x0A31, MsgType.POWER_STATE to 0x0A32,
            MsgType.RESCUE_DATA to 0x0A33, MsgType.FOCUS_STATE to 0x0A41, MsgType.FOCUS_CTL to 0x0A42,
            MsgType.APPROVAL_REQUEST to 0x0A51, MsgType.APPROVAL_DECISION to 0x0A52, MsgType.APPROVAL_CANCEL to 0x0A53,
        )
        for ((t, v) in all) {
            assertEquals(v, t.value)
            assertEquals(t, MsgType.fromValue(v))
            assertFalse(RelayRoutes.allowed(t), "$t 는 중계 금지")
            assertTrue(t in LinkFrames.TOOLS_B_OUT || t in LinkFrames.TOOLS_B_IN)
            assertTrue(t in LinkFrames.OUT || t in LinkFrames.IN)
        }
        // 폰이 보내는 것은 OUT, 받는 것은 IN.
        assertTrue(MsgType.GUARD_CMD in LinkFrames.OUT && MsgType.GUARD_STATE in LinkFrames.IN)
        assertTrue(MsgType.APPROVAL_DECISION in LinkFrames.OUT && MsgType.APPROVAL_REQUEST in LinkFrames.IN)
    }

    @Test
    fun buildersMakeExpectedJson() {
        val a = obj(ToolsBMessages.guardArm("r1", mouse = true, power = false, lock = true, sens = 9))
        assertEquals("arm", (a["cmd"] as Json.Str).v)
        assertEquals("3", (a["sens"] as Json.Num).text, "민감도는 1~3으로 줄인다")
        assertEquals(false, (a["power"] as Json.Bool).v)
        assertEquals("disarm", (obj(ToolsBMessages.guardCmd("r", "disarm"))["cmd"] as Json.Str).v)
        val k = obj(ToolsBMessages.perfKill("r2", "chrome.exe", force = false))
        assertEquals("chrome.exe", (k["name"] as Json.Str).v)
        assertEquals(false, (k["force"] as Json.Bool).v)
        assertEquals(60, (obj(ToolsBMessages.watchAddProc("r", "x".repeat(200)))["name"] as Json.Str).v.length)
        val p = obj(ToolsBMessages.powerSub("r", push = true, rescue = true))
        assertEquals(true, (p["rescue"] as Json.Bool).v)
        val f = obj(ToolsBMessages.focusState(true, -5))
        assertEquals("0", (f["elapsed_s"] as Json.Num).text)
        val d = obj(ToolsBMessages.approvalDecision("a1", false))
        assertEquals("deny", (d["decision"] as Json.Str).v)
        assertTrue(ToolsBMessages.newReq() != ToolsBMessages.newReq())
    }

    @Test
    fun parseGuardStateAndErrors() {
        val g = ToolsBMessages.parseGuard(j("""{"req":"g","ok":true,"armed":true,"mouse":true,"power":true,"lock":true,"sens":2,"power_watch":true,"alarms":1,"alarm":{"kind":"power","locked":false,"lock_in_ms":2500}}"""))!!
        assertTrue(g.armed && g.powerWatch)
        assertEquals("power", g.alarm?.kind)
        assertEquals(2500L, g.alarm?.lockInMs)
        val e = ToolsBMessages.parseGuard(j("""{"req":"g","ok":false,"error":"disabled"}"""))!!
        assertFalse(e.ok)
        assertEquals("disabled", e.error)
        assertTrue(ToolsBMessages.errorText("disabled").contains("허용"))
        assertNull(ToolsBMessages.parseGuard(j("""{"armed":true}""")), "ok가 없으면 모양 오류")
        assertNull(ToolsBMessages.parseGuard(j("not json")))
        assertTrue(ToolsBMessages.alarmText("power").contains("충전선"))
    }

    @Test
    fun parseWatchListAndEvent() {
        val w = ToolsBMessages.parseWatch(j("""{"req":"l","ok":true,"watches":[{"id":2,"kind":"proc","name":"cargo.exe","secs":10}],"procs":[{"name":"cargo.exe","count":2,"mem_mb":300}]}"""))!!
        assertEquals(1, w.watches.size)
        assertEquals("cargo.exe", w.procs!![0].name)
        assertNull(w.event)
        val ev = ToolsBMessages.parseWatch(j("""{"req":null,"ok":true,"event":{"id":3,"kind":"downloads","name":"a.zip","size":99}}"""))!!
        assertEquals("downloads", ev.event?.kind)
        assertEquals(99L, ev.event?.size)
        assertEquals("not_running", ToolsBMessages.parseWatch(j("""{"ok":false,"error":"not_running"}"""))!!.error)
    }

    @Test
    fun parsePerfListAndKill() {
        val p = ToolsBMessages.parsePerf(j("""{"req":"p","ok":true,"cmd":"list","load":42,"mem_total_mb":8000,"can_kill":true,"procs":[{"name":"hog.exe","count":3,"cpu":30,"mem_mb":900,"protected":false},{"name":"dwm.exe","count":1,"cpu":2,"mem_mb":90,"protected":true}]}"""))!!
        assertEquals(2, p.procs.size)
        assertTrue(p.procs[1].protected && !p.procs[0].protected && p.canKill)
        val k = ToolsBMessages.parsePerf(j("""{"req":"k","ok":true,"cmd":"kill","name":"hog.exe","mode":"close","requested":2,"no_window":1,"failed":0}"""))!!
        assertEquals("close", k.mode)
        assertEquals(1, k.noWindow)
        assertFalse(ToolsBMessages.parsePerf(j("""{"ok":false,"cmd":"kill","error":"protected"}"""))!!.ok)
        assertTrue(ProcExplain.explain("Chrome.exe")!!.contains("탭"))
        assertNull(ProcExplain.explain("zzz.exe"))
        assertTrue(ProcExplain.advice(90, p.procs[0]).contains("hog.exe"))
        assertTrue(ProcExplain.advice(5, null).isNotEmpty())
    }

    @Test
    fun parsePowerAndRescueAndApproval() {
        val p = ToolsBMessages.parsePower(j("""{"req":null,"ok":true,"percent":77,"ac":false,"charging":false,"battery":true,"rescue_allowed":true,"rescue":false}"""))!!
        assertEquals(77, p.percent)
        assertEquals(false, p.ac)
        assertEquals(150, ToolsBMessages.parsePower(j("""{"ok":true,"percent":150}"""))!!.percent?.let { 150 }, "범위 밖은 0~100으로 줄인다")
        assertEquals(100, ToolsBMessages.parsePower(j("""{"ok":true,"percent":150}"""))!!.percent)
        val r = ToolsBMessages.parseRescue(j("""{"id":"r123","at_ms":5,"percent":4,"clipboard":"안녕","tabs":[{"title":"t","url":"a.com/b"}],"windows":["w"]}"""))!!
        assertEquals("안녕", r.clipboard)
        assertEquals("a.com/b", r.tabs[0].second)
        assertNull(ToolsBMessages.parseRescue(j("""{"id":"../x","clipboard":"a"}""")), "파일 이름에 쓰일 번호는 안전한 글자만")
        val a = ToolsBMessages.parseApprovalRequest(j("""{"id":"a1","kind":"linkbridge","title":"파일 받기","detail":"x","expires_s":999}"""))!!
        assertEquals(30, a.expiresS, "30초를 넘는 값은 30초로")
        assertNull(ToolsBMessages.parseApprovalRequest(j("""{"title":"x"}""")))
        assertEquals("a1" to "expired", ToolsBMessages.parseApprovalCancel(j("""{"id":"a1","reason":"expired"}""")))
        assertEquals("end", ToolsBMessages.parseFocusCtl(j("""{"cmd":"end"}"""))!!.cmd)
        assertEquals("disabled", ToolsBMessages.parseFocusCtl(j("""{"cmd":"ack","ok":false,"error":"disabled"}"""))!!.error)
    }

    // ───────── 뒤집기 감지 ─────────

    @Test
    fun flipNeedsThreeSecondsAndEndsWhenPickedUp() {
        val d = FlipDetector()
        var t = 0L
        // 2.9초만 엎으면 시작하지 않는다.
        while (t < 2900) { assertNull(d.onSample(-9.8f, t)); t += 50 }
        assertNull(d.onSample(0f, t)); t += 50   // 다시 듦
        assertFalse(d.active)
        // 3초 엎으면 시작.
        var started = 0
        val t0 = t
        while (t - t0 <= 3000) { if (d.onSample(-9.8f, t) == FlipDetector.Event.STARTED) started++; t += 50 }
        assertEquals(1, started)
        assertTrue(d.active)
        // 살짝 흔들려도(-6) 끝나지 않고, 들어 올리면 0.5초 뒤 끝.
        assertNull(d.onSample(-6.2f, t)); t += 50
        assertNull(d.onSample(9.0f, t)); t += 100
        assertNull(d.onSample(-9.8f, t)); t += 50 // 순간 흔들림은 끝으로 치지 않는다
        var ended = 0
        val t1 = t
        while (t - t1 <= 600) { if (d.onSample(9.0f, t) == FlipDetector.Event.ENDED) ended++; t += 50 }
        assertEquals(1, ended)
        assertFalse(d.active)
    }

    @Test
    fun twentyFlipsAreAllRecognizedExactlyOnce() {
        val d = FlipDetector()
        val rnd = java.util.Random(7)
        var t = 0L
        var started = 0
        var ended = 0
        repeat(20) {
            // 책상 위에 올려 두는 동안(잡음 포함) 3.5초.
            repeat(70) {
                val z = -9.8f + (rnd.nextFloat() - 0.5f) * 1.2f
                when (d.onSample(z, t)) { FlipDetector.Event.STARTED -> started++; FlipDetector.Event.ENDED -> ended++; null -> {} }
                t += 50
            }
            // 다시 들고 1초.
            repeat(20) {
                val z = 6f + rnd.nextFloat() * 3f
                when (d.onSample(z, t)) { FlipDetector.Event.STARTED -> started++; FlipDetector.Event.ENDED -> ended++; null -> {} }
                t += 50
            }
        }
        assertEquals(20, started)
        assertEquals(20, ended)
    }

    @Test
    fun faceUpOrPocketNeverStartsAndResetWorks() {
        val d = FlipDetector()
        var t = 0L
        repeat(400) { assertNull(d.onSample(9.8f, t)); t += 50 }   // 화면이 위로 놓임
        repeat(400) { assertNull(d.onSample(0.5f, t)); t += 50 }   // 세워 둠
        repeat(100) { d.onSample(-9.8f, t); t += 50 }
        assertTrue(d.active)
        d.reset()
        assertFalse(d.active)
    }

    // ───────── 조건 예약 ─────────

    private fun ps(percent: Int?, ac: Boolean?) = ToolsBMessages.PowerState(null, true, null, percent, ac, ac == true, percent != null, true, false)

    @Test
    fun rulesFireOnlyOnTransitionAndOncePerCrossing() {
        val eng = PowerRules.Engine()
        val r80 = PowerRules.Rule("a", PowerRules.Kind.PERCENT_AT_LEAST, 80)
        val rules = listOf(r80)
        assertTrue(eng.step(rules, ps(70, true)).isEmpty())
        assertTrue(eng.step(rules, ps(79, true)).isEmpty())
        assertEquals(listOf(r80), eng.step(rules, ps(80, true)))
        assertTrue(eng.step(rules, ps(81, true)).isEmpty(), "조건 한 번에 한 번만")
        assertTrue(eng.step(rules, ps(95, true)).isEmpty())
        assertTrue(eng.step(rules, ps(60, false)).isEmpty())
        assertEquals(1, eng.step(rules, ps(85, true)).size, "한 번 내려갔다 다시 오르면 다시 알린다")
    }

    @Test
    fun rulesFirstObservationDoesNotFireAndUnknownKeepsState() {
        val eng = PowerRules.Engine()
        val low = PowerRules.Rule("l", PowerRules.Kind.PERCENT_AT_MOST, 20)
        assertTrue(eng.step(listOf(low), ps(10, false)).isEmpty(), "처음부터 참이면 알리지 않는다")
        assertTrue(eng.step(listOf(low), ps(null, null)).isEmpty())
        assertTrue(eng.step(listOf(low), ps(10, false)).isEmpty())
        eng.step(listOf(low), ps(50, true))
        assertEquals(1, eng.step(listOf(low), ps(19, false)).size)
        val plug = PowerRules.Rule("p", PowerRules.Kind.PLUGGED, 0)
        val unplug = PowerRules.Rule("u", PowerRules.Kind.UNPLUGGED, 0)
        val e2 = PowerRules.Engine()
        e2.step(listOf(plug, unplug), ps(50, false))
        assertEquals(listOf(plug), e2.step(listOf(plug, unplug), ps(50, true)))
        assertEquals(listOf(unplug), e2.step(listOf(plug, unplug), ps(50, false)))
    }

    @Test
    fun disabledRulesNeverFireAndLabelsAreReadable() {
        val eng = PowerRules.Engine()
        val off = PowerRules.Rule("o", PowerRules.Kind.PERCENT_AT_LEAST, 50, enabled = false)
        eng.step(listOf(off), ps(10, true))
        assertTrue(eng.step(listOf(off), ps(60, true)).isEmpty())
        assertTrue(PowerRules.Rule("x", PowerRules.Kind.PERCENT_AT_LEAST, 80).label().contains("80%"))
        assertTrue(PowerRules.valid(PowerRules.Rule("x", PowerRules.Kind.PERCENT_AT_LEAST, 80)))
        assertFalse(PowerRules.valid(PowerRules.Rule("x", PowerRules.Kind.PERCENT_AT_LEAST, 0)))
        assertFalse(PowerRules.valid(PowerRules.Rule("x", PowerRules.Kind.PERCENT_AT_MOST, 101)))
        assertNotNull(PowerRules.Rule("x", PowerRules.Kind.PLUGGED, 0).message(ps(5, true)))
    }
}
