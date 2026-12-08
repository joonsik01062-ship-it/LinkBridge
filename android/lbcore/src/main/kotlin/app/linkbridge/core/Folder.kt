package app.linkbridge.core

/**
 * 폴더 전송 검증(규격 5.8). 폴더 1개 = 여러 FILE_OFFER(파트)의 묶음이다. Rust `core/src/folder.rs`와 같은 동작.
 *
 * [FolderAssembly]는 같은 `folder_id`의 파트를 모아 파트 간 일관성(`part`·`part_count`·`total_files`·`folder.total_size`·합계·
 * `dirs`와 `files` 겹침·같은 경로 이름 충돌)을 본다. 파트는 순서 없이 도착할 수 있으므로 이름 충돌의 `(2)` 번호는 **도착 순서**로
 * 정해진다(한 파트 안에서는 `files` 순서 -> `dirs` 순서).
 *
 * 검사 순서(한 파트): 3011(offer 일관성) -> 4003(중계 2 GB, `folder.total_size` 포함) -> 3011/3012(폴더 숫자 필드) ->
 * 3008(경로 구성요소) -> 3011(`name`≠마지막 구성요소) -> 3012(깊이·원문 길이) -> 3012(빈 폴더 수) ->
 * 3011(`dirs` 겹침·파트 일관성·합계) -> 3012(최종 경로 길이).
 */
object FolderLimits {
    /** 파일의 부모 폴더 단계 수 상한(`dirs[]` 항목은 구성요소 수). `root`는 세지 않는다. */
    const val MAX_DEPTH = 16

    /** `rel_path`·`dirs[]` 항목 전체 상한(UTF-8 바이트). 받은 원문과 최종 경로 둘 다 검사한다. */
    const val MAX_REL_PATH_BYTES = 512
    const val MAX_TOTAL_FILES = 5_000uL
    const val MAX_RELAY_FILES = 1_000uL
    const val MAX_DIRS = 1_000
    const val MAX_RELAY_PARTS = 20uL

    /** 파트 본문(제어 JSON) 권장 상한(56 KiB, 64 KiB에 여유). */
    const val PART_BODY_TARGET_BYTES = 56 * 1024

    /** Windows 기본 경로 한계(UTF-16 코드 단위, 긴 경로 설정 전, **[검증 필요]**). */
    const val WINDOWS_MAX_PATH_UTF16 = 260

    /** macOS 경로 한계(바이트, **[검증 필요]**). */
    const val MACOS_MAX_PATH_BYTES = 1024

    /**
     * 저장 폴더 + `root` + 최종 상대 경로를 이은 전체 경로가 OS 한계 안인지(5.8 "실제 저장 경로"). [limitUtf16]이 있으면
     * UTF-16 코드 단위 수, [limitBytes]가 있으면 UTF-8 바이트 수를 본다. 넘으면 3012.
     */
    fun checkFullPathLimit(fullPath: String, limitUtf16: Int?, limitBytes: Int?) {
        if ((limitUtf16 != null && fullPath.length > limitUtf16) ||
            (limitBytes != null && Filename.utf8Len(fullPath) > limitBytes)
        ) throw FrameException(ErrorCode.ERR_FOLDER_LIMIT)
    }
}

/** 한 폴더 안의 이름 공간(같은 부모 아래 파일·폴더가 함께 쓴다). */
private class DirNode(
    /** 보낸 쪽 폴더(NFC 원문 구성요소) -> (최종 이름, 자식 노드 번호). */
    val dirs: HashMap<String, Pair<String, Int>> = HashMap(),
    /** 최종 이름의 비교 키(NFC + 전체 대소문자 접기). */
    val used: HashSet<String> = HashSet(),
    /** (파일 여부, 정리된 이름) -> 다음에 시도할 `(n)` 번호. */
    val next: HashMap<Pair<Boolean, String>, Int> = HashMap(),
) {
    fun copy() = DirNode(HashMap(dirs), HashSet(used), HashMap(next))

    /** 같은 이름이 이미 있으면 `이름 (2)`, `(3)`...을 붙여 유일한 최종 이름을 돌려준다. 파일은 확장자 앞, 폴더는 이름 끝에 붙인다. */
    fun unique(san: String, isFile: Boolean): String {
        if (used.add(Filename.collisionKey(san))) return san
        var slot = next[isFile to san] ?: 2
        while (true) {
            val cand = if (isFile) Filename.withSuffix(san, slot) else Filename.withSuffixNoExt(san, slot)
            slot++
            if (used.add(Filename.collisionKey(cand))) {
                next[isFile to san] = slot
                return cand
            }
        }
    }
}

private class PartRecord(val transferId: String, val offer: FileOffer, val result: ValidatedOffer)

/** 검사를 통과한 경로의 구성요소. */
private class Comps(
    /** NFC 원문 구성요소(보낸 쪽 폴더의 정체성). */
    val raw: List<String>,
    /** 5.7로 정리한 구성요소. */
    val san: List<String>,
)

