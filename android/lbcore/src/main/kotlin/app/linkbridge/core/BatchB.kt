package app.linkbridge.core

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/*
 * 배치 B(폰 센서·소리·설정)의 순수 규칙. 센서·마이크·NFC를 직접 읽는 코드는 앱(ui/tools/BatchBSection.kt)에 있고,
 * 여기서는 이미 읽은 숫자(가속도 표본, 음량 숫자, 인식된 글, 설정 상태)만 받아 판정한다. 그래서 JVM 시험으로 합성 표본을 먹여 볼 수 있다.
 * 실제 폰 센서의 값 크기는 기기마다 달라서 기준값은 **추정치**이고, 실기기에서 맞춰 봐야 한다.
 */

private const val GRAVITY = 9.81

private fun dynAccel(x: Double, y: Double, z: Double): Double = abs(sqrt(x * x + y * y + z * z) - GRAVITY)

/** 14. 휙 던지기: 가속도 표본(m/s², 시각 ms)에서 "던지는 동작"(짧고 센 가속 한 번)을 찾는다. 걷기·흔들기·천천히 움직이기는 던지기가 아니다. */
class ThrowDetector(private val threshold: Double = 14.0) {
    private var calmSince = -1L
    private var burstStart = -1L
    private var burstValid = false
    private var peak = 0.0
    private var lastFire = -1_000_000L

    /** 표본 하나를 넣는다. 던지기가 끝났다고 판단되는 순간에만 true. */
    fun feed(t: Long, x: Double, y: Double, z: Double): Boolean {
        val d = dynAccel(x, y, z)
        if (d < CALM) {
            var fire = false
            if (burstStart >= 0) {
                val dur = t - burstStart
                fire = burstValid && peak >= threshold && dur in 50..600 && t - lastFire >= REFRACTORY
                if (fire) lastFire = t
                burstStart = -1; peak = 0.0
                calmSince = t
            }
            if (calmSince < 0) calmSince = t
            return fire
        }
        if (burstStart < 0) {
            burstStart = t; burstValid = calmSince >= 0 && t - calmSince >= 300; peak = d; calmSince = -1
        } else {
            if (d > peak) peak = d
            if (t - burstStart > 600) burstValid = false
        }
        return false
    }

    companion object { private const val CALM = 5.0; private const val REFRACTORY = 1500L }
}

/** 같은 것을 두 번 보내지 않게 막는다(14의 완성 기준). [windowMs] 안에 같은 key를 다시 보내려 하면 거절. */
class DedupeGuard(private val windowMs: Long = 10 * 60_000L) {
    private val sent = HashMap<String, Long>()
    fun allow(key: String, now: Long): Boolean {
        sent.entries.removeAll { now - it.value > windowMs }
        return !sent.containsKey(key)
    }
    fun markSent(key: String, now: Long) { sent[key] = now }
    fun clear() = sent.clear()
}

/**
 * 27. 책상 두드리기: 책상 위에 **평평하게 놓인** 폰의 가속도에서 두드림(짧은 충격)을 세어 "두 번"·"세 번"을 알려 준다.
 * 오작동 막기: 폰이 기울어졌거나 움직이면 무시, 두드리기 전 0.3초는 조용해야 함, 충격 사이가 0.12초보다 짧거나(타자 진동) 4번 이상이면 버림,
 * 한 번만 두드린 것은 무시. 민감도 [sensitivity] 1(둔함)~5(예민).
 */
class KnockDetector(val sensitivity: Int = 3) {
    private val thr: Double = THRESHOLDS[sensitivity.coerceIn(1, 5) - 1]
    private var lastLoud = -1_000_000L
    private var inImpulse = false
    private var count = 0
    private var firstQuiet = false
    private var lastImpulse = -1L
    private var bad = false

    /** 마지막으로 버린 이유(화면 안내용). */
    var lastRejected: String? = null; private set

    private fun reset() { count = 0; lastImpulse = -1; bad = false; firstQuiet = false }

