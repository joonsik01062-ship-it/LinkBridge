package app.linkbridge.core

/**
 * 제어 메시지 구조체 중 이번 수정에서 규격이 바뀐 것(Rust `core/src/message.rs`와 같은 동작):
 * DEVICE_INFO(앱 모드 모르는 값), FILE_OFFER(폴더 필드), FILE_ACCEPT(`saved_root`), TRANSFER_COMPLETE(`saved_path`).
 * 설정 동기화·기기 상태 메시지는 [SettingsSync] 등(Settings.kt). 아직 옮기지 않은 유형은 [Message.Other]로 원본 객체만 담는다.
 */
sealed interface Message {
    /** 아직 모델링하지 않은 유형: 본문이 JSON 객체인지만 확인했다. */
    data class Other(val type: MsgType, val body: Json.Obj) : Message

    companion object {
        /** 제어 프레임 본문을 유형에 맞게 디코드한다(요청 형태). 데이터 채널 유형은 1004. */
        fun decode(t: MsgType, payload: ByteArray): Message = when (t) {
            MsgType.DEVICE_INFO -> DeviceInfo.fromJson(Json.parseObject(payload))
            MsgType.FILE_OFFER -> FileOffer.fromJson(Json.parseObject(payload))
            MsgType.FILE_ACCEPT -> FileAccept.fromJson(Json.parseObject(payload)).also { it.validate() }
            MsgType.TRANSFER_COMPLETE -> TransferComplete.fromJson(Json.parseObject(payload))
            MsgType.SETTINGS_SYNC -> SettingsSync.decode(payload)
            MsgType.SETTINGS_SYNC_RESULT -> SettingsSyncResult.decode(payload)
            MsgType.DEVICE_STATUS -> DeviceStatus.decode(payload)
            MsgType.FILE_DATA, MsgType.SCREEN_DATA, MsgType.SCREEN_PART -> throw malformed()
            else -> Other(t, Json.parseObject(payload))
        }

        /** 본문(JSON 바이트)으로 직렬화(디코드를 구현한 유형만). */
        fun encode(m: Message): ByteArray = when (m) {
            is DeviceInfo -> m.toJson().toBytes()
            is FileOffer -> m.toJson().toBytes()
            is FileAccept -> m.toJson().toBytes()
            is TransferComplete -> m.toJson().toBytes()
            is SettingsSync -> m.toJson().toBytes()
            is SettingsSyncResult -> m.toJson().toBytes()
            is DeviceStatus -> m.toJson().toBytes()
            is Other -> m.body.toBytes()
        }
    }
}

enum class Platform(val wire: String) {
    ANDROID("android"), MACOS("macos"), WINDOWS("windows");

    companion object {
        fun parse(j: Json): Platform {
            val s = j.str()
            return entries.firstOrNull { it.wire == s } ?: throw malformed()
        }
    }
}

/**
 * 앱 모드(2.2, 16장). **모르는 값은 [ALL_DEVICES]로 취급**한다(표시용 필드이고 동작은 `features`로만 판단).
 * 문자열이면 무엇이든 받아 `mac_only`만 [MAC_ONLY]로 읽는다. 문자열이 아닌 값(숫자·null 등)은 1004.
 */
enum class AppMode(val wire: String) {
    MAC_ONLY("mac_only"), ALL_DEVICES("all_devices");

    companion object {
        fun parse(j: Json): AppMode = if (j.str() == "mac_only") MAC_ONLY else ALL_DEVICES
    }
}

enum class Route(val wire: String) {
    DIRECT("direct"), RELAY("relay");

    companion object {
        fun parse(j: Json): Route {
            val s = j.str()
            return entries.firstOrNull { it.wire == s } ?: throw malformed()
        }
    }
}

enum class Origin(val wire: String) {
    MANUAL("manual"), PHOTO_SYNC("photo_sync"), CLIPBOARD_FILE("clipboard_file");

    companion object {
        fun parse(j: Json): Origin {
            val s = j.str()
            return entries.firstOrNull { it.wire == s } ?: throw malformed()
        }
    }
}

