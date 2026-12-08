package app.linkbridge.core

/**
 * 제어 메시지 본문을 구조체로 읽는 보조 함수. Rust 코어가 serde로 하는 것과 같은 결과를 내도록 맞췄다.
 * - 필수 필드가 없으면 [ErrorCode.ERR_MISSING_FIELD](1006), 그 밖의 형식 오류는 [ErrorCode.ERR_MALFORMED](1004).
 * - serde는 필드를 키 이름 사전순으로 읽다가 **형식 오류를 만나면 즉시** 실패하고 "필드 없음"은 맨 끝에 판단한다.
 *   그래서 형식 오류(1004)가 필드 없음(1006)보다 우선한다. [Fields]가 같은 순서를 지킨다(호출 측이 사전순으로 읽는다).
 * - uint64 필드는 십진 문자열(1.6)이거나 JSON 정수(개수·인덱스류)다.
 */
internal fun malformed() = FrameException(ErrorCode.ERR_MALFORMED)

internal class Fields(val o: Json.Obj) {
    private var missing = false

    /** 선택 필드: 없거나 JSON null이면 null. */
    fun opt(name: String): Json? = o[name]?.takeIf { it !is Json.Null }

    /** 키가 있으면(null 포함) 그 값. */
    fun raw(name: String): Json? = o[name]

    /** 필수 필드. 없으면 표시만 해 두고 [done]에서 1006을 낸다. */
    fun req(name: String): Json? = o[name].also { if (it == null) missing = true }

    fun done() {
        if (missing) throw FrameException(ErrorCode.ERR_MISSING_FIELD)
    }
}

internal fun Json.str(): String = (this as? Json.Str)?.v ?: throw malformed()
internal fun Json.bool(): Boolean = (this as? Json.Bool)?.v ?: throw malformed()
internal fun Json.arr(): List<Json> = (this as? Json.Arr)?.items ?: throw malformed()
internal fun Json.obj(): Json.Obj = this as? Json.Obj ?: throw malformed()

/** JSON 정수 표기의 u64(개수·인덱스). */
internal fun Json.u64(): ULong = (this as? Json.Num)?.asU64() ?: throw malformed()

internal fun Json.u32(): Long = u64().let { if (it > 0xFFFF_FFFFuL) throw malformed() else it.toLong() }

internal fun Json.u16(): Int = u64().let { if (it > 0xFFFFuL) throw malformed() else it.toInt() }

/** 1.6의 uint64 십진 문자열: 숫자만, 선행 0 금지("0" 제외), u64 범위. */
internal fun Json.u64Str(): ULong {
    val s = (this as? Json.Str)?.v ?: throw malformed()
    return parseU64Str(s) ?: throw malformed()
}

internal fun parseU64Str(s: String): ULong? {
    if (s.isEmpty() || !s.all { it in '0'..'9' }) return null
    if (s.length > 1 && s[0] == '0') return null
    return s.toULongOrNull()
}

internal fun <T> Json?.optional(f: (Json) -> T): T? = if (this == null || this is Json.Null) null else f(this)

/** u64 덧셈(넘치면 null). */
internal fun addU64(a: ULong, b: ULong): ULong? {
    val s = a + b
    return if (s < a) null else s
}

/** 표준 Base64(패딩 있음, 정규형)를 정확히 [n]바이트로. 아니면 1004. */
internal fun b64DecodeExact(s: String, n: Int): ByteArray {
    val v = try {
        java.util.Base64.getDecoder().decode(s)
    } catch (e: IllegalArgumentException) {
        throw malformed()
    }
    // 자바 디코더는 패딩 생략·남는 비트를 봐주므로 다시 인코딩해 원문과 같은지 확인한다(Rust 표준 엔진과 같은 엄격함).
    if (java.util.Base64.getEncoder().encodeToString(v) != s || v.size != n) throw malformed()
    return v
}

/** 소문자 UUID(8-4-4-4-12, 대소문자 허용)를 16바이트로. 형식이 틀리면 null. */
internal fun uuidOrNull(s: String): ByteArray? {
    if (s.length != 36 || s[8] != '-' || s[13] != '-' || s[18] != '-' || s[23] != '-') return null
    val compact = s.replace("-", "")
    if (compact.length != 32 || !compact.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    return Bytes.fromHex(compact)
}

internal fun uuidToString(b: ByteArray): String {
    val h = Bytes.toHex(b)
    return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20, 32)}"
}
