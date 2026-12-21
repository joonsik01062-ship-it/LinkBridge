package app.linkbridge.ui

import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 링·도구 목록이 `Class.forName` 으로 여는 화면 클래스는 릴리스(R8)에서 이름이 바뀌거나 지워지면 열리지 않는다.
 * proguard-rules.pro 의 keep 줄에 모두(그리고 `$Companion` 까지) 들어 있는지 본다. 새 화면을 추가하고 keep 을 빼먹으면 여기서 실패한다.
 */
class ProguardKeepTest {
    private fun moduleFile(rel: String): File {
        val a = File(rel); if (a.exists()) return a
        val b = File("app/$rel"); if (b.exists()) return b
        error("파일을 못 찾았어요: $rel (cwd=${File(".").absoluteFile})")
    }

    private val rules: String get() = moduleFile("proguard-rules.pro").readText()

    private fun keeps(cls: String, rules: String) = Regex("(?m)^-keep\\s+class\\s+" + Regex.escape(cls) + "\\s*\\{").containsMatchIn(rules)

    /** RingCatalog 의 CLS_* 상수 전부. */
    private fun catalogClasses(): List<String> = RingCatalog::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.name.startsWith("CLS_") }
        .map { it.isAccessible = true; it.get(null) as String }

    /** 소스에 문자열로 적힌 화면 클래스 이름(ControlTools 의 Via.ACTIVITY 대상 등). */
    private fun literalActivities(): Set<String> {
        val out = sortedSetOf<String>()
        val re = Regex("\"(app\\.linkbridge\\.[A-Za-z0-9_.]*Activity)\"")
        File(moduleFile("src/main/kotlin").path).walkTopDown().filter { it.extension == "kt" }.forEach { f -> re.findAll(f.readText()).forEach { out += it.groupValues[1] } }
        return out
    }

    @Test fun `RingCatalog 상수가 최소 7개(레이아웃·웹·글명령·패드·보기·창목록·홀로) 있다`() {
        val c = catalogClasses()
        assertTrue(c.size >= 7, "CLS_* 가 줄었어요: $c")
        for (n in listOf("LayoutActivity", "WebControlActivity", "CmdActivity", "TouchpadActivity", "ScreenViewerActivity", "WindowsActivity", "HoloActivity")) assertTrue(c.any { it.endsWith(n) }, n)
    }

    @Test fun `모든 CLS 상수와 그 Companion 이 keep 에 있다`() {
        val r = rules
        for (c in catalogClasses()) {
            assertTrue(keeps(c, r), "proguard-rules.pro 에 -keep class $c 가 없어요")
            assertTrue(keeps("$c\$Companion", r), "proguard-rules.pro 에 -keep class $c\$Companion 이 없어요")
        }
    }

    @Test fun `소스에 이름으로 적힌 모든 화면 클래스가 keep 에 있다(FxActivity 포함)`() {
        val r = rules
        val lits = literalActivities()
        assertTrue("app.linkbridge.ui.future.FxActivity" in lits && "app.linkbridge.HoloActivity" in lits, "소스 스캔이 비었어요: $lits")
        for (c in lits) assertTrue(keeps(c, r), "proguard-rules.pro 에 -keep class $c 가 없어요")
        assertTrue(keeps("app.linkbridge.ui.future.FxActivity\$Companion", r))
    }
}
