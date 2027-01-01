package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class ScreenPartsTest {
    private fun part(flags: Int, vararg b: Int) = byteArrayOf(flags.toByte(), *b.map { it.toByte() }.toByteArray())

    @Test
    fun joinsPartsAndDropsBrokenOnes() {
        val p = ScreenParts()
        assertNull(p.add(part(1, 1, 2)))
        assertNull(p.add(part(0, 3)))
        assertContentEquals(byteArrayOf(1, 2, 3, 4), p.add(part(2, 4)))
        assertNull(p.add(part(2, 9)), "첫 조각 없이 온 것은 버린다")
        assertContentEquals(byteArrayOf(5), p.add(part(3, 5)))
        assertNull(p.add(part(1, 6)))
        assertContentEquals(byteArrayOf(7), p.add(part(3, 7)), "새 첫 조각이 오면 옛 것은 버린다")
    }

    @Test
    fun refusesOversize() {
        val p = ScreenParts()
        assertNull(p.add(ByteArray(900_000).also { it[0] = 1 }))
        assertNull(p.add(ByteArray(900_000).also { it[0] = 2 }))
    }
}
