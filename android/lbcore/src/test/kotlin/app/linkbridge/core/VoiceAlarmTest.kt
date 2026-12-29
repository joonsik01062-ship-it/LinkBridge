package app.linkbridge.core

import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 알람 말과 이지스의 대답 읽기. 지금은 화요일 밤 10시로 둔다. */
class VoiceAlarmTest {
    private val now = LocalDateTime.of(2026, 12, 29, 22, 0, 30)
    private fun show(a: VoiceAlarm.Act?) = when (a) {
        null -> "-"
        is VoiceAlarm.Act.Set -> if (a.alarm.seconds > 0) "${a.alarm.seconds}초" else "%d:%02d".format(a.alarm.hour, a.alarm.minute)
        is VoiceAlarm.Act.Say -> when (a.text) { VoiceAlarm.ASK -> "묻기"; VoiceAlarm.FAR -> "하루 넘음"; VoiceAlarm.BAD -> "못 알아들음"; VoiceAlarm.PAST -> "지남"; VoiceAlarm.OTHER -> "시계 앱"; else -> "알겠음" }
    }
    private fun same(table: String, f: (String) -> String) {
        val l = table.trimIndent().lines().map { it.split(" => ") }
        assertEquals(l.joinToString("\n") { "${it[0]} => ${it[1]}" }, l.joinToString("\n") { "${it[0]} => ${f(it[0])}" })
    }

    @Test fun `또렷한 알람 말은 이름 없이도 된다`() = same("""
        내일 아침 7시에 깨워 줘 => 7:00
        오후 3시 반에 알람 맞춰 줘 => 15:30
        10분 뒤에 알람 맞춰 줘 => 600초
        10분 뒤에 알려 줘 => 600초
        한 시간 반 뒤에 깨워 줘 => 5400초
        30초 후에 알려 줘 => 30초
        5분 타이머 맞춰 줘 => 300초
        타이머 십오 분 맞춰 줘 => 900초
        3분 있다가 알려 줘 => 180초
        알람 맞춰 줘 => 묻기
        내일 알람 맞춰 줘 => 묻기
        알람 좀 맞춰 주세요 => 묻기
        알람 7시로 맞춰 줘 => 7:00
        일곱 시 삼십 분에 알람 맞춰 줘 => 7:30
        7:30에 알람 맞춰줘. => 7:30
        나 내일 6시 반에 꼭 깨워 줘 => 6:30
        밤 11시에 알람 맞춰 줘 => 23:00
        11시에 알람 맞춰 줘 => 11:00
        12시에 알람 맞춰 줘 => 0:00
        내일 12시에 알람 맞춰 줘 => 12:00
        자정에 알람 맞춰 줘 => 0:00
        오늘 9시에 알람 맞춰 줘 => 지남
        25시에 알람 맞춰 줘 => 못 알아들음
        매일 7시에 알람 맞춰 줘 => 하루 넘음
        월요일 7시에 깨워 줘 => 하루 넘음
        내일 밤 11시에 알람 맞춰 줘 => 하루 넘음
        30시간 뒤에 깨워 줘 => 하루 넘음
        알람 꺼 줘 => 시계 앱
    """) { show(VoiceAlarm.order(it, now)) }

    @Test fun `옆 사람 말과 노트북 일은 알람이 아니다`() {
        for (x in """
            엄마 나 내일 7시에 깨워 줘
            엄마가 7시에 깨워 줘서 일어났어
            내일 7시에 동생 깨워 줘
            알람 맞췄어?
            알람 맞춰 놨는데 못 들었어
            내일 7시에 일어나야 돼
            7시에 알람 울렸어
            아까 알람 맞춰 줬잖아
            알람 앱 열어 줘
            알람 켜 줘
            알람 맞추는 법 검색해 줘
            알람 맞춰 줘라고 입력해 줘
            유튜브에서 알람 소리 틀어 줘
            10분 뒤에 노트북 꺼 줘
            타이머 꺼 줘
            7시
            응
            깨워
            3시에 알려 줘
            알람 맞추지 마
        """.trimIndent().lines()) assertNull(VoiceAlarm.order(x, now), x)
    }

    @Test fun `이름을 부르면 짧게 말해도 된다`() {
        same("""
            7시 30분 알람 => 7:30
            내일 7시에 깨워 => 7:00
            알람 => 묻기
            깨워 줘 => 묻기
            내일 7시에 약 먹으라고 알려 줘 => 7:00
        """) { show(VoiceAlarm.order(it, now, called = true)) }
        assertEquals("약 먹으라고", (VoiceAlarm.order("내일 7시에 약 먹으라고 알려 줘", now, true) as VoiceAlarm.Act.Set).alarm.label)
    }

