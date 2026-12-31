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
    fun nothingShownOnThePhoneIsLeftOut() {
        val s = VoiceNote.Sender()
        val sent = s.next(true, false, "네, 유튜브를 열겠습니다.", 0, "이지스 유튜브 열어", false, "이미 유튜브 화면이에요.", listOf("✓ 유튜브 열기 — 이미 유튜브 화면이에요.")).words().last()
        assertEquals("{\"text\":\"들은 말: 이지스 유튜브 열어\\n네, 유튜브를 열겠습니다.\\n✓ 유튜브 열기 — 이미 유튜브 화면이에요.\"}", sent)
    }

    @Test
    fun longAnswersAreCut() {
        val body = VoiceNote.text("가".repeat(1300)).toString(Charsets.UTF_8)
        assertEquals("{\"text\":\"" + "가".repeat(1200) + "…\"}", body)
    }
}
