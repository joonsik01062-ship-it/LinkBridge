package app.linkbridge.ui

import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 모든 링 항목이 [RingHost] 의 실제 함수에 이어져 있는지(빈 동작 아님), 그 함수를 두 화면(또는 공통 [AndroidRingHost])이 실제로 덮어쓰는지 본다.
 * 호출 기록은 [RingHost] 의 모든 함수를 기록하는 가짜(프록시)로 한다: 항목을 누르면 호스트 함수가 하나라도 불려야 한다.
 */
class RingHostWiringTest {
    /** 상태 질문(Boolean·String·Int 를 돌려주는 함수)은 '모든 조건이 갖춰진' 값으로 답해 조건부 항목을 전부 링에 올린다. */
    private class Recorder : InvocationHandler {
        val calls = ArrayList<String>()
        /** 참이면 소리가 켜져 있으나 멈춘 상태로 답한다(그때만 [다시 재생] 이 audioResume 을 부른다). */
        var audioPausedState = false
        /** 참이면 노트북이 폰을 조종·보는 중으로 답한다(그때만 같은 칸이 uniStop·shareStop 을 부른다). */
        var remoteActive = false
        override fun invoke(proxy: Any, m: Method, args: Array<out Any?>?): Any? {
            return when (m.returnType) {
                java.lang.Boolean.TYPE -> when (m.name) {
                    "audioRunning", "audioPaused" -> audioPausedState
                    "uniActive", "shareActive" -> remoteActive
                    "cameraOn" -> false
                    else -> true // futureOn·hasAccel·tiltOn·cameraSupported·uniConsentPending·a11yMissing … 모두 참
                }
                String::class.java -> if (m.name == "audioReason" || m.name == "wandReason" || m.name == "jarvisReason" || m.name == "padReason") null else "1"
                else -> { calls += m.name; null } // Unit 함수: 동작 호출
            }
        }
    }

    private fun host(rec: Recorder): RingHost = Proxy.newProxyInstance(RingHost::class.java.classLoader, arrayOf(RingHost::class.java), rec) as RingHost

    private fun leaves(list: List<DialAction>): List<DialAction> = list.flatMap { if (it is DialAction.Group) leaves(it.children()) else listOf(it) }

    private val allOk = DialModel.Env({ null }, hasGyro = true)

    private fun ring(mode: RingMode, rec: Recorder) = DialModel.resolve(RingCatalog.build(mode, host(rec)), allOk)

    @Test
    fun `링의 모든 실행 항목은 눌렀을 때 실제로 무언가를 한다`() {
        for (mode in RingMode.values()) {
            val rec = Recorder()
            for (a in leaves(ring(mode, rec))) {
                rec.calls.clear()
                when (a) {
                    is DialAction.Keys -> assertTrue(a.keys.isNotEmpty() && a.keys.all { it.key.isNotBlank() }, "[$mode] ${a.id} 키가 비었어요")
                    is DialAction.Open -> assertTrue(a.className.startsWith("app.linkbridge."), "[$mode] ${a.id} 이동 대상이 없어요")
                    is DialAction.Toggle -> { a.onToggle(); assertTrue(rec.calls.isNotEmpty(), "[$mode] 토글 '${a.id}' 이 호스트 함수를 부르지 않아요(빈 동작)") }
                    is DialAction.Run -> { a.run(); assertTrue(rec.calls.isNotEmpty(), "[$mode] 실행 '${a.id}' 가 호스트 함수를 부르지 않아요(빈 동작)") }
                    is DialAction.Disabled -> assertTrue(a.reason.isNotBlank(), "[$mode] 회색 '${a.id}' 에 이유가 없어요")
                    else -> {}
                }
            }
        }
    }

    @Test
    fun `링에서 부르는 모든 호스트 함수는 해당 화면 또는 공통 호스트가 덮어쓰고 있다`() {
        val src = File("src/main/kotlin/app/linkbridge")
        val common = File(src, "ui/RingHostAndroid.kt").readText()
        val screens = mapOf(RingMode.PAD to File(src, "TouchpadActivity.kt").readText(), RingMode.VIEWER to File(src, "ScreenViewerActivity.kt").readText())
        for (mode in RingMode.values()) {
            val rec = Recorder()
            val called = HashSet<String>()
            for (a in leaves(ring(mode, rec))) {
                rec.calls.clear()
                when (a) { is DialAction.Toggle -> a.onToggle(); is DialAction.Run -> a.run(); else -> {} }
                called += rec.calls
            }
            assertTrue(called.isNotEmpty())
            for (name in called) {
                val re = Regex("override fun $name\\b")
                assertTrue(re.containsMatchIn(common) || re.containsMatchIn(screens.getValue(mode)), "[$mode] 호스트 함수 '$name' 을 구현한 곳이 없어요(눌러도 아무 일도 안 함)")
            }
        }
    }

    @Test
    fun `호스트의 모든 동작 함수는 어떤 링 항목에서 불린다(고아 함수 없음)`() {
        val used = HashSet<String>()
        for (mode in RingMode.values()) {
            val rec = Recorder()
            for (a in leaves(ring(mode, rec))) when (a) { is DialAction.Toggle -> a.onToggle(); is DialAction.Run -> a.run(); else -> {} }
            used += rec.calls
            rec.remoteActive = true
            rec.audioPausedState = true // 멈춘 소리 항목([다시 재생])도 한 번 누른다
            for (a in leaves(ring(mode, rec))) when (a) { is DialAction.Toggle -> a.onToggle(); is DialAction.Run -> a.run(); else -> {} }
            used += rec.calls
        }
        // 호스트가 기본 구현만 가진 채 항목이 없는 함수는 링에서 닿지 않는 죽은 코드다.
        val unitFns = RingHost::class.java.methods.filter { it.returnType == Void.TYPE && it.declaringClass == RingHost::class.java }.map { it.name }.toSet()
        // 화면 안 일(키 패널 열기 등)과 소리 값 조절처럼 인자를 받는 함수도 모두 항목에서 불려야 한다.
        assertEquals(emptySet(), unitFns - used - setOf("uniConsent"), "링 항목이 부르지 않는 호스트 함수")
        assertTrue("uniConsent" in used)
    }
}