    /** 표본을 넣는다. 두드림 묶음이 끝났을 때 2 또는 3을 돌려주고, 아니면 null. */
    fun feed(t: Long, x: Double, y: Double, z: Double): Int? {
        var result: Int? = null
        if (count > 0 && t - lastImpulse > GROUP_END) {
            result = when {
                bad -> { lastRejected = "타자·진동처럼 보여서 무시했어요."; null }
                !firstQuiet -> { lastRejected = "움직이는 중이어서 무시했어요."; null }
                count == 1 -> null
                count in 2..3 -> { lastRejected = null; count }
                else -> { lastRejected = "너무 많이 쳐서 무시했어요."; null }
            }
            reset()
        }
        val flat = abs(x) < 2.5 && abs(y) < 2.5
        if (!flat) {
            if (count > 0) { lastRejected = "폰이 평평하지 않아서 무시했어요."; reset() }
            lastLoud = t; inImpulse = false
            return result
        }
        val d = dynAccel(x, y, z)
        if (!inImpulse && d >= thr) {
            if (count == 0) { firstQuiet = t - lastLoud >= QUIET; count = 1; lastImpulse = t }
            else {
                if (t - lastImpulse < MIN_GAP) bad = true else { count++; lastImpulse = t }
            }
            inImpulse = true
        } else if (inImpulse && d < thr * 0.5) {
            inImpulse = false
        }
        if (d >= thr * 0.5) lastLoud = t
        return result
    }

    companion object {
        val THRESHOLDS = doubleArrayOf(6.0, 4.5, 3.5, 2.5, 1.8)
        private const val GROUP_END = 700L
        private const val MIN_GAP = 120L
        private const val QUIET = 300L
    }
}

/** 27에서 연결할 수 있는 동작. **안전한 것만**: 폰 화면 표시, 폰 타이머, 정해 둔 주소 열기. 끄기·삭제·입력·클릭 같은 동작은 목록에 없다. */
enum class KnockAction(val label: String) {
    NONE("아무것도 안 함"),
    SHOW_MARK("폰에 표시만 하기"),
    TIMER_5("폰 타이머 5분"),
    OPEN_URL("정해 둔 주소를 노트북에서 열기"),
}

/** 37. 소음 감지: 마이크 PCM 덩어리에서 음량 숫자만 뽑는다(소리는 저장하지 않는다). */
object NoiseLevel {
    /** 0(무음)~90(최대). dBFS+90을 0..90으로 자른 **상대값**이다(보정 안 된 마이크라 실제 dB 소음계가 아니다). */
    fun level(pcm: ShortArray, n: Int = pcm.size): Double {
        if (n <= 0) return 0.0
        var s = 0.0
        for (i in 0 until n) { val v = pcm[i].toDouble(); s += v * v }
        val rms = sqrt(s / n)
        if (rms < 1.0) return 0.0
        return (20 * log10(rms / 32768.0) + 90).coerceIn(0.0, 90.0)
    }

    fun label(level: Double): String = when {
        level < 30 -> "조용함"
        level < 45 -> "보통"
        level < 60 -> "시끄러움"
        else -> "매우 시끄러움"
    }
}

/** 시끄러움이 [loudMs] 이어지면 SUGGEST, 그 뒤 [quietMs] 동안 threshold보다 6 낮으면 CALM. 제안 뒤에는 조용해지기 전까지 다시 제안하지 않는다. */
class NoiseWatch(val threshold: Double = 50.0, private val loudMs: Long = 5_000, private val quietMs: Long = 10_000) {
    enum class Event { SUGGEST, CALM }
    private var loudSince = -1L
    private var lastLoud = -1L
    private var quietSince = -1L
    var suggested = false; private set