/** 같은 `folder_id`의 파트를 모아 검증한다. 실패한 파트는 상태를 바꾸지 않는다. */
class FolderAssembly private constructor(
    val folderId: String,
    private val rootRaw: String,
    private val root: String,
    private val partCount: ULong,
    private val totalFiles: ULong,
    private val totalSize: ULong,
    private var arena: ArrayList<DirNode>,
    private var fileAnc: HashSet<String>,
    private var dirsRaw: HashSet<String>,
    private var dirsAnc: HashSet<String>,
    private var filesSeen: ULong,
    private var sizeSeen: ULong,
    private var parts: HashMap<ULong, PartRecord>,
) {
    /**
     * 첫 파트의 `folder` 객체로 시작한다. `folder_id`가 UUID가 아니면 1004, `root`가 5.7 파일명 규칙에 어긋나면 3008.
     */
    constructor(info: FolderInfo) : this(
        folderId = uuidToString(uuidOrNull(info.folderId) ?: throw malformed()),
        rootRaw = info.root,
        root = Filename.sanitize(info.root),
        partCount = info.partCount,
        totalFiles = info.totalFiles,
        totalSize = info.totalSize,
        arena = arrayListOf(DirNode()),
        fileAnc = HashSet(),
        dirsRaw = HashSet(),
        dirsAnc = HashSet(),
        filesSeen = 0uL,
        sizeSeen = 0uL,
        parts = HashMap(),
    )

    /** 지금까지 받은 파트 수. */
    val partsReceived: Int get() = parts.size

    /** `part_count`개 파트가 모두 모였는지. */
    val isComplete: Boolean get() = parts.size.toULong() == partCount

    private fun snapshot() = FolderAssembly(
        folderId, rootRaw, root, partCount, totalFiles, totalSize,
        ArrayList(arena.map { it.copy() }), HashSet(fileAnc), HashSet(dirsRaw), HashSet(dirsAnc), filesSeen, sizeSeen, HashMap(parts),
    )

    private fun restore(o: FolderAssembly) {
        arena = o.arena; fileAnc = o.fileAnc; dirsRaw = o.dirsRaw; dirsAnc = o.dirsAnc
        filesSeen = o.filesSeen; sizeSeen = o.sizeSeen; parts = o.parts
    }

    /** 파트 하나를 일반 offer 검사(3011/4003)부터 폴더 검사까지 전부 수행해 추가한다. */
    fun addPart(offer: FileOffer, chunkSizeMax: Long): ValidatedOffer {
        if (Offers.isFolderOffer(offer) && offer.folder == null) throw FrameException(ErrorCode.ERR_INCONSISTENT_OFFER)
        val tid = Offers.checkBase(offer, chunkSizeMax)
        return addPartAfterBase(offer, tid)
    }

    /** 일반 offer 검사를 이미 마친 파트를 추가한다. 실패하면 상태는 그대로다. */
    internal fun addPartAfterBase(offer: FileOffer, transferId: String): ValidatedOffer {
        val work = snapshot()
        val r = work.addInner(offer, transferId)
        restore(work)
        return r
    }

    private fun addInner(offer: FileOffer, transferId: String): ValidatedOffer {
        val bad = FrameException(ErrorCode.ERR_INCONSISTENT_OFFER)
        val info = offer.folder ?: throw bad
        val isRelay = offer.route == Route.RELAY

        // 같은 폴더의 파트인지: folder_id·root·part_count·total_files·folder.total_size가 같아야 한다.
        val fid = uuidToString(uuidOrNull(info.folderId) ?: throw malformed())
        if (fid != folderId || info.root != rootRaw || info.partCount != partCount ||
            info.totalFiles != totalFiles || info.totalSize != totalSize
        ) throw bad

        // 폴더 숫자 필드: part < part_count <= total_files, 파트마다 파일 1개 이상.
        val nFiles = offer.files.size.toULong()
        if (partCount == 0uL || info.part >= partCount || partCount > totalFiles || nFiles > totalFiles || offer.totalSize > totalSize) throw bad
        if (partCount == 1uL && (nFiles != totalFiles || offer.totalSize != totalSize)) throw bad
        // 중계: 폴더 합계 2 GB(4003), 파일 1,000개·파트 20개(3012).
        if (isRelay && totalSize > Offers.RELAY_MAX_TOTAL) throw FrameException(ErrorCode.ERR_RELAY_SIZE_LIMIT)
        if (totalFiles > FolderLimits.MAX_TOTAL_FILES ||
            (isRelay && (totalFiles > FolderLimits.MAX_RELAY_FILES || partCount > FolderLimits.MAX_RELAY_PARTS))
        ) throw FrameException(ErrorCode.ERR_FOLDER_LIMIT)

        // 같은 파트의 재제안(5.4: 같은 transfer_id)은 처음 결과를 그대로 돌려준다. 내용이 다르면 3011.
        parts[info.part]?.let { prev ->
            if (prev.transferId == transferId && prev.offer == offer) {
                return prev.result.copy(folder = prev.result.folder?.copy(complete = isComplete))
            }
            throw bad // 같은 part 번호가 다른 transfer_id(또는 다른 내용)로 옴
        }
        if (parts.values.any { it.transferId == transferId }) throw bad // 같은 transfer_id를 다른 파트에 재사용

        // 경로 구성요소 검사(3008), name 일치(3011), 깊이·원문 길이(3012).
        val files = ArrayList<Comps>(offer.files.size)
        for (f in offer.files) {
            val rp = f.relPath ?: throw bad
            val c = splitPath(rp, false)
            if (c.raw.last() != Filename.nfc(f.name)) throw bad
            files.add(c)
        }
        val dirList = offer.dirs ?: emptyList()
        val dirs = ArrayList<Comps>(dirList.size)
        for (d in dirList) dirs.add(splitPath(d, true))
        if (dirsRaw.size + dirs.size > FolderLimits.MAX_DIRS) throw FrameException(ErrorCode.ERR_FOLDER_LIMIT)

        // 빈 폴더 정의 위반(3011): 중복, 파일의 부모·조상, 다른 빈 폴더의 조상.
        for (c in files) {
            for (a in properPrefixes(c.raw)) {
                if (a in dirsRaw) throw bad
                fileAnc.add(a)
            }
        }
        for (c in dirs) {
            val p = c.raw.joinToString("/")
            if (p in dirsRaw || p in fileAnc || p in dirsAnc) throw bad
            val anc = properPrefixes(c.raw)
            if (anc.any { it in dirsRaw }) throw bad
            dirsRaw.add(p)
            dirsAnc.addAll(anc)
        }

        // 합계: 즉시 초과 또는 마지막 파트에서 불일치.
        filesSeen += nFiles
        sizeSeen = addU64(sizeSeen, offer.totalSize) ?: throw bad
        if (filesSeen > totalFiles || sizeSeen > totalSize) throw bad
        val complete = parts.size.toULong() + 1uL == partCount
        if (complete && (filesSeen != totalFiles || sizeSeen != totalSize)) throw bad

        // 이름 배치: files 순서 -> dirs 순서. 최종 경로 512바이트 초과는 3012(자르지 않는다).
        val savedPaths = ArrayList<String>(files.size)
        val renamed = ArrayList<Boolean>(files.size)
        for ((f, c) in offer.files.zip(files)) {
            val p = place(c, false).joinToString("/")
            if (Filename.utf8Len(p) > FolderLimits.MAX_REL_PATH_BYTES) throw FrameException(ErrorCode.ERR_FOLDER_LIMIT)
            renamed.add(p != Filename.nfc(f.relPath ?: ""))
            savedPaths.add(p)
        }
        val savedDirs = ArrayList<String>(dirs.size)
        for (c in dirs) {
            val p = place(c, true).joinToString("/")
            if (Filename.utf8Len(p) > FolderLimits.MAX_REL_PATH_BYTES) throw FrameException(ErrorCode.ERR_FOLDER_LIMIT)
            savedDirs.add(p)
        }

        val result = ValidatedOffer(
            transferId,
            savedPaths.map { it.substringAfterLast('/') },
            ValidatedFolderPart(folderId, root, info.part, partCount, savedPaths, renamed, savedDirs, complete),
        )
        parts[info.part] = PartRecord(transferId, offer, result)
        return result
    }

    /** 경로를 트리에 놓고 최종 구성요소를 돌려준다. 폴더 이름이 바뀌면 그 아래도 같이 바뀐다. */
    private fun place(c: Comps, leafIsDir: Boolean): List<String> {
        var node = 0
        val out = ArrayList<String>(c.san.size)
        val last = c.san.size - 1
        for ((i, pair) in c.raw.zip(c.san).withIndex()) {
            val (raw, san) = pair
            if (i == last && !leafIsDir) {
                out.add(arena[node].unique(san, true))
                break
            }
            val known = arena[node].dirs[raw]
            if (known != null) {
                out.add(known.first)
                node = known.second
            } else {
                val name = arena[node].unique(san, false)
                val child = arena.size
                arena.add(DirNode())
                arena[node].dirs[raw] = name to child
                out.add(name)
                node = child
            }
        }
        return out
    }

    private companion object {
        /**
         * `/`로 쪼개 모든 구성요소에 5.7 파일명 규칙을 적용한다. 빈 구성요소(`a//b`, 앞뒤 `/`, UNC), `.`, `..`, `\`, 드라이브 표기,
         * 제어·서식 문자는 3008. 깊이·원문 길이는 3012.
         */
        fun splitPath(path: String, isDirEntry: Boolean): Comps {
            val raw = ArrayList<String>()
            val san = ArrayList<String>()
            for (c in path.split('/')) {
                san.add(Filename.sanitize(c))
                raw.add(Filename.nfc(c))
            }
            val depth = if (isDirEntry) raw.size else raw.size - 1
            if (depth > FolderLimits.MAX_DEPTH || Filename.utf8Len(path) > FolderLimits.MAX_REL_PATH_BYTES) {
                throw FrameException(ErrorCode.ERR_FOLDER_LIMIT)
            }
            return Comps(raw, san)
        }

        /** 경로 접두(진짜 조상)들: `a/b/c` -> `a`, `a/b`. */
        fun properPrefixes(raw: List<String>): List<String> = (1 until raw.size).map { raw.subList(0, it).joinToString("/") }
    }
}
