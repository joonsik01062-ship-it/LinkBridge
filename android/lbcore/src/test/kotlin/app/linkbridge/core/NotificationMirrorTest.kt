package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NotificationMirrorTest {
    private fun raw(pkg: String = "com.example.app", title: String? = "제목", text: String? = "내용", ongoing: Boolean = false, cat: String? = null) =
        NotificationMirror.Raw("k", pkg, "앱", title, text, 1L, ongoing = ongoing, category = cat)
    private val rules = NotificationMirror.Rules(ownPackage = "app.linkbridge")

    @Test fun normalIsSent() = assertEquals(NotificationMirror.Verdict.SEND, NotificationMirror.decide(raw(), rules))
    @Test fun otpAndBankAreBlocked() {
        assertEquals(NotificationMirror.Verdict.BLOCKED, NotificationMirror.decide(raw(text = "인증번호 [123456]를 입력하세요"), rules))
        assertEquals(NotificationMirror.Verdict.BLOCKED, NotificationMirror.decide(raw(pkg = "com.kbstar.kbbank"), rules))
        assertEquals(NotificationMirror.Verdict.BLOCKED, NotificationMirror.decide(raw(pkg = "viva.republica.toss"), rules))
    }
    @Test fun messengerIsAppOnlyUnlessAllowed() {
        assertEquals(NotificationMirror.Verdict.SEND_APP_ONLY, NotificationMirror.decide(raw(pkg = "com.kakao.talk"), rules))
        assertEquals(NotificationMirror.Verdict.SEND, NotificationMirror.decide(raw(pkg = "com.kakao.talk"), NotificationMirror.Rules(messengerBody = true)))
    }
    @Test fun disabledOngoingAndOwnAreSkipped() {
        assertEquals(NotificationMirror.Verdict.SKIP, NotificationMirror.decide(raw(), NotificationMirror.Rules(disabledApps = setOf("com.example.app"))))
        assertEquals(NotificationMirror.Verdict.SKIP, NotificationMirror.decide(raw(ongoing = true), rules))
        assertEquals(NotificationMirror.Verdict.SKIP, NotificationMirror.decide(raw(cat = "call"), rules))
        assertEquals(NotificationMirror.Verdict.SKIP, NotificationMirror.decide(raw(pkg = "app.linkbridge"), rules))
        assertEquals(NotificationMirror.Verdict.SKIP, NotificationMirror.decide(raw(title = null, text = " "), rules))
    }
    @Test fun appOnlyBodyHasNoContent() {
        val s = String(NotificationMirror.body(raw(title = "비밀", text = "내용"), true))
        assertFalse("비밀" in s || "내용" in s)
        assertTrue("app_only" in s)
        assertTrue("\"redacted\":\"none\"" in String(NotificationMirror.body(raw(), false)).replace(" ", ""))
    }
}

class NotificationMirrorOtpTest {
    @Test fun variedOtpPhrasesAreCaught() {
        assertTrue(NotificationMirror.looksLikeOtp("Google", "Your code is 123456"))
        assertTrue(NotificationMirror.looksLikeOtp(null, "G-123456 is your Google verification code"))
        assertTrue(NotificationMirror.looksLikeOtp("PIN", "PIN 4821"))
        assertFalse(NotificationMirror.looksLikeOtp("친구", "오늘 7시에 만나자"))
    }
}
