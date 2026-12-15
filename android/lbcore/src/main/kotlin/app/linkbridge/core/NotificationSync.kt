package app.linkbridge.core

/**
 * 알림 닫기 동기화(NOTIFICATION_DISMISS 0x0402, 양방향)와 빠른 답장(NOTIFICATION_REPLY 0x0403, 노트북 -> 폰)의 순수 로직(규격 2.6).
 * 안드로이드 API 없이 시험한다. 실제 알림 닫기·답장 실행은 앱의 [NotificationMirrorService]가 한다.
 *
 * 규칙: 폰이 노트북으로 **실제로 보낸** 알림만 닫기·답장 대상이다(모르는 키는 무시). 폰이 닫은 것을 노트북이 닫으라는 메시지가 오가는 순환을 막으려고
 * 상대가 닫아 달라고 해서 닫은 알림은 되돌려 보내지 않는다. 답장은 설정 스위치(기본 꺼짐)가 켜져 있고, 그 알림에 글자 답장 동작(RemoteInput)이 있고,
 * 메신저 내용을 숨기지 않은 경우에만 가능하다. 분당 10건 이하.
 */
object NotificationSync {
    const val MAX_REPLY_BYTES = 4096
    const val MAX_PER_MIN = 10
    const val REGISTRY_CAP = 150

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    fun dismissBody(notifId: String): ByteArray = obj("notif_id" to Json.Str(notifId.take(200))).toBytes()

    fun parseDismiss(body: ByteArray): String? = runCatching {
        ((Json.parseObject(body)["notif_id"] as? Json.Str)?.v)?.takeIf { it.isNotEmpty() && it.length <= 200 }
    }.getOrNull()

    class Reply(val id: String, val text: String, val actionIndex: Int?)

    /** 노트북이 보낸 답장. 글이 비었거나(공백뿐) 4 KiB(UTF-8)를 넘으면 null. 제어 문자(줄바꿈 제외)는 공백으로 바꾼다. */
    fun parseReply(body: ByteArray): Reply? = runCatching {
        val o = Json.parseObject(body)
        val id = (o["notif_id"] as? Json.Str)?.v?.takeIf { it.isNotEmpty() && it.length <= 200 } ?: return null
        val raw = (o["reply_text"] as? Json.Str)?.v ?: return null
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_REPLY_BYTES) return null
        val text = raw.map { if (it.isISOControl() && it != '\n') ' ' else it }.joinToString("")
        if (text.isBlank()) return null
        val idx = (o["action_index"] as? Json.Num)?.text?.toIntOrNull()?.takeIf { it in 0..31 }
        Reply(id, text, idx)
    }.getOrNull()

    /** 답장 결과(응답 프레임 본문). */
    fun replyResult(notifId: String, ok: Boolean, reason: String? = null): ByteArray {
        val m = linkedMapOf<String, Json>("notif_id" to Json.Str(notifId.take(200)), "ok" to Json.Bool(ok))
        if (reason != null) m["reason"] = Json.Str(reason)
        return Json.Obj(m).toBytes()
    }

    enum class Verdict { OK, DISABLED, UNKNOWN, CANNOT_REPLY, RATE_LIMITED }

    /** 보낸 알림 장부(최근 [REGISTRY_CAP]개). 스레드 안전. */
    class Registry {
        private class Entry(val canReply: Boolean)
        private val sent = object : LinkedHashMap<String, Entry>(64, 0.75f, false) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Entry>?) = size > REGISTRY_CAP
        }
        /** 상대가 시켜서 닫는 중인 키. 닫힘 신호가 끝내 안 와도 쌓이지 않게 장부와 같은 상한을 둔다. */
        private val peerDismissed = object : LinkedHashSet<String>() {
            override fun add(element: String): Boolean {
                val r = super.add(element)
                while (size > REGISTRY_CAP) remove(first())
                return r
            }
        }
        private val times = ArrayDeque<Long>()

        /** 다시 올라온 알림은 새 알림이다: 이전 "상대가 닫는 중" 표시가 남아 있으면 지운다. */
        @Synchronized fun recordSent(key: String, canReply: Boolean) { sent[key] = Entry(canReply); peerDismissed.remove(key) }
        @Synchronized fun peerDismissPending(): Int = peerDismissed.size
        @Synchronized fun known(key: String) = key in sent
        @Synchronized fun canReply(key: String) = sent[key]?.canReply == true

        /** 상대가 닫아 달라고 해서 우리가 닫는다: 곧 오는 "닫혔다" 신호를 되돌려 보내지 않게 표시한다. 장부에 있을 때만 true. */
        @Synchronized fun markPeerDismiss(key: String): Boolean { if (key !in sent) return false; peerDismissed.add(key); return true }

        /**
         * 폰에서 알림이 사라졌다. 노트북에 닫기를 알려야 하면 true(장부에 있고 상대가 시켜서 닫은 것이 아님). 장부에서는 지운다.
         */
        @Synchronized fun onRemoved(key: String): Boolean {
            val echo = peerDismissed.remove(key)
            val had = sent.remove(key) != null
            return had && !echo
        }

        /** 답장 가능 여부. [enabled]는 설정 스위치. 통과하면 분당 횟수를 센다. */
        @Synchronized fun checkReply(key: String, enabled: Boolean, nowMs: Long): Verdict {
            if (!enabled) return Verdict.DISABLED
            val e = sent[key] ?: return Verdict.UNKNOWN
            if (!e.canReply) return Verdict.CANNOT_REPLY
            while (times.isNotEmpty() && nowMs - times.first() > 60_000) times.removeFirst()
            if (times.size >= MAX_PER_MIN) return Verdict.RATE_LIMITED
            times.addLast(nowMs)
            return Verdict.OK
        }
    }

    /** 사용자에게 보일 이유(노트북 화면). */
    fun reasonText(v: Verdict): String = when (v) {
        Verdict.OK -> ""
        Verdict.DISABLED -> "폰에서 '노트북에서 답장 허용'이 꺼져 있어요"
        Verdict.UNKNOWN -> "폰에서 이미 사라진 알림이에요"
        Verdict.CANNOT_REPLY -> "이 알림은 답장을 지원하지 않아요"
        Verdict.RATE_LIMITED -> "답장을 너무 자주 보냈어요. 잠시 뒤에 다시 해 주세요"
    }
}
