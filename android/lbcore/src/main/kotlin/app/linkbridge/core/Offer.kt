package app.linkbridge.core

import java.security.MessageDigest

/** 검증 통과 결과. `transferId`는 소문자 UUID 문자열이다. */
data class ValidatedOffer(
    val transferId: String,
    /**
     * 파일별 최종 저장 이름(정리 + offer 내 충돌 해소). `files`와 같은 순서. 폴더 전송이면 최종 상대 경로의 마지막 구성요소.
     */
    val savedNames: List<String>,
    /** 폴더 전송(5.8)의 검증 결과. 일반 offer이면 null. */
    val folder: ValidatedFolderPart?,
)

/** 폴더 파트 하나의 검증 결과(5.8). 경로는 모두 `/` 구분, 정규화·치환·`(2)` 접미가 끝난 값이다. */
data class ValidatedFolderPart(
    val folderId: String,
    /**
     * 5.7 규칙으로 정리한 루트 이름. 같은 이름의 폴더가 이미 있을 때 `root (2)`로 바꾸는 것은 파일 시스템을 보는 호출 측 몫
     * (`FILE_ACCEPT.saved_root`).
     */
    val root: String,
    val part: ULong,
    val partCount: ULong,
    /** `files`와 같은 순서의 루트 기준 최종 상대 경로. */
    val savedPaths: List<String>,
    /** 받은 `rel_path`(NFC)에서 바뀌었는지. true이면 `TRANSFER_COMPLETE.saved_path`로 알린다. */
    val renamed: List<Boolean>,
    /** 만들 빈 폴더의 최종 상대 경로(`dirs` 순서). */
    val savedDirs: List<String>,
    /** 이 파트로 `part_count`개 파트가 모두 모였는지. */
    val complete: Boolean,
)

/** FILE_OFFER 검증(규격 5.7, 폴더는 5.8). Rust `core/src/offer.rs`와 같은 동작. */
object Offers {
    const val MIN_CHUNK_SIZE = 65_536uL
    const val RELAY_MAX_CHUNK_SIZE = 524_288uL
    const val MAX_FILES = 200
    const val RELAY_MAX_TOTAL = 2_000_000_000uL
    const val MAX_CHUNK_COUNT = 4_194_304uL

    private val EMPTY_SHA256: ByteArray = MessageDigest.getInstance("SHA-256").digest(ByteArray(0))

    /** `ceil(size / chunk_size)`. `chunk_size == 0`이면 null. */
    fun expectedChunkCount(size: ULong, chunkSize: ULong): ULong? {
        if (chunkSize == 0uL) return null
        return size / chunkSize + if (size % chunkSize != 0uL) 1uL else 0uL
    }

    /** 폴더 offer인지(5.8): `folder`, `dirs`, `files[].rel_path` 중 하나라도 있으면 폴더 전송이다. */
    fun isFolderOffer(offer: FileOffer): Boolean =
        offer.folder != null || offer.dirs != null || offer.files.any { it.relPath != null }

    /**
     * 받는 쪽이 FILE_ACCEPT 전에 수행하는 offer 검증. [chunkSizeMax]는 받는 쪽 DEVICE_INFO 값.
     * 검사 순서: 파일 수/청크 크기/파일별 일관성/합계(3011) -> 중계 2 GB(4003) -> 파일명(3008).
     *
     * **폴더 offer**는 5.8 규칙으로 검증하며 결과의 [ValidatedOffer.folder]에 경로가 담긴다. 일반 offer로 조용히 처리되는 일은
     * 없다: `folder` 없이 `dirs`/`rel_path`만 있거나 `folder`가 있는데 `rel_path`가 빠진 offer는 3011이다. 파트 간 일관성은
     * [FolderAssembly]를 쓴다. 이 함수는 파트 하나를 따로 검증한다(파트 간 검사는 `part_count == 1`일 때 완결된다).
     */
    fun validateOffer(offer: FileOffer, chunkSizeMax: Long): ValidatedOffer = validateOfferWith(offer, chunkSizeMax, true)

    /**
     * [validateOffer]에 `folder` 기능 협상 결과를 더한 형태. [folderSupported]가 false(내 `features`에 `folder`가 없음)인데
     * 폴더 offer가 오면 일반 offer로 처리하지 않고 5003으로 거절한다.
     */
    fun validateOfferWith(offer: FileOffer, chunkSizeMax: Long, folderSupported: Boolean): ValidatedOffer {
        val isFolder = isFolderOffer(offer)
        if (isFolder && !folderSupported) throw FrameException(ErrorCode.ERR_FEATURE_UNSUPPORTED)
        val transferId = checkBase(offer, chunkSizeMax)
        if (isFolder) {
            val info = offer.folder ?: throw FrameException(ErrorCode.ERR_INCONSISTENT_OFFER)
            return FolderAssembly(info).addPartAfterBase(offer, transferId)
        }
        val names = offer.files.map { Filename.sanitize(it.name) }
        return ValidatedOffer(transferId, Filename.dedupeNames(names), null)
    }

    /** 일반·폴더 공통 검사(파일명 제외): 3011 -> 4003. 성공하면 소문자 UUID 문자열 `transfer_id`. */
    internal fun checkBase(offer: FileOffer, chunkSizeMax: Long): String {
        val bad = FrameException(ErrorCode.ERR_INCONSISTENT_OFFER)
        val tid = uuidOrNull(offer.transferId) ?: throw malformed()
        if (offer.files.isEmpty() || offer.files.size > MAX_FILES) throw bad
        var upper = minOf(chunkSizeMax.toULong(), Frame.MAX_CHUNK_DATA.toULong())
        if (offer.route == Route.RELAY) upper = minOf(upper, RELAY_MAX_CHUNK_SIZE)
        if (offer.chunkSize == 0uL || offer.chunkSize < MIN_CHUNK_SIZE || offer.chunkSize > upper) throw bad
        var sum = 0uL
        for ((i, f) in offer.files.withIndex()) {
            if (f.fileIndex != i.toULong()) throw bad
            val want = expectedChunkCount(f.size, offer.chunkSize) ?: throw bad
            if (f.chunkCount != want || want > MAX_CHUNK_COUNT) throw bad
            f.sha256?.let { h ->
                val b = hexDecodeStrict(h)
                if (b == null || b.size != 32) throw bad
                if (f.size == 0uL && !b.contentEquals(EMPTY_SHA256)) throw bad
            }
            sum = addU64(sum, f.size) ?: throw bad
        }
        if (sum != offer.totalSize) throw bad
        if (offer.route == Route.RELAY && offer.totalSize > RELAY_MAX_TOTAL) throw FrameException(ErrorCode.ERR_RELAY_SIZE_LIMIT)
        return uuidToString(tid)
    }

    private fun hexDecodeStrict(s: String): ByteArray? {
        if (s.length % 2 != 0 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return Bytes.fromHex(s)
    }
}
