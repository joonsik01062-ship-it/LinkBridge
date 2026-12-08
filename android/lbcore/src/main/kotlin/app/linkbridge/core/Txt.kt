package app.linkbridge.core

/**
 * mDNS TXT 레코드 값 계산(규격 3.1~3.2): `id`(device_id 앞 8자), 인스턴스 이름, `m`, `f` 기능 비트. Rust `core/src/txt.rs`와 같다.
 * 네트워크 코드는 없다(광고·탐색은 플랫폼 몫). `fp`(지문 앞 8~16자)와 `n`(이름 자르기)은 [Pairing]에 있다.
 */
object Txt {
    /**
     * `f` 비트 정의(3.2): `DEVICE_INFO.features` 이름과 비트 번호. 비트 8(`relay_enabled`)은 `features` 항목이 아니라
     * `DEVICE_INFO.relay_enabled`이므로 여기에 없다.
     */
    val FEATURE_BITS: List<Pair<String, Int>> = listOf(
        "file" to 0, "clipboard" to 1, "notification" to 2, "sms" to 3, "call" to 4, "screen_view" to 5,
        "page_handoff" to 6, "photo_sync" to 7, "folder" to 9, "settings_sync" to 10, "device_status" to 11,
    )

    /** 비트 8: `relay_enabled`. */
    const val RELAY_ENABLED_BIT = 8

    /** 비트 12~15는 예약(0). */
    const val RESERVED_MASK = 0xF000

    /**
     * `features`와 `relay_enabled`로 `f` 비트를 만든다. 비트가 없는 기능(`file_resume`, `notification_reply`, `ext`, `mac_*`
     * 등)과 모르는 이름은 무시한다.
     */
    fun featureBits(features: List<String>, relayEnabled: Boolean): Int {
        var bits = 0
        for (f in features) FEATURE_BITS.firstOrNull { it.first == f }?.let { bits = bits or (1 shl it.second) }
        if (relayEnabled) bits = bits or (1 shl RELAY_ENABLED_BIT)
        return bits
    }

    /** `f` 값 문자열: 소문자 hex, 앞 0 생략(`7`, `303`). 비트가 하나도 없으면 `0`. */
    fun formatF(bits: Int): String = (bits and RESERVED_MASK.inv() and 0xFFFF).toString(16)

    /**
     * `f` 값 파싱. hex 1~4자(대소문자 허용). 예약 비트(12~15)는 0으로 만든다. 형식이 틀리면 null(`f`는 힌트일 뿐이라 호출 측은
     * 무시하면 된다).
     */
    fun parseF(s: String): Int? {
        if (s.isEmpty() || s.length > 4 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return s.toInt(16) and RESERVED_MASK.inv() and 0xFFFF
    }

    /** 광고에 쓰는 `id`: `device_id`(UUID)의 앞 8자(소문자). **지문 앞 8자가 아니다**(3.2). UUID 형식이 아니면 null. */
    fun idPrefix(deviceId: String): String? = uuidOrNull(deviceId)?.let { uuidToString(it).substring(0, 8) }

    /** 서비스 인스턴스 이름 `LB-` + device_id 앞 8자(3.1). */
    fun instanceName(deviceId: String): String? = idPrefix(deviceId)?.let { "LB-$it" }

    /** `m` 값: 페어링 대기 중이면 `pairing`, 아니면 `ready`. */
    fun modeValue(pairing: Boolean): String = if (pairing) "pairing" else "ready"
}