    @Test fun `물은 뒤의 대답`() = same("""
        응 => 묻기
        그래 맞춰 줘 => 묻기
        네, 부탁해요 => 묻기
        응 7시 => 7:00
        일곱 시 반으로 해 줘 => 7:30
        7시요 => 7:00
        내일 아침 여섯 시 => 6:00
        30분 뒤 => 1800초
        아니 => 알겠음
        아니 괜찮아 => 알겠음
        됐어 => 알겠음
        나 배고파 => -
        응 그래서 어제 갔는데 => -
        유튜브 열어 줘 => -
    """) { show(VoiceAlarm.answer(it, now)) }

    private fun heard(x: String, asking: Boolean = false, open: Boolean = false) = VoiceRoute.route(listOf(x), VoiceContext(front = "네이버 chrome.exe"), open, now, asking)

    @Test fun `노트북 일과 섞어 말해도 둘 다 한다`() {
        for (x in listOf("유튜브 열고 내일 7시에 알람 맞춰 줘", "내일 7시에 알람 맞추고 유튜브 열어 줘")) heard(x).let {
            assertEquals("7:00", show(it.alarm), x); assertEquals(listOf(VoiceStep(VoiceOp.OPEN, "유튜브")), (it.result as VoiceResult.Do).steps, x)
        }
        heard("노트북 끄고 7시에 알람 맞춰 줘").let { assertEquals("7:00", show(it.alarm)); assertTrue(it.result is VoiceResult.Unknown) }
        heard("피곤한데 10분 뒤에 깨워 줘").let { assertEquals("600초", show(it.alarm)); assertTrue(it.result is VoiceResult.Ignore) }
        // 앞말의 날을 잃지 않는다.
        assertEquals("하루 넘음", show(heard("월요일에 회의가 있으니까 7시에 알람 맞춰 줘").alarm))
        assertEquals("7:00", show(heard("이지스 7시 알람").alarm)); assertNull(heard("7시 알람").alarm)
    }

    @Test fun `물어 두지 않았으면 응과 7시는 알람이 아니다`() {
        for (x in listOf("응", "7시", "아니")) { assertNull(heard(x, open = true).alarm, x); assertNull(heard(x, asking = true).alarm, x); assertTrue(heard(x, asking = true, open = true).alarm != null, x) }
        assertNull(VoiceRoute.route(listOf("알람 맞춰 줘"), VoiceContext()).alarm) // 시계가 없으면 받지 않는다
    }

    @Test fun `맞춘 뒤에 하는 말`() {
        assertEquals("네, 내일 오전 7시 알람을 맞췄습니다.", VoiceReply.alarmSet(PhoneAlarm(7, 0), now))
        assertEquals("네, 오후 11시 5분 알람을 맞췄습니다.", VoiceReply.alarmSet(PhoneAlarm(23, 5), now))
        assertEquals("네, 1시간 30분 뒤에 울리게 맞췄습니다.", VoiceReply.alarmSet(PhoneAlarm(seconds = 5400), now))
    }

    @Test fun `이지스의 대답을 읽는다`() {
        fun j(text: String, c: String, acts: String = "[]", state: String = "{\\\"n\\\":1}") = AegisReply.read("""{"text":"$text","topic":"","confidence":$c,"matched":"x","actions":$acts,"state":"$state"}""")
        assertEquals(TalkReply("안녕하세요."), j("안녕하세요.", "0.95")!!.reply); assertEquals("{\"n\":1}", j("안녕하세요.", "0.95")!!.state)
        assertEquals(null, j("아무 말", "0.1")!!.reply); assertEquals(TalkReply("그러셨군요."), j("그러셨군요.", "0.3")!!.reply)
        assertTrue(j("알람 맞춰 드릴까요?", "0.95", state = "{\\\"pend\\\":{\\\"type\\\":\\\"alarm\\\"}}")!!.reply!!.asks)
        assertEquals(PhoneAlarm(7, 5), j("네.", "1", """[{"type":"alarm","hour":7,"minute":5,"label":""}]""")!!.reply!!.alarm)
        // 우리가 못 하는 일은 했다고 하지 않는다.
        for (a in listOf("""[{"type":"memo","text":"우유"}]""", """[{"type":"alarm","hour":31,"minute":0}]""", """[{"type":"alarm","hour":7,"minute":0},{"type":"call"}]""", "[3]")) assertEquals(TalkReply("그 일은 제가 할 수 없습니다."), j("네, 했습니다.", "1", a)!!.reply, a)
        assertNull(AegisReply.read("null")); assertNull(AegisReply.read("")); assertNull(j("a", "1", state = "x"))
    }
}
