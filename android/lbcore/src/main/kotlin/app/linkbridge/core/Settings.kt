package app.linkbridge.core

/**
 * 설정 동기화(규격 13장: SETTINGS_SYNC 0x0601, SETTINGS_SYNC_RESULT 0x0602)와 기기 상태(14.2: DEVICE_STATUS 0x0610).
 * Rust `core/src/settings.rs`와 같은 결과를 내도록 옮겼다(core/OPEN_QUESTIONS 24~28 참고).
 *
 * - 설정 동기화: 구조 위반은 메시지 전체를 1004/1006으로 거절한다. **키·값의 형식 위반**은 메시지를 버리지 않고 그 항목만
 *   `rejected: invalid`로 돌린다([SettingsSync.partition]).
 * - 기기 상태: 표시 보조 정보라 **필드 단위**로 검사한다. 잘못된 필드는 그 필드만 무시하고 ERROR도 보내지 않는다
 *   ([DeviceStatus.fromJson]). JSON 자체가 깨졌거나 중복 키이면 일반 규칙대로 1004.
 */
object SettingsLimits {
    const val MAX_KEY_LEN = 128
    const val MAX_VALUE_BYTES = 16 * 1024
    const val MAX_ENTRIES_PER_PAGE = 100
    const val MAX_ITEMS = 2000

    /** JSON 숫자로 안전한 정수 상한 2^53(1.6). */
    internal const val MAX_JSON_INT = 9_007_199_254_740_992uL

    /** 키 규칙(13.2): `[A-Za-z0-9._-]`, 1~128자, 대소문자 구분. */
    fun isValidKey(k: String): Boolean =
        k.isNotEmpty() && k.length <= MAX_KEY_LEN &&
            k.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }

    /** 한 기기의 설정 항목 수 한도(2,000). 넘으면 1004. */
    fun checkItemCount(count: Int) {
        if (count > MAX_ITEMS) throw FrameException(ErrorCode.ERR_MALFORMED)
    }

    /** 값의 직렬화(컴팩트 JSON, UTF-8) 크기가 16 KiB 이하인지. */
    fun valueWithinLimit(v: Json): Boolean = v.toBytes().size <= MAX_VALUE_BYTES
}

enum class SyncKind(val wire: String) {
    DIGEST("digest"), DELTA("delta"), REQUEST("request");

    companion object {
        fun parse(j: Json): SyncKind {
            val s = j.str()
            return entries.firstOrNull { it.wire == s } ?: throw malformed()
        }
    }
}

/** `entries[]` 항목. `request`에서는 `k`만 쓴다. [v]는 키가 있으면(null 포함) 값이 들어 있다. */
data class SettingEntry(
    val k: String,
    val rev: ULong? = null,
    val ts: ULong? = null,
    val dev: String? = null,
    val v: Json? = null,
    val del: Boolean? = null,
) {
    val isDelete: Boolean get() = del == true

    /** 키·값 형식(13.2)이 맞는지. 틀리면 그 항목만 `rejected: invalid`. */
    fun formatOk(): Boolean = SettingsLimits.isValidKey(k) && (v == null || SettingsLimits.valueWithinLimit(v))

    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["k"] = Json.Str(k)
        rev?.let { m["rev"] = Json.num(it) }
        ts?.let { m["ts"] = Json.num(it) }
        dev?.let { m["dev"] = Json.Str(it) }
        v?.let { m["v"] = it }
        del?.let { m["del"] = Json.Bool(it) }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(j: Json): SettingEntry {
            val f = Fields(j.obj())
            // 사전순: del, dev, k, rev, ts, v
            val del = f.opt("del")?.bool()
            val dev = f.opt("dev")?.str()
            val k = f.req("k")?.str()
            val rev = f.opt("rev")?.u64()
            val ts = f.opt("ts")?.u64()
            val v = f.raw("v")
            f.done()
            return SettingEntry(k!!, rev, ts, dev, v, del)
        }
    }
}

