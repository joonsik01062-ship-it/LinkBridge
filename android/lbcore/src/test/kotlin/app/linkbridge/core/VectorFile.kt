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

/**
 * 같은 벡터 파일을 제품 코드의 엄격 JSON 파서([Json])로 읽는다. org.json은 `50.0`을 `50`으로 바꾸고 숫자 원문을 잃으므로
 * (tv24의 "정수 표기만 받는다" 사례), 초안 4 벡터(tv19, tv23~tv27)는 이 로더를 쓴다. 복사본은 만들지 않는다.
 */
fun VectorFile.loadJson(name: String): Json.Obj {
    val dir = System.getProperty("lb.vectors") ?: error("lb.vectors 시스템 속성 없음")
    val f = File(dir, name)
    check(f.isFile) { "테스트 벡터가 없습니다: $f" }
    return Json.parseObject(f.readBytes())
}
