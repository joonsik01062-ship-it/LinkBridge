package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PocketTest {
    private fun ok(a: Pocket.Added) = (a as Pocket.Added.Ok).state
    private fun no(a: Pocket.Added) = (a as Pocket.Added.No).why

    @Test fun `담기와 종류 구분`() {
        var s = ok(Pocket.add(Pocket.EMPTY, "기본", "  메모입니다  ", 1))
        s = ok(Pocket.add(s, "기본", "https://example.com/a", 2))
        val items = s.bag("기본")!!.items
        assertEquals(listOf("메모입니다", "https://example.com/a"), items.map { it.text })
        assertEquals(listOf(Pocket.Type.TEXT, Pocket.Type.LINK), items.map { it.type })
        assertEquals(listOf(1L, 2L), items.map { it.id })
    }

    @Test fun `비밀번호 같은 글은 담지 않는다`() {
        for (t in listOf("내 비밀번호는 abc", "password: 1234", "OTP 123456", "인증번호 482910", "ghp1234567890abcdefghijklmnop", "-----BEGIN PRIVATE KEY-----"))
            assertEquals(Pocket.Reject.SECRET, no(Pocket.add(Pocket.EMPTY, "기본", t, 1)), t)
        // 일반 글·긴 주소는 담긴다
        ok(Pocket.add(Pocket.EMPTY, "기본", "pinterest 에서 본 사진", 1))
        ok(Pocket.add(Pocket.EMPTY, "기본", "https://example.com/very/long/path/with/abc123def456ghi789", 1))
    }

    @Test fun `빈 글 긴 글 제어문자 가득 참 없는 주머니`() {
        assertEquals(Pocket.Reject.EMPTY, no(Pocket.add(Pocket.EMPTY, "기본", "   ", 1)))
        assertEquals(Pocket.Reject.TOO_LONG, no(Pocket.add(Pocket.EMPTY, "기본", "가".repeat(4001), 1)))
        assertEquals(Pocket.Reject.CONTROL, no(Pocket.add(Pocket.EMPTY, "기본", "a\u0001b", 1)))
        assertEquals(Pocket.Reject.NO_BAG, no(Pocket.add(Pocket.EMPTY, "없음", "a", 1)))
        var s = Pocket.EMPTY
        for (i in 0 until Pocket.MAX_ITEMS) s = ok(Pocket.add(s, "기본", "항목 $i", 1))
        assertEquals(Pocket.Reject.FULL, no(Pocket.add(s, "기본", "하나 더", 1)))
    }

    @Test fun `지운 항목은 남지 않고 id는 다시 쓰지 않는다`() {
        var s = ok(Pocket.add(Pocket.EMPTY, "기본", "a", 1))
        s = ok(Pocket.add(s, "기본", "b", 2))
        s = Pocket.remove(s, "기본", 1)
        assertEquals(listOf("b"), s.bag("기본")!!.items.map { it.text })
        s = ok(Pocket.add(s, "기본", "c", 3))
        assertEquals(listOf(2L, 3L), s.bag("기본")!!.items.map { it.id })
        assertTrue(Pocket.clear(s, "기본").bag("기본")!!.items.isEmpty())
    }

    @Test fun `과제별 주머니와 자동 삭제`() {
        var s = Pocket.addBag(Pocket.EMPTY, " 수학 과제 ")!!
        assertNull(Pocket.addBag(s, "수학 과제"))
        assertNull(Pocket.addBag(s, "  "))
        s = ok(Pocket.add(s, "수학 과제", "old", 0))
        s = ok(Pocket.add(s, "수학 과제", "new", 5 * 86_400_000L))
        s = Pocket.setExpire(s, "수학 과제", 7)
        s = ok(Pocket.add(Pocket.setExpire(s, "기본", 1), "기본", "오래된", 0))
        val later = Pocket.expire(s, 8 * 86_400_000L)
        assertEquals(listOf("new"), later.bag("수학 과제")!!.items.map { it.text })
        assertTrue(later.bag("기본")!!.items.isEmpty())
        assertEquals(0, Pocket.setExpire(s, "기본", 5).bag("기본")!!.expireDays) // 모르는 값은 끔
        // 마지막 주머니는 지우면 비워지기만 한다
        assertEquals(1, Pocket.removeBag(Pocket.EMPTY, "기본").bags.size)
        assertEquals(1, Pocket.removeBag(s, "수학 과제").bags.size)
    }

    @Test fun `전체 순서대로 붙이기`() {
        var s = ok(Pocket.add(Pocket.EMPTY, "기본", "첫째", 1))
        s = ok(Pocket.add(s, "기본", "둘째", 2))
        assertEquals("첫째\n둘째", Pocket.joinAll(s.bag("기본")!!))
        assertNull(Pocket.joinAll(Pocket.EMPTY.bags[0]))
    }

    @Test fun `저장 왕복과 깨진 저장`() {
        var s = Pocket.addBag(Pocket.EMPTY, "과제")!!
        s = ok(Pocket.add(s, "과제", "한글\n줄바꿈 \"따옴표\"", 7))
        s = Pocket.setExpire(s, "과제", 30)
        assertEquals(s, Pocket.decode(Pocket.encode(s)))
        assertEquals(Pocket.EMPTY, Pocket.decode("깨짐"))
        assertEquals(Pocket.EMPTY, Pocket.decode(null))
    }
}