/** SETTINGS_SYNC(0x0601). */
data class SettingsSync(
    val syncId: String,
    val kind: SyncKind,
    /** 0부터. 없으면 0(한 쪽짜리 메시지). */
    val page: Long = 0,
    /** 전체 쪽수. 없으면 1. */
    val pages: Long = 1,
    val entries: List<SettingEntry> = emptyList(),
    val ts: ULong? = null,
) : Message {
    /**
     * 구조 검사. 쪽 번호(`page < pages`, `pages >= 1`), 항목 100개 이하, `sync_id` UUID, 종류별 필수 필드
     * (`digest`/`delta`: `rev`(1 이상)·`ts`·`dev`, `delta`: `v` 또는 `del:true`)를 본다. 필수 누락은 1006, 그 밖은 1004.
     * 키·값 형식은 여기서 보지 않는다([partition]).
     */
    fun validate() {
        uuidOrNull(syncId) ?: throw malformed()
        if (pages == 0L || page >= pages) throw malformed()
        if (entries.size > SettingsLimits.MAX_ENTRIES_PER_PAGE) throw malformed()
        for (e in entries) {
            if (kind == SyncKind.REQUEST) continue
            val rev = e.rev ?: throw FrameException(ErrorCode.ERR_MISSING_FIELD)
            val ts = e.ts ?: throw FrameException(ErrorCode.ERR_MISSING_FIELD)
            val dev = e.dev ?: throw FrameException(ErrorCode.ERR_MISSING_FIELD)
            if (rev == 0uL || ts >= SettingsLimits.MAX_JSON_INT || uuidOrNull(dev) == null) throw malformed()
            if (kind == SyncKind.DELTA && e.v == null && !e.isDelete) throw FrameException(ErrorCode.ERR_MISSING_FIELD)
        }
    }

    /**
     * 키·값 형식이 맞는 항목과 틀린 항목의 키로 나눈다(틀린 키는 `rejected: invalid`). `digest`·`request`에 값 `v`가
     * 실려 있어도 쓰지 않는다(값을 적용하는 것은 `delta`뿐).
     */
    fun partition(): Pair<List<SettingEntry>, List<String>> {
        val ok = ArrayList<SettingEntry>()
        val bad = ArrayList<String>()
        for (e in entries) if (e.formatOk()) ok.add(e) else bad.add(e.k)
        return ok to bad
    }

    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["sync_id"] = Json.Str(syncId)
        m["kind"] = Json.Str(kind.wire)
        m["page"] = Json.num(page)
        m["pages"] = Json.num(pages)
        m["entries"] = Json.Arr(entries.map { it.toJson() })
        ts?.let { m["ts"] = Json.num(it) }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(o: Json.Obj): SettingsSync {
            val f = Fields(o)
            // 사전순: entries, kind, page, pages, sync_id, ts
            val entries = f.raw("entries")?.arr()?.map { SettingEntry.fromJson(it) } ?: emptyList()
            val kind = f.req("kind")?.let { SyncKind.parse(it) }
            val page = f.raw("page")?.u32() ?: 0L
            val pages = f.raw("pages")?.u32() ?: 1L
            val syncId = f.req("sync_id")?.str()
            val ts = f.opt("ts")?.u64()
            f.done()
            return SettingsSync(syncId!!, kind!!, page, pages, entries, ts)
        }

        fun decode(payload: ByteArray): SettingsSync = fromJson(Json.parseObject(payload)).also { it.validate() }
    }
}

enum class RejectReason(val wire: String) {
    USER("user"), INVALID("invalid"), PROTECTED("protected"), LIMIT("limit"),

    /** 모르는 이유(앞으로 추가될 수 있음). 보내지 않는다. */
    UNKNOWN("unknown");

    companion object {
        fun parse(j: Json): RejectReason {
            val s = j.str()
            return entries.firstOrNull { it.wire == s && it != UNKNOWN } ?: UNKNOWN
        }
    }
}

enum class InfoReason(val wire: String) {
    UNKNOWN_KEY("unknown_key"), UNKNOWN("unknown");

    companion object {
        fun parse(j: Json): InfoReason {
            val s = j.str()
            return entries.firstOrNull { it.wire == s && it != UNKNOWN } ?: UNKNOWN
        }
    }
}

enum class Resolution(val wire: String) {
    KEPT_LOCAL("kept_local"), TOOK_REMOTE("took_remote"), NEEDS_USER("needs_user"), UNKNOWN("unknown");

    companion object {
        fun parse(j: Json): Resolution {
            val s = j.str()
            return entries.firstOrNull { it.wire == s && it != UNKNOWN } ?: UNKNOWN
        }
    }
}

data class Rejected(val k: String, val reason: RejectReason)
data class Info(val k: String, val reason: InfoReason)
data class Conflict(val k: String, val resolution: Resolution)

