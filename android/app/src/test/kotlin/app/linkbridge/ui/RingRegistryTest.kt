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
                if (a is DialAction.Back) continue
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
    fun `링은 두 단계까지이고 막힌 키 조합은 없다`() {
        for (mode in RingMode.values()) {
            val r = ring(mode)
            for (g in r.filterIsInstance<DialAction.Group>()) assertTrue(g.children().none { it is DialAction.Group })
            for (k in leaves(r).filterIsInstance<DialAction.Keys>()) assertTrue(k.keys.none { DialModel.keyBlocked(it) })
            assertTrue(r.size <= 10, "1단계가 너무 길어요: ${r.size}")
        }
    }

    @Test
    fun `창 목록 소리 폰 이동은 두 링 모두에서 한 번에 닿는다`() {
        for (mode in RingMode.values()) {
            val top = ring(mode).map { it.id }
            assertTrue("g_sound" in top && "g_remote" in top && "g_window" in top, "[$mode] $top")
        }
    }

    @Test
    fun `쓸 수 없는 연결 상태에서도 항목은 사라지지 않고 회색으로 남는다`() {
        val env = DialModel.Env({ DialModel.WHY_NOT_ALLOWED }, hasGyro = false)
        val host = object : RingHost { override fun tiltOn() = true; override fun audioReason() = DialModel.WHY_NO_LINK }
        for (mode in RingMode.values()) {
            val r = DialModel.resolve(RingCatalog.build(mode, host), env)
            val ids = DialModel.allIds(r).toSet()
            for (f in ControlFeatures.ALL.filter { mode in it.modes }) assertTrue(f.id in ids, "[$mode] 회색일 때 '${f.id}' 사라짐")
            val audio = leaves(r).first { it.id == "audio" }
            assertTrue(audio is DialAction.Disabled && audio.reason == DialModel.WHY_NO_LINK)
        }
    }
}
