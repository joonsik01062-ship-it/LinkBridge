package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals

class VoiceEndpointTest {
    private fun frame(level: Int) = ByteArray(3200) { i -> val v = if (i / 2 % 2 == 0) level else -level; (if (i % 2 == 0) v and 0xff else v shr 8 and 0xff).toByte() }

    /** 100ms 조각들을 넣고 몇 번째에서 끝났는지(안 끝나면 0). */
    private fun end(vararg parts: Pair<Int, Int>): Int {
        val e = VoiceEndpoint()
        var n = 0
        for ((level, times) in parts) repeat(times) { n++; val f = frame(level); if (e.hear(f, f.size)) return n }
        return 0
    }

    @Test fun `말이 끝나고 1초 조용하면 끝`() = assertEquals(23, end(100 to 5, 3000 to 8, 100 to 40))
    @Test fun `말하는 중의 짧은 쉼은 끝이 아니다`() = assertEquals(0, end(100 to 5, 3000 to 5, 100 to 7, 3000 to 5, 100 to 9))
    @Test fun `아무 말이 없으면 끝내지 않고 계속 기다린다`() = assertEquals(0, end(100 to 600))
    @Test fun `톡 치는 소리가 드문드문 나도 말이 시작된 것이 아니다`() {
        val e = VoiceEndpoint()
        repeat(20) { e.hear(frame(3000), 3200); repeat(8) { e.hear(frame(100), 3200) } }
        assertEquals(false, e.started)
    }
    @Test fun `마이크가 켜질 때의 빈 소리 뒤에 방 소음이 있어도 끝을 찾는다`() = assertEquals(25, end(0 to 2, 300 to 5, 3000 to 8, 300 to 40))
    @Test fun `빈 소리 뒤 방 소음만으로는 말이 시작되지 않는 크기를 배운다`() {
        val e = VoiceEndpoint()
        repeat(2) { e.hear(frame(0), 3200) }
        repeat(100) { e.hear(frame(150), 3200) }
        repeat(100) { e.hear(frame(300), 3200) }
        assertEquals(false, e.started)
    }
    @Test fun `처음부터 말해도 끝을 찾는다`() = assertEquals(18, end(3000 to 8, 100 to 40))
    @Test fun `시끄러워 조용해지지 않아도 15초쯤이면 끝`() = assertEquals(true, end(100 to 3, 3000 to 300) in 150..160)
    @Test fun `문턱을 올리면 작은 헛소리에는 안 켜지고 보통 말소리에는 켜진다`() {
        val e = VoiceEndpoint(floor = 10_000.0)
        repeat(5) { e.hear(frame(50), 3200) }
        repeat(10) { e.hear(frame(400), 3200) }
        assertEquals(false, e.started)
        repeat(3) { e.hear(frame(1500), 3200) }
        assertEquals(true, e.started)
    }
    @Test fun `올린 문턱은 오래 조용하면 되돌아온다`() {
        val e = VoiceEndpoint(floor = VoiceEndpoint.FLOOR_MAX)
        repeat(210) { e.hear(frame(50), 3200) }
        repeat(3) { e.hear(frame(400), 3200) }
        assertEquals(true, e.started)
    }

    // ── 옆에서 소리가 계속 날 때(지어낸 음량) ──
    @Test fun `영상 소리가 계속 나도 큰 목소리가 끝나면 1초 뒤 끝`() = assertEquals(40, end(800 to 20, 4000 to 10, 800 to 100))
    @Test fun `영상 소리가 출렁여도 끝을 찾는다`() {
        val tv = Array(40) { (if (it % 2 == 0) 500 else 900) to 1 }
        assertEquals(30, end(600 to 10, 4000 to 10, *tv))
    }
    @Test fun `영상이 오래 난 뒤에 말해도 15초 제한에 말이 잘리지 않는다`() = assertEquals(180, end(800 to 140, 4000 to 30, 800 to 100))
    @Test fun `조용한 방에서 뒤를 조금 작게 말해도 끝이 아니다`() = assertEquals(0, end(100 to 5, 4000 to 8, 2000 to 30))
    @Test fun `톡 한 번 크게 친 소리 때문에 보통 말이 끊기지 않는다`() = assertEquals(0, end(100 to 5, 20000 to 1, 2000 to 40))
    @Test fun `영상 소리가 목소리만큼 크면 끝을 못 가려 15초까지 간다`() = assertEquals(true, end(3000 to 10, 4000 to 10, 3000 to 200) in 150..170)

    @Test fun `끝맺은 시킴말이면 0점3초만 조용해도 끝`() {
        val e = VoiceEndpoint()
        repeat(8) { e.hear(frame(3000), 3200) }
        e.quick = true
        assertEquals(listOf(false, false, true), List(3) { e.hear(frame(100), 3200) })
    }
    @Test fun `그리고에서 쉬면 2초까지 기다린다`() {
        val e = VoiceEndpoint()
        repeat(8) { e.hear(frame(3000), 3200) }
        e.open = true
        assertEquals(List(19) { false } + true, List(20) { e.hear(frame(100), 3200) })
    }
    @Test fun `그리고를 붙인 말은 일찍 끊지 않고 뒷말을 기다린다`() {
        for (t in listOf("소리 줄여 줘 그리고", "아래로 내려 그다음에", "소리 줄여 줘 그리고 아래로 내려")) assertEquals(false, VoiceEndpoint.quickWords(t), t)
        assertEquals(true, VoiceEndpoint.dangling("설정 눌러 줘 그리고"))
        for (t in listOf("설정 눌러 줘", "설정 눌러 줘 그리고 창 내려", "그리고리 열어 줘")) assertEquals(false, VoiceEndpoint.dangling(t), t)
    }
    @Test fun `일찍 끊는 말은 끝맺은 가벼운 시킴말만`() {
        for (t in listOf("소리 줄여 줘", "아래로 내려", "이지스 유튜브 열어 줘")) assertEquals(true, VoiceEndpoint.quickWords(t), t)
        for (t in listOf("유튜브 열어", "유튜브 열고", "창 닫아 줘", "노트북 꺼 줘", "안녕하세요 써 줘", "그거 있잖아 해 줘", "소리")) assertEquals(false, VoiceEndpoint.quickWords(t), t)
    }
}
