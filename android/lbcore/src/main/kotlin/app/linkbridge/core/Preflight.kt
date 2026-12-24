package app.linkbridge.core

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * 보내기 전 검사: 사용자가 정한 규칙(과목별로 여러 벌)으로 파일 이름·크기·글 속 빈칸·학번을 점검한다. 순수 로컬 로직(AI·네트워크 없음).
 * 읽을 수 있는 형식은 글 파일(txt·md·csv·코드류)과 docx·hwpx(압축 안의 글만 꺼낸다). 그 밖의 형식(pdf·hwp·pptx·xlsx·그림 등)은
 * 내용을 읽지 못하므로 [Severity.MANUAL]("직접 확인")로 따로 알린다. 고치는 일은 사용자가 정한다(자동으로 바꾸지 않는다).
 */
object Preflight {
    enum class Severity { FAIL, WARN, MANUAL }

    data class Finding(val severity: Severity, val message: String, val line: Int? = null)

    /** 규칙 한 벌. 모든 항목은 비워 두면 검사하지 않는다. */
    data class Rules(
        val name: String = "기본",
        /** 내 학번(글자 그대로). 파일 이름·본문에 들어 있어야 하는지 아래 두 값으로 정한다. */
        val studentId: String = "",
        val idInName: Boolean = false,
        val idInText: Boolean = false,
        /** 파일 이름 전체가 맞아야 하는 정규식(예: `\d{8}_[가-힣]{2,4}\.(docx|hwpx)`). 잘못된 식이면 검사 때 안내한다. */
        val namePattern: String = "",
        val noSpacesInName: Boolean = false,
        /** 허용 확장자(점 없이, 소문자). 비면 모두 허용. */
        val extensions: List<String> = emptyList(),
        val maxKiB: Int = 0,
        /** 글 속에 남아 있으면 "안 채운 곳"으로 보는 표시들(기본 목록에 더해서 쓴다). */
        val extraBlankMarkers: List<String> = emptyList(),
        val minChars: Int = 0,
    )

    val DEFAULT_BLANK_MARKERS = listOf("____", "(  )", "( )", "[ ]", "OOO", "XXX", "○○○", "000000", "TODO", "내용을 입력", "여기에 작성", "여기에 입력", "홍길동")

    private val TEXT_EXT = setOf("txt", "md", "csv", "tsv", "py", "java", "kt", "c", "cpp", "h", "js", "ts", "html", "css", "json", "xml", "tex", "rtf", "log", "sql", "r", "m", "cs", "go", "rs", "sh", "ipynb")
    private val ZIP_DOC_EXT = setOf("docx", "hwpx")

    sealed class Readable {
        data class Text(val text: String) : Readable()
        data class Unreadable(val reason: String) : Readable()
    }

    fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    /** 파일 내용에서 글을 꺼낸다. 못 읽는 형식·너무 큰 파일·깨진 파일은 [Readable.Unreadable]. */
    fun readText(name: String, bytes: ByteArray): Readable {
        val ext = extOf(name)
        return when {
            ext in TEXT_EXT -> decodeText(bytes)
            ext in ZIP_DOC_EXT -> runCatching { Readable.Text(zipDocText(ext, bytes)) }.getOrElse { Readable.Unreadable("문서 안의 글을 꺼내지 못했어요(파일이 손상됐거나 암호가 걸려 있을 수 있어요).") }
            else -> Readable.Unreadable("이 형식(.$ext)은 앱이 내용을 읽지 못해요.")
        }
    }

    /**
     * 큰 파일용: 전체를 메모리에 올리지 않고 스트림으로 읽는다(20 MiB 한도 없음). 글 파일은 5 MB까지만 내용을 보고,
     * docx·hwpx는 압축을 풀며 본문 XML만 모은다(풀린 크기 8 MB 상한으로 압축 폭탄 방지).
     */
    fun readTextStream(name: String, size: Long, open: () -> java.io.InputStream): Readable {
        val ext = extOf(name)
        return when {
            ext in TEXT_EXT -> if (size > 5_000_000) Readable.Unreadable("파일이 너무 커서 내용은 검사하지 않았어요.")
                else runCatching { readText(name, open().use { readUpTo(it, 5_000_001) }) }.getOrElse { Readable.Unreadable("파일을 읽지 못했어요.") }
            ext in ZIP_DOC_EXT -> runCatching { Readable.Text(zipDocTextStream(ext, open())) }.getOrElse { Readable.Unreadable("문서 안의 글을 꺼내지 못했어요(파일이 손상됐거나 암호가 걸려 있을 수 있어요).") }
            else -> Readable.Unreadable("이 형식(.$ext)은 앱이 내용을 읽지 못해요.")
        }
    }