class PocketImageTest {
    private fun base() = Pocket.EMPTY

    @Test fun imageLimitsAndRoundtrip() {
        var s = base()
        val r = Pocket.addImage(s, "기본", 800, 600, 1000, 5)
        s = (r as Pocket.Added.Ok).state
        assertEquals(Pocket.Type.IMAGE, r.item.type)
        assertEquals("img_1.png", Pocket.imageFileName(r.item.id))
        val s2 = Pocket.decode(Pocket.encode(s))
        assertEquals(1000L, s2.bags[0].items[0].size)
        assertEquals(setOf(1L), Pocket.imageIds(s2))
        assertTrue(Pocket.addImage(s, "기본", 1, 1, Pocket.MAX_IMAGE_BYTES + 1L, 5) is Pocket.Added.No)
        assertTrue(Pocket.addImage(s, "없음", 1, 1, 10, 5) is Pocket.Added.No)
        repeat(Pocket.MAX_IMAGES_PER_BAG - 1) { s = (Pocket.addImage(s, "기본", 1, 1, 10, 5) as Pocket.Added.Ok).state }
        assertEquals(Pocket.Reject.TOO_MANY_IMAGES, (Pocket.addImage(s, "기본", 1, 1, 10, 5) as Pocket.Added.No).why)
    }

    @Test fun totalCapAcrossBagsAndExpireAndJoin() {
        var s = Pocket.addBag(base(), "둘")!!
        val big = Pocket.MAX_IMAGE_BYTES.toLong()
        var n = 0
        while (true) {
            val bag = if (n % 2 == 0) "기본" else "둘"
            val r = Pocket.addImage(s, bag, 10, 10, big, 5)
            if (r is Pocket.Added.No) { assertEquals(Pocket.Reject.IMAGE_TOTAL_FULL, r.why); break }
            s = (r as Pocket.Added.Ok).state; n++
            assertTrue(n < 30)
        }
        assertEquals(10, n)
        s = Pocket.setExpire(s, "기본", 1)
        val e = Pocket.expire(s, 5 + 2 * 86_400_000L)
        assertEquals(setOf<Long>(), Pocket.imageIds(e).intersect(s.bags[0].items.map { it.id }.toSet()))
        val t = (Pocket.add(base(), "기본", "글 하나", 1) as Pocket.Added.Ok).state
        val t2 = (Pocket.addImage(t, "기본", 3, 3, 10, 2) as Pocket.Added.Ok).state
        assertEquals("글 하나", Pocket.joinAll(t2.bags[0]))
    }

    @Test fun badImageEntryInStorageIsDropped() {
        val bad = """{"next":3,"bags":[{"n":"기본","x":0,"i":[{"id":1,"t":"그림 1×1","a":0,"k":"img","s":999999999},{"id":2,"t":"글","a":0}]}]}"""
        val s = Pocket.decode(bad)
        assertEquals(1, s.bags[0].items.size)
        assertEquals(Pocket.Type.TEXT, s.bags[0].items[0].type)
    }

    @Test fun preflightGateBlocksOnFailOnly() {
        val ok = Preflight.sendGate(listOf(Preflight.Finding(Preflight.Severity.MANUAL, "직접 확인")))
        assertTrue(!ok.blocked)
        val no = Preflight.sendGate(listOf(Preflight.Finding(Preflight.Severity.FAIL, "학번 없음", 3), Preflight.Finding(Preflight.Severity.WARN, "알림")))
        assertTrue(no.blocked)
        assertEquals(listOf("3번째 줄: 학번 없음"), no.reasons)
    }
}
