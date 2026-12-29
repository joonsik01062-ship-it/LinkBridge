package app.linkbridge.core

/**
 * 음성 인식기가 잘못 받아 적은 말을 아는 낱말로 되돌린다(순수 함수). 두 가지만 본다.
 *
 * - 띄어쓰기가 갈린 것: "볼 륨" → "볼륨", "축 소해 줘" → "축소해 줘"
 * - 소리 나는 대로 적힌 것: "트러" → "틀어", "맨 미트로" → "맨 밑으로", "유투 브" → "유튜브"
 *
 * 여기서 나온 말은 짐작이다. [VoiceIntent]는 그대로는 못 알아들었을 때만 쓰고, 되돌리기 어려운 일은 하지 않는다.
 */
internal object VoiceSound {
    /** 조종할 때 늘 쓰는 낱말. 이름(유튜브)과 동사 꼴(열어 줘)은 [VoiceWords]에서 가져온다. */
    private val WORDS = ("화면 소리 볼륨 음량 밝기 영상 동영상 노래 음악 검색 재생 자막 페이지 전체 전체화면 바탕화면 최소화 최대화 종료 실행 접속 저장 복사 인쇄 캡처 화면캡처 스크린샷 클릭 버튼 링크 메뉴 " +
        "사이트 폴더 프로그램 마우스 오른쪽 왼쪽 가운데 스크롤 새로고침 전환 음소거 정지 일시정지 확대 축소 엔터 다음 이전 마지막 첫번째 두번째 세번째 네번째 다섯번째 여섯번째 일곱번째 여덟번째 아홉번째 열번째 " +
        "검색창 주소창 배속 속도 아래 아래로 위로 뒤로 앞으로 최대 최소 조금 선택 전체선택 붙여넣기 되돌리기 잘라내기 건너뛰기 다시실행 뒤로가기 앞으로가기 로그인 로그아웃 확인 취소 닫기 열기 더보기 댓글 구독 좋아요 " +
        "새탭 새창 시크릿창 이탭 이창 화면잠금 글씨 글자 광고 크게 작게 밝게 어둡게 빠르게 느리게 천천히").split(" ")
    /** 한 글자라 붙은 토씨까지 맞아야 잇는 말. */
    private val SHORT = setOf("탭", "창", "위", "밑", "뒤", "앞", "옆", "맨", "끝")
    private val JOSA = listOf("에서", "으로", "이랑", "까지", "을", "를", "에", "로", "은", "는", "이", "가", "도", "랑")
    /** "해 줘", "하고": 이름씨 뒤에 붙는 "하다"의 꼴. */
    private val DOING: Set<String> by lazy { VoiceWords.forms.filter { it.value.v == VoiceWords.V.DO }.keys }
    private val VERBS: Set<String> by lazy { VoiceWords.forms.filter { (k, _) -> k.length >= 2 && !k.startsWith("열러") }.keys }

    // ── 소리 ──

    private const val HEAD = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private val TAIL = arrayOf("", "ㄱ", "ㄲ", "ㄱㅅ", "ㄴ", "ㄴㅈ", "ㄴㅎ", "ㄷ", "ㄹ", "ㄹㄱ", "ㄹㅁ", "ㄹㅂ", "ㄹㅅ", "ㄹㅌ", "ㄹㅍ", "ㄹㅎ", "ㅁ", "ㅂ", "ㅂㅅ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ")