    fun feed(t: Long, level: Double): Event? {
        if (level >= threshold) {
            if (loudSince < 0 || t - lastLoud > 1_000) loudSince = t
            lastLoud = t; quietSince = -1
            if (!suggested && t - loudSince >= loudMs) { suggested = true; return Event.SUGGEST }
        } else if (level < threshold - 6) {
            if (suggested) {
                if (quietSince < 0) quietSince = t
                if (t - quietSince >= quietMs) { suggested = false; loudSince = -1; quietSince = -1; return Event.CALM }
            } else if (loudSince >= 0 && t - lastLoud > 1_000) loudSince = -1
        }
        return null
    }
}

/** 13. 발표 코치: 인식된 글에서 말 속도와 '음·어' 횟수를 센다. 인식이 없으면(시간만 측정) [Report.timingOnly]가 true. */
object SpeechCoach {
    private val FILLER = Regex("^(음+|으+음+|흠+|어+|으+어+|에+|에또|그니까|저기|뭐냐|뭐지)$")
    private val PUNCT = Regex("[\\p{P}\\p{S}]")
    private val WS = Regex("\\s+")

    fun syllables(text: String): Int = text.count { !it.isWhitespace() && !PUNCT.matches(it.toString()) }
    fun words(text: String): Int = text.trim().split(WS).count { it.isNotEmpty() }
    fun fillers(text: String): Int = text.trim().split(WS).count { FILLER.matches(PUNCT.replace(it, "")) }

    enum class Pace(val label: String) { SLOW("느린 편"), GOOD("알맞음"), FAST("빠른 편"), UNKNOWN("재지 못함") }

    data class Report(val elapsedMs: Long, val goalMs: Long, val syllables: Int, val words: Int, val fillers: Int, val timingOnly: Boolean) {
        val syllablesPerMin: Int get() = if (elapsedMs < 10_000 || timingOnly) 0 else (syllables * 60_000.0 / elapsedMs).toInt()
        val pace: Pace get() = pace(syllablesPerMin)
        /** 목표 시간과의 차이(초). 양수면 초과. 목표가 없으면 0. */
        val overSec: Int get() = if (goalMs <= 0) 0 else ((elapsedMs - goalMs) / 1000).toInt()
    }

    /** 한국어 발표의 알맞은 속도는 대략 분당 240~360음절(추정치, 사람·내용마다 다름). */
    fun pace(spm: Int): Pace = when {
        spm <= 0 -> Pace.UNKNOWN
        spm < 240 -> Pace.SLOW
        spm > 360 -> Pace.FAST
        else -> Pace.GOOD
    }

    fun report(elapsedMs: Long, goalMs: Long, text: String, recognized: Boolean): Report =
        Report(elapsedMs, goalMs, syllables(text), words(text), fillers(text), !recognized || text.isBlank())

    fun fmt(ms: Long): String { val s = (ms / 1000).toInt(); return "%d분 %02d초".format(s / 60, s % 60) }

    fun summary(r: Report): List<String> = buildList {
        add("걸린 시간 ${fmt(r.elapsedMs)}" + if (r.goalMs > 0) " (목표 ${fmt(r.goalMs)}, " + (if (r.overSec >= 0) "${r.overSec}초 넘김" else "${-r.overSec}초 남김") + ")" else "")
        if (r.timingOnly) add("음성 인식 결과가 없어 시간만 쟀어요. 말 속도·'음/어' 횟수는 알 수 없어요.")
        else {
            add("말한 글자 ${r.syllables}자, ${r.words}어절" + if (r.syllablesPerMin > 0) " → 분당 약 ${r.syllablesPerMin}자(${r.pace.label})" else " (10초 미만이라 속도는 안 재요)")
            add("'음·어·그니까' 같은 군더더기 ${r.fillers}번(인식기가 이런 소리를 빼 버리는 경우가 많아 실제보다 적을 수 있어요)")
        }
    }