/** SETTINGS_SYNC_RESULT(0x0602). 응답 비트·`in_reply_to`는 쓰지 않고 `sync_id`로 상관한다(2.1.1). */
data class SettingsSyncResult(
    val syncId: String,
    val applied: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val rejected: List<Rejected> = emptyList(),
    val info: List<Info> = emptyList(),
    val conflicts: List<Conflict> = emptyList(),
    val ts: ULong? = null,
) : Message {
    fun validate() {
        uuidOrNull(syncId) ?: throw malformed()
    }

    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["sync_id"] = Json.Str(syncId)
        m["applied"] = Json.Arr(applied.map { Json.Str(it) })
        m["pending"] = Json.Arr(pending.map { Json.Str(it) })
        m["rejected"] = Json.Arr(rejected.map { Json.Obj(linkedMapOf("k" to Json.Str(it.k), "reason" to Json.Str(it.reason.wire))) })
        m["info"] = Json.Arr(info.map { Json.Obj(linkedMapOf("k" to Json.Str(it.k), "reason" to Json.Str(it.reason.wire))) })
        m["conflicts"] = Json.Arr(conflicts.map { Json.Obj(linkedMapOf("k" to Json.Str(it.k), "resolution" to Json.Str(it.resolution.wire))) })
        ts?.let { m["ts"] = Json.num(it) }
        return Json.Obj(m)
    }

    companion object {
        private fun strList(j: Json?): List<String> = j?.arr()?.map { it.str() } ?: emptyList()

        fun fromJson(o: Json.Obj): SettingsSyncResult {
            val f = Fields(o)
            // 사전순: applied, conflicts, info, pending, rejected, sync_id, ts
            val applied = strList(f.raw("applied"))
            val conflicts = f.raw("conflicts")?.arr()?.map {
                val g = Fields(it.obj())
                val k = g.req("k")?.str()
                val r = g.req("resolution")?.let { x -> Resolution.parse(x) }
                g.done()
                Conflict(k!!, r!!)
            } ?: emptyList()
            val info = f.raw("info")?.arr()?.map {
                val g = Fields(it.obj())
                val k = g.req("k")?.str()
                val r = g.req("reason")?.let { x -> InfoReason.parse(x) }
                g.done()
                Info(k!!, r!!)
            } ?: emptyList()
            val pending = strList(f.raw("pending"))
            val rejected = f.raw("rejected")?.arr()?.map {
                val g = Fields(it.obj())
                val k = g.req("k")?.str()
                val r = g.req("reason")?.let { x -> RejectReason.parse(x) }
                g.done()
                Rejected(k!!, r!!)
            } ?: emptyList()
            val syncId = f.req("sync_id")?.str()
            val ts = f.opt("ts")?.u64()
            f.done()
            return SettingsSyncResult(syncId!!, applied, pending, rejected, info, conflicts, ts)
        }

        fun decode(payload: ByteArray): SettingsSyncResult = fromJson(Json.parseObject(payload)).also { it.validate() }
    }
}

// ---------------------------------------------------------------- DEVICE_STATUS (14.2)

enum class Network(val wire: String) {
    WIFI("wifi"), CELLULAR("cellular"), ETHERNET("ethernet"), NONE("none"), UNKNOWN("unknown");

    companion object {
        fun parse(s: String): Network? = entries.firstOrNull { it.wire == s }
    }
}

/**
 * `null`이 "값이 JSON null"(예: 배터리 없는 기기의 `battery_pct`)을 뜻하는 필드를 Kotlin에서 구별하려고 쓰는 포장.
 * [Nullable]에 `value == null`이면 JSON null이다. 필드 자체가 `null`(Kotlin)이면 "없거나 잘못되어 무시".
 */
data class Nullable<T>(val value: T?)

