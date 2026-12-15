package app.linkbridge.link

import android.content.Context

/** 폰 알림을 노트북에 보여 주기 설정(비밀 아님). 기본은 켜짐(단 시스템의 "알림 접근"을 허용해야 동작한다). */
object NotificationMirrorPrefs {
    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("lb_notif_mirror", Context.MODE_PRIVATE)

    fun enabled(c: Context) = sp(c).getBoolean("enabled", true)
    fun setEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("enabled", v).apply()

    /** 메신저 알림의 내용(보낸 사람·본문)까지 보낼지(기본 꺼짐: 앱 이름만). */
    fun messengerBody(c: Context) = sp(c).getBoolean("messenger_body", false)
    fun setMessengerBody(c: Context, v: Boolean) = sp(c).edit().putBoolean("messenger_body", v).apply()

    /** 노트북에서 알림을 닫으면 폰의 같은 알림도 닫기(기본 꺼짐). 폰에서 닫은 것을 노트북에 알리는 것은 항상 한다. */
    fun syncDismissFromLaptop(c: Context) = sp(c).getBoolean("sync_dismiss", false)
    fun setSyncDismissFromLaptop(c: Context, v: Boolean) = sp(c).edit().putBoolean("sync_dismiss", v).apply()

    /** 노트북에서 알림에 빠른 답장 허용(기본 꺼짐). 켜면 글자 답장 동작이 있는 알림(메신저 등)에 노트북이 보낸 글이 폰에서 전송된다. */
    fun replyFromLaptop(c: Context) = sp(c).getBoolean("reply_laptop", false)
    fun setReplyFromLaptop(c: Context, v: Boolean) = sp(c).edit().putBoolean("reply_laptop", v).apply()

    fun disabledApps(c: Context): Set<String> = sp(c).getStringSet("disabled", emptySet()).orEmpty().toSet()
    fun setAppEnabled(c: Context, pkg: String, on: Boolean) {
        val s = disabledApps(c).toMutableSet()
        if (on) s.remove(pkg) else s.add(pkg)
        sp(c).edit().putStringSet("disabled", s).apply()
    }

    /** 알림을 보낸 적 있는 앱(패키지 -> 이름). 설정의 앱별 스위치 목록에 쓴다. */
    fun seenApps(c: Context): Map<String, String> =
        sp(c).getStringSet("seen", emptySet()).orEmpty().mapNotNull { e -> e.split('\u0001', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()

    fun markSeen(c: Context, pkg: String, name: String) {
        val cur = sp(c).getStringSet("seen", emptySet()).orEmpty()
        if (cur.any { it.startsWith(pkg + '\u0001') }) return
        sp(c).edit().putStringSet("seen", (cur + (pkg + '\u0001' + name)).toSet()).apply()
    }

    /** 규칙으로 막은 건수(인증번호·금융 앱). 내용은 남기지 않는다. */
    fun blocked(c: Context) = sp(c).getInt("blocked", 0)
    fun addBlocked(c: Context) = sp(c).edit().putInt("blocked", blocked(c) + 1).apply()
    fun sent(c: Context) = sp(c).getInt("sent", 0)
    fun addSent(c: Context) = sp(c).edit().putInt("sent", sent(c) + 1).apply()
}
