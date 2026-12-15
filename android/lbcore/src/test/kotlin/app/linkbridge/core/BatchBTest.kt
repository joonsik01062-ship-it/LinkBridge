package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BatchBTest {
    private val g = 9.81

    /** 50 Hz 표본: 시각 [t0, t0+ms)를 [mag] 크기로 z축에 채운다. */
    private fun calm(from: Long, ms: Long, step: Long = 20) = (from until from + ms step step).map { Triple(it, 0.0, g) }

    private fun runThrow(det: ThrowDetector, s: List<Triple<Long, Double, Double>>, z: (Triple<Long, Double, Double>) -> Double = { it.third }): Int =
        s.count { det.feed(it.first, it.second, 0.0, z(it)) }

    @Test fun throwDetected() {
        val d = ThrowDetector()
        var n = 0
        for (t in 0L until 1000 step 20) if (d.feed(t, 0.0, 0.0, g)) n++
        for (t in 1000L until 1160 step 20) if (d.feed(t, 0.0, 0.0, g + 22)) n++ // 160 ms 센 가속
        for (t in 1160L until 2000 step 20) if (d.feed(t, 0.0, 0.0, g)) n++
        assertEquals(1, n)
    }

    @Test fun walkingAndSlowMovesAreNotThrows() {
        val d = ThrowDetector()
        var n = 0
        for (t in 0L until 20_000 step 20) { // 걷기: 진폭 4, 2 Hz
            val z = g + 4 * Math.sin(2 * Math.PI * 2 * t / 1000.0)
            if (d.feed(t, 0.0, 0.0, z)) n++
        }
        assertEquals(0, n)
    }

    @Test fun longShakeAndSmallBumpRejected() {
        val d = ThrowDetector()
        var n = 0
        for (t in 0L until 1000 step 20) d.feed(t, 0.0, 0.0, g)
        for (t in 1000L until 2500 step 20) if (d.feed(t, 0.0, 0.0, g + 22)) n++ // 1.5초 계속 = 흔들기
        for (t in 2500L until 3500 step 20) d.feed(t, 0.0, 0.0, g)
        for (t in 3500L until 3600 step 20) if (d.feed(t, 0.0, 0.0, g + 9)) n++ // 약한 툭
        for (t in 3600L until 4600 step 20) if (d.feed(t, 0.0, 0.0, g)) n++
        assertEquals(0, n)
    }

    @Test fun twoThrowsWithinRefractoryCountOnce() {
        val d = ThrowDetector(); var n = 0
        var t = 0L
        fun calmFor(ms: Long) { val e = t + ms; while (t < e) { if (d.feed(t, 0.0, 0.0, g)) n++; t += 20 } }
        fun burst() { val e = t + 120; while (t < e) { if (d.feed(t, 0.0, 0.0, g + 22)) n++; t += 20 } }
        calmFor(1000); burst(); calmFor(400); burst(); calmFor(400)
        assertEquals(1, n)
    }

    @Test fun dedupeBlocksSameKeyUntilWindow() {
        val g = DedupeGuard(1000)
        assertTrue(g.allow("a", 0)); g.markSent("a", 0)
        assertFalse(g.allow("a", 500)); assertTrue(g.allow("b", 500))
        assertTrue(g.allow("a", 1500))
    }

    private class Feeder(sens: Int = 3) {
        val k = KnockDetector(sens); var t = 0L; val out = mutableListOf<Int>()
        fun sample(z: Double, x: Double = 0.0) { k.feed(t, x, 0.0, z)?.let { out += it }; t += 10 } // 100 Hz
        fun quiet(ms: Long) { repeat((ms / 10).toInt()) { sample(9.81) } }
        fun knock(amp: Double = 6.0) { sample(9.81 + amp); sample(9.81 - amp / 2); sample(9.81 + amp / 4); sample(9.81) }
    }

    @Test fun twoAndThreeKnocks() {
        val f = Feeder()
        f.quiet(1000); f.knock(); f.quiet(250); f.knock(); f.quiet(1200)
        f.knock(); f.quiet(250); f.knock(); f.quiet(250); f.knock(); f.quiet(1200)
        assertEquals(listOf(2, 3), f.out)
    }

    @Test fun singleKnockAndManyKnocksIgnored() {
        val f = Feeder()
        f.quiet(1000); f.knock(); f.quiet(1200)
        repeat(5) { f.knock(); f.quiet(250) }; f.quiet(1200)
        assertTrue(f.out.isEmpty())
    }

    @Test fun tiltedPhoneIgnored() {
        val f = Feeder()
        f.quiet(1000)
        // 들고 있어서 기울어짐(x 축 중력 5)
        repeat(30) { f.sample(8.0, x = 5.0) }
        f.knock(); f.quiet(250); f.knock(); f.quiet(1200)
        assertTrue(f.out.isEmpty())
    }

    @Test fun rapidTypingBurstRejected() {
        val f = Feeder()
        f.quiet(1000)
        repeat(8) { f.knock(5.0); f.quiet(70) } // 0.1초도 안 되는 간격 = 진동
        f.quiet(1500)
        assertTrue(f.out.isEmpty())
    }

    @Test fun knockRightAfterMovementIgnored() {
        val f = Feeder()
        f.quiet(1000)
        repeat(10) { f.sample(9.81 + 3.0) } // 100ms 흔들림이 막 끝남
        f.quiet(100)
        f.knock(); f.quiet(250); f.knock(); f.quiet(1200)
        assertTrue(f.out.isEmpty())
    }

    @Test fun sensitivityChangesThreshold() {
        val weak = Feeder(1); weak.quiet(1000); weak.knock(3.0); weak.quiet(250); weak.knock(3.0); weak.quiet(1200)
        assertTrue(weak.out.isEmpty())
        val strong = Feeder(5); strong.quiet(1000); strong.knock(3.0); strong.quiet(250); strong.knock(3.0); strong.quiet(1200)
        assertEquals(listOf(2), strong.out)
    }

    /** 합성 타자 진동 10분: 키 입력마다 감쇠 진동(최대 1.5). 보통 민감도에서 오작동 0. (실제 책상·키보드로는 확인 못 함) */
    @Test fun syntheticTypingTenMinutesNoFalseTrigger() {
        val f = Feeder(3); val rnd = java.util.Random(7)
        var nextKey = 100L
        var amp = 0.0
        val total = 600_000L
        while (f.t < total) {
            if (f.t >= nextKey) { amp = 0.3 + rnd.nextDouble() * 1.2; nextKey = f.t + 60 + rnd.nextInt(300) }
            val z = 9.81 + amp * Math.sin(f.t / 4.0) + (rnd.nextDouble() - 0.5) * 0.2
            f.sample(z); amp *= 0.8
        }
        assertTrue(f.out.isEmpty())
    }

    @Test fun noiseLevelFromPcm() {
        assertEquals(0.0, NoiseLevel.level(ShortArray(100)), 0.0)
        val loud = ShortArray(1600) { (if (it % 2 == 0) 12000 else -12000).toShort() }
        val quiet = ShortArray(1600) { (if (it % 2 == 0) 100 else -100).toShort() }
        assertTrue(NoiseLevel.level(loud) > NoiseLevel.level(quiet))
        assertTrue(NoiseLevel.level(loud) in 50.0..90.0)
    }

    @Test fun noiseWatchSuggestsAfterSustainedLoudThenCalm() {
        val w = NoiseWatch(50.0, 5000, 10_000)
        val ev = mutableListOf<NoiseWatch.Event>()
        for (t in 0L until 4000 step 100) w.feed(t, 60.0)?.let { ev += it }
        assertTrue(ev.isEmpty())
        for (t in 4000L until 8000 step 100) w.feed(t, 60.0)?.let { ev += it }
        assertEquals(listOf(NoiseWatch.Event.SUGGEST), ev)
        for (t in 8000L until 30_000 step 100) w.feed(t, 60.0)?.let { ev += it } // 계속 시끄러워도 다시 제안 안 함
        assertEquals(1, ev.size)
        for (t in 30_000L until 41_000 step 100) w.feed(t, 30.0)?.let { ev += it }
        assertEquals(listOf(NoiseWatch.Event.SUGGEST, NoiseWatch.Event.CALM), ev)
    }

    @Test fun shortNoiseDoesNotSuggest() {
        val w = NoiseWatch(50.0, 5000, 10_000)
        var n = 0
        for (t in 0L until 60_000 step 100) { val lvl = if ((t / 1000) % 4 == 0L) 70.0 else 20.0; if (w.feed(t, lvl) != null) n++ }
        assertEquals(0, n)
    }

    @Test fun speechCounting() {
        val text = "음 안녕하세요 저는 어... 오늘 그니까 발표를 시작하겠습니다."
        assertEquals(3, SpeechCoach.fillers(text))
        assertEquals(8, SpeechCoach.words(text))
        assertEquals(SpeechCoach.syllables("가 나 다."), 3)
        assertEquals(0, SpeechCoach.fillers("그 사람은 어제 왔어요"))
    }

    @Test fun speechPaceAndTimingOnly() {
        val text = "가".repeat(300)
        val r = SpeechCoach.report(60_000, 90_000, text, true)
        assertEquals(300, r.syllablesPerMin); assertEquals(SpeechCoach.Pace.GOOD, r.pace); assertEquals(-30, r.overSec)
        assertEquals(SpeechCoach.Pace.FAST, SpeechCoach.report(60_000, 0, "가".repeat(500), true).pace)
        val t = SpeechCoach.report(75_000, 60_000, "", false)
        assertTrue(t.timingOnly); assertEquals(SpeechCoach.Pace.UNKNOWN, t.pace); assertEquals(15, t.overSec)
        assertTrue(SpeechCoach.summary(t).any { it.contains("시간만") })
        assertEquals(r, SpeechCoach.decode(SpeechCoach.encode(r)))
        assertNotNull(SpeechCoach.compare(r, r)); assertNull(SpeechCoach.compare(null, r))
    }

    private fun snap(
        wifiRadioOn: Boolean = true, onWifi: Boolean = true, vpn: Boolean = false, bat: Boolean = true, ps: Boolean = false, ds: Boolean = false,
        notif: Boolean = true, nearbyDenied: Boolean? = false, reg: Int = 1, direct: Boolean = false, relay: Boolean = false, connecting: Boolean = false,
    ) = ConnectionDoctor.Snapshot(wifiRadioOn, onWifi, vpn, bat, ps, ds, notif, nearbyDenied, reg, direct, relay, connecting)

    @Test fun doctorRules() {
        val ok = ConnectionDoctor.diagnose(snap(direct = true))
        assertTrue(ok.none { it.level == ConnectionDoctor.Level.PROBLEM || it.level == ConnectionDoctor.Level.WARN })
        val off = ConnectionDoctor.diagnose(snap(wifiRadioOn = false))
        assertEquals(ConnectionDoctor.Fix.WIFI, off.first { it.level == ConnectionDoctor.Level.PROBLEM }.fix)
        val all = ConnectionDoctor.diagnose(snap(onWifi = false, vpn = true, bat = false, ps = true, ds = true, notif = false, nearbyDenied = true))
        val fixes = all.map { it.fix }.toSet()
        assertTrue(fixes.containsAll(listOf(
            ConnectionDoctor.Fix.WIFI, ConnectionDoctor.Fix.VPN, ConnectionDoctor.Fix.BATTERY_OPT, ConnectionDoctor.Fix.BATTERY_SAVER,
            ConnectionDoctor.Fix.DATA_SAVER, ConnectionDoctor.Fix.APP_NOTIFICATIONS, ConnectionDoctor.Fix.APP_DETAILS,
        )))
        // 버튼이 있는(fix != NONE) 항목은 항상 버튼 문구가 있다
        assertTrue(all.all { (it.fix == ConnectionDoctor.Fix.NONE) == (it.fixLabel == null) })
        val none = ConnectionDoctor.diagnose(snap(reg = 0))
        assertEquals(ConnectionDoctor.Level.PROBLEM, none.first().level)
        val lost = ConnectionDoctor.diagnose(snap())
        assertTrue(lost.any { it.title.contains("안 보여요") })
        assertTrue(lost.any { it.explain.contains("방화벽") })
    }

    @Test fun stickerKeys() {
        assertEquals("nfc:04a1b2c3d4e5f6", Stickers.keyForNfc(byteArrayOf(4, 0xa1.toByte(), 0xb2.toByte(), 0xc3.toByte(), 0xd4.toByte(), 0xe5.toByte(), 0xf6.toByte())))
        assertNull(Stickers.keyForNfc(byteArrayOf(0x08, 1, 2, 3))) // 무작위 UID
        assertNull(Stickers.keyForNfc(null))
        val k = Stickers.keyForQr("lbsticker:abc123")!!
        assertEquals(k, Stickers.keyForQr(" lbsticker:abc123 "))
        assertTrue(k != Stickers.keyForQr("lbsticker:abc124"))
        assertNull(Stickers.keyForQr("")); assertNull(Stickers.keyForQr("x".repeat(301))); assertNull(Stickers.keyForQr(null))
    }

    @Test fun stickerSessionIgnoresUnknownDebouncesAndToggles() {
        val list = listOf(
            Stickers.Sticker("qr:aaaa1", "과학", Stickers.Kind.OPEN_URL, "https://example.com"),
            Stickers.Sticker("qr:bbbb2", "공부", Stickers.Kind.TIMER, "25"),
        )
        val s = Stickers.Session()
        assertEquals(Stickers.Outcome.Unknown, s.scan(list, "qr:zzzz9", 0))
        assertTrue(s.scan(list, "qr:aaaa1", 0) is Stickers.Outcome.Fire)
        assertEquals(Stickers.Outcome.Repeat, s.scan(list, "qr:aaaa1", 1000))
        val a = s.scan(list, "qr:bbbb2", 10_000) as Stickers.Outcome.Fire
        val b = s.scan(list, "qr:bbbb2", 20_000) as Stickers.Outcome.Fire
        val c = s.scan(list, "qr:bbbb2", 30_000) as Stickers.Outcome.Fire
        assertEquals(listOf(true, false, true), listOf(a.starting, b.starting, c.starting))
    }

    @Test fun stickerValidateAndStore() {
        val l = emptyList<Stickers.Sticker>()
        assertNull(Stickers.validate("과학", Stickers.Kind.OPEN_URL, "https://example.com", l, "qr:aaaa1"))
        assertTrue(Stickers.validate("과학", Stickers.Kind.OPEN_URL, "javascript:alert(1)", l, "qr:aaaa1") != null)
        assertTrue(Stickers.validate("", Stickers.Kind.TIMER, "5", l, "k") != null)
        assertTrue(Stickers.validate("a", Stickers.Kind.TIMER, "0", l, "k") != null)
        val one = listOf(Stickers.Sticker("k", "a", Stickers.Kind.TIMER, "5"))
        assertTrue(Stickers.validate("b", Stickers.Kind.TIMER, "5", one, "k") != null)
        assertEquals(one, Stickers.decode(Stickers.encode(one)))
        assertTrue(Stickers.decode("깨진").isEmpty())
        assertNull(Stickers.timeAfter(23, 50, 30)); assertEquals(10 to 30, Stickers.timeAfter(10, 0, 30))
    }
}
