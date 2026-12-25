package app.linkbridge.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 마우스(손가락으로 만지는 포인터 조종·평범한 조작)와 미래(센서·카메라·마이크·제스처)가 링과 조종 도구 줄에서 섞이지 않는지 고정한다.
 * 분류표는 [RingKinds] 한 곳에만 있다.
 */
class RingKindsTest {
    private val allOk = DialModel.Env({ null }, hasGyro = true)
    private val stub = object : RingHost { override fun tiltOn() = true }
    private fun ring(mode: RingMode, h: RingHost = stub) = DialModel.resolve(RingCatalog.build(mode, h), allOk)
    private fun leaves(list: List<DialAction>): List<DialAction> = list.flatMap { if (it is DialAction.Group) leaves(it.children()) else listOf(it) }

    @Test
    fun `조종 기능 목록과 링의 모든 항목과 묶음은 분류표에 적혀 있다`() {
        for (f in ControlFeatures.ALL) assertTrue(RingKinds.sideOf(f.id) != null, "ControlFeatures '${f.id}' 가 RingKinds 에 없어요")
        for (mode in RingMode.values()) for (id in leaves(ring(mode)).map { it.id }) {
            assertTrue(RingKinds.sideOf(id) != null, "[$mode] 링 항목 '$id' 가 RingKinds 에 없어요")
        }
        // 표에만 있고 어디에도 없는 아이디(낡은 항목)도 없다.
        val live = ControlFeatures.ALL.map { it.id }.toSet() + RingMode.values().flatMap { DialModel.allIds(ring(it)) }
        val stale = RingKinds.knownIds() - live - setOf("uni_yes", "uni_no", "a11y") // 조건부로만 생기는 항목
        assertEquals(emptySet(), stale, "RingKinds 에만 있는 낡은 아이디")
    }

    @Test
    fun `공중 마우스 감도는 터치 속도와 항목이 따로다`() {
        val r = ring(RingMode.PAD)
        val mouse = DialModel.allIds(listOf(r.first { it.id == "g_mouse" }))
        val tilt = DialModel.allIds(listOf(r.first { it.id == "g_future" }))
        for (id in listOf(DialModel.ID_AIR, "air_speed", "air_inv")) assertTrue(id !in mouse && id in tilt, id)
        assertTrue("speed" in mouse && "speed" !in tilt)
        // 두 값은 서로 다른 호스트 함수를 부른다.
        val got = ArrayList<String>()
        val h = object : RingHost { override fun cycleSpeed() { got += "speed" }; override fun cycleAirSpeed() { got += "air" } }
        val items = leaves(ring(RingMode.PAD, h))
        (items.first { it.id == "speed" } as DialAction.Toggle).onToggle()
        (items.first { it.id == "air_speed" } as DialAction.Toggle).onToggle()
        assertEquals(listOf("speed", "air"), got)
    }

    @Test
    fun `미래 터치가 꺼져 있어도 가리키기 말로 조작 카메라 손짓은 잠기지 않고 눌린다`() {
        val got = ArrayList<String>()
        val h = object : RingHost {
            override fun futureOn() = false
            override fun toggleWand() { got += "wand" }
            override fun toggleJarvis() { got += "voice" }
            override fun toggleCamera() { got += "cam" }
        }
        val air = leaves(listOf(ring(RingMode.PAD, h).first { it.id == "g_future_air" }))
        val all = air + leaves(listOf(ring(RingMode.PAD, h).first { it.id == "g_future_tools" }))
        for (id in listOf("ft_wand", "ft_voice", "ft_cam")) (all.first { it.id == id } as DialAction.Toggle).onToggle()
        assertEquals(listOf("wand", "voice", "cam"), got)
    }

    @Test
    fun `가리킴 가운데는 가리키기가 꺼져 있으면 켜고 켜져 있으면 다시 맞춘다`() {
        val got = ArrayList<String>()
        for (on in listOf(false, true)) {
            val h = object : RingHost { override fun wandOn() = on; override fun toggleWand() { got += "on" }; override fun wandCalibrate() { got += "cal" } }
            (leaves(ring(RingMode.PAD, h)).first { it.id == "ft_wand_cal" } as DialAction.Run).run()
        }
        assertEquals(listOf("on", "cal"), got)
    }

    @Test
    fun `조종 도구 줄도 마우스 줄과 미래 줄이 섞이지 않는다`() {
        for (t in ControlTools.ALL) {
            val side = ControlTools.sideOf(t)
            assertTrue(side != null, "줄 '${t.id}' 의 항목들이 마우스·미래·공통에 걸쳐 섞였거나 분류표에 없어요")
            assertEquals(side == RingKinds.Side.FUTURE, t.title.startsWith("미래"), "줄 '${t.title}' 이름과 분류")
        }
        // 마우스 줄은 미래 줄보다 앞(도구 탭 위쪽)에 모여 있다.
        val sides = ControlTools.ALL.map { ControlTools.sideOf(it) }
        val firstFuture = sides.indexOf(RingKinds.Side.FUTURE)
        assertTrue(sides.drop(firstFuture).all { it == RingKinds.Side.FUTURE }, "미래 줄은 끝에 모여 있어야 해요: $sides")
    }

    @Test
    fun `공중 감도는 터치 속도와 저장 키가 다르고 옛 값을 한 번 이어받는다`() {
        val src = File("src/main/kotlin/app/linkbridge/TouchpadActivity.kt").readText()
        assertTrue("\"speed2\"" in src && "\"air_speed2\"" in src)
        assertTrue(Regex("if \\(!prefs.contains\\(\"air_speed2\"\\)\\)").containsMatchIn(src), "옛 speed2 값을 한 번 이어받는 처리")
        assertTrue(!Regex("air.gain = speeds\\[i\\]").containsMatchIn(src.substringAfter("private fun cycleSpeed()").substringBefore("private fun cycleAirSpeed()")), "터치 속도를 바꿀 때 공중 감도까지 바뀌면 안 돼요")
    }
}
