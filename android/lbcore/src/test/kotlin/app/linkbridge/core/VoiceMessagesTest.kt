package app.linkbridge.core

import app.linkbridge.core.link.LinkFrames
import app.linkbridge.core.relay.RelayRoutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceMessagesTest {
    private val v = VectorFile.load("voice_messages.json")
    private fun cases(k: String) = v.getJSONArray(k).objects().map { it.getString("name") to it.getString("body").toByteArray(Charsets.UTF_8) }

    @Test
    fun typesAreLanOnlyAndInFrameSets() {
        for (o in v.getJSONArray("types").objects()) {
            val t = MsgType.fromValue(o.getInt("value"))
            assertEquals(o.getString("name"), t?.name)
            assertFalse(t!!.isData)
            assertFalse(RelayRoutes.allowed(t), "$t 는 중계 금지")
            for (s in ConnState.entries) assertEquals(s == ConnState.AUTHENTICATED, s.allows(t))
        }
        assertTrue(MsgType.VOICE_RUN in LinkFrames.OUT && MsgType.VOICE_RUN !in LinkFrames.IN)
        assertTrue(MsgType.VOICE_STATE in LinkFrames.IN && MsgType.VOICE_STATE !in LinkFrames.OUT)
        assertEquals(v.getString("feature"), VoiceMessages.FEATURE)
        assertEquals(v.getInt("max_body"), VoiceMessages.MAX_BODY)
    }

    @Test
    fun sharedVectors() {
        for ((n, b) in cases("run_ok")) {
            val r = assertNotNull(VoiceMessages.parseRun(b), n)
            // 다시 만들면 글자까지 같다.
            val again = r.steps?.let { VoiceMessages.run(r.id, it, r.unnamed) } ?: VoiceMessages.cancel(r.id)
            assertEquals(String(b, Charsets.UTF_8), String(again!!, Charsets.UTF_8), n)
        }
        for ((n, b) in cases("run_bad")) assertNull(VoiceMessages.parseRun(b), n)
        for ((n, b) in cases("state_ok")) assertEquals(String(b, Charsets.UTF_8), String(VoiceMessages.state(assertNotNull(VoiceMessages.parseState(b), n))!!, Charsets.UTF_8), n)
        for ((n, b) in cases("state_bad")) assertNull(VoiceMessages.parseState(b), n)
    }

    @Test
    fun everyOpHasAVector() {
        val used = cases("run_ok").flatMap { VoiceMessages.parseRun(it.second)?.steps ?: emptyList() }.map { it.op }.toSet()
        assertEquals(VoiceOp.entries.toSet(), used)
    }

    @Test
    fun oldLaptopMeansUpdate() = assertTrue("업데이트" in VoiceMessages.stateText(VoiceMessages.State("a1", 0, VoiceMessages.St.BAD, "알아들을 수 없는 명령이에요.")))

    @Test
    fun encoderRefusesBadSteps() {
        assertNull(VoiceMessages.run("a1", emptyList()))
        assertNull(VoiceMessages.run("a1", List(9) { VoiceStep(VoiceOp.BACK) }))
        assertNull(VoiceMessages.run("A", listOf(VoiceStep(VoiceOp.BACK))))
        assertNull(VoiceMessages.run("a1", listOf(VoiceStep(VoiceOp.BACK, "글"))))
        assertNull(VoiceMessages.run("a1", listOf(VoiceStep(VoiceOp.OPEN))))
        assertNull(VoiceMessages.run("a1", listOf(VoiceStep(VoiceOp.TYPE, "a\uD800b"))))
        assertNull(VoiceMessages.run("a1", List(8) { VoiceStep(VoiceOp.TYPE, "가".repeat(400)) })) // 4KB 넘음
        assertTrue(VoiceMessages.validId(VoiceMessages.newId()))
        assertEquals(50, List(50) { VoiceMessages.newId() }.toSet().size)
    }

    @Test
    fun onlyOkContinues() {
        for (s in VoiceMessages.St.entries) {
            assertEquals(s != VoiceMessages.St.OK, s.terminal)
            assertTrue(VoiceMessages.stateText(VoiceMessages.State("a1", 0, s)).isNotBlank())
        }
    }

    @Test
    fun probeAsksForNothing() {
        assertEquals("{\"id\":\"v1\",\"steps\":[]}", VoiceMessages.probe("v1")!!.decodeToString())
        assertEquals(null, VoiceMessages.parseRun(VoiceMessages.probe("v1")!!)); assertEquals(null, VoiceMessages.probe("X!"))
    }
}
