package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatchATest {
    private val sq = listOf(
        Cutout.Pt(2f, 2f), Cutout.Pt(6f, 2f), Cutout.Pt(10f, 2f), Cutout.Pt(10f, 6f),
        Cutout.Pt(10f, 10f), Cutout.Pt(6f, 10f), Cutout.Pt(2f, 10f), Cutout.Pt(2f, 6f),
    )

    @Test fun insideBasics() {
        assertTrue(Cutout.inside(sq, 5f, 5f))
        assertFalse(Cutout.inside(sq, 11f, 5f))
        assertFalse(Cutout.inside(sq, 1f, 1f))
    }

    @Test fun cutMakesOutsideTransparentAndCrops() {
        val w = 12; val h = 12
        val img = IntArray(w * h) { 0xFF112233.toInt() }
        val r = assertNotNull(Cutout.cut(img, w, h, sq))
        assertEquals(9, r.width) // x 2..10
        assertEquals(9, r.height)
        assertEquals(0xFF112233.toInt(), r.argb[4 * r.width + 4])
        // 윤곽 상자 모서리 바로 안쪽도 사각형이라 불투명, 삼각형 윤곽이면 모서리가 투명이어야 한다
        val tri = listOf(Cutout.Pt(2f, 10f), Cutout.Pt(4f, 8f), Cutout.Pt(6f, 4f), Cutout.Pt(6f, 2f), Cutout.Pt(8f, 4f), Cutout.Pt(10f, 8f), Cutout.Pt(10f, 10f), Cutout.Pt(6f, 10f))
        val t = assertNotNull(Cutout.cut(img, w, h, tri))
        assertEquals(0, t.argb[0] ushr 24) // 왼쪽 위 모서리는 바깥
        assertEquals(0xFF, t.argb[(t.height - 2) * t.width + t.width / 2] ushr 24)
    }

    @Test fun cutRejectsShortOrTinyOutline() {
        val img = IntArray(100)
        assertNull(Cutout.cut(img, 10, 10, sq.take(5)))
        val dot = List(8) { Cutout.Pt(3f, 3f) }
        assertNull(Cutout.cut(img, 10, 10, dot))
        assertNull(Cutout.cut(IntArray(3), 10, 10, sq))
    }

    @Test fun fitAndMapping() {
        assertEquals(1000 to 500, Cutout.fitSize(1000, 500, 2048))
        assertEquals(1024 to 512, Cutout.fitSize(4000, 2000, 1024))
        // 100x50 그림이 200x200 칸에 그려지면 배율 2, 세로 오프셋 50
        val p = assertNotNull(Cutout.toImage(100f, 100f, 200f, 200f, 100, 50))
        assertEquals(50f, p.x); assertEquals(25f, p.y)
        assertNull(Cutout.toImage(100f, 10f, 200f, 200f, 100, 50)) // 그림 위쪽 여백
        assertNull(Cutout.toImage(1f, 1f, 0f, 200f, 100, 50))
    }

    @Test fun averageColor() {
        val w = 5; val h = 5
        val img = IntArray(w * h) { 0xFF000000.toInt() }
        img[12] = 0xFFFFFFFF.toInt() // 가운데 한 점
        val c = assertNotNull(ColorPick.average(img, w, h, 2, 2, 1)) // 3x3 중 1개 흰색 -> 28.33 -> 28
        assertEquals(ColorPick.Rgb(28, 28, 28), c)
        assertEquals("#1C1C1C", c.hex())
        assertEquals("rgb(28, 28, 28)", c.rgbText())
        // 가장자리: 잘라서 계산
        assertNotNull(ColorPick.average(img, w, h, 0, 0, 3))
        // 전부 투명이면 null
        assertNull(ColorPick.average(IntArray(w * h), w, h, 2, 2, 1))
        assertNull(ColorPick.average(img, w, h, 2, 2, -1))
    }

    @Test fun colorName() {
        assertEquals("빨강", ColorPick.nearestName(ColorPick.Rgb(230, 20, 20)))
        assertEquals("흰색", ColorPick.nearestName(ColorPick.Rgb(250, 250, 250)))
        assertEquals("검정", ColorPick.nearestName(ColorPick.Rgb(5, 5, 5)))
    }

    private val a = ObjectShortcut.Item("lb:desk", "책상 사이트", ObjectShortcut.Act.OPEN_URL, "https://example.com/a")

    @Test fun shortcutCheck() {
        assertNull(ObjectShortcut.check(a.code, a.label, a.act, a.value))
        assertNotNull(ObjectShortcut.check("", "x", a.act, a.value))
        assertNotNull(ObjectShortcut.check("c", "", a.act, a.value))
        assertNotNull(ObjectShortcut.check("c", "x", ObjectShortcut.Act.OPEN_URL, "javascript:alert(1)"))
        assertNotNull(ObjectShortcut.check("c", "x", ObjectShortcut.Act.COPY_TEXT, ""))
    }

    @Test fun shortcutAddMatchRemove() {
        var l = ObjectShortcut.add(emptyList(), a)
        l = ObjectShortcut.add(l, a.copy(label = "새 이름"))
        assertEquals(1, l.size); assertEquals("새 이름", l[0].label)
        assertNull(ObjectShortcut.match(l, "lb:other"))
        assertNull(ObjectShortcut.match(l, null))
        assertNull(ObjectShortcut.match(l, "lb:desk ")) // 정확히 같아야 한다
        assertNotNull(ObjectShortcut.match(l, "lb:desk"))
        assertEquals(l, ObjectShortcut.add(l, a.copy(code = "z", value = "ftp://x"))) // 검사 실패는 무시
        assertTrue(ObjectShortcut.remove(l, "lb:desk").isEmpty())
    }

    @Test fun shortcutLimitAndRoundTrip() {
        var l = emptyList<ObjectShortcut.Item>()
        for (i in 1..ObjectShortcut.MAX_ITEMS) l = ObjectShortcut.add(l, ObjectShortcut.Item("c$i", "n$i", ObjectShortcut.Act.COPY_TEXT, "t$i"))
        assertEquals(ObjectShortcut.MAX_ITEMS, l.size)
        assertEquals(l, ObjectShortcut.add(l, ObjectShortcut.Item("new", "n", ObjectShortcut.Act.COPY_TEXT, "t"))) // 가득 차면 안 늘림
        assertEquals(ObjectShortcut.MAX_ITEMS, ObjectShortcut.add(l, l[3].copy(value = "바뀜")).size) // 같은 QR 대체는 가능
        val back = ObjectShortcut.decode(ObjectShortcut.encode(l))
        assertEquals(l, back)
        assertTrue(ObjectShortcut.decode("깨진 글").isEmpty())
        assertTrue(ObjectShortcut.decode(null).isEmpty())
    }
}
