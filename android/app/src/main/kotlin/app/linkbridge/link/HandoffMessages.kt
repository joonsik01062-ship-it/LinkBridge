package app.linkbridge.link

import android.content.Context
import androidx.annotation.StringRes
import app.linkbridge.R
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.core.link.HandoffResult

/** 보낸 결과를 쉬운 한국어 문구로 바꾼다(문구는 모두 strings.xml). 토스트와 전송 탭·설정 기록이 같이 쓴다. */
object HandoffMessages {
    @StringRes
    fun res(outcome: HandoffOutcome, problem: PageHandoff.UrlProblem? = null): Int = when (outcome) {
        HandoffOutcome.OPENED -> R.string.handoff_opened
        HandoffOutcome.CONFIRM_PENDING -> R.string.handoff_confirm_pending
        HandoffOutcome.DISMISSED -> R.string.handoff_dismissed
        HandoffOutcome.REJECTED -> R.string.handoff_rejected
        HandoffOutcome.SENT_NO_ACK -> R.string.handoff_sent_no_ack
        HandoffOutcome.NOT_CONNECTED -> R.string.handoff_not_connected
        HandoffOutcome.CONNECT_TIMEOUT -> R.string.handoff_connect_timeout
        HandoffOutcome.DISABLED -> R.string.handoff_disabled
        HandoffOutcome.UNSUPPORTED_BY_PEER -> R.string.handoff_unsupported
        HandoffOutcome.QUOTA -> R.string.handoff_quota
        HandoffOutcome.SEND_FAILED -> R.string.handoff_failed
        HandoffOutcome.INVALID_URL -> when (problem) {
            PageHandoff.UrlProblem.EMPTY, null -> R.string.share_no_url
            PageHandoff.UrlProblem.TOO_LONG -> R.string.handoff_url_too_long
            PageHandoff.UrlProblem.BAD_SCHEME -> R.string.handoff_url_bad_scheme
            PageHandoff.UrlProblem.CONTROL_CHAR, PageHandoff.UrlProblem.WHITESPACE -> R.string.handoff_url_space
            PageHandoff.UrlProblem.USER_INFO -> R.string.handoff_url_userinfo
            PageHandoff.UrlProblem.NO_HOST, PageHandoff.UrlProblem.BAD_HOST -> R.string.handoff_url_no_host
            PageHandoff.UrlProblem.BAD_PORT -> R.string.handoff_url_bad_port
        }
    }

    /** 노트북이 ACK에 적은 사유 코드를 알려진 것만 쉬운 말로(모르는 글은 화면에 그대로 내지 않는다). */
    @StringRes
    private fun reasonRes(reason: String?): Int? = when (reason) {
        "blocked" -> R.string.handoff_reason_blocked
        "dismissed", "declined", "user_declined", "rejected" -> R.string.handoff_reason_declined
        "disabled", "off" -> R.string.handoff_reason_disabled
        "invalid_url", "bad_url" -> R.string.handoff_reason_bad_url
        else -> null
    }

    fun text(c: Context, r: HandoffResult): String {
        val base = c.getString(res(r.outcome, r.urlProblem))
        if (r.outcome != HandoffOutcome.REJECTED) return base
        val why = reasonRes(r.reason) ?: return base
        return c.getString(R.string.handoff_rejected_with_reason, c.getString(why))
    }

    fun text(c: Context, outcome: HandoffOutcome): String = c.getString(res(outcome))
}