enum class SaveConflict(val wire: String) {
    RENAME("rename"), OVERWRITE("overwrite"), SKIP("skip");

    companion object {
        fun parse(j: Json): SaveConflict {
            val s = j.str()
            return entries.firstOrNull { it.wire == s } ?: throw malformed()
        }
    }
}

data class DeviceInfo(
    val deviceId: String,
    val name: String,
    val platform: Platform,
    val osVersion: String? = null,
    val appVersion: String,
    val protoMin: Long,
    val protoMax: Long,
    val sessionNonce: String,
    val features: List<String>,
    val maxParallelTransfers: Long,
    val chunkSizeMax: Long,
    val relayEnabled: Boolean,
    val mode: AppMode,
    val ts: ULong? = null,
) : Message {
    /**
     * [senderId]는 헤더의 발신 기기 ID. device_id와 달라도(1004), `proto_min > proto_max`여도(1002),
     * `session_nonce`가 16바이트 Base64가 아니어도(1004) 거부한다.
     */
    fun validate(senderId: ByteArray) {
        val b = uuidOrNull(deviceId)
        if (b == null || !b.contentEquals(senderId)) throw malformed()
        if (protoMin > protoMax) throw FrameException(ErrorCode.ERR_VERSION_UNSUPPORTED)
        b64DecodeExact(sessionNonce, 16)
        if (chunkSizeMax > Frame.MAX_CHUNK_DATA) throw malformed()
    }

    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["device_id"] = Json.Str(deviceId)
        m["name"] = Json.Str(name)
        m["platform"] = Json.Str(platform.wire)
        osVersion?.let { m["os_version"] = Json.Str(it) }
        m["app_version"] = Json.Str(appVersion)
        m["proto_min"] = Json.num(protoMin)
        m["proto_max"] = Json.num(protoMax)
        m["session_nonce"] = Json.Str(sessionNonce)
        m["features"] = Json.Arr(features.map { Json.Str(it) })
        m["max_parallel_transfers"] = Json.num(maxParallelTransfers)
        m["chunk_size_max"] = Json.num(chunkSizeMax)
        m["relay_enabled"] = Json.Bool(relayEnabled)
        m["mode"] = Json.Str(mode.wire) // 모르는 값을 읽었어도 보낼 때는 규격 이름으로
        ts?.let { m["ts"] = Json.num(it) }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(o: Json.Obj): DeviceInfo {
            val f = Fields(o)
            // 사전순: app_version, chunk_size_max, device_id, features, max_parallel_transfers, mode, name,
            // os_version, platform, proto_max, proto_min, relay_enabled, session_nonce, ts
            val appVersion = f.req("app_version")?.str()
            val chunkSizeMax = f.req("chunk_size_max")?.u32()
            val deviceId = f.req("device_id")?.str()
            val features = f.req("features")?.arr()?.map { it.str() }
            val maxParallel = f.req("max_parallel_transfers")?.u32()
            val mode = f.req("mode")?.let { AppMode.parse(it) }
            val name = f.req("name")?.str()
            val osVersion = f.opt("os_version")?.str()
            val platform = f.req("platform")?.let { Platform.parse(it) }
            val protoMax = f.req("proto_max")?.u32()
            val protoMin = f.req("proto_min")?.u32()
            val relayEnabled = f.req("relay_enabled")?.bool()
            val nonce = f.req("session_nonce")?.str()
            val ts = f.opt("ts")?.u64()
            f.done()
            return DeviceInfo(
                deviceId!!, name!!, platform!!, osVersion, appVersion!!, protoMin!!, protoMax!!, nonce!!, features!!,
                maxParallel!!, chunkSizeMax!!, relayEnabled!!, mode!!, ts,
            )
        }
    }
}

