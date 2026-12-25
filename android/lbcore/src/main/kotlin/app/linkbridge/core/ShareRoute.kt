package app.linkbridge.core

/**
 * [공유] -> LinkBridge 로 들어온 것을 무엇으로 보낼지 정하는 순수 규칙: 주소 = 노트북에서 열기, 글 = 노트북 클립보드, 파일 = 큰 파일 보내기.
 * 다른 앱이 준 값은 믿지 않는다: 파일은 `content://`만, 우리 앱 자신의 저장소는 거절, 개수·크기 제한.
 */
object ShareRoute {
    const val MAX_FILES = 20
    const val MAX_TOTAL = 4L * 1024 * 1024 * 1024

    /** 주소 말고 남는 글이 이보다 짧으면(제목 한 줄 정도) 주소 열기를 먼저 고른다. */
    private const val URL_REMAINDER = 150

    /** 받아도 되는 파일 위치인가. [authority]는 `Uri.authority`(디코드된 값). 안 되면 이유. */
    fun uriProblem(scheme: String?, authority: String?, ownPackage: String): String? {
        if (scheme != "content") return "앱이 안전하지 않은 방식으로 파일을 넘겨서 받지 않았어요."
        val host = authority?.substringAfterLast('@').orEmpty().lowercase()
        val own = ownPackage.lowercase()
        if (host.isEmpty() || host == own || host.startsWith("$own.")) return "LinkBridge 자신의 파일은 공유로 보낼 수 없어요."
        return null
    }

    class FileItem(val name: String, val size: Long)

    /** 파일마다 보낼 수 없는 이유(보낼 수 있으면 null). 앞에서부터 개수·합계 한도 안에 드는 것만 통과한다. */
    fun fileProblems(files: List<FileItem>): List<String?> {
        var count = 0
        var total = 0L
        return files.map { f ->
            val p = when {
                f.size < 0 -> "크기를 알 수 없어서 보낼 수 없어요."
                else -> BigTransfer.problem(f.name, f.size)
            }
            when {
                p != null -> p
                count >= MAX_FILES -> "한 번에 ${MAX_FILES}개까지만 보낼 수 있어요."
                total + f.size > MAX_TOTAL -> "한 번에 모두 4 GB까지만 보낼 수 있어요."
                else -> { count++; total += f.size; null }
            }
        }
    }

    /**
     * 공유한 글의 쓰임. [url]: 노트북에서 열 수 있는 첫 주소, [clip]: 클립보드에 넣을 글(4000자 초과 등으로 못 넣으면 null + [clipProblem]),
     * [urlFirst]: 주소 열기를 먼저 권한다(글이 사실상 주소뿐일 때).
     */
    class TextPlan(val url: String?, val clip: String?, val clipProblem: String?, val urlFirst: Boolean)

    fun text(raw: String?): TextPlan {
        val t = raw?.replace("\r\n", "\n")?.replace('\r', '\n')?.replace("\t", "    ")?.trim().orEmpty()
        if (t.isEmpty()) return TextPlan(null, null, null, false)
        val found = PageHandoff.extractFirstUrl(t)
        val url = found?.takeIf { PageHandoff.validateUrl(it).problem == null }
        val ok = QuickMessages.validText(t)
        val problem = when {
            ok -> null
            t.codePointCount(0, t.length) > QuickMessages.MAX_TEXT -> "글이 너무 길어요(${QuickMessages.MAX_TEXT}자까지)."
            else -> "글에 보낼 수 없는 특수 문자가 있어요."
        }
        val urlFirst = url != null && t.replaceFirst(url, "").trim().length <= URL_REMAINDER
        return TextPlan(url, t.takeIf { ok }, problem, urlFirst)
    }
}