    /** 앞에서부터 최대 [max]바이트. `InputStream.readNBytes`는 Android 13(API 33)부터라 쓰지 않는다(minSdk 29). */
    fun readUpTo(input: java.io.InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (out.size() < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeText(bytes: ByteArray): Readable {
        if (bytes.size > 5_000_000) return Readable.Unreadable("파일이 너무 커서 내용은 검사하지 않았어요.")
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return runCatching { Readable.Text(dec.decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")) }
            .getOrElse {
                runCatching { Readable.Text(String(bytes, java.nio.charset.Charset.forName("EUC-KR"))) }.getOrElse { Readable.Unreadable("글자 인코딩을 알 수 없어요.") }
            }
    }

    private fun zipDocText(ext: String, bytes: ByteArray): String {
        if (bytes.size > 20_000_000) error("big")
        return zipDocTextStream(ext, ByteArrayInputStream(bytes))
    }

    private fun zipDocTextStream(ext: String, input: java.io.InputStream): String {
        val wanted: (String) -> Boolean = if (ext == "docx") { n -> n == "word/document.xml" || n.startsWith("word/header") || n.startsWith("word/footer") }
        else { n -> n.startsWith("Contents/section") || n.startsWith("Contents/header") || n.startsWith("Contents/footer") }
        val sb = StringBuilder()
        var total = 0L
        ZipInputStream(input.buffered()).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (!e.isDirectory && e.name.endsWith(".xml") && wanted(e.name)) {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = z.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 8_000_000) error("압축 폭탄 방지")
                        out.write(buf, 0, n)
                    }
                    sb.append(xmlToText(out.toString("UTF-8"))).append('\n')
                }
                e = z.nextEntry
            }
        }
        return sb.toString()
    }

    /** 문서 XML에서 글만: 문단 끝은 줄바꿈, 탭은 탭, 나머지 태그는 제거, 기본 엔터티 풀기. */
    fun xmlToText(xml: String): String {
        val s = xml.replace(Regex("</(w:p|hp:p)>"), "\n").replace(Regex("<(w:tab|hp:tab)\\s*/>"), "\t").replace(Regex("<(w:br|hp:lineBreak)\\s*/>"), "\n")
            .replace(Regex("<[^>]*>"), "")
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
    }

    /**
     * 검사 실행. [text]가 null이면 내용은 못 읽은 것이다([unreadableReason]에 이유). 위치는 글 줄 번호(1부터).
     * 일부러 만든 누락(이름 규칙 위반·학번 없음·표시 글자·빈 파일)은 모두 찾아야 한다는 것이 완성 기준이다.
     */
    /** 보내기 전 판정: 고쳐야 하는 문제([Severity.FAIL])가 하나라도 있으면 보내기를 막고 이유 목록을 준다(직접 확인·알림은 막지 않는다). */
    class SendGate(val blocked: Boolean, val reasons: List<String>)

    fun sendGate(findings: List<Finding>): SendGate {
        val fails = findings.filter { it.severity == Severity.FAIL }
        return SendGate(fails.isNotEmpty(), fails.take(5).map { f -> (f.line?.let { "${it}번째 줄: " } ?: "") + f.message })
    }