    /** 지난 연습과 비교한 한 줄. */
    fun compare(prev: Report?, cur: Report): String? {
        prev ?: return null
        val dt = ((cur.elapsedMs - prev.elapsedMs) / 1000).toInt()
        val parts = mutableListOf(if (dt == 0) "시간은 같아요" else "시간은 지난번보다 ${abs(dt)}초 ${if (dt > 0) "길어요" else "짧아요"}")
        if (!cur.timingOnly && !prev.timingOnly) {
            val df = cur.fillers - prev.fillers
            parts += if (df == 0) "군더더기는 같아요" else "군더더기는 ${abs(df)}번 ${if (df > 0) "늘었어요" else "줄었어요"}"
        }
        return parts.joinToString(", ")
    }

    fun encode(r: Report): String = "${r.elapsedMs}|${r.goalMs}|${r.syllables}|${r.words}|${r.fillers}|${if (r.timingOnly) 1 else 0}"
    fun decode(s: String?): Report? {
        val p = s?.split('|') ?: return null
        if (p.size != 6) return null
        return runCatching { Report(p[0].toLong(), p[1].toLong(), p[2].toInt(), p[3].toInt(), p[4].toInt(), p[5] == "1") }.getOrNull()
    }
}

/** 연결 주치의: 폰의 설정 상태 -> 쉬운 말 진단. 읽기만 하고 아무것도 바꾸지 않는다. */
object ConnectionDoctor {
    enum class Fix { NONE, WIFI, APP_DETAILS, APP_NOTIFICATIONS, BATTERY_OPT, BATTERY_SAVER, VPN, DATA_SAVER }
    enum class Level { PROBLEM, WARN, INFO, OK }

    data class Snapshot(
        val wifiRadioOn: Boolean,
        val onWifi: Boolean,
        val vpnActive: Boolean,
        val batteryOptimizationIgnored: Boolean,
        val powerSaveOn: Boolean,
        val dataSaverOn: Boolean,
        val notificationsAllowed: Boolean,
        /** 주변 기기 검색(Android 13+) 권한이 거부되었나. 해당 없는 버전이면 null. */
        val nearbyDenied: Boolean?,
        val registeredCount: Int,
        val directConnected: Boolean,
        val relayConnected: Boolean,
        val connecting: Boolean,
    )

    data class Finding(val level: Level, val title: String, val explain: String, val fix: Fix, val fixLabel: String?)

