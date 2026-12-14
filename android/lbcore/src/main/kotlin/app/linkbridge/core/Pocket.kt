package app.linkbridge.core

/**
 * 폰 속 작업 주머니: 글·링크를 과제별 주머니에 담아 두었다가 노트북 클립보드나 커서 위치로 꺼낸다. 폰 안에만 저장한다(노트북·인터넷으로 보내지 않는다).
 * 순수 규칙(담기 검사·자동 삭제·순서·저장 형식)만 여기 있다. 이미지는 담지 않는다(노트북에 큰 그림을 보내는 길이 아직 없다).
 *
 * 비밀번호·인증번호·토큰처럼 보이는 글은 담지 않는다([looksSecret], 완전하지 않으므로 화면에서도 안내한다).
 * 지운 항목은 바로 사라지고 복원 목록은 없다.
 */
object Pocket {
    const val MAX_BAGS = 10
    const val MAX_ITEMS = 50
    const val MAX_NAME = 20
    const val DEFAULT_BAG = "기본"

    enum class Type { TEXT, LINK }
    data class Item(val id: Long, val type: Type, val text: String, val addedAt: Long)
    data class Bag(val name: String, val items: List<Item>, val expireDays: Int)
    data class State(val bags: List<Bag>, val nextId: Long) {
        fun bag(name: String): Bag? = bags.firstOrNull { it.name == name }
    }

    val EMPTY = State(listOf(Bag(DEFAULT_BAG, emptyList(), 0)), 1)

    /** 자동 삭제 선택지(일). 0은 지우지 않음. */
    val EXPIRE_CHOICES = listOf(0, 1, 7, 30)

    enum class Reject { EMPTY, TOO_LONG, SECRET, FULL, NO_BAG, CONTROL }

    sealed class Added {
        class Ok(val state: State, val item: Item) : Added()
        class No(val why: Reject) : Added()
    }

    private val SECRET_WORDS = Regex(
        "password|passwd|passcode|\\bpwd\\b|\\botp\\b|\\bpin\\b|api[ _-]?key|secret|private key|token|비밀번호|비번|패스워드|인증\\s*번호|보안\\s*코드|카드\\s*번호|계좌\\s*번호|주민\\s*(등록)?\\s*번호",
        RegexOption.IGNORE_CASE,
    )
    private val BEGIN_KEY = Regex("-----BEGIN [A-Z ]*(PRIVATE|SECRET)")

    /** 공백 없는 20자 이상 영문·숫자 덩어리(토큰·키처럼 보이는 것)에 글자와 숫자가 섞여 있으면 비밀로 본다. 주소는 예외. */
    private fun tokenLike(t: String): Boolean {
        if (t.any { it.isWhitespace() } || t.length < 20) return false
        if (PageHandoff.validateUrl(t).ok) return false
        val word = t.all { it.isLetterOrDigit() || it in "-_=+/.~" } && t.all { it.code < 128 }
        return word && t.any { it.isDigit() } && t.any { it.isLetter() }
    }

    fun looksSecret(t: String): Boolean = SECRET_WORDS.containsMatchIn(t) || BEGIN_KEY.containsMatchIn(t) || tokenLike(t.trim())

    fun typeOf(t: String): Type = if (PageHandoff.validateUrl(t.trim()).ok) Type.LINK else Type.TEXT

    fun add(s: State, bagName: String, raw: String, now: Long): Added {
        val t = raw.trim()
        if (t.isEmpty()) return Added.No(Reject.EMPTY)
        if (t.codePointCount(0, t.length) > QuickMessages.MAX_TEXT) return Added.No(Reject.TOO_LONG)
        if (!QuickMessages.validText(t)) return Added.No(Reject.CONTROL)
        if (looksSecret(t)) return Added.No(Reject.SECRET)
        val bag = s.bag(bagName) ?: return Added.No(Reject.NO_BAG)
        if (bag.items.size >= MAX_ITEMS) return Added.No(Reject.FULL)
        val item = Item(s.nextId, typeOf(t), t, now)
        val bags = s.bags.map { if (it.name == bagName) it.copy(items = it.items + item) else it }
        return Added.Ok(State(bags, s.nextId + 1), item)
    }

