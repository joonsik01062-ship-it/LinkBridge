package app.linkbridge.core

import app.linkbridge.core.TypingDiff.Op
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TypingDiffTest {
    /** 노트북 쪽 글 상자 흉내: 커서는 늘 끝. */
    private fun apply(doc: String, ops: List<Op>): String {
        val b = StringBuilder(doc)
        for (o in ops) when (o) {
            Op.Backspace -> if (b.isNotEmpty()) b.delete(b.offsetByCodePoints(b.length, -1), b.length)
            Op.Enter -> b.append('\n')
            Op.Tab -> b.append('\t')
            is Op.Text -> b.append(o.s)
        }
        return b.toString()
    }

    private fun follow(steps: List<String>) {
        var sent = ""; var doc = ""
        for (s in steps) { doc = apply(doc, TypingDiff.diff(sent, s)); sent = s; assertEquals(s, doc) }
    }

    @Test fun `한글 조합 중 글자는 지우고 다시 친다`() {
        assertEquals(listOf(Op.Backspace, Op.Text("하")), TypingDiff.diff("ㅎ", "하"))
        assertEquals(listOf(Op.Backspace, Op.Text("하")), TypingDiff.diff("한", "하"))
        follow(listOf("ㅎ", "하", "한", "한ㄱ", "한그", "한글", "한긇", "한그ㄹ", "한그", ""))
    }

    @Test fun `중간 수정과 자동완성 교체는 바뀐 뒤쪽을 다시 친다`() {
        assertEquals(List(3) { Op.Backspace } + Op.Text("Xcd"), TypingDiff.diff("abbcd", "abXcd"))
        follow(listOf("teh", "the ", "the cat", "a the cat", "a the dog"))
    }

    @Test fun `붙여넣기는 256자씩 나누고 이모지를 반으로 자르지 않는다`() {
        val long = "가".repeat(255) + "😀" + "나".repeat(300)
        val ops = TypingDiff.diff("", long)
        assertTrue(ops.all { it is Op.Text && it.s.length <= TypingDiff.MAX_TEXT && !Character.isHighSurrogate(it.s.last()) })
        assertEquals(long, apply("", ops))
    }

    @Test fun `이모지는 한 번의 지우기이고 같은 앞 서로게이트로 갈라지지 않는다`() {
        assertEquals(listOf(Op.Backspace), TypingDiff.diff("a😀", "a"))
        assertEquals(listOf(Op.Backspace, Op.Text("😁")), TypingDiff.diff("😀", "😁"))
    }

    @Test fun `줄바꿈과 탭은 키로 보내고 다른 제어 문자는 버린다`() {
        assertEquals(listOf(Op.Text("a"), Op.Enter, Op.Text("b"), Op.Tab), TypingDiff.type("a\r\nb\t\u0001"))
    }

    @Test fun `묶음은 32개 이하이고 순서가 유지된다`() {
        val ops = TypingDiff.diff("x".repeat(80), "y")
        val b = TypingDiff.batches(ops)
        assertTrue(b.all { it.size <= TypingDiff.MAX_EVENTS })
        assertEquals(ops.map { TypingDiff.event(it).toString() }, b.flatten().map { it.toString() })
    }
}