    fun diagnose(s: Snapshot): List<Finding> {
        val out = mutableListOf<Finding>()
        if (s.registeredCount == 0) {
            out += Finding(Level.PROBLEM, "등록된 노트북이 없어요", "아직 노트북과 짝을 맺지 않았어요. [기기] 탭에서 노트북 화면의 QR을 읽어 등록해 주세요.", Fix.NONE, null)
        }
        if (!s.wifiRadioOn) {
            out += Finding(Level.PROBLEM, "Wi-Fi가 꺼져 있어요", "같은 Wi-Fi에 있어야 노트북을 바로 찾을 수 있어요. Wi-Fi를 켜 주세요.", Fix.WIFI, "Wi-Fi 설정 열기")
        } else if (!s.onWifi) {
            out += Finding(Level.PROBLEM, "Wi-Fi에 연결돼 있지 않아요", "지금은 모바일 데이터나 다른 연결이에요. 노트북과 같은 Wi-Fi에 연결해 주세요(인터넷 중계는 느리거나 일부 기능이 안 돼요).", Fix.WIFI, "Wi-Fi 설정 열기")
        }
        if (s.vpnActive) {
            out += Finding(Level.WARN, "VPN이 켜져 있어요", "VPN은 같은 Wi-Fi 안의 노트북을 못 찾게 막을 수 있어요. 잠시 꺼 보세요.", Fix.VPN, "VPN 설정 열기")
        }
        if (s.nearbyDenied == true) {
            out += Finding(Level.WARN, "주변 기기 권한이 막혀 있어요", "이 권한이 없으면 같은 Wi-Fi의 노트북을 못 찾는 폰이 있어요. 앱 정보에서 허용해 주세요.", Fix.APP_DETAILS, "앱 정보 열기")
        }
        if (!s.notificationsAllowed) {
            out += Finding(Level.WARN, "알림이 꺼져 있어요", "알림이 꺼져 있으면 연결 상태 표시와 노트북 알림을 못 받아요.", Fix.APP_NOTIFICATIONS, "알림 설정 열기")
        }
        if (!s.batteryOptimizationIgnored) {
            out += Finding(Level.WARN, "배터리 최적화 대상이에요", "화면을 끄면 폰이 앱을 재워서 연결이 끊길 수 있어요. 이 앱을 '제한 없음/최적화 안 함'으로 바꿔 주세요.", Fix.BATTERY_OPT, "배터리 설정 열기")
        }
        if (s.powerSaveOn) {
            out += Finding(Level.WARN, "절전 모드가 켜져 있어요", "절전 모드는 백그라운드 연결을 끊을 수 있어요. 필요할 때만 꺼 보세요.", Fix.BATTERY_SAVER, "절전 설정 열기")
        }
        if (s.dataSaverOn) {
            out += Finding(Level.WARN, "데이터 절약 모드가 켜져 있어요", "백그라운드 연결(특히 인터넷 중계)이 막힐 수 있어요.", Fix.DATA_SAVER, "데이터 절약 설정 열기")
        }
        if (s.directConnected) {
            out += Finding(Level.OK, "지금 노트북과 직접 연결돼 있어요", "같은 Wi-Fi로 바로 연결 중이에요.", Fix.NONE, null)
        } else if (s.relayConnected) {
            out += Finding(Level.INFO, "인터넷 중계로 연결 중이에요", "직접 연결은 아니에요. 같은 Wi-Fi에 있다면 위 항목을 먼저 확인해 보세요.", Fix.NONE, null)
        } else if (s.connecting) {
            out += Finding(Level.INFO, "연결을 시도하는 중이에요", "잠시 기다려 보세요. 계속 안 되면 아래 안내를 확인해 주세요.", Fix.NONE, null)
        } else if (s.registeredCount > 0) {
            out += Finding(Level.INFO, "노트북이 안 보여요", "노트북에서 LinkBridge 앱이 켜져 있는지, 같은 Wi-Fi인지 확인해 주세요. Windows 노트북은 방화벽이 연결을 막을 수 있는데, 폰에서는 노트북 방화벽을 확인할 수 없어요(노트북 앱의 안내를 보세요).", Fix.NONE, null)
            if (out.none { it.level == Level.PROBLEM || it.level == Level.WARN }) {
                out += Finding(Level.INFO, "폰 쪽 설정에서는 문제를 못 찾았어요", "원인이 노트북이나 공유기일 수 있어요(같은 Wi-Fi 안 기기끼리 통신을 막는 '기기 격리' 설정 등).", Fix.NONE, null)
            }
        }
        return out
    }
}

/** 24. 책상 마법 스티커: NFC 스티커(UID)나 QR 스티커(아무 QR)를 저장한 동작과 잇는다. 등록하지 않은 것은 무시한다. */
object Stickers {
    enum class Kind(val label: String) {
        OPEN_URL("노트북에서 사이트 열기"),
        TIMER("폰 타이머(다시 대면 끝)"),
        SCHED_AFTER("N분 뒤 폰에 알림(조건 예약)"),
    }

    data class Sticker(val key: String, val label: String, val kind: Kind, val arg: String)

    const val MAX = 10
    const val DEBOUNCE_MS = 3_000L

    /** NFC UID -> 키. 4바이트 UID가 0x08로 시작하면 읽을 때마다 바뀌는 무작위 번호라 쓸 수 없어 null. */
    fun keyForNfc(uid: ByteArray?): String? {
        if (uid == null || uid.size < 4) return null
        if (uid.size == 4 && uid[0] == 0x08.toByte()) return null
        return "nfc:" + uid.joinToString("") { "%02x".format(it) }
    }