    fun remove(s: State, bagName: String, id: Long): State =
        s.copy(bags = s.bags.map { if (it.name == bagName) it.copy(items = it.items.filter { i -> i.id != id }) else it })

    fun clear(s: State, bagName: String): State = s.copy(bags = s.bags.map { if (it.name == bagName) it.copy(items = emptyList()) else it })

    /** 새 주머니. 이름은 앞뒤 공백을 떼고 [MAX_NAME]자까지, 겹치거나 비면 null. */
    fun addBag(s: State, rawName: String): State? {
        val n = rawName.trim().take(MAX_NAME)
        if (n.isEmpty() || n.any { it.isISOControl() } || s.bag(n) != null || s.bags.size >= MAX_BAGS) return null
        return s.copy(bags = s.bags + Bag(n, emptyList(), 0))
    }

    /** 주머니를 지운다. 마지막 하나는 남긴다(비우기만 된다). */
    fun removeBag(s: State, name: String): State =
        if (s.bags.size <= 1) clear(s, name) else s.copy(bags = s.bags.filter { it.name != name })

    fun setExpire(s: State, name: String, days: Int): State =
        s.copy(bags = s.bags.map { if (it.name == name) it.copy(expireDays = days.takeIf { d -> d in EXPIRE_CHOICES } ?: 0) else it })

    /** 자동 삭제 기한이 지난 항목을 지운다. */
    fun expire(s: State, now: Long): State = s.copy(
        bags = s.bags.map { b ->
            if (b.expireDays <= 0) b else b.copy(items = b.items.filter { now - it.addedAt < b.expireDays * 86_400_000L })
        },
    )

    /** 주머니 전체를 담은 순서대로 한 글로(줄바꿈으로 구분). 비었으면 null, 4000자를 넘으면 null(나눠 보내야 한다). */
    fun joinAll(b: Bag): String? {
        val t = b.items.joinToString("\n") { it.text }
        return t.takeIf { QuickMessages.validText(it) }
    }

    // ── 저장 ──
    fun encode(s: State): String = String(encodeJson(s).toBytes(), Charsets.UTF_8)

    private fun encodeJson(s: State): Json = Json.Obj(
        linkedMapOf(
            "next" to Json.num(s.nextId),
            "bags" to Json.Arr(
                s.bags.map { b ->
                    Json.Obj(
                        linkedMapOf(
                            "n" to Json.Str(b.name), "x" to Json.num(b.expireDays.toLong()),
                            "i" to Json.Arr(b.items.map { i -> Json.Obj(linkedMapOf("id" to Json.num(i.id), "t" to Json.Str(i.text), "a" to Json.num(i.addedAt))) }),
                        ),
                    )
                },
            ),
        ),
    )

    fun decode(text: String?): State {
        if (text.isNullOrBlank()) return EMPTY
        return runCatching {
            val o = Json.parseObject(text.toByteArray(Charsets.UTF_8))
            var maxId = 0L
            val bags = (o["bags"] as Json.Arr).items.mapNotNull { j ->
                val b = j as? Json.Obj ?: return@mapNotNull null
                val name = (b["n"] as? Json.Str)?.v?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val items = (b["i"] as? Json.Arr)?.items.orEmpty().mapNotNull { k ->
                    val i = k as? Json.Obj ?: return@mapNotNull null
                    val t = (i["t"] as? Json.Str)?.v ?: return@mapNotNull null
                    val id = (i["id"] as? Json.Num)?.text?.toLongOrNull() ?: return@mapNotNull null
                    if (!QuickMessages.validText(t)) return@mapNotNull null
                    maxId = maxOf(maxId, id)
                    Item(id, typeOf(t), t, (i["a"] as? Json.Num)?.text?.toLongOrNull() ?: 0L)
                }.take(MAX_ITEMS)
                Bag(name, items, ((b["x"] as? Json.Num)?.text?.toIntOrNull() ?: 0).takeIf { it in EXPIRE_CHOICES } ?: 0)
            }.distinctBy { it.name }.take(MAX_BAGS)
            if (bags.isEmpty()) EMPTY else State(bags, maxOf(maxId + 1, (o["next"] as? Json.Num)?.text?.toLongOrNull() ?: 1L))
        }.getOrDefault(EMPTY)
    }
}
