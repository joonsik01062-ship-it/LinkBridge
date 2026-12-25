package app.linkbridge.ui

import app.linkbridge.ui.PairSection.ADD_TOGGLE
import app.linkbridge.ui.PairSection.MINE
import app.linkbridge.ui.PairSection.PENDING
import app.linkbridge.ui.PairSection.REGISTER
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FirstUseTest {
    @Test fun `등록이 없으면 등록이 먼저, 있으면 내 노트북이 맨 위고 등록은 접는다`() {
        assertEquals(listOf(REGISTER), pairHomeSections(0, 0, false))
        assertEquals(listOf(MINE, ADD_TOGGLE), pairHomeSections(1, 0, false))
        assertEquals(listOf(MINE, ADD_TOGGLE, REGISTER), pairHomeSections(1, 0, true))
        assertEquals(listOf(MINE, PENDING, ADD_TOGGLE), pairHomeSections(1, 1, false))
        assertEquals(listOf(REGISTER, PENDING), pairHomeSections(0, 1, false))
    }

    @Test fun `등록 성공 안내는 노트북에서 켤 스위치 이름을 그대로 말한다`() {
        val xml = File("src/main/res/values/strings.xml").readText()
        for (name in listOf("pair_ok_msg", "pair_ok_msg_noack")) {
            val text = xml.substringAfter("<string name=\"$name\">").substringBefore("</string>")
            assertTrue(LaptopLabels.SCREEN in text && "[${LaptopLabels.TAB_CONTROL}]" in text, name)
        }
    }
}
