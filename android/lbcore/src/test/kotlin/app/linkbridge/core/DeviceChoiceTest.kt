package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceChoiceTest {
    private val reg = listOf("aa11", "BB22", "cc33")

    @Test fun `저장값이 등록 목록에 있으면 그 기기, 없거나 비면 자동`() {
        assertEquals("BB22", DeviceChoice.resolve("bb22", reg))
        assertNull(DeviceChoice.resolve("zz99", reg))   // 지워진 기기
        assertNull(DeviceChoice.resolve(null, reg))
        assertNull(DeviceChoice.resolve("  ", reg))
        assertNull(DeviceChoice.resolve("aa11", emptyList())) // 서비스가 아직 안 떠서 목록이 빈 경우
    }

    @Test fun `고른 기기만 남기고 자동이면 전부 순서 유지`() {
        val items = listOf("aa11" to "A", "bb22" to "B", "cc33" to "C")
        assertEquals(listOf("B"), DeviceChoice.filter(items, "BB22") { it.first }.map { it.second })
        assertEquals(listOf("A", "B", "C"), DeviceChoice.filter(items, null) { it.first }.map { it.second })
        assertEquals(emptyList(), DeviceChoice.filter(items.take(1), "bb22") { it.first }) // 고른 기기가 안 보이면 다른 기기로 새지 않는다
    }

    @Test fun `현재 기기 우선순위`() {
        assertEquals("x", DeviceChoice.current("x", listOf("y"), listOf("z")))
        assertEquals("y", DeviceChoice.current(null, listOf("y"), listOf("z")))
        assertEquals("z", DeviceChoice.current(null, emptyList(), listOf("z")))
        assertNull(DeviceChoice.current(null, emptyList(), emptyList()))
    }

    @Test fun `버튼은 1대 이하면 추가·관리, 2대 이상이면 변경`() {
        assertEquals(DeviceChoice.Action.ADD_OR_MANAGE, DeviceChoice.action(0))
        assertEquals(DeviceChoice.Action.ADD_OR_MANAGE, DeviceChoice.action(1))
        assertEquals(DeviceChoice.Action.CHOOSE, DeviceChoice.action(2))
        assertEquals("기기 추가/관리", DeviceChoice.buttonLabel(1))
        assertEquals("기기 변경", DeviceChoice.buttonLabel(3))
    }

    @Test fun `세션이 있고 다른 기기로 바꿀 때만 확인`() {
        assertTrue(DeviceChoice.needsConfirm(true, "aa11", "bb22"))
        assertFalse(DeviceChoice.needsConfirm(true, "AA11", "aa11"))
        assertFalse(DeviceChoice.needsConfirm(false, "aa11", "bb22"))
    }

    @Test fun `상태 문구`() {
        assertEquals("같은 Wi-Fi로 연결됨", DeviceChoice.stateText(true, false))
        assertEquals("인터넷으로 연결됨", DeviceChoice.stateText(true, true))
        assertEquals("연결 안 됨", DeviceChoice.stateText(false, false))
    }
}
