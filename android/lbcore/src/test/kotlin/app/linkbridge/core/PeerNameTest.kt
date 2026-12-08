package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PeerNameTest {
    @Test
    fun removesControlBidiZeroWidthAndLineSeparators() {
        assertEquals("ab", PeerName.sanitize("a\u0000\u0007\u001b\u007f\u0085b"))
        assertEquals("ab", PeerName.sanitize("a‪‫‬‭‮b"))
        assertEquals("ab", PeerName.sanitize("a⁦⁧⁨⁩b"))
        assertEquals("ab", PeerName.sanitize("a​‌‍‎‏b﻿"))
        assertEquals("ab", PeerName.sanitize("a  b"))
        assertEquals("a b", PeerName.sanitize("  a b  "))
        assertEquals("내 노트북", PeerName.sanitize("내 노트북"))
    }

    @Test
    fun cutsAt64BytesOnCharacterBoundary() {
        // 한글 3바이트 x 21 = 63, 22번째는 66바이트가 되므로 21자만
        assertEquals(21, PeerName.sanitize("가".repeat(30)).length)
        assertEquals(64, PeerName.sanitize("a".repeat(100)).length)
        // 서로게이트 쌍(4바이트): 62바이트 + 이모지(4) = 66 > 64 이므로 이모지는 통째로 빠진다(반쪽이 남지 않는다)
        val s = PeerName.sanitize("a".repeat(62) + "😀")
        assertEquals("a".repeat(62), s)
        val t = PeerName.sanitize("a".repeat(60) + "😀😀")
        assertEquals(60 + 2, t.length) // 이모지 1개(UTF-16 2칸, 4바이트)
        assertTrue(t.toByteArray(Charsets.UTF_8).size <= 64)
        assertTrue(Character.isSurrogatePair(t[60], t[61]))
        // 짝 없는 서로게이트는 버린다
        assertEquals("ab", PeerName.sanitize("a\uD83Db"))
    }

    @Test
    fun emptyBecomesFallbackForDisplay() {
        assertEquals(PeerName.FALLBACK, PeerName.display("‮​"))
    }

    @Test
    fun phoneGenericNameDoesNotUseUserSetName() {
        assertEquals("Galaxy SM-S918N", PeerName.phoneGenericName("samsung", "SM-S918N"))
        assertEquals("Pixel 8", PeerName.phoneGenericName("Google", "Pixel 8").removePrefix("Google ").let { it })
        assertEquals("Android", PeerName.phoneGenericName(null, null))
        val long = PeerName.phoneGenericName("samsung", "가".repeat(40))
        assertTrue(long.toByteArray(Charsets.UTF_8).size <= 64)
    }
}