data class FileEntry(
    val fileIndex: ULong,
    val name: String,
    val size: ULong,
    val sha256: String? = null,
    val mtime: ULong? = null,
    val mime: String? = null,
    val chunkCount: ULong,
    /** 폴더 전송(5.8)에서만: 폴더 안 상대 경로(`/` 구분, 루트 이름 제외). 마지막 구성요소는 `name`과 같아야 한다. */
    val relPath: String? = null,
) {
    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["file_index"] = Json.num(fileIndex)
        m["name"] = Json.Str(name)
        m["size"] = Json.u64Str(size)
        sha256?.let { m["sha256"] = Json.Str(it) }
        mtime?.let { m["mtime"] = Json.u64Str(it) }
        mime?.let { m["mime"] = Json.Str(it) }
        m["chunk_count"] = Json.num(chunkCount)
        relPath?.let { m["rel_path"] = Json.Str(it) }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(j: Json): FileEntry {
            val f = Fields(j.obj())
            // 사전순: chunk_count, file_index, mime, mtime, name, rel_path, sha256, size
            val chunkCount = f.req("chunk_count")?.u64()
            val fileIndex = f.req("file_index")?.u64()
            val mime = f.opt("mime")?.str()
            val mtime = f.opt("mtime")?.u64Str()
            val name = f.req("name")?.str()
            val relPath = f.opt("rel_path")?.str()
            val sha = f.opt("sha256")?.str()
            val size = f.req("size")?.u64Str()
            f.done()
            return FileEntry(fileIndex!!, name!!, size!!, sha, mtime, mime, chunkCount!!, relPath)
        }
    }
}

/** 폴더 전송 `folder.skipped`(part=0, UI 안내용): 건너뛴 개수. */
data class FolderSkipped(
    val symlinks: ULong = 0uL,
    val special: ULong = 0uL,
    val hidden: ULong = 0uL,
    val unreadable: ULong = 0uL,
) {
    fun toJson(): Json = Json.Obj(
        linkedMapOf(
            "symlinks" to Json.num(symlinks), "special" to Json.num(special),
            "hidden" to Json.num(hidden), "unreadable" to Json.num(unreadable),
        ),
    )

    companion object {
        fun fromJson(j: Json): FolderSkipped {
            val f = Fields(j.obj())
            // 사전순: hidden, special, symlinks, unreadable (모두 기본 0)
            val hidden = f.raw("hidden")?.u64() ?: 0uL
            val special = f.raw("special")?.u64() ?: 0uL
            val symlinks = f.raw("symlinks")?.u64() ?: 0uL
            val unreadable = f.raw("unreadable")?.u64() ?: 0uL
            return FolderSkipped(symlinks, special, hidden, unreadable)
        }
    }
}

/** FILE_OFFER의 `folder` 객체(5.8). 폴더 1개는 파트(여러 FILE_OFFER)의 묶음이다. */
data class FolderInfo(
    val folderId: String,
    /** 최상위 폴더 이름(5.7 파일명 규칙으로 검증). */
    val root: String,
    val part: ULong,
    val partCount: ULong,
    /** 폴더 전체 파일 수. */
    val totalFiles: ULong,
    /** 폴더 전체 바이트 합. */
    val totalSize: ULong,
    val skipped: FolderSkipped? = null,
) {
    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["folder_id"] = Json.Str(folderId)
        m["root"] = Json.Str(root)
        m["part"] = Json.num(part)
        m["part_count"] = Json.num(partCount)
        m["total_files"] = Json.num(totalFiles)
        m["total_size"] = Json.u64Str(totalSize)
        skipped?.let { m["skipped"] = it.toJson() }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(j: Json): FolderInfo {
            val f = Fields(j.obj())
            // 사전순: folder_id, part, part_count, root, skipped, total_files, total_size
            val folderId = f.req("folder_id")?.str()
            val part = f.req("part")?.u64()
            val partCount = f.req("part_count")?.u64()
            val root = f.req("root")?.str()
            val skipped = f.opt("skipped")?.let { FolderSkipped.fromJson(it) }
            val totalFiles = f.req("total_files")?.u64()
            val totalSize = f.req("total_size")?.u64Str()
            f.done()
            return FolderInfo(folderId!!, root!!, part!!, partCount!!, totalFiles!!, totalSize!!, skipped)
        }
    }
}

