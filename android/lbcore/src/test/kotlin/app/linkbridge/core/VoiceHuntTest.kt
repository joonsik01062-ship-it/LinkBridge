package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VoiceHuntTest {
    private fun run(t: String, ctx: VoiceContext = VoiceContext()) = VoiceRoute.route(listOf(t), ctx).result
    private fun show(t: String, ctx: VoiceContext = VoiceContext()) = (run(t, ctx) as? VoiceResult.Do)?.steps?.joinToString(" + ") { listOfNotNull(it.op.name, it.s?.replace('\n', '/')).joinToString(":") }
    private fun table(vararg rows: Pair<String, String?>) = assertEquals(rows.joinToString("\n") { "${it.first} => ${it.second}" }, rows.joinToString("\n") { "${it.first} => ${show(it.first)}" })

    @Test fun mouseEndsCellsAndDoubleClick() {
        table(
            "마우스 맨 위로" to "MOUSE_MOVE:up + MOUSE_MOVE:up", "마우스 맨 왼쪽으로" to "MOUSE_MOVE:left + MOUSE_MOVE:left",
            "마우스 위로 세 칸" to "MOUSE_MOVE:up", "위로 세 칸" to "SCROLL:up", "맨 위로" to "SCROLL:top", "두 번 눌러" to null,
        )
        val moved = VoiceContext(last = listOf(VoiceStep(VoiceOp.MOUSE_MOVE, "up", 100)))
        assertEquals("MOUSE_MOVE:up", show("위로 세 칸", moved))
        for (t in listOf("두 번 눌러", "두번 눌러 줘", "이지스 두 번 눌러")) assertEquals("MOUSE:double", show(t, moved), t)
        assertEquals("CLICK:새 창", show("새 창 클릭해"))
        // 이름을 붙이면 VoiceRoute.split 이 "이어서"를 떼어 낸다(대화팀 파일): 그때까지는 이름 없는 말만 본다.
        for (t in listOf("이어서 보기 눌러", "이어서 보기 버튼 눌러 줘")) assertEquals("CLICK:이어서 보기", show(t), t)
    }

    @Test fun musingNeverShutsDownOrCloses() {
        for (t in listOf("컴퓨터 꺼야지", "아 컴퓨터 꺼야지", "노트북 꺼야지", "이따 컴퓨터 꺼야지", "창 닫아야지", "탭 다 닫아야지", "탭 닫아야지", "컴퓨터 꺼 달라고", "컴퓨터 끄라니까"))
            for (x in listOf(t, "이지스 $t")) assertNull(show(x), x)
    }

    @Test fun closingWithoutSaving() {
        val drop = "WIN_CLOSE + CLICK:저장 안 함"
        for (t in listOf("창 닫아 저장 안 하고", "창 닫아 저장하지 말고", "창 닫고 저장 안 함", "창 닫고 저장 안 함 눌러", "창 닫고 저장하지 마", "저장 안 하고 창 닫아",
            "저장하지 말고 창 닫아", "저장하지 말고 닫아 줘", "창 닫아줘 저장은 하지 말고", "창 닫아 저장은 안 해", "저장 없이 창 닫아", "닫아 창 저장하지 말고"))
            for (x in listOf(t, "이지스 $t")) assertEquals(drop, show(x), x)
        assertEquals("WIN_CLOSE:메모장 + CLICK:저장 안 함", show("메모장 닫아 저장 안 하고"))
        for (t in listOf("저장 안 하면 창 닫아", "창 닫아 저장 안 했어", "창 닫아 저장 안 하고 싶은데", "저장 안 하고 꺼", "저장하지 마", "저장 안 해", "창 닫지 마", "창 닫아 저장 안 해?"))
            assertNull(show(t), t)
        table("저장 안 함 눌러" to "CLICK:저장 안 함", "저장하고 창 닫아" to "EDIT:save + WIN_CLOSE", "창 닫아 저장하고" to null, "닫아 저장하고" to null)
    }

    @Test fun verbFirstAndFillers() = table(
        "닫아 창" to "WIN_CLOSE", "닫아 이 창" to "WIN_CLOSE", "닫아 줘 창" to "WIN_CLOSE", "내려 창" to "WIN_MIN", "최소화 창" to "WIN_MIN",
        "닫아 탭" to "TAB_CLOSE", "눌러 확인 버튼" to "CLICK:확인", "열어 메모장" to "OPEN:메모장", "켜 크롬" to "OPEN:크롬",
        "야 너 유튜브 열어" to "OPEN:유튜브", "탭 새로고침" to "RELOAD",
    )

    @Test fun mouseTalkIsNotAButtonName() = table(
        "마우스 가운데로 가서 눌러" to "MOUSE_CELL:20,13 + MOUSE:left", "마우스 옮겨서 클릭" to null, "어어 클릭" to "MOUSE:left", "길게 눌러" to null,
        "아래로 내리고 클릭" to "SCROLL:down + MOUSE:left", "마우스 오른쪽 위로" to "MOUSE_MOVE:right + MOUSE_MOVE:up", "마우스 살짝 아래" to "MOUSE_MOVE:down",
    )

    @Test fun searchKeepsItsFirstWord() = table(
        "그 겨울 검색해 줘" to "SEARCH:그 겨울", "그 여자 그 남자 검색해 줘" to "SEARCH:그 여자 그 남자", "그 해 여름 검색해" to "SEARCH:그 해 여름",
        "이제 만나러 갑니다 검색해 줘" to "SEARCH:이제 만나러 갑니다",
    )

    @Test fun markingAWindowImportant() {
        table("이 창 중요해" to "IMPORTANT:on", "이 탭 중요해" to "IMPORTANT:on", "중요 표시 풀어 줘" to "IMPORTANT:off", "이거 중요해" to null, "이 창 중요해?" to null)
        assertEquals("IMPORTANT:on", show("이지스 이 창 중요해"))
    }

    @Test fun moreAndOppositeFollowTheLastLightAction() {
        val after = VoiceContext(last = listOf(VoiceStep(VoiceOp.VOL, "up")))
        assertEquals("VOL:up", show("더", after)); assertEquals("VOL:up", show("조금 더", after)); assertEquals("VOL:down", show("반대로", after))
        assertNull(show("더")); assertNull(show("더", VoiceContext(last = listOf(VoiceStep(VoiceOp.WIN_CLOSE)))))
    }
}