    /** 소리로 견주는 꼴: 받침을 뒤로 넘기고(틀어=트러), 된소리·거센 "ㅎ"·비슷한 홀소리를 하나로 본다. */
    fun of(word: String): String {
        val s = word.replace(" ", "").lowercase()
        val out = StringBuilder()
        var carry = ' ' // 앞 글자에서 넘어온 받침
        for ((i, c) in s.withIndex()) {
            if (c !in '가'..'힣') { out.append(c); carry = ' '; continue }
            val x = c - '가'
            var h = HEAD[x / 588]
            var v = x % 588 / 28
            var t = TAIL[x % 28]
            if (carry != ' ' && (h == 'ㅇ' || h == 'ㅎ')) h = carry
            // "붙여" = "부쳐"
            if (carry == 'ㅌ' || carry == 'ㄷ' && h == 'ㄷ' && x / 588 == 11) if (v == 20 || v == 6) h = 'ㅊ'
            carry = ' '
            val next = s.getOrNull(i + 1)
            if (next != null && next in '가'..'힣') {
                val n = HEAD[(next - '가') / 588]
                if (t.isNotEmpty() && t != "ㅇ" && (n == 'ㅇ' || n == 'ㅎ' && t != "ㄴ" && t != "ㅁ" && t != "ㄹ")) {
                    val l = t.last()
                    t = t.dropLast(1)
                    carry = if (l == 'ㅎ') (if (t.isEmpty()) ' ' else t.last().also { t = t.dropLast(1) }) else l
                }
            }
            v = when (v) { 3 -> 1; 5, 7 -> 1; 2 -> 0; 10, 11, 15 -> 15; 6, 14 -> 4; 12 -> 8; 17 -> 13; 19 -> 20; else -> v }
            // 받침 소리는 일곱 가지뿐이다.
            val b = when (t.firstOrNull()) { null -> ' '; 'ㄱ', 'ㄲ', 'ㅋ' -> 'ㄱ'; 'ㅂ', 'ㅍ' -> 'ㅂ'; 'ㄷ', 'ㅌ', 'ㅅ', 'ㅆ', 'ㅈ', 'ㅊ' -> 'ㄷ'; else -> t[0] }.let { if (t == "ㄹㄱ" && (next == null || next !in '가'..'힣' || (next - '가') / 588 > 1)) 'ㄱ' else it }
            out.append(when (h) { 'ㄲ' -> 'ㄱ'; 'ㄸ' -> 'ㄷ'; 'ㅃ' -> 'ㅂ'; 'ㅆ' -> 'ㅅ'; 'ㅉ' -> 'ㅈ'; else -> h }).append(('ㅏ' + v)).append(b)
        }
        return out.toString()
    }