data class FileOffer(
    val transferId: String,
    val files: List<FileEntry>,
    val totalSize: ULong,
    val chunkSize: ULong,
    val route: Route,
    val origin: Origin,
    val resumeToken: String? = null,
    /** 폴더 전송이면 있다(5.8). 있으면 일반 파일 전송으로 처리해서는 안 된다([Offers.validateOffer]가 폴더 규칙으로 검증). */
    val folder: FolderInfo? = null,
    /** 빈 폴더의 상대 경로 목록(5.8). `folder`가 있을 때만 의미가 있다. */
    val dirs: List<String>? = null,
    val ts: ULong? = null,
) : Message {
    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["transfer_id"] = Json.Str(transferId)
        m["files"] = Json.Arr(files.map { it.toJson() })
        m["total_size"] = Json.u64Str(totalSize)
        m["chunk_size"] = Json.num(chunkSize)
        m["route"] = Json.Str(route.wire)
        m["origin"] = Json.Str(origin.wire)
        resumeToken?.let { m["resume_token"] = Json.Str(it) }
        folder?.let { m["folder"] = it.toJson() }
        dirs?.let { d -> m["dirs"] = Json.Arr(d.map { Json.Str(it) }) }
        ts?.let { m["ts"] = Json.num(it) }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(o: Json.Obj): FileOffer {
            val f = Fields(o)
            // 사전순: chunk_size, dirs, files, folder, origin, resume_token, route, total_size, transfer_id, ts
            val chunkSize = f.req("chunk_size")?.u64()
            val dirs = f.opt("dirs")?.arr()?.map { it.str() }
            val files = f.req("files")?.arr()?.map { FileEntry.fromJson(it) }
            val folder = f.opt("folder")?.let { FolderInfo.fromJson(it) }
            val origin = f.req("origin")?.let { Origin.parse(it) }
            val resume = f.opt("resume_token")?.str()
            val route = f.req("route")?.let { Route.parse(it) }
            val total = f.req("total_size")?.u64Str()
            val tid = f.req("transfer_id")?.str()
            val ts = f.opt("ts")?.u64()
            f.done()
            return FileOffer(tid!!, files!!, total!!, chunkSize!!, route!!, origin!!, resume, folder, dirs, ts)
        }
    }
}

/** 파일별 이미 가진 청크 닫힌 구간 `[시작, 끝]`. */
data class HaveEntry(val fileIndex: Long, val ranges: List<Pair<Long, Long>>)

data class HaveBitmapEntry(val fileIndex: Long, val bitmap: String)

