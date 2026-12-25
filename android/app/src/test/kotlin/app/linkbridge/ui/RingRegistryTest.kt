package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 조종 기능 목록([ControlFeatures])과 링 구조([RingCatalog])가 어긋나지 않는지 본다. 링에 없는 조종 기능이 생기면 여기서 실패한다. */
class RingRegistryTest {
    private val stub = object : RingHost { override fun tiltOn() = true }
    private val allOk = DialModel.Env({ null }, hasGyro = true)

    private fun ring(mode: RingMode) = DialModel.resolve(RingCatalog.build(mode, stub), allOk) + RingCatalog.exit(stub)

    private fun leaves(list: List<DialAction>): List<DialAction> = list.flatMap { if (it is DialAction.Group) leaves(it.children()) else listOf(it) }

    @Test
    fun `조종 기능 목록의 모든 기능이 해당 링에 들어 있다`() {
        for (mode in RingMode.values()) {
            val ids = DialModel.allIds(ring(mode)).toSet()
            for (f in ControlFeatures.ALL.filter { mode in it.modes }) assertTrue(f.id in ids, "[$mode] '${f.title}'(${f.id}) 이 링에 없어요")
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
    fun `링은 두 단계까지이고 1단계는 12칸, 묶음도 12개 이하이고 막힌 키 조합은 없다`() {
        for (mode in RingMode.values()) {
            val r = DialModel.resolve(RingCatalog.build(mode, stub), allOk)
            assertEquals(DialModel.SLOTS, r.size, "[$mode] 1단계")
            for (g in r.filterIsInstance<DialAction.Group>()) {
                val kids = g.children()
                assertTrue(kids.none { it is DialAction.Group })
                assertTrue(kids.size in 2..DialModel.SLOTS, "[$mode] ${g.id}: ${kids.size}개 (하나뿐이면 묶지 않고 바로 실행)")
            }
            for (k in leaves(r).filterIsInstance<DialAction.Keys>()) assertTrue(k.keys.none { DialModel.keyBlocked(it) })
        }
    }

    @Test
    fun `12칸의 순서는 위에서부터 시계 방향으로 자주 쓰는 것이 먼저이고 두 화면의 자리가 같다`() {
        assertEquals(
            listOf("view", "g_window", "g_future_air", "g_future", "g_future_tools", "g_sound", "g_keys", "g_edit", "g_mouse", "web", "g_remote", "g_settings"),
            ring(RingMode.PAD).dropLast(1).map { it.id },
        )
        assertEquals(
            listOf("quality", "g_window", "future", "touchpad", "g_future_tools", "g_sound", "g_keys", "g_edit", "scroll", "web", "g_remote", "g_settings"),
            ring(RingMode.VIEWER).dropLast(1).map { it.id },
        )
    }

    @Test
    fun `끝내기는 12칸에 없고 링 밖의 나가기 단추다`() {
        for (mode in RingMode.values()) assertTrue("quit" !in DialModel.allIds(DialModel.resolve(RingCatalog.build(mode, stub), allOk)))
        assertEquals(ExitLabels.EXIT, RingCatalog.exit(stub).label())
    }

    @Test
    fun `쓸 수 없는 연결 상태에서도 항목은 사라지지 않고 회색으로 남는다`() {
        val env = DialModel.Env({ DialModel.WHY_NOT_ALLOWED }, hasGyro = false)
        val host = object : RingHost { override fun tiltOn() = true; override fun audioReason() = DialModel.WHY_NO_LINK }
        for (mode in RingMode.values()) {
            val r = DialModel.resolve(RingCatalog.build(mode, host), env) + RingCatalog.exit(host)
            val ids = DialModel.allIds(r).toSet()
            for (f in ControlFeatures.ALL.filter { mode in it.modes }) assertTrue(f.id in ids, "[$mode] 회색일 때 '${f.id}' 사라짐")
            val audio = leaves(r).first { it.id == "audio" }
            assertTrue(audio is DialAction.Disabled && audio.reason == DialModel.WHY_NO_LINK)
        }
    }
}

/** 도구 탭 '조종 도구' 줄([ControlTools])과 조종 기능 목록([ControlFeatures])이 양방향으로 맞는지, 화면 열기 중 상태 판정이 맞는지 본다. */
class ControlToolsTest {
    @Test
    fun `화면 열기 버튼은 누른 시점의 세션 상태로 동작을 정한다`() {
        // 세션이 켜져 있으면 돌아가기, 이미 끝났으면(낡은 값이 true였더라도) 새로 시작: 첫 클릭 먹통 방지
        assertEquals(ControlTools.ScreenAction.RESUME, ControlTools.screenAction(true, hasViewer = true, hasPad = true))
        assertEquals(ControlTools.ScreenAction.START_VIEWER, ControlTools.screenAction(false, hasViewer = true, hasPad = true))
        assertEquals(ControlTools.ScreenAction.START_PAD, ControlTools.screenAction(false, hasViewer = false, hasPad = true))
        assertEquals(ControlTools.ScreenAction.NONE, ControlTools.screenAction(false, hasViewer = false, hasPad = false))
        assertEquals(ControlTools.ScreenAction.RESUME, ControlTools.screenAction(true, hasViewer = false, hasPad = false))
    }

    @Test
    fun `화면 열기 버튼 글자와 활성은 세션 상태를 그대로 따른다`() {
        assertEquals("화면 열기", ControlTools.screenButtonLabel(false))
        assertEquals("화면 열기로 돌아가기", ControlTools.screenButtonLabel(true))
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
        assertEquals(setOf("remote", "future", "future_air", "touchpad"), conflict)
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
