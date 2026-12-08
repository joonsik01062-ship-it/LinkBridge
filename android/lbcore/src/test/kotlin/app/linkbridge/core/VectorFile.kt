package app.linkbridge.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 공유 테스트 벡터(core/tests/vectors 폴더의 JSON) 로더. 경로는 Gradle이 -Dlb.vectors 로 준다. */
object VectorFile {
    fun load(name: String): JSONObject {
        val dir = System.getProperty("lb.vectors") ?: error("lb.vectors 시스템 속성 없음")
        val f = File(dir, name)
        check(f.isFile) { "테스트 벡터가 없습니다: $f" }
        return JSONObject(f.readText(Charsets.UTF_8))
    }
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
fun hex(s: String): ByteArray = Bytes.fromHex(s)