data class FileAccept(
    val transferId: String,
    val accept: Boolean,
    val have: List<HaveEntry> = emptyList(),
    val haveBitmap: List<HaveBitmapEntry> = emptyList(),
    val saveConflict: SaveConflict? = null,
    val reason: String? = null,
    val errorCode: Int? = null,
    /**
     * 폴더 전송 수락 때(5.8): 받는 쪽이 정한 최종 루트 폴더 이름. **표시용**이며 파일 시스템 경로로 쓰기 전에
     * 5.7 규칙으로 다시 검증한다.
     */
    val savedRoot: String? = null,
) : Message {
    /**
     * `have`/`have_bitmap` 한도 검사(5.6): 구간 합계 <= 2,000, 구간 start <= end, 같은 file_index 중복 금지.
     * 어기면 1004.
     */
    fun validate() {
        val seen = HashSet<Long>()
        var total = 0
        for (h in have) {
            if (!seen.add(h.fileIndex)) throw malformed()
            total += h.ranges.size
            if (total > MAX_RANGES_ON_WIRE) throw malformed()
            if (h.ranges.any { (s, e) -> s > e }) throw malformed()
        }
        for (b in haveBitmap) if (!seen.add(b.fileIndex)) throw malformed()
    }

    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["transfer_id"] = Json.Str(transferId)
        m["accept"] = Json.Bool(accept)
        m["have"] = Json.Arr(
            have.map { h ->
                Json.Obj(
                    linkedMapOf(
                        "file_index" to Json.num(h.fileIndex),
                        "ranges" to Json.Arr(h.ranges.map { (s, e) -> Json.Arr(listOf(Json.num(s), Json.num(e))) }),
                    ),
                )
            },
        )
        if (haveBitmap.isNotEmpty()) {
            m["have_bitmap"] = Json.Arr(
                haveBitmap.map { Json.Obj(linkedMapOf("file_index" to Json.num(it.fileIndex), "bitmap" to Json.Str(it.bitmap))) },
            )
        }
        saveConflict?.let { m["save_conflict"] = Json.Str(it.wire) }
        reason?.let { m["reason"] = Json.Str(it) }
        errorCode?.let { m["error_code"] = Json.num(it.toLong()) }
        savedRoot?.let { m["saved_root"] = Json.Str(it) }
        return Json.Obj(m)
    }

    companion object {
        const val MAX_RANGES_ON_WIRE = 2000

        fun fromJson(o: Json.Obj): FileAccept {
            val f = Fields(o)
            // 사전순: accept, error_code, have, have_bitmap, reason, save_conflict, saved_root, transfer_id
            val accept = f.req("accept")?.bool()
            val errorCode = f.opt("error_code")?.u16()
            val have = f.raw("have")?.arr()?.map { h ->
                val g = Fields(h.obj())
                val idx = g.req("file_index")?.u32()
                val ranges = g.req("ranges")?.arr()?.map { r ->
                    val p = r.arr()
                    if (p.size != 2) throw malformed()
                    p[0].u32() to p[1].u32()
                }
                g.done()
                HaveEntry(idx!!, ranges!!)
            } ?: emptyList()
            val haveBitmap = f.raw("have_bitmap")?.arr()?.map { h ->
                val g = Fields(h.obj())
                val bitmap = g.req("bitmap")?.str()
                val idx = g.req("file_index")?.u32()
                g.done()
                HaveBitmapEntry(idx!!, bitmap!!)
            } ?: emptyList()
            val reason = f.opt("reason")?.str()
            val sc = f.opt("save_conflict")?.let { SaveConflict.parse(it) }
            val savedRoot = f.opt("saved_root")?.str()
            val tid = f.req("transfer_id")?.str()
            f.done()
            return FileAccept(tid!!, accept!!, have, haveBitmap, sc, reason, errorCode, savedRoot)
        }
    }
}

data class TransferComplete(
    val transferId: String,
    val fileIndex: Long,
    val sha256: String? = null,
    val ok: Boolean,
    val savedSize: ULong? = null,
    val savedName: String? = null,
    val duplicate: Boolean = false,
    val allDone: Boolean = false,
    /** 폴더 전송에서 자동 이름 변경이 일어난 경우(5.8): 루트 기준 최종 상대 경로. **표시용**. */
    val savedPath: String? = null,
) : Message {
    fun toJson(): Json {
        val m = LinkedHashMap<String, Json>()
        m["transfer_id"] = Json.Str(transferId)
        m["file_index"] = Json.num(fileIndex)
        sha256?.let { m["sha256"] = Json.Str(it) }
        m["ok"] = Json.Bool(ok)
        savedSize?.let { m["saved_size"] = Json.u64Str(it) }
        savedName?.let { m["saved_name"] = Json.Str(it) }
        m["duplicate"] = Json.Bool(duplicate)
        m["all_done"] = Json.Bool(allDone)
        savedPath?.let { m["saved_path"] = Json.Str(it) }
        return Json.Obj(m)
    }

    companion object {
        fun fromJson(o: Json.Obj): TransferComplete {
            val f = Fields(o)
            // 사전순: all_done, duplicate, file_index, ok, saved_name, saved_path, saved_size, sha256, transfer_id
            val allDone = f.raw("all_done")?.bool() ?: false
            val duplicate = f.raw("duplicate")?.bool() ?: false
            val fileIndex = f.req("file_index")?.u32()
            val ok = f.req("ok")?.bool()
            val savedName = f.opt("saved_name")?.str()
            val savedPath = f.opt("saved_path")?.str()
            val savedSize = f.opt("saved_size")?.u64Str()
            val sha = f.opt("sha256")?.str()
            val tid = f.req("transfer_id")?.str()
            f.done()
            return TransferComplete(tid!!, fileIndex!!, sha, ok!!, savedSize, savedName, duplicate, allDone, savedPath)
        }
    }
}
