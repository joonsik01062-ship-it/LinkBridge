package app.linkbridge.core

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceNoteTest {
    private fun List<ByteArray>.words() = map { it.toString(Charsets.UTF_8) }

    @Test
    fun answersGoToTheLaptopOnlyWhenSoundIsOff() {
        val s = VoiceNote.Sender()
        assertEquals(listOf("{\"listening\":true}"), s.next(true, true, "네", 0).words())
        assertEquals(emptyList<String>(), s.next(true, true, "네", 1_000).words())
        assertEquals(listOf("{\"text\":\"네\"}"), s.next(true, false, "네", 2_000).words())
        assertEquals(emptyList<String>(), s.next(true, false, "네", 3_000).words())
        assertEquals(emptyList<String>(), s.next(true, false, "", 4_000).words())
        assertEquals(listOf("{\"text\":\"네\"}"), s.next(true, false, "네", 5_000).words())
        assertEquals(listOf("{\"text\":\"\"}"), s.next(true, true, "네", 6_000).words())
    }

    @Test
    fun listeningIsToldAgainAndTurnedOff() {
        val s = VoiceNote.Sender()
        s.next(true, true, "", 0)
        assertEquals(listOf("{\"listening\":true}"), s.next(true, true, "", VoiceNote.BEAT_MS).words())
        assertEquals(listOf("{\"listening\":false}"), s.next(false, true, "", VoiceNote.BEAT_MS + 1).words())
        assertEquals(emptyList<String>(), s.next(false, true, "", 10 * VoiceNote.BEAT_MS).words())
    }

    @Test
    fun longAnswersAreCut() {
        val body = VoiceNote.text("가".repeat(700)).toString(Charsets.UTF_8)
        assertEquals("{\"text\":\"" + "가".repeat(600) + "…\"}", body)
    }
}
