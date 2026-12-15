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
            MsgType.SCHED_CMD to 0x0A61, MsgType.SCHED_STATE to 0x0A62,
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


    // ───────── 제작팀 Z: 조건 예약·지문 승인 기록 ─────────

    @Test
    fun schedBuildsAddWithConditionsAndRejectsBadDrafts() {
        val d = SchedMessages.Draft(
            listOf(SchedMessages.Cond.PercentAtLeast(80), SchedMessages.Cond.Cpu(90, 5), SchedMessages.Cond.Time(18, 30)),
            SchedMessages.Join.OR, SchedMessages.Repeat.EVERY,
        )
        val o = obj(SchedMessages.add("r1", d)!!)
        assertEquals("add", (o["cmd"] as Json.Str).v)
        assertEquals("or", (o["join"] as Json.Str).v)
        assertEquals("every", (o["repeat"] as Json.Str).v)
        val conds = (o["conds"] as Json.Arr).items.map { it as Json.Obj }
        assertEquals(listOf("pct_ge", "cpu", "time"), conds.map { (it["k"] as Json.Str).v })
        assertEquals("5", (conds[1]["mins"] as Json.Num).text)
        assertEquals("30", (conds[2]["m"] as Json.Num).text)
        assertTrue(d.label().contains("또는") && d.label().contains("매번") && d.label().contains("18:30"))
        // 조건 0개·4개·중복·범위 밖은 보내지 않는다.
        assertNull(SchedMessages.add("r", SchedMessages.Draft(emptyList(), SchedMessages.Join.AND, SchedMessages.Repeat.ONCE)))
        val four = listOf(SchedMessages.Cond.Plugged, SchedMessages.Cond.Unplugged, SchedMessages.Cond.PercentAtLeast(5), SchedMessages.Cond.PercentAtMost(9))
        assertNull(SchedMessages.add("r", SchedMessages.Draft(four, SchedMessages.Join.AND, SchedMessages.Repeat.ONCE)))
        assertNull(SchedMessages.add("r", SchedMessages.Draft(listOf(SchedMessages.Cond.Plugged, SchedMessages.Cond.Plugged), SchedMessages.Join.AND, SchedMessages.Repeat.ONCE)))
        assertFalse(SchedMessages.Cond.PercentAtLeast(0).valid())
        assertFalse(SchedMessages.Cond.Cpu(5, 5).valid())
        assertFalse(SchedMessages.Cond.Cpu(50, 31).valid())
        assertFalse(SchedMessages.Cond.Time(24, 0).valid())
        assertEquals("remove", (obj(SchedMessages.remove("r", "s1"))["cmd"] as Json.Str).v)
        assertEquals("list", (obj(SchedMessages.list("r"))["cmd"] as Json.Str).v)
    }

    @Test
    fun schedParsesListEventMissedAndErrors() {
        val st = SchedMessages.parseState(
            j("""{"req":"r","ok":true,"cmd":"list","max":8,"caps":{"power":true,"cpu":false,"time":true},"rules":[{"id":"s1","label":"배터리 80% 이상 (한 번만)","repeat":"once","fired":2}],"missed":[{"label":"a","at_ms":5},{"label":"b","at_ms":6}]}"""),
        )!!
        assertTrue(st.ok && st.caps.power && !st.caps.cpu && st.caps.time)
        assertEquals("s1", st.rules[0].id)
        assertEquals(2, st.rules[0].fired)
        assertEquals(2, st.missed.size)
        assertTrue(SchedMessages.missedSummary(st.missed)!!.contains("2개"))
        assertNull(SchedMessages.missedSummary(emptyList()))
        val ev = SchedMessages.parseState(j("""{"req":null,"ok":true,"cmd":"event","event":{"id":"s1","label":"x","at_ms":7,"removed":true}}"""))!!
        assertEquals(true, ev.event!!.removed)
        val bad = SchedMessages.parseState(j("""{"req":"r","ok":false,"error":"too_many"}"""))!!
        assertFalse(bad.ok)
        assertTrue(SchedMessages.errorText(bad.error).contains("8"))
        assertTrue(SchedMessages.errorText("time_passed").contains("지났"))
        assertNull(SchedMessages.parseState(j("""{"x":1}""")))
        // 20개를 넘는 쌓인 알림은 20개로 줄여 받는다.
        val many = (1..30).joinToString(",") { """{"label":"m$it","at_ms":$it}""" }
        assertEquals(20, SchedMessages.parseState(j("""{"ok":true,"missed":[$many]}"""))!!.missed.size)
    }

    @Test
    fun approvalRequestHasActionAndDeniedCodesAreExplained() {
        val a = ToolsBMessages.parseApprovalRequest(j("""{"id":"a3-abcdef012345","kind":"linkbridge","action":"kill","title":"폰의 프로그램 종료 요청","detail":"x","at_ms":5,"expires_s":30}"""))!!
        assertEquals("kill", a.action)
        assertEquals("a3-abcdef012345", a.id)
        // action 이 없는 옛 노트북도 읽힌다.
        assertEquals("", ToolsBMessages.parseApprovalRequest(j("""{"id":"a1","title":"t"}"""))!!.action)
        for (c in listOf("denied", "approval_expired", "approval_cancelled", "approval_no_phone", "approval_off", "approval_busy")) {
            assertNotNull(ToolsBMessages.approvalText(c))
            assertFalse(ToolsBMessages.errorText(c).contains("처리하지 못했어요"))
        }
        assertNull(ToolsBMessages.approvalText("disabled"))
    }

    @Test
    fun approvalHistoryKeepsFiftyNewestFirstAndRoundTrips() {
        var l = emptyList<ApprovalHistory.Entry>()
        for (i in 1..60) l = ApprovalHistory.add(l, ApprovalHistory.Entry(i.toLong(), "동작$i", if (i % 2 == 0) "approved" else "denied"))
        assertEquals(50, l.size)
        assertEquals(60L, l[0].atMs)
        assertEquals(11L, l.last().atMs)
        val back = ApprovalHistory.decode(ApprovalHistory.encode(l))
        assertEquals(l, back)
        assertEquals(emptyList(), ApprovalHistory.decode("not json"))
        assertEquals("승인", ApprovalHistory.resultText("approved"))
        assertEquals("거절", ApprovalHistory.resultText("denied"))
    }
}
