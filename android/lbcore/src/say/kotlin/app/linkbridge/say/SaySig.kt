package app.linkbridge.say

import app.linkbridge.core.PhoneAiBrain
import app.linkbridge.core.PhoneAiOrder
import app.linkbridge.core.PhoneAiText
import app.linkbridge.core.VoiceContext
import app.linkbridge.core.VoiceIntent
import app.linkbridge.core.VoiceRoute
import java.security.MessageDigest
import java.time.LocalDateTime

/**
 * 한마디를 말 읽기 전체에 통과시킨 결과를 글 한 덩이로 만든다. 컴퓨터(SayCorpusTest)와 안드로이드(SayOnDeviceTest)가
 * 같은 이 파일을 써서 답을 견준다: 폰의 정규식(ICU)은 컴퓨터와 달라서 안 터져도 다르게 읽을 수 있다.
 */
object SaySig {
    private val CLOCK = LocalDateTime.of(2026, 3, 4, 15, 20)
    private val FRONT = VoiceContext(front = "YouTube - Chrome chrome.exe", windows = listOf("YouTube - Chrome", "제목 없음 - 메모장"))

    fun of(said: String): String {
        val plain = VoiceContext()
        val heard = listOf(
            VoiceRoute.route(listOf(said), plain, open = false, clock = CLOCK),
            VoiceRoute.route(listOf("이지스 $said"), FRONT, open = true, clock = CLOCK),
            VoiceRoute.route(listOf(said), plain, open = true, clock = CLOCK, asking = true),
        )
        val plan = when (val p = PhoneAiOrder.plan(said, said, plain)) { is PhoneAiOrder.Offer -> "${p.plan} ${p.question}"; else -> p.toString() }
        return listOf(
            VoiceIntent.parse(said, FRONT), heard, heard.map(PhoneAiBrain::order), plan,
            PhoneAiOrder.answer(said), PhoneAiText.tidy(said), PhoneAiText.claims(said), PhoneAiText.enough(said),
        ).joinToString(" | ")
    }

    fun hash(said: String): String = MessageDigest.getInstance("SHA-1").digest(of(said).toByteArray()).take(8).joinToString("") { "%02x".format(it) }
}
