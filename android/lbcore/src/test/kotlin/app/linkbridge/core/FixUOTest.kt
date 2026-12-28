package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 수정팀 U/O: 카메라 수명주기·포인터 소유·자비스 확인/흐름·자리 지킴이 '모름'·센서 계획. 합성 입력이며 실기기 값이 아니다. */
class FixUOTest {
    // ───── #2 카메라 수명주기: 상태별 stop 이 안전 ─────
    @Test fun `INITIALIZED 에서 바로 DESTROYED 로 가지 않는다`() {
        val m = CamLifecycleModel()
        val steps = m.stopSteps()
        assertEquals(listOf(CamLifecycleModel.S.CREATED, CamLifecycleModel.S.DESTROYED), steps) // 라이브러리는 INITIALIZED→DESTROYED 를 던진다
        assertEquals(CamLifecycleModel.S.DESTROYED, m.state)
    }
    @Test fun `STARTED 와 CREATED 는 한 단계로 파괴`() {
        val m = CamLifecycleModel(); m.startTarget()
        assertEquals(listOf(CamLifecycleModel.S.DESTROYED), m.stopSteps())
    }
    @Test fun `stop 을 여러 번 불러도 두 번째부터는 빈 목록`() {
        val m = CamLifecycleModel(); m.stopSteps()
        assertTrue(m.stopSteps().isEmpty()); assertTrue(m.stopSteps().isEmpty())
    }
    @Test fun `파괴된 뒤에는 시작하지 않는다 - 모델 로드 중 stop 뒤 bind 방어`() {
        val m = CamLifecycleModel(); m.stopSteps()
        assertNull(m.startTarget()); assertEquals(CamLifecycleModel.S.DESTROYED, m.state)
    }
    @Test fun `시작은 한 번만`() {
        val m = CamLifecycleModel(); assertNotNull(m.startTarget()); assertNull(m.startTarget())
    }

    // ───── 손 없음 자동 잠금 ─────
    @Test fun `손이 한 번도 안 보였으면 잠그지 않는다`() {
        val l = HandIdleLock(3000); assertFalse(l.shouldLock(60_000, true))
    }
    @Test fun `손이 보인 뒤 3초 넘게 없으면 한 번만 잠근다`() {
        val l = HandIdleLock(3000); l.seen(1000)
        assertFalse(l.shouldLock(3900, true)); assertTrue(l.shouldLock(4000, true)); assertFalse(l.shouldLock(9000, true))
        l.seen(10_000); assertTrue(l.shouldLock(13_000, true))
    }
    @Test fun `옵션이 꺼져 있으면 잠그지 않는다`() {
        val l = HandIdleLock(3000); l.seen(0); assertFalse(l.shouldLock(60_000, false))
    }

    // ───── #4 포인터 소유 전이표 ─────
    @Test fun `전이표 - 새로 켜면 먼저 켠 것을 끄고 이유를 낸다`() {
        val kinds = listOf(PointerKind.WAND, PointerKind.HAND, PointerKind.TILT, PointerKind.AIR_MOUSE)
        for (a in kinds) for (b in kinds) {
            val m = PointerOwnerModel()
            val first = m.claim(a); assertNull(first.displaced); assertNull(first.reason); assertEquals(a, m.owner)
            val c = m.claim(b)
            if (a == b) { assertNull(c.displaced) } else {
                assertEquals(a, c.displaced, "$a→$b"); assertTrue(c.reason!!.contains(a.label) && c.reason!!.contains(b.label))
            }
            assertEquals(b, m.owner)
        }
    }
    @Test fun `끄면 TOUCH 로 돌아가고 이미 넘어간 소유는 건드리지 않는다`() {
        val m = PointerOwnerModel(); m.claim(PointerKind.WAND); m.claim(PointerKind.HAND)
        m.release(PointerKind.WAND) // 꺼진 지휘봉이 뒤늦게 release 해도 HAND 는 유지
        assertEquals(PointerKind.HAND, m.owner)
        m.release(PointerKind.HAND); assertEquals(PointerKind.TOUCH, m.owner)
        assertNull(m.claim(PointerKind.TOUCH).displaced)
    }

    // ───── #10 자리 지킴이 '모름' ─────
    @Test fun `얼굴 검사가 연속 실패하면 UNKNOWN 이고 자동 잠금 제안을 하지 않는다`() {
        val e = FxPresenceEngine(); var t = 0L
        while (t <= 15_000) { e.feed(t, 1); t += 500 } // 앉아 있었음
        assertEquals(FxPresenceEngine.State.PRESENT, e.state)
        assertFalse(e.feedFailure(t)); assertFalse(e.feedFailure(t)) // 두 번까지는 참는다
        assertTrue(e.feedFailure(t)); assertEquals(FxPresenceEngine.State.UNKNOWN, e.state); assertTrue(e.blind)
        var sug = false
        while (t <= 200_000) { t += 500; if (e.feedFailure(t) ) sug = true }
        assertFalse(sug); assertEquals(FxPresenceEngine.State.UNKNOWN, e.state)
        // 복구 뒤에도 옛 기록 때문에 곧바로 자리 비움이 되지 않는다
        var ev = false
        for (i in 0 until 100) { t += 500; if (e.feed(t, 0) == FxPresenceEngine.Event.SUGGEST_LOCK) ev = true }
        assertFalse(ev)
    }
    @Test fun `실패가 간헐적이면 판정이 이어진다`() {
        val e = FxPresenceEngine(); var t = 0L
        while (t <= 15_000) { e.feed(t, 1); t += 500 }
        e.feedFailure(t); e.feedFailure(t); e.feed(t, 1)
        e.feedFailure(t); e.feedFailure(t)
        assertEquals(FxPresenceEngine.State.PRESENT, e.state); assertFalse(e.blind)
        var sug = false
        while (t <= 60_000) { t += 500; if (e.feed(t, 0) == FxPresenceEngine.Event.SUGGEST_LOCK) sug = true }
        assertTrue(sug) // 실제로 얼굴이 없으면 제안한다
    }

    // ───── #10/#11 마이크 오류·센서 계획·사용 중 표시 ─────
    @Test fun `마이크 읽기 오류 코드에 한국어 이유`() {
        for (c in listOf(-1, -2, -3, -6)) assertTrue(FxMicFailure.text(c).isNotBlank())
        assertTrue(FxMicFailure.text(-6).contains("끊"))
    }
    @Test fun `센서는 켜진 기능이 필요할 때만`() {
        val none = FxSensorPlan.of(false, false, false, false, false, false)
        assertEquals(FxSensorPlan(false, false, false, false), none)
        assertEquals(FxSensorPlan(false, false, false, false), FxSensorPlan.of(true, false, false, false, false, true)) // HUD·자리 지킴이는 센서 불필요
        assertEquals(FxSensorPlan(true, false, true, true), FxSensorPlan.of(false, true, false, false, false, false))
        assertEquals(FxSensorPlan(false, true, true, false), FxSensorPlan.of(false, false, false, true, false, false))
        assertEquals(FxSensorPlan(false, false, true, false), FxSensorPlan.of(false, false, false, false, true, false))
    }
    @Test fun `사용 중 한 줄 요약`() {
        assertNull(UseSummary.line(false, false, false))
        assertEquals("● 카메라·마이크·움직임 센서 사용 중 (저장·전송 안 함)", UseSummary.line(mic = true, camera = true, motion = true))
        assertTrue(UseSummary.line(true, false, false)!!.startsWith("● 마이크"))
    }
}