/** DEVICE_STATUS(0x0610). 모든 필드는 "이 메시지에서 유효하게 받은 값"이다(없거나 잘못되면 Kotlin null = 이전 값 유지). */
data class DeviceStatus(
    val batteryPct: Nullable<Int>? = null,
    val charging: Nullable<Boolean>? = null,
    val lowPower: Nullable<Boolean>? = null,
    val network: Network? = null,
    val wifiLevel: Nullable<Int>? = null,
    val lanHint: String? = null,
    val bgConnection: Nullable<Boolean>? = null,
    val enabled: List<String>? = null,
    val needsPermission: List<String>? = null,
    val wantReply: Boolean? = null,
    val ts: ULong? = null,
    /** `network`가 있었지만 모르는 값이라 무시했다(화면에는 `unknown`으로 표시, 14.2). */
    val networkUnrecognized: Boolean = false,
) : Message {
    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        batteryPct?.let { m["battery_pct"] = it.value?.let { v -> Json.num(v.toLong()) } ?: Json.Null }
        charging?.let { m["charging"] = it.value?.let { v -> Json.Bool(v) } ?: Json.Null }
        lowPower?.let { m["low_power"] = it.value?.let { v -> Json.Bool(v) } ?: Json.Null }
        network?.let { m["network"] = Json.Str(it.wire) }
        wifiLevel?.let { m["wifi_level"] = it.value?.let { v -> Json.num(v.toLong()) } ?: Json.Null }
        lanHint?.let { m["lan_hint"] = Json.Str(it) }
        bgConnection?.let { m["bg_connection"] = it.value?.let { v -> Json.Bool(v) } ?: Json.Null }
        enabled?.let { m["enabled"] = Json.Arr(it.map { s -> Json.Str(s) }) }
        needsPermission?.let { m["needs_permission"] = Json.Arr(it.map { s -> Json.Str(s) }) }
        wantReply?.let { m["want_reply"] = Json.Bool(it) }
        ts?.let { m["ts"] = Json.num(it) }
        return Json.Obj(m)
    }

    fun toBytes(): ByteArray = toJson().toBytes()

    companion object {
        /** `enabled`/`needs_permission`에 올 수 있는 기능 이름(2.2 `features` + 16.2의 `mac_` 접두). */
        fun isKnownFeature(name: String): Boolean = name in KNOWN_FEATURES || (name.startsWith("mac_") && name.length > 4)

        private val KNOWN_FEATURES = setOf(
            "file", "file_resume", "clipboard", "page_handoff", "notification", "notification_reply", "call", "sms",
            "screen_view", "photo_sync", "ext", "folder", "settings_sync", "device_status", "mac_browser_url",
        )

        /** `null` 또는 `0..=max` 정수만 받는다. 그 밖(범위 밖·소수·문자열 등)은 Kotlin null(무시). */
        private fun smallIntOrNull(v: Json?, max: ULong): Nullable<Int>? = when (v) {
            null -> null
            is Json.Null -> Nullable(null)
            is Json.Num -> v.asU64()?.takeIf { it <= max }?.let { Nullable(it.toInt()) }
            else -> null
        }

        private fun boolOrNull(v: Json?): Nullable<Boolean>? = when (v) {
            null -> null
            is Json.Null -> Nullable(null)
            is Json.Bool -> Nullable(v.v)
            else -> null
        }

        /** 문자열 배열에서 모르는 기능 이름·문자열이 아닌 항목만 걸러 낸다. 배열이 아니면 필드 전체 무시. */
        private fun featureList(v: Json?): List<String>? {
            val a = (v as? Json.Arr)?.items ?: return null
            val out = ArrayList<String>()
            for (x in a) {
                val s = (x as? Json.Str)?.v
                if (s != null && isKnownFeature(s) && s !in out) out.add(s)
            }
            return out
        }

        /** 파싱된 JSON 객체에서 유효한 필드만 뽑는다. */
        fun fromJson(o: Json.Obj): DeviceStatus {
            val networkRaw = o["network"]
            val network = (networkRaw as? Json.Str)?.v?.let { Network.parse(it) }
            return DeviceStatus(
                batteryPct = smallIntOrNull(o["battery_pct"], 100uL),
                charging = boolOrNull(o["charging"]),
                lowPower = boolOrNull(o["low_power"]),
                network = network,
                wifiLevel = smallIntOrNull(o["wifi_level"], 4uL),
                lanHint = (o["lan_hint"] as? Json.Str)?.v?.takeIf { s ->
                    s.length == 8 && s.all { it in '0'..'9' || it in 'a'..'f' }
                },
                bgConnection = boolOrNull(o["bg_connection"]),
                enabled = featureList(o["enabled"]),
                needsPermission = featureList(o["needs_permission"]),
                wantReply = (o["want_reply"] as? Json.Bool)?.v,
                ts = (o["ts"] as? Json.Num)?.asU64(),
                networkUnrecognized = networkRaw != null && network == null,
            )
        }

        /** 본문 바이트에서. JSON이 깨졌거나 객체가 아니거나 중복 키이면 1004. */
        fun decode(payload: ByteArray): DeviceStatus = fromJson(Json.parseObject(payload))
    }
}