    /** 소리 → 바른 말. 소리가 같은 낱말이 둘이면 먼저 넣은 것(조종 낱말, 이름, 동사)이 이긴다. */
    private val heard: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (w in WORDS) m.putIfAbsent(of(w), w)
        for (w in SHORT + WORDS.filter { it.length > 1 }) for (j in listOf("으로", "을", "이", "은", "에", "에서")) if ((w.last() - '가') % 28 != 0) m.putIfAbsent(of(w + j), w + j)
        for ((k, v) in VoiceWords.names) if (k.length >= 3 && k.all { it in '가'..'힣' }) m.putIfAbsent(of(k), v.name)
        for (w in VERBS) m.putIfAbsent(of(w), w)
        m
    }
    private val words: Set<String> by lazy { WORDS.toSet() }
    /** 소리 하나만 달라도 이 낱말로 볼 만큼 긴 것. */
    private val long: List<String> by lazy { WORDS.filter { it.length >= 3 } }
    private val names: List<String> by lazy { VoiceWords.names.keys.filter { it.length in 3..8 && it.all { c -> c in '가'..'힣' } } }

    /** 화면에 흔한 단추나 조종 낱말인가. */
    fun knows(x: String) = x in words

    private fun exact(x: String) = x in words || x in VERBS || VoiceWords.known(x)?.let { x.length >= 2 } == true

    /** [x](띄어쓰기 없음)가 아는 낱말로 들리면 그 낱말. [split]=갈라져 적힌 것을 이은 것, [near]=소리 하나가 달라도 본다. */
    private fun word(x: String, split: Boolean, near: Boolean): String? {
        if (x.length < 2 || !x.all { it in '가'..'힣' }) return null
        if (exact(x)) return if (split) x else null
        // "지웠어"는 "지워서"가 아니라 지난 이야기이고, "열려 있는"은 꾸미는 말이다.
        if (x.any { (it - '가') % 28 == 20 } || x.startsWith("열려")) return null
        heard[of(x)]?.let { return it }
        if (x.length < 3 || !near) return null
        long.filter { VoiceWords.near(it, x) }.let { l -> if (l.isNotEmpty()) return l.singleOrNull() }
        return names.filter { it.length == x.length && VoiceWords.near(it, x) }.mapNotNull { VoiceWords.known(it)?.name }.distinct().singleOrNull()
    }

    private fun read(x: String, split: Boolean, near: Boolean): String? {
        word(x, split, near)?.let { return it }
        for (j in JOSA) if (x.length > j.length && x.endsWith(j)) {
            val a = x.removeSuffix(j)
            if (split && a in SHORT) return x
            if (exact(a)) return if (split) x else null
            word(a, split, near)?.let { return it + j }
        }
        for (i in 2 until x.length) {
            val b = x.substring(i)
            if (b !in DOING) continue
            val a = x.substring(0, i)
            if (exact(a)) return if (split) "$a $b" else null
            word(a, split, near)?.let { return "$it $b" }
        }
        return null
    }

    private const val DIGIT = "[영공일이삼사오육칠팔구십백]"
    private val NUMBER = Regex("(?<=^| )($DIGIT) (?=(?:$DIGIT|점 $DIGIT)(?:$DIGIT| |배|퍼|초|으|로))")
    private val POINT = Regex("(?<=$DIGIT)점 (?=$DIGIT)")
    private val BEFORE = listOf(
        Regex("번 째") to "번째", Regex("(?<=^| )멘 (?=위|밑|아래|끝|앞|뒤|처음|미|이)") to "맨 ", Regex("(?<=^| )세 (?=(?:탭|창)(?:을|좀| )*(?:열|여러|켜|띄|만들|하나))") to "새 ",
        Regex("(?<=^| )(이|그|저|새|다음|이전|옆|모든) ?(?:텝|탑|탶)(?= |을|으로|이|$)") to "$1 탭",
        Regex("(?<=[가-힣])(?<![어아여]) ?(?:죠|조|저|쥐|줴)$") to " 줘",
    )

    /**
     * 받아쓰기를 고친 꼴. 고칠 것이 없으면 null. 아는 낱말은 건드리지 않는다.
     * [named]=이미 이름으로는 읽힌 말. 화면의 단추나 탭 이름("블로그")은 우리가 모르는 것이 많으니 소리가 똑같을 때만 고친다.
     */
    fun mend(text: String, named: Boolean = false): String? {
        var t = text.trim().replace(Regex("\\s+"), " ")
        val was = t
        for ((r, to) in BEFORE) t = r.replace(t, to)
        t = NUMBER.replace(t, "$1"); t = POINT.replace(t, "점")
        t = Regex("([어아여]) ?(?:조|죠)$").replace(t, "$1 줘")
        val w = t.split(" ")
        val out = ArrayList<String>()
        var i = 0
        while (i < w.size) {
            val hit = (minOf(5, w.size - i) downTo 1).firstNotNullOfOrNull { k ->
                val part = w.subList(i, i + k)
                // 따로도 멀쩡한 낱말끼리는 잇지 않는다("이전 탭", "화면 크게").
                if (k > 1 && part.none(::broken)) null else read(part.joinToString(""), k > 1, if (k == 1) !named else part.none { p -> base(p).let { it in SHORT || it in words } })?.let { k to it }
            }
            if (hit == null) { out += w[i]; i++ } else { out += hit.second; i += hit.first }
        }
        return out.joinToString(" ").takeIf { it != was }
    }

    private fun base(x: String) = JOSA.firstOrNull { x.length > it.length && x.endsWith(it) }?.let { x.removeSuffix(it) } ?: x
    /** 낱말의 토막처럼 보인다. */
    private fun broken(x: String) = !exact(x) && x !in SHORT && JOSA.none { x.endsWith(it) && x.removeSuffix(it).let { b -> b in SHORT || exact(b) } } && x !in setOf("보기", "가", "좀", "더", "다", "이", "그", "저", "줘", "해", "주세요")
}
