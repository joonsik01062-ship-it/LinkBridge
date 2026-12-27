package app.linkbridge.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 링 글자: TalkBack 은 이름부터, 칸에는 그림 한 줄 + 짧은 이름 두 줄, 모든 항목이 돌리지 않고 한 번에 보인다. */
class RingTextTest {
    private val stubs = listOf(object : RingHost {}, object : RingHost {
        override fun uniConsentPending() = true
        override fun padReason() = "허용필요"
        override fun tiltOn() = true
        override fun audioRunning() = true
    })

    private fun levels(): List<List<DialAction>> = stubs.flatMap { h ->
        RingMode.entries.flatMap { m ->
            fun all(l: List<DialAction>): List<List<DialAction>> = listOf(l) + l.filterIsInstance<DialAction.Group>().flatMap { all(it.children()) }
            all(RingCatalog.build(m, h))
        }
    }

    @Test fun `어느 단계든 9칸을 넘지 않는다`() {
        for (l in levels()) assertTrue(l.size <= DialModel.SLOTS, l.map { it.id }.toString())
    }

    @Test fun `이름 한 줄은 5자까지이고 칸 글은 세 줄까지다`() {
        for (a in levels().flatten()) {
            for (line in a.label().split("\n")) assertTrue(DialModel.spokenName(line).length <= 6 && DialModel.spokenName(line).count { it != ' ' } <= 5, "${a.id}: $line")
            for (on in listOf(false, true)) assertTrue(DialModel.tileText(a, on).split("\n").size <= 3, "${a.id}: ${DialModel.tileText(a, on)}")
        }
    }

    @Test fun `읽어 주기는 이름이 먼저이고 그림 문자는 읽지 않는다`() {
        val on = DialAction.Toggle("x", { "✋\n손짓·\n카메라" }, "설명", { true }, {})
        assertEquals("손짓·카메라, 켜짐. 설명", DialModel.spoken(on, true))
        assertEquals("복사. 복사 (Ctrl+C)", DialModel.spoken(RingCatalog.editKeys().first(), false))
    }

    @Test fun `켜짐은 색 말고 표시로도 알 수 있다`() {
        val a = DialAction.Toggle("x", { "소리\n끄기" }, "설명", { true }, {})
        assertEquals("✓\n소리\n끄기", DialModel.tileText(a, true))
        assertEquals("소리\n끄기", DialModel.tileText(a, false))
    }
}
