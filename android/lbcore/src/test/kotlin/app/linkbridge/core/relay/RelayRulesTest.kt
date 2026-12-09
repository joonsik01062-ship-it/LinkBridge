package app.linkbridge.core.relay

import app.linkbridge.core.Json
import app.linkbridge.core.MsgType
import app.linkbridge.core.Message
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 규칙 만족 검사(⑧). 실제 `firebase/database.rules.json`을 해석기로 평가한다.
 * 클라이언트가 쓰는 노드(presence, inbox 항목, 사용량 small)의 형태·크기·범위가 규칙이 요구하는 값과 맞는지,
 * 그리고 해석기가 규칙 위반을 실제로 잡아내는지(음성 대조)를 함께 본다.
 */
class RelayRulesTest {
    private val uid = "uid-owner"
    private val rules = RulesEvaluator(rulesFile(), uid)
    private val now = 1_800_000_000_000L
    private val me = "11111111-2222-4333-8444-555555555555"
    private val peerId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"

    private fun check(path: String, v: Json?, db: Any? = null, who: String? = uid, at: Long = now) =
        rules.checkWrite(db, path.split('/').filter { it.isNotEmpty() }, toTree(v), who, at)

    private fun obj(vararg p: Pair<String, Json>) = Json.Obj(linkedMapOf(*p))

    @Test
    fun `앱 상수가 규칙 파일의 값과 같다`() {
        val text = rulesFile().readText()
        assertTrue(text.contains("<= ${RelayLimits.SMALL_COUNT_RULE_MAX} &&"), "msg_count 상한")
        assertTrue(text.contains("<= ${RelayLimits.SMALL_BYTES_RULE_MAX} &&"), "bytes 상한")
        assertTrue(text.contains("<= ${RelayLimits.CT_MAX_CHARS}\""), "ct 길이")
        assertTrue(text.contains("now + ${RelayLimits.EXP_MAX_AHEAD_MS}"), "exp 상한")
        assertEquals(30_000, RelayLimits.SMALL_COUNT_RULE_MAX * 10 / 11)
        assertEquals(100_000_000, RelayLimits.SMALL_BYTES_RULE_MAX * 10 / 11)
    }

    @Test
    fun `presence 쓰기 형태`() {
        val ok = obj("online" to Json.Bool(true), "last_seen" to Json.num(now))
        assertNull(check("v1/devices/$me/presence", ok))
        assertNull(check("v1/devices/$me/presence", obj("online" to Json.Bool(false), "last_seen" to Json.num(now))))
        // 음성 대조
        assertNotNull(check("v1/devices/$me/presence", obj("online" to Json.Bool(true)))) // last_seen 없음
        assertNotNull(check("v1/devices/$me/presence", obj("online" to Json.Str("yes"), "last_seen" to Json.num(now))))
        assertNotNull(check("v1/devices/$me/presence", obj("online" to Json.Bool(true), "last_seen" to Json.num(now), "extra" to Json.num(1))))
        assertNotNull(check("v1/devices/$me/presence", ok, who = "someone-else"))
        assertNotNull(check("v1/devices/NOT-A-UUID/presence", ok))
    }

    private fun inboxEntry(exp: Long = now + 3_600_000, ke: Long = 1, nonceLen: Int = 12, ct: String = Base64.getEncoder().encodeToString(ByteArray(80)), from: String = me) =
        obj(
            "from" to Json.Str(from), "exp" to Json.num(exp), "ke" to Json.num(ke),
            "n" to Json.Str(Base64.getEncoder().encodeToString(ByteArray(nonceLen))), "ct" to Json.Str(ct),
        )

