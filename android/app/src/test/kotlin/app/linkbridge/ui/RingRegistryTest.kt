package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 조종 기능 목록([ControlFeatures])과 링 구조([RingCatalog])가 어긋나지 않는지 본다. 링에 없는 조종 기능이 생기면 여기서 실패한다. */
class RingRegistryTest {
    private val stub = object : RingHost { override fun tiltOn() = true }
    private val allOk = DialModel.Env({ null }, hasGyro = true)

    private fun ring(mode: RingMode) = DialModel.resolve(RingCatalog.build(mode, stub), allOk)

    private fun leaves(list: List<DialAction>): List<DialAction> = list.flatMap { if (it is DialAction.Group) leaves(it.children()) else listOf(it) }

    @Test
    fun `조종 기능 목록의 모든 기능이 해당 링이나 도구 탭 조종 줄에 있다`() {
        for (f in ControlFeatures.ALL.filter { it.modes.isEmpty() }) assertTrue(ControlTools.ALL.any { f.id in it.ringIds }, "다이얼에도 도구 탭에도 없음: ${f.id}")
        for (mode in RingMode.values()) {
            val ids = DialModel.allIds(ring(mode)).toSet()
            for (f in ControlFeatures.ALL.filter { mode in it.modes }) {
                assertTrue((f.absorbedBy ?: f.id) in ids, "[$mode] '${f.title}'(${f.id}) 이 링에 없어요")
                if (f.absorbedBy != null) assertTrue(f.id !in ids, "[$mode] ${f.id} 는 ${f.absorbedBy} 가 맡는데 칸이 또 있어요")
            }
        }
    }

    @Test
    fun `링의 모든 실행 항목은 조종 기능 목록에 적혀 있다`() {
        val known = ControlFeatures.ALL.map { it.id }.toSet()
        for (mode in RingMode.values()) {
            for (a in leaves(ring(mode))) {
                assertTrue(a.id in known, "[$mode] 링 항목 '${a.id}' 가 ControlFeatures 에 없어요")
            }
        }
    }

    @Test
    fun `조종 기능 아이디는 겹치지 않고 링 아이디도 겹치지 않는다`() {
        val ids = ControlFeatures.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (mode in RingMode.values()) {
            val ring = DialModel.allIds(ring(mode))
            assertEquals(ring.size, ring.toSet().size, "[$mode] 링 아이디 중복")
        }
    }

    @Test
    fun `1단계는 큰 기능뿐이고 어느 단계도 9칸을 넘지 않으며 세 단계까지다`() {
        fun check(mode: RingMode, g: DialAction.Group, depth: Int) {
            val kids = g.children()
            assertTrue(kids.size in 3..DialModel.SLOTS, "[$mode] ${g.id}: ${kids.size}개 (두 칸 이하면 비어 보이니 묶지 않는다)")
            for (k in kids.filterIsInstance<DialAction.Group>()) { assertTrue(depth < 2, "[$mode] ${k.id} 가 너무 깊어요"); check(mode, k, depth + 1) }
        }
        for (mode in RingMode.values()) {
            val r = ring(mode)
            val want = if (mode == RingMode.PAD) listOf("g_window", "g_keys", "g_mouse", "g_fut", "g_sound") else listOf("g_window", "g_keys", "scroll", "ft_voice", "touchpad", "future", "exit", "g_sound")
            assertEquals(want, r.map { it.id }, "[$mode]")
            for (g in r.filterIsInstance<DialAction.Group>()) check(mode, g, 1)
            for (k in leaves(r).filterIsInstance<DialAction.Keys>()) assertTrue(k.keys.none { DialModel.keyBlocked(it) })
        }
    }

    @Test
    fun `조종 허용과 끝내기는 그때만 다이얼 맨 앞에 나온다`() {
        val got = ArrayList<String>()
        val h = object : RingHost {
            override fun uniActive() = true; override fun shareActive() = true; override fun uniConsentPending() = true
            override fun uniStop() { got += "uni" }; override fun shareStop() { got += "share" }; override fun uniConsent(allow: Boolean) { got += "$allow" }
        }
        val ids = listOf("uni_yes", "uni_no", "uni_stop", "share_stop")
        for (mode in RingMode.values()) {
            got.clear()
            val top = DialModel.resolve(RingCatalog.build(mode, h), allOk).take(4)
            assertEquals(ids, top.map { it.id })
            top.forEach { (it as DialAction.Run).run() }
            assertEquals(listOf("true", "false", "uni", "share"), got)
            assertTrue(ring(mode).none { it.id in ids }, "평소에는 없다")
        }
    }

