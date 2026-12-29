package app.linkbridge

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.linkbridge.core.NavTargets
import app.linkbridge.core.PhoneAlarm
import app.linkbridge.core.TalkReply
import app.linkbridge.core.PhoneAiOrder
import app.linkbridge.core.PhoneAiText
import app.linkbridge.core.TalkState
import app.linkbridge.core.VoiceContext
import app.linkbridge.core.VoiceRoute
import app.linkbridge.core.ToolDeck
import app.linkbridge.link.HandlePrefs
import app.linkbridge.ui.PhoneAi
import app.linkbridge.ui.PhoneAiModel
import app.linkbridge.ui.AppNav
import app.linkbridge.ui.DialMenuView
import app.linkbridge.ui.RingCatalog
import app.linkbridge.ui.RingHost
import app.linkbridge.ui.RingMode
import app.linkbridge.ui.buildToolEntries
import app.linkbridge.ui.future.FxActivity
import app.linkbridge.ui.voice.AegisTalk
import app.linkbridge.ui.voice.PhoneClock
import app.linkbridge.ui.voice.VoiceClock
import app.linkbridge.ui.voice.VoiceControl
import app.linkbridge.ui.voice.VoiceUi
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 화면 둘러보기(CI 에뮬레이터용): 주요 화면을 열어 죽지 않는지 보고 스크린샷을 남긴다. 노트북은 없다(연결 안 된 상태의 화면).
 * 스크린샷은 앱 외부 파일 폴더의 shots/ 에 쌓인다. android/ci/screen-tour.sh 가 시험마다 새 프로세스로 돌려 한 곳이 죽어도 나머지는 본다.
 * 잘림은 자동으로 판정하지 못한다: 스크린샷을 사람이 봐야 한다.
 */