    @Test
    fun `inbox 항목 형태 - 보내기와 지우기`() {
        val key = "-MockPush00000000001"
        assertEquals(20, key.length)
        assertNull(check("v1/devices/$peerId/inbox/$key", inboxEntry()))
        // 이미 있는 항목을 덮어쓰기는 거부(멱등 규칙, 6.4), 지우기는 허용
        val db = rules.set(null, "v1/devices/$peerId/inbox/$key".split('/'), toTree(inboxEntry()))
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(), db))
        assertNull(check("v1/devices/$peerId/inbox/$key", null, db))
        // 음성 대조: 규칙이 요구하는 값에서 벗어나면 거부
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(nonceLen = 9)), "n은 16자(12바이트)")
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(exp = now + 90_000_001)), "exp는 25시간 이내")
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(ke = 0)), "ke는 1 이상")
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(ke = 4_294_967_296)), "ke는 u32 이내")
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(ct = "A".repeat(90_001))), "ct는 90,000자 이하")
        assertNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(ct = "A".repeat(90_000))))
        assertNotNull(check("v1/devices/$peerId/inbox/$key", inboxEntry(from = peerId.uppercase())), "from은 소문자 UUID")
        assertNotNull(check("v1/devices/$peerId/inbox/not-a-push-key", inboxEntry()), "푸시 키 형식")
    }

    @Test
    fun `한 프레임이 최대 크기여도 ct가 규칙 한도 안이다`() {
        // 제어 프레임 상한 64 KiB + 헤더 34 + GCM 태그 16 -> Base64
        val raw = 65_536 + 34 + 16
        val b64 = (raw + 2) / 3 * 4
        assertTrue(b64 <= RelayLimits.CT_MAX_CHARS, "최대 프레임의 Base64($b64)가 규칙 한도 안")
    }

    @Test
    fun `사용량 small 쓰기 범위`() {
        val ym = "2026-12"
        fun small(c: Long, b: Long) = obj("msg_count" to Json.num(c), "bytes" to Json.num(b))
        assertNull(check("v1/usage/$ym/small", small(12, 3400)))
        // 증가 상한: 한 번에 30,000건 / 100,000,000바이트
        assertNull(check("v1/usage/$ym/small", small(30_000, 100_000_000)))
        assertNotNull(check("v1/usage/$ym/small", small(30_001, 0)))
        assertNotNull(check("v1/usage/$ym/small", small(0, 100_000_001)))
        // 월 합계 상한: 33,000 / 110,000,000
        val db = rules.set(null, "v1/usage/$ym/small".split('/'), toTree(small(25_000, 90_000_000)))
        assertNull(check("v1/usage/$ym/small", small(33_000, 110_000_000), db))
        assertNotNull(check("v1/usage/$ym/small", small(33_001, 0), db))
        assertNotNull(check("v1/usage/$ym/small", small(-1, 0)))
        assertNull(check("v1/usage/$ym/small", small(10_000, 0), db)) // 감소(반환)는 허용
        // 월 키는 서버 시각 기준 현재 달(KST) 안: 2026-12는 2026-12(KST) 중 유효
        assertNull(check("v1/usage/2026-12/small", small(1, 1), at = 1_796_000_000_000L)) // 2026-12-30 KST
        assertNotNull(check("v1/usage/2026-09/small", small(1, 1), at = 1_796_000_000_000L))
        assertNotNull(check("v1/usage/2027-03/small", small(1, 1), at = 1_796_000_000_000L))
    }

    @Test
    fun `엔진이 만드는 DEVICE_INFO 항목이 규칙을 통과한다`() {
        RelayEnv().use { e ->
            e.start()
            e.direct = false
            e.peer.presence()
            e.run(16_000) // 15초 뒤 중계 시작
            await(what = "info sent") { e.peer.drain().any { it.type == MsgType.DEVICE_INFO } }
            assertTrue(e.mock.rejected.isEmpty(), e.mock.rejected.joinToString { "${it.method} ${it.path}: ${it.reason}" })
            // 실제로 올라간 presence가 규칙 형태다
            val p = e.mock.get("v1/devices/${e.phoneId}/presence") as Json.Obj
            assertEquals(setOf("online", "last_seen"), p.map.keys)
            assertTrue(Message.encode(e.peer.info()).isNotEmpty())
        }
    }
}
