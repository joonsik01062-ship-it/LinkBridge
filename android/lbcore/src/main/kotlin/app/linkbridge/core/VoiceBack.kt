package app.linkbridge.core

/**
 * "아까 그거 다시": 방금 보던 창·탭으로 간다. 폰이 창 목록을 받을 때마다 맨 앞이던 것을 메모리에만 기억한다(저장하지 않는다).
 * 있던 op(`tab_go`·`win_go`)만 쓴다.
 */
object VoiceBack {
    data class Seen(val title: String, val exe: String)

    private val ASK = Regex("(?:아까|방금(?:전에?)?)(?:(?:그|저)(?:거|것)다시|(?:그|저)(?:창|탭|영상|화면|페이지)(?:으로|로)?(?:다시)?|(?:보던|봤던)(?:거|것|창|탭|영상|화면|페이지|데|곳)(?:을|를|으로|로)?(?:다시)?)(?:(?:보여|열어|띄워|틀어|가|돌아가)(?:줘|줘요|주세요)?)?")
    private val BROWSERS = setOf("chrome.exe", "msedge.exe", "firefox.exe", "whale.exe", "brave.exe", "opera.exe")
    private val HIDDEN = Regex("[\\p{Cf}\\p{Cc}]")
    private val APP = Regex(" [-—–] (?:Google Chrome|Chrome|Microsoft Edge|Edge|Mozilla Firefox|Whale|웨일|Brave|Opera)$")
    private val TAIL = Regex("(?: [-—–] 개인| 및 (?:기타 )?(?:페이지|탭) ?\\d+개(?: 더)?)$")
    private const val KEEP = 6

    fun asks(text: String): Boolean = ASK.matches(VoiceTaught.key(text))

    private fun clean(s: Seen): String {
        var t = s.title.replace(HIDDEN, "").trim()
        if (s.exe.lowercase() in BROWSERS) t = t.replace(APP, "").replace(TAIL, "").replace(TAIL, "")
        return t.take(VoiceMessages.MAX_TEXT).trim()
    }

    class History {
        private val seen = ArrayList<Seen>()

        /** 지금 맨 앞의 것. */
        fun saw(front: Seen) {
            if (front.title.isBlank() || seen.lastOrNull() == front) return
            seen.remove(front)
            seen.add(front)
            if (seen.size > KEEP) seen.removeAt(0)
        }

        fun clear() = seen.clear()

        /** [open]=지금 열린 창(맨 앞부터, 내린 것은 뺀다). 갈 곳이 없으면 null. */
        fun back(open: List<Seen>, heard: String): VoiceResult.Do? {
            val now = open.firstOrNull() ?: return null
            saw(now)
            // 브라우저의 탭은 창 목록에 없어 본 것을 믿는다. 다른 것은 아직 열려 있어야 한다.
            val to = seen.asReversed().firstOrNull { it != now && (it.exe.lowercase() in BROWSERS || it in open) }
                ?: open.firstOrNull { it != now && it.title.isNotBlank() } ?: return null
            val name = clean(to).ifEmpty { return null }
            val tab = to.exe.lowercase() in BROWSERS && to.exe == now.exe
            val step = VoiceStep(if (tab) VoiceOp.TAB_GO else VoiceOp.WIN_GO, name)
            return VoiceResult.Do(listOf(step), listOf(VoiceIntent.label(step)), heard)
        }
    }
}