    @Test
    fun `쓸 수 없는 연결 상태에서도 항목은 사라지지 않고 회색으로 남는다`() {
        val env = DialModel.Env({ DialModel.WHY_NOT_ALLOWED }, hasGyro = false)
        val host = object : RingHost { override fun tiltOn() = true; override fun audioReason() = DialModel.WHY_NO_LINK }
        for (mode in RingMode.values()) {
            val r = DialModel.resolve(RingCatalog.build(mode, host), env)
            val ids = DialModel.allIds(r).toSet()
            for (f in ControlFeatures.ALL.filter { mode in it.modes }) assertTrue((f.absorbedBy ?: f.id) in ids, "[$mode] 회색일 때 '${f.id}' 사라짐")
            val audio = leaves(r).first { it.id == "audio" }
            assertTrue(audio is DialAction.Disabled && audio.reason == DialModel.WHY_NO_LINK)
        }
    }
}

/** 도구 탭 '조종 도구' 줄([ControlTools])과 조종 기능 목록([ControlFeatures])이 양방향으로 맞는지, 화면 열기 중 상태 판정이 맞는지 본다. */
class ControlToolsTest {
    @Test
    fun `화면 열기 버튼은 누른 시점의 세션 상태로 동작을 정한다`() {
        // 세션이 켜져 있다고 '보였던' 값이 아니라, 누른 순간 세션이 끝나 있으면 새로 연다.
        assertEquals(ControlTools.ScreenAction.RESUME, ControlTools.screenAction(true, hasViewer = true))
        assertEquals(ControlTools.ScreenAction.START_VIEWER, ControlTools.screenAction(false, hasViewer = true))
        assertEquals(ControlTools.ScreenAction.NONE, ControlTools.screenAction(false, hasViewer = false))
        assertEquals(ControlTools.ScreenAction.RESUME, ControlTools.screenAction(true, hasViewer = false))
    }

    @Test
    fun `화면 열기 버튼 글자와 활성은 세션 상태를 그대로 따른다`() {
        assertEquals("노트북 화면", ControlTools.screenButtonLabel(false))
        assertEquals("노트북 화면으로 돌아가기", ControlTools.screenButtonLabel(true))
        assertTrue(ControlTools.screenButtonEnabled(true, false))
        assertTrue(ControlTools.screenButtonEnabled(false, true))
        assertTrue(!ControlTools.screenButtonEnabled(false, false))
    }

    @Test
    fun `조종 기능 목록의 모든 항목은 조종 도구 줄이 맡거나 화면 안 전용으로 적혀 있다`() {
        val covered = ControlTools.ALL.flatMap { it.ringIds }.toSet() + ControlTools.RING_ONLY
        val all = ControlFeatures.ALL.map { it.id }.toSet()
        assertEquals(emptySet(), all - covered, "줄도 화면 전용 표시도 없는 조종 기능")
        assertEquals(emptySet(), covered - all, "ControlFeatures 에 없는 아이디를 줄이 맡고 있어요")
    }

    @Test
    fun `한 기능을 두 줄이 맡지 않고 줄 아이디도 겹치지 않는다`() {
        val ring = ControlTools.ALL.flatMap { it.ringIds }
        assertEquals(ring.size, ring.toSet().size)
        assertTrue(ring.none { it in ControlTools.RING_ONLY })
        val ids = ControlTools.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun `화면 열기가 꺼져 있으면 모두 평소 상태`() {
        for (t in ControlTools.ALL) assertTrue(ControlTools.status(t, false) is ControlTools.Status.Normal, t.id)
    }

    @Test
    fun `화면 열기 중에는 같은 화면 세션을 쓰는 것만 함께 쓸 수 없음으로 표시한다`() {
        val conflict = ControlTools.ALL.filter { ControlTools.status(it, true) is ControlTools.Status.Conflict }.map { it.id }.toSet()
        assertEquals(setOf("remote", "future", "touchpad"), conflict)
        for (t in ControlTools.ALL) {
            val s = ControlTools.status(t, true)
            if (s is ControlTools.Status.Conflict) assertTrue(s.reason.startsWith("함께 쓸 수 없음"), t.id)
            else assertTrue(s is ControlTools.Status.GoHere, t.id)
        }
    }

    @Test
    fun `화면 열기와 함께 쓸 수 없다고 한 줄은 링의 보기 쪽에서도 그 기능이 이동 항목이거나 없는 것과 맞는다`() {
        // 핸드폰 마우스·미래 터치는 화면 보기 링에서 '핸드폰 마우스로 이동' 항목(세션을 끝내고 옮김)이므로 같이 쓰는 기능이 아니다.
        val viewer = DialModel.allIds(DialModel.resolve(RingCatalog.build(RingMode.VIEWER, object : RingHost {}), DialModel.Env({ null }, true))).toSet()
        assertTrue("touchpad" in viewer && "future" in viewer)
        assertTrue(DialModel.ID_AIR !in viewer)
    }
}