    /** 아무 QR 코드나 스티커로 쓸 수 있다(글자 1~300자). 키는 내용의 SHA-256 앞 16자리. 등록하지 않은 QR은 무시한다. */
    fun keyForQr(raw: String?): String? {
        val r = raw?.trim() ?: return null
        if (r.isEmpty() || r.length > 300) return null
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(r.toByteArray(Charsets.UTF_8))
        return "qr:" + h.take(8).joinToString("") { "%02x".format(it) }
    }

    /** 오류 문구(없으면 null). */
    fun validate(label: String, kind: Kind, arg: String, existing: List<Sticker>, key: String): String? {
        if (label.isBlank() || label.length > 20) return "이름은 1~20자로 적어 주세요."
        if (existing.any { it.key == key }) return "이미 등록된 스티커예요."
        if (existing.size >= MAX) return "스티커는 ${MAX}개까지 등록할 수 있어요."
        return when (kind) {
            Kind.OPEN_URL -> if (PageHandoff.validateUrl(arg.trim()).ok) null else "열 주소가 올바르지 않아요(http/https 주소만)."
            Kind.TIMER, Kind.SCHED_AFTER -> if (arg.trim().toIntOrNull() in 1..180) null else "분은 1~180 사이 숫자로 적어 주세요."
        }
    }

    /** 오늘 안에서 nowH:nowM의 minutes분 뒤 시각. 자정을 넘으면 null(조건 예약의 시각 조건은 하루 안에서만 의미가 있다). */
    fun timeAfter(nowH: Int, nowM: Int, minutes: Int): Pair<Int, Int>? {
        val t = nowH * 60 + nowM + minutes
        return if (t >= 24 * 60) null else t / 60 to t % 60
    }

    sealed class Outcome {
        object Unknown : Outcome()
        object Repeat : Outcome()
        data class Fire(val sticker: Sticker, val starting: Boolean) : Outcome()
    }

    /** 스캔 처리기. 같은 스티커를 3초 안에 또 읽으면 무시(NFC는 한 번 대면 여러 번 읽힘), 타이머 스티커는 대면 때마다 시작/끝 전환. */
    class Session {
        private val lastSeen = HashMap<String, Long>()
        private val running = HashSet<String>()
        fun scan(list: List<Sticker>, key: String, now: Long): Outcome {
            val s = list.firstOrNull { it.key == key } ?: return Outcome.Unknown
            val prev = lastSeen[key]
            lastSeen[key] = now
            if (prev != null && now - prev < DEBOUNCE_MS) return Outcome.Repeat
            if (s.kind != Kind.TIMER) return Outcome.Fire(s, true)
            val start = running.add(key)
            if (!start) running.remove(key)
            return Outcome.Fire(s, start)
        }
        fun timerEnded(key: String) { running.remove(key) }
    }

    fun encode(list: List<Sticker>): String = String(
        Json.Arr(list.map { Json.Obj(linkedMapOf("k" to Json.Str(it.key), "l" to Json.Str(it.label), "t" to Json.Str(it.kind.name), "a" to Json.Str(it.arg))) }).toBytes(),
        Charsets.UTF_8,
    )

    fun decode(text: String?): List<Sticker> {
        if (text.isNullOrBlank()) return emptyList()
        return runCatching {
            (Json.parse(text.toByteArray(Charsets.UTF_8)) as Json.Arr).items.mapNotNull { j ->
                val o = j as? Json.Obj ?: return@mapNotNull null
                val k = (o["k"] as? Json.Str)?.v ?: return@mapNotNull null
                val l = (o["l"] as? Json.Str)?.v ?: return@mapNotNull null
                val kind = runCatching { Kind.valueOf((o["t"] as? Json.Str)?.v ?: "") }.getOrNull() ?: return@mapNotNull null
                Sticker(k, l, kind, (o["a"] as? Json.Str)?.v ?: "")
            }.take(MAX)
        }.getOrDefault(emptyList())
    }
}
