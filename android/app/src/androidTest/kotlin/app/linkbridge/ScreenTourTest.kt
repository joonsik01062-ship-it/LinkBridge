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
import app.linkbridge.core.ToolDeck
import app.linkbridge.link.HandlePrefs
import app.linkbridge.ui.AppNav
import app.linkbridge.ui.buildToolEntries
import app.linkbridge.ui.future.FxActivity
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
        inst.uiAutomation.rootInActiveWindow?.let { println("보이는 글자($where): " + texts(it).joinToString(" | ")) }
        assertTrue(false, "'$text' 이(가) 화면에 없어요: $where")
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

    @Test fun zones() = main { s ->
        s.go { AppNav.requestTab = NavTargets.TOOLS }
        shot("tools_home")
        for (z in ToolDeck.Zone.entries) {
            s.go { AppNav.openTools(ToolDeck.zoneTarget(z)) }
            assertOnScreen(z.title, "zone_${z.id}")
            shot("zone_${z.id}")
        }
    }

    /** 구역의 줄을 하나씩 펼친다('더 보기' 안의 것은 펼치면 더 보기도 열린다). */
    private fun rows(z: ToolDeck.Zone) = main { s ->
        val byId = buildToolEntries().associateBy { it.id }
        for (id in ToolDeck.ITEMS.getValue(z)) {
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

    @Test fun future() = open("future_tools", FxActivity.intent(app, fakeDevice))
    @Test fun holo() = open("holo", HoloActivity.intent(app, fakeDevice))
    @Test fun touchpad() = open("touchpad", TouchpadActivity.intent(app, fakeDevice))
    @Test fun viewer() = open("viewer", ScreenViewerActivity.intent(app, fakeDevice))
    @Test fun cmd() = open("cmd", CmdActivity.intent(app, fakeDevice))
    @Test fun layout() = open("layout", LayoutActivity.intent(app, fakeDevice))
    @Test fun windows() = open("windows", WindowsActivity.intent(app, fakeDevice))
    @Test fun web() = open("web", WebControlActivity.intent(app, fakeDevice))
    @Test fun cardsAudio() = open("cards_audio", ControlCardsActivity.intent(app, ControlCardsActivity.PAGE_AUDIO))
    @Test fun cardsRemote() = open("cards_remote", ControlCardsActivity.intent(app, ControlCardsActivity.PAGE_REMOTE))
    @Test fun cardsFuture() = open("cards_future", ControlCardsActivity.intent(app, ControlCardsActivity.PAGE_FUTURE))
}