@RunWith(AndroidJUnit4::class)
class ScreenTourTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val shots = File(app.getExternalFilesDir(null), "shots").apply { mkdirs() }
    private val fakeDevice = "00000000-0000-0000-0000-000000000000"

    @Before fun skipFirstRunDialog() = HandlePrefs.setOnboarded(app)

    private fun settle(ms: Long = 1500) { inst.waitForIdleSync(); SystemClock.sleep(ms) }

    private fun shot(name: String) {
        val b = inst.uiAutomation.takeScreenshot() ?: return
        File(shots, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Compose 화면은 `findAccessibilityNodeInfosByText`(가상 노드 검색)를 지원하지 않아 나무를 직접 훑는다. */
    private fun texts(n: android.view.accessibility.AccessibilityNodeInfo): List<String> =
        listOfNotNull(n.text?.toString(), n.contentDescription?.toString()) +
            (0 until n.childCount).flatMap { i -> n.getChild(i)?.let(::texts) ?: emptyList() }

    private fun hasText(root: android.view.accessibility.AccessibilityNodeInfo, text: String) = texts(root).any { text in it }

    private fun assertOnScreen(text: String, where: String) {
        val end = SystemClock.elapsedRealtime() + 8_000
        while (SystemClock.elapsedRealtime() < end) {
            val root = inst.uiAutomation.rootInActiveWindow
            if (root != null && hasText(root, text)) return
            SystemClock.sleep(250)
        }
        shot("FAIL_$where")
        val root = inst.uiAutomation.rootInActiveWindow
        // 우리 앱이 틀린 것인지, 다른 창(시스템 알림창 등)이 가린 것인지 기록만 보고 가를 수 있게 남긴다.
        assertTrue(false, "'$text' 이(가) 화면에 없어요: $where · 맨 앞 창=${root?.packageName} · 보이는 글자=" + root?.let(::texts)?.joinToString(" / ")?.take(300))
    }

    /** 첫 실행 인트로가 화면 순회를 가리지 않게 '봤음'으로 둔다. */
    @org.junit.Before
    fun skipIntro() = IntroPrefs.setAutoPlay(androidx.test.core.app.ApplicationProvider.getApplicationContext(), false)

    private fun main(block: (ActivityScenario<MainActivity>) -> Unit) =
        ActivityScenario.launch(MainActivity::class.java).use { settle(); block(it) }

    private fun ActivityScenario<MainActivity>.go(block: () -> Unit) { onActivity { block() }; settle() }

    @Test fun tabs() = main { s ->
        for (tab in listOf(NavTargets.DEVICES, NavTargets.CONTROL, NavTargets.TOOLS, NavTargets.SETTINGS)) {
            s.go { AppNav.requestTab = tab }
            shot("tab_$tab")
        }
    }

    /** 설정의 '폰 안의 AI': 폰 AI 부품이 없는 에뮬레이터에서 [확인]을 눌러도 죽지 않고 안 된다고 보인다. */
    @Test fun phoneAi() = main { s ->
        s.go { AppNav.requestTab = NavTargets.SETTINGS }
        fun find(n: android.view.accessibility.AccessibilityNodeInfo, ok: (android.view.accessibility.AccessibilityNodeInfo) -> Boolean): android.view.accessibility.AccessibilityNodeInfo? =
            if (ok(n)) n else (0 until n.childCount).firstNotNullOfOrNull { i -> n.getChild(i)?.let { find(it, ok) } }
        fun root() = inst.uiAutomation.rootInActiveWindow
        for (i in 0 until 12) {
            if (root()?.let { hasText(it, "이 폰에 들어 있는 AI") && find(it) { n -> n.text?.toString() == "확인" } != null } == true) break
            root()?.let { r -> find(r) { it.isScrollable } }?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            settle(700)
        }
        assertOnScreen("이 폰에 들어 있는 AI", "phone_ai"); shot("phone_ai_before")
        inst.runOnMainSync { PhoneAi.check() }
        val end = SystemClock.elapsedRealtime() + 30_000
        while (PhoneAi.ui.busy && SystemClock.elapsedRealtime() < end) SystemClock.sleep(250)
        settle(); shot("phone_ai_after")
        assertTrue(!PhoneAi.ui.busy, "폰 안의 AI 확인이 끝나지 않아요")
        assertOnScreen(PhoneAi.ui.title, "phone_ai_after")
    }

    /** 설정의 '폰 안의 AI'에서 받아서 쓰는 AI: 받기 전·받는 중·다 받은 뒤·꺼 둔 때의 모습. 실제로 받지는 않는다. */
    @Test fun phoneAiGet() = main { s ->
        s.go { AppNav.requestTab = NavTargets.SETTINGS }
        fun root() = inst.uiAutomation.rootInActiveWindow
        // 한 화면씩 넘기면 긴 카드의 단추를 지나칠 수 있어, 화면의 3분의 1씩 천천히 민다.
        val m = app.resources.displayMetrics
        for (i in 0 until 40) {
            if (root()?.let { hasText(it, "받기 2.5GB") } == true) break
            inst.uiAutomation.executeShellCommand("input swipe ${m.widthPixels / 2} ${m.heightPixels * 2 / 3} ${m.widthPixels / 2} ${m.heightPixels / 3} 600").close()
            settle(1200)
        }
        assertOnScreen("받기 2.5GB", "phone_ai_get"); shot("phone_ai_get")
        val was = PhoneAiModel.ui
        for ((name, u, text) in listOf(
            Triple("getting", PhoneAiModel.Ui(PhoneAiModel.Get.GETTING, 1_000_000_000), "받는 중이에요"),
            Triple("paused", PhoneAiModel.Ui(PhoneAiModel.Get.PAUSED, 1_000_000_000, "인터넷이 끊겨서 멈췄어요. 이어받기를 눌러 주세요."), "이어받기"),
            Triple("ready", PhoneAiModel.Ui(PhoneAiModel.Get.READY, PhoneAiModel.SIZE), "다 받았어요"),
            Triple("stopped", PhoneAiModel.Ui(PhoneAiModel.Get.READY, PhoneAiModel.SIZE, power = PhoneAiModel.Power.STOPPED), "AI에게 시험"),
            Triple("tried", PhoneAiModel.Ui(PhoneAiModel.Get.READY, PhoneAiModel.SIZE, trial = PhoneAiModel.Trial(answer = "정말 잘하셨습니다.", detail = "첫 글자까지 0.8초, 다 답하는 데 1.9초.")), "AI의 답: 정말 잘하셨습니다."),
            Triple("failed", PhoneAiModel.Ui(PhoneAiModel.Get.READY, PhoneAiModel.SIZE, power = PhoneAiModel.Power.FAILED, why = "GPU: LiteRtLmJniException INTERNAL\nCPU: LiteRtLmJniException INTERNAL", trial = PhoneAiModel.Trial(error = "켜지지 않았어요.")), "켜지지 않았어요."),
        )) { inst.runOnMainSync { PhoneAiModel.showForTest(u) }; settle(); assertOnScreen(text, "phone_ai_$name"); shot("phone_ai_$name") }
        inst.runOnMainSync { PhoneAiModel.showForTest(was) }
    }

    @Test fun zones() = main { s ->
        s.go { AppNav.requestTab = NavTargets.TOOLS }
        shot("tools_home")
        for (z in ToolDeck.Zone.entries) {
            s.go { AppNav.openTools(ToolDeck.zoneTarget(z)) }
            assertOnScreen(z.title, "zone_${z.id}")
            shot("zone_${z.id}")
        }
    }

    /** 구역의 줄과 그 안의 작은 기능을 하나씩 펼친다('더 보기' 안의 것은 펼치면 더 보기도 열린다). */
    private fun rows(z: ToolDeck.Zone) = main { s ->
        val byId = buildToolEntries().associateBy { it.id }
        for (id in ToolDeck.ITEMS.getValue(z).flatMap(ToolDeck::partsOf)) {
            s.go { AppNav.openTools(id) }
            assertOnScreen(byId.getValue(id).title, "row_$id")
            shot("row_${z.id}_$id")
        }
    }

    @Test fun rowsSend() = rows(ToolDeck.Zone.SEND)
    @Test fun rowsFind() = rows(ToolDeck.Zone.FIND)
    @Test fun rowsGuard() = rows(ToolDeck.Zone.GUARD)
    @Test fun rowsAuto() = rows(ToolDeck.Zone.AUTO)
    @Test fun rowsStudy() = rows(ToolDeck.Zone.STUDY)
    @Test fun rowsControl() = rows(ToolDeck.Zone.CONTROL)

    /** 다른 화면 하나: 노트북이 없어 스스로 닫히는 화면도 있다. 여기서 잡는 것은 죽음(프로세스 종료)이다. */
    private fun open(name: String, intent: Intent) {
        ActivityScenario.launch<Activity>(intent).use { settle(3000); shot("screen_$name") }
    }

    /** 링: 열기 → 큰 기능 → 작은 기능 → 뒤로. 왼쪽·오른쪽(왼손 모드) 모두 칸이 화면 안에 있고 서로 겹치지 않는지 실제로 그려 확인한다. */
    @Test fun ring() = main { s ->
        for (right in listOf(false, true)) {
            lateinit var dial: DialMenuView
            fun views(v: android.view.View): List<android.view.View> =
                if (v is android.view.ViewGroup && v !is android.widget.ScrollView) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else listOf(v)
            fun tap(desc: String) = inst.runOnMainSync {
                val v = views(dial).firstOrNull { it.visibility == android.view.View.VISIBLE && it.contentDescription?.startsWith(desc) == true }
                assertTrue(v != null && v.performClick(), "링에서 '$desc' 을(를) 못 눌렀어요")
            }
            fun check(name: String) {
                settle(600)
                s.onActivity {
                    val shown = views(dial).filter { it.visibility == android.view.View.VISIBLE && it.isClickable && it.isShown && it.width == it.height }
                    val r = shown.map { android.graphics.RectF(it.translationX, it.translationY, it.translationX + it.width, it.translationY + it.height) }
                    assertTrue(r.size >= 3, "$name 칸 ${r.size}개")
                    for ((i, x) in r.withIndex()) {
                        assertTrue(x.left >= 0 && x.top >= 0 && x.right <= dial.width && x.bottom <= dial.height, "$name '${shown[i].contentDescription}' 이 화면 밖: $x")
                        for (j in i + 1 until r.size) {
                            val d = kotlin.math.hypot(x.centerX() - r[j].centerX(), x.centerY() - r[j].centerY())
                            assertTrue(d >= (x.width() + r[j].width()) / 2 - 1, "$name 겹침: ${shown[i].contentDescription} / ${shown[j].contentDescription}")
                        }
                    }
                }
                shot("ring_${if (right) "right" else "left"}_$name")
            }
            app.getSharedPreferences("dial_ui", 0).edit().putBoolean("legend_seen", true).commit()
            s.onActivity { a ->
                dial = DialMenuView(a)
                dial.rightSide = right
                dial.setItems { RingCatalog.build(RingMode.PAD, object : RingHost {}) }
                a.addContentView(dial, android.view.ViewGroup.LayoutParams(-1, -1))
            }
            settle(600)
            tap("기능 메뉴"); check("root")
            fun visible(desc: String): Boolean { var ok = false; inst.runOnMainSync { ok = views(dial).any { it.visibility == android.view.View.VISIBLE && it.contentDescription?.startsWith(desc) == true } }; return ok }
            // 다섯 칸짜리 1단계도 돌아가고, 돌려도 겹치거나 사라지지 않는다.
            fun swipeUp() = inst.runOnMainSync {
                val (d, w, h) = Triple(dial.resources.displayMetrics.density, dial.width.toFloat(), dial.height.toFloat())
                val x = if (right) w - 150 * d else 150 * d
                val t = android.os.SystemClock.uptimeMillis()
                fun send(a: Int, y: Float, at: Long) = android.view.MotionEvent.obtain(t, at, a, x, y, 0).let { dial.dispatchTouchEvent(it); it.recycle() }
                send(android.view.MotionEvent.ACTION_DOWN, h / 2 + 40 * d, t)
                for (k in 1..8) { android.os.SystemClock.sleep(40); send(android.view.MotionEvent.ACTION_MOVE, h / 2 + (40 - 10 * k) * d, t + 40L * k) }
                android.os.SystemClock.sleep(150) // 멈췄다가 놓는다(더 돌지 않게)
                send(android.view.MotionEvent.ACTION_UP, h / 2 - 40 * d, t + 470)
            }
            fun y(desc: String): Float { var v = 0f; inst.runOnMainSync { v = views(dial).first { it.contentDescription?.startsWith(desc) == true }.translationY }; return v }
            val before = y("마우스"); swipeUp(); check("root_turned")
            assertTrue(y("마우스") < before - 10, "위로 돌렸는데 [마우스]가 안 올라갔어요")
            tap("글자·복사"); settle(600)
            // 일곱 칸: 여섯 칸만 보이고, 돌리면 마지막 칸이 나온다. 뒤로 갔다 와도 그 자리다.
            assertTrue(!visible("취소"), "처음부터 일곱 칸이 보여요")
            swipeUp(); check("keys_turned")
            assertTrue(visible("취소"), "돌려도 [취소 Esc]가 안 나와요")
            tap("뒤로"); tap("글자·복사"); settle(600)
            assertTrue(visible("취소"), "다시 오면 보던 자리가 아니에요"); tap("뒤로")
            tap("글자·복사"); check("keys"); tap("뒤로")
            tap("미래"); check("future"); tap("기울기·흔들기"); check("tilt"); tap("뒤로"); check("future_back")
            s.onActivity { assertTrue(dial.handleBack() && dial.handleBack() && !dial.isOpen, "뒤로 가기로 링이 닫히지 않아요"); (dial.parent as android.view.ViewGroup).removeView(dial) }
        }
    }

    @Test fun future() = open("future_tools", FxActivity.intent(app, fakeDevice))
    @Test fun holo() = open("holo", HoloActivity.intent(app, fakeDevice))
    @Test fun touchpad() = open("touchpad", TouchpadActivity.intent(app, fakeDevice))
    @Test fun viewer() = open("viewer", ScreenViewerActivity.intent(app, fakeDevice))
    /** 말로 조작 큰 화면: 꺼짐·듣는 중(됨과 안 됨)·고르기. 마이크는 켜지 않는다. */
    @Test fun voice() {
        val v = VoiceControl
        fun row(l: String, m: VoiceUi.Mark, msg: String = "") = VoiceUi.Row(l, m, msg)
        val m = VoiceUi.Mark.OK
        val i = VoiceActivity.intent(app).putExtra(VoiceActivity.EXTRA_STAY_OFF, true)
        ActivityScenario.launch<VoiceActivity>(i).use {
            settle(); shot("voice_off"); assertOnScreen("켜기", "voice_off")
            inst.runOnMainSync {
                v.showForTest(VoiceUi(on = true, heard = "유튜브 열고 아이유 검색해서 첫 번째 거 눌러 줘", note = "첫 번째 것을 못 찾았어요.",
                    rows = listOf(row("유튜브에서 '아이유' 검색", m, "열었어요."), row("1번째 누르기", VoiceUi.Mark.FAIL)), earTrouble = true, news = 1))
            }
            settle(); shot("voice_steps"); assertOnScreen("끄기", "voice_steps")
            inst.runOnMainSync {
                v.showForTest(VoiceUi(on = true, heard = "이지스, 구글 열어서 유튜브 검색", reply = "네, 구글을 열고 유튜브를 검색하겠습니다.", speaking = true,
                    rows = listOf(row("구글에서 '유튜브' 검색", VoiceUi.Mark.DOING)), note = "구글에서 '유튜브' 검색", busy = true, news = 5))
            }
            settle(); shot("voice_reply"); assertOnScreen("네, 구글을 열고 유튜브를 검색하겠습니다.", "voice_reply")
            inst.runOnMainSync { v.showForTest(VoiceUi(on = true, heard = "로그인 눌러", choices = listOf("로그인", "네이버 아이디로 로그인", "다른 방법으로 로그인"), news = 2)) }
            settle(); shot("voice_choices"); assertOnScreen("1. 로그인", "voice_choices")
            inst.runOnMainSync { v.showForTest(VoiceUi(on = true, problem = v.NOT_LINKED, note = v.NOT_LINKED.help, news = 3)) }
            settle(); shot("voice_not_linked"); assertOnScreen("노트북 연결 안 됨", "voice_not_linked")
            inst.runOnMainSync { v.showForTest(VoiceUi(needMic = true, news = 4)) }
            settle(); shot("voice_no_mic"); assertOnScreen("허락하러 가기", "voice_no_mic")
            inst.runOnMainSync { v.showForTest(VoiceUi()) }
        }
    }
    /** 진짜 웹 화면에 이지스를 올려 대답을 하나 받는다. 걸린 시간은 사진에 남는다. */
    @Test fun talk() {
        // 폰의 정규식은 컴퓨터(시험)와 달라서, 말 읽기는 여기서도 돌려 본다. 안 되는 규칙이 하나라도 있으면 여기서 터진다.
        for (said in listOf("안녕 반가워", "이지스 안녕 반가워", "반", "이지스 맨 위로 쭉 올려", "소리 키워 줘", "이지스 화면이 너무 눈부셔", "유튜브 켜고 아이유 검색해 줘", "이지스 7시에 알람 맞춰 줘", "이지스 어 그 메모장 켜 줘", "어제 컴퓨터 끄고 잤어")) {
            VoiceRoute.route(listOf(said), VoiceContext(), open = true, clock = java.time.LocalDateTime.now())
        }
        PhoneAiOrder.plan("소리 키워 줘", "시끄럽게 해 줘", VoiceContext())
        PhoneAiText.tidy("주인님, 반갑습니다! 좋은 하루예요.")
        ActivityScenario.launch<VoiceActivity>(VoiceActivity.intent(app).putExtra(VoiceActivity.EXTRA_STAY_OFF, true)).use {
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val aegis = AegisTalk(app, main)
            val t0 = android.os.SystemClock.elapsedRealtime()
            inst.runOnMainSync { aegis.open() }
            while (!aegis.isReady && android.os.SystemClock.elapsedRealtime() - t0 < 30_000) Thread.sleep(20)
            val load = android.os.SystemClock.elapsedRealtime() - t0
            assertTrue(aegis.isReady, "이지스가 30초 안에 준비되지 않았다")
            fun ask(text: String, asking: Boolean = false): Pair<TalkReply?, Long> {
                val got = java.util.concurrent.CountDownLatch(1); var r: TalkReply? = null; val a = android.os.SystemClock.elapsedRealtime(); var b = a
                inst.runOnMainSync { aegis.reply(text, a, TalkState(false, asking = asking)) { r = it; b = android.os.SystemClock.elapsedRealtime(); got.countDown() } }
                assertTrue(got.await(5, java.util.concurrent.TimeUnit.SECONDS), text)
                return r to b - a
            }
            val (r, ms) = ask("나 피곤해")
            assertTrue(r != null && r.known && r.asks && "알람 맞춰 드릴까요?" in r.text, "$r")
            // 새벽(7시 앞)에는 내일 7시가 하루를 넘으므로 안 된다고 하고 몇 시인지 묻는다.
            ask("내일 아침 7시에 일어나게 알람 부탁해").first.let { assertTrue(it != null && (it.alarm?.hour == 7 || it.asks && "하루 안" in it.text), "$it") }
            // 새 이지스는 모르는 말에 입을 다물지 않고 무슨 뜻인지 되묻는다. 알람을 걸거나 아는 척하지 않으면 된다.
            ask("아브라카다브라 쿵짝").first.let { assertTrue(it == null || it.alarm == null && "뜻" in it.text, "$it") }
            inst.runOnMainSync {
                aegis.close()
                VoiceControl.showForTest(VoiceUi(on = true, heard = "이지스 나 피곤해", reply = r!!.text, speaking = true, note = "준비 ${load}ms · 대답 ${ms}ms", news = 6))
            }
            settle(); shot("voice_talk"); assertOnScreen("알람 맞춰 드릴까요?", "voice_talk")
            inst.runOnMainSync { VoiceControl.showForTest(VoiceUi(on = true, heard = "7시에 알람 맞춰 줘", reply = "앱이 앞에 있지 않아 알람을 아직 맞추지 못했습니다. 말로 조작 화면의 단추를 눌러 주세요.", alarm = "내일 오전 7시 알람 맞추기", news = 7)) }
            settle(); shot("voice_alarm"); assertOnScreen("내일 오전 7시 알람 맞추기", "voice_alarm")
            inst.runOnMainSync { VoiceControl.showForTest(VoiceUi()) }
        }
    }

    /** 폰의 시계 앱에 정말 알람이 생기는지 폰에게 되묻는다. */
    @Test fun alarm() {
        val at = java.time.LocalDateTime.now().plusHours(2)
        ActivityScenario.launch<VoiceActivity>(VoiceActivity.intent(app).putExtra(VoiceActivity.EXTRA_STAY_OFF, true)).use {
            settle()
            var did: VoiceClock.Did? = null
            inst.runOnMainSync { did = PhoneClock(app).set(PhoneAlarm(at.hour, at.minute)) }
            assertEquals(VoiceClock.Did.DONE, did)
            val am = app.getSystemService(android.app.AlarmManager::class.java)
            fun next() = am.nextAlarmClock?.triggerTime?.let { java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(it), java.time.ZoneId.systemDefault()) }
            val end = android.os.SystemClock.elapsedRealtime() + 15_000
            while (next()?.let { it.hour == at.hour && it.minute == at.minute } != true && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(200)
            shot("voice_alarm_set")
            assertEquals(at.hour to at.minute, next()?.let { it.hour to it.minute })
        }
    }
    @Test fun cmd() = open("cmd", CmdActivity.intent(app, fakeDevice))
    @Test fun layout() = open("layout", LayoutActivity.intent(app, fakeDevice))
    @Test fun windows() = open("windows", WindowsActivity.intent(app, fakeDevice))
    @Test fun web() = open("web", WebControlActivity.intent(app, fakeDevice))
    @Test fun cardsAudio() = open("cards_audio", ControlCardsActivity.intent(app, ControlCardsActivity.PAGE_AUDIO))
    @Test fun cardsRemote() = open("cards_remote", ControlCardsActivity.intent(app, ControlCardsActivity.PAGE_REMOTE))
    @Test fun cardsFuture() = open("cards_future", ControlCardsActivity.intent(app, ControlCardsActivity.PAGE_FUTURE))
}
