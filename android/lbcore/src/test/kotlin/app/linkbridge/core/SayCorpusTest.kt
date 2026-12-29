package app.linkbridge.core

import app.linkbridge.say.SaySig
import org.json.JSONObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 시험에 쓰는 말을 모두 모은다. 환경 변수 LB_SAY_OUT 에 파일 이름을 주면 "말\t답의 지문"을 적는다:
 * 안드로이드 시험(SayOnDeviceTest)이 폰의 정규식으로 다시 읽어 견준다.
 */
class SayCorpusTest {
    private val hangul = Regex("[가-힣]")

    private fun corpus(): List<String> {
        val out = LinkedHashSet<String>()
        for (n in listOf("tune", "held")) javaClass.getResourceAsStream("/voice_mass_$n.jsonl")!!.bufferedReader().forEachLine { if (it.isNotBlank()) out += JSONObject(it).getString("say") }
        val block = Regex("\"\"\"([\\s\\S]*?)\"\"\"")
        val quoted = Regex("\"((?:[^\"\\\\\\n]|\\\\.)*)\"")
        for (f in File("src/test/kotlin").walk().filter { it.name.startsWith("Voice") || it.name.startsWith("PhoneAi") }.filter { it.isFile }.sortedBy { it.path }) {
            var t = f.readText()
            block.findAll(t).forEach { m -> m.groupValues[1].lines().forEach { out += it.substringBefore("=>").trim() } }
            t = block.replace(t, "")
            quoted.findAll(t).map { it.groupValues[1] }.filter { '$' !in it }.forEach { out += it.replace("\\n", " ").replace("\\\"", "\"").replace("\\\\", "\\") }
        }
        return out.filter { it.length in 1..200 && hangul.containsMatchIn(it) && '\t' !in it && '\n' !in it }
    }

    @Test fun everySaying() {
        val all = corpus()
        assertTrue(all.size > 10_000, "말이 ${all.size}개뿐이다")
        // 지문이 돌릴 때마다 달라지면 견줄 수 없다.
        all.filterIndexed { i, _ -> i % 100 == 0 }.forEach { assertEquals(SaySig.of(it), SaySig.of(it), it) }
        assertFalse(Regex("@[0-9a-f]{5,}").containsMatchIn(SaySig.of("이지스 7시에 알람 맞춰 줘") + SaySig.of("메모장 열어 줘")))
        val to = System.getenv("LB_SAY_OUT") ?: return
        val lines = all.parallelStream().map { it + "\t" + SaySig.hash(it) }.toList()
        File(to).apply { parentFile.mkdirs() }.writeText(lines.joinToString("\n"))
        println("말 ${lines.size}개를 적었다: $to")
    }
}