    fun check(rules: Rules, fileName: String?, sizeBytes: Long?, text: String?, unreadableReason: String? = null): List<Finding> {
        val out = mutableListOf<Finding>()
        val id = rules.studentId.trim()
        if (fileName != null) {
            if (rules.noSpacesInName && fileName.any { it.isWhitespace() }) out += Finding(Severity.FAIL, "파일 이름에 띄어쓰기가 있어요: \"$fileName\"")
            if (rules.idInName && id.isNotEmpty() && !fileName.contains(id)) out += Finding(Severity.FAIL, "파일 이름에 학번($id)이 없어요: \"$fileName\"")
            if (rules.idInName && id.isEmpty()) out += Finding(Severity.WARN, "규칙에 '이름에 학번 포함'이 켜져 있지만 학번이 비어 있어요.")
            if (rules.extensions.isNotEmpty()) {
                val e = extOf(fileName)
                if (e !in rules.extensions.map { it.trim().trimStart('.').lowercase() }) out += Finding(Severity.FAIL, "허용된 형식이 아니에요(.${e.ifEmpty { "없음" }}). 허용: ${rules.extensions.joinToString(", ") { ".${it.trim().trimStart('.')}" }}")
            }
            if (rules.namePattern.isNotBlank()) {
                val re = runCatching { Regex(rules.namePattern) }.getOrNull()
                if (re == null) out += Finding(Severity.WARN, "파일 이름 규칙(정규식)이 올바르지 않아 검사하지 못했어요.")
                else if (!re.matches(fileName)) out += Finding(Severity.FAIL, "파일 이름이 규칙과 달라요: \"$fileName\" (규칙: ${rules.namePattern})")
            }
        }
        if (sizeBytes != null) {
            if (sizeBytes == 0L) out += Finding(Severity.FAIL, "파일이 비어 있어요(0바이트).")
            if (rules.maxKiB > 0 && sizeBytes > rules.maxKiB * 1024L) out += Finding(Severity.FAIL, "파일이 너무 커요(${sizeBytes / 1024} KiB > ${rules.maxKiB} KiB).")
        }
        if (text == null) {
            if (rules.idInText || fileName != null) out += Finding(Severity.MANUAL, "직접 확인: ${unreadableReason ?: "내용을 읽지 못했어요."} 빈칸이 없는지${if (rules.idInText && id.isNotEmpty()) "·본문에 학번($id)이 있는지" else ""} 열어서 확인해 주세요.")
            return out
        }
        if (text.isBlank()) out += Finding(Severity.FAIL, "내용이 비어 있어요.")
        else if (rules.minChars > 0 && text.count { !it.isWhitespace() } < rules.minChars) out += Finding(Severity.FAIL, "글자가 너무 적어요(${text.count { !it.isWhitespace() }}자 < ${rules.minChars}자).")
        if (rules.idInText) {
            if (id.isEmpty()) out += Finding(Severity.WARN, "규칙에 '본문에 학번 포함'이 켜져 있지만 학번이 비어 있어요.")
            else if (!text.contains(id)) out += Finding(Severity.FAIL, "본문에 학번($id)이 없어요.")
        }
        val markers = (DEFAULT_BLANK_MARKERS + rules.extraBlankMarkers).map { it.trim('\n') }.filter { it.isNotBlank() }.distinct()
        var shown = 0
        text.lines().forEachIndexed { i, line ->
            val hit = markers.firstOrNull { line.contains(it, ignoreCase = true) } ?: return@forEachIndexed
            if (shown < 30) out += Finding(Severity.FAIL, "채우지 않은 곳 같아요: \"${hit}\" → ${line.trim().take(50)}", i + 1)
            shown++
        }
        if (shown > 30) out += Finding(Severity.WARN, "같은 종류가 ${shown - 30}곳 더 있어요.")
        return out
    }

    /** 규칙을 저장용 JSON으로(휴대폰 설정에 문자열로 보관). */
    fun encode(rules: List<Rules>): String = String(Json.Arr(rules.map {
        Json.Obj(linkedMapOf(
            "name" to Json.Str(it.name), "id" to Json.Str(it.studentId), "idn" to Json.Bool(it.idInName), "idt" to Json.Bool(it.idInText),
            "pat" to Json.Str(it.namePattern), "nosp" to Json.Bool(it.noSpacesInName), "ext" to Json.Arr(it.extensions.map { e -> Json.Str(e) }),
            "max" to Json.Num(it.maxKiB.toString()), "mk" to Json.Arr(it.extraBlankMarkers.map { m -> Json.Str(m) }), "min" to Json.Num(it.minChars.toString()),
        ))
    }).toBytes(), Charsets.UTF_8)

    fun decode(text: String): List<Rules> = runCatching {
        val arr = Json.parse(text.toByteArray(Charsets.UTF_8)) as? Json.Arr ?: return emptyList()
        arr.items.take(20).mapNotNull { j ->
            val o = j as? Json.Obj ?: return@mapNotNull null
            fun s(k: String) = (o[k] as? Json.Str)?.v.orEmpty()
            fun b(k: String) = (o[k] as? Json.Bool)?.v ?: false
            fun n(k: String) = (o[k] as? Json.Num)?.asU64()?.toInt() ?: 0
            fun l(k: String) = (o[k] as? Json.Arr)?.items.orEmpty().mapNotNull { (it as? Json.Str)?.v }
            Rules(s("name").ifBlank { "규칙" }.take(30), s("id").take(30), b("idn"), b("idt"), s("pat").take(200), b("nosp"), l("ext").take(20), n("max"), l("mk").take(30), n("min"))
        }
    }.getOrDefault(emptyList())
}
