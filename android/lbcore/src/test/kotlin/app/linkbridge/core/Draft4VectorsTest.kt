package app.linkbridge.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 수정 부서(2026-12) 회귀 시험의 Kotlin 판: 규격 7장(3012), 2.1(0x0601·0x0602·0x0610), 5.8 폴더 전송, 2.2 앱 모드, 3.2 TXT,
 * 6.5 사용량 증가 상한. Rust `core/tests/draft4_fixes.rs`와 같은 벡터(core/tests/vectors/tv19, tv23~tv27)를 읽어 같은 결과를
 * 내는지 확인한다. 기대값은 벡터에 있고 이 파일에는 규격 수치(경계값)만 있다.
 */
class Draft4VectorsTest {
    // ---- 작은 도우미 ----
    private fun Json?.o() = this as Json.Obj
    private fun Json?.a() = (this as Json.Arr).items
    private fun Json?.s() = (this as Json.Str).v
    private fun Json?.b() = (this as Json.Bool).v
    private fun Json?.n() = (this as Json.Num).asU64()!!

    /** 실패하면 오류 코드 숫자를, 성공하면 null. */
    private fun errOf(block: () -> Any?): Int? = try {
        block(); null
    } catch (e: FrameException) {
        e.error.code
    }

    private fun codeOf(block: () -> Any?): Int = assertNotNull(errOf(block), "오류여야 함")

    private fun bodyOf(c: Json.Obj): ByteArray = c["body_raw"]?.s()?.toByteArray(Charsets.UTF_8) ?: c["body"]!!.toBytes()

    private fun state(s: String) = when (s) {
        "pairing_preauth" -> ConnState.PAIRING_PRE_AUTH
        "pairing_confirmed" -> ConnState.PAIRING_CONFIRMED
        "normal_first_frame" -> ConnState.NORMAL_FIRST_FRAME
        "normal_pre_device_info" -> ConnState.NORMAL_PRE_DEVICE_INFO
        "authenticated" -> ConnState.AUTHENTICATED
        else -> error("모르는 state $s")
    }

    private fun header(type: Int, length: Long, flags: Int = 0) = Header(flags, type, ByteArray(16) { 1 }, 1L, length)

    // ------------------------------------------------------------ 1. 오류 코드 3012
    @Test
    fun folderLimitErrorIsInTheTable() {
        assertEquals(44, ErrorCode.entries.size)
        val e = assertNotNull(ErrorCode.fromCode(3012))
        assertEquals(ErrorCode.ERR_FOLDER_LIMIT, e)
        assertEquals("ERR_FOLDER_LIMIT", e.name)
        assertFalse(e.fatal)
        assertTrue(e.userMessage.startsWith("폴더가 너무 크거나 깊어서"))
        assertEquals(ErrorCode.entries.size, ErrorCode.entries.map { it.code }.toSet().size)
        for (c in ErrorCode.entries) assertEquals(c, ErrorCode.fromCode(c.code))
    }

    // ------------------------------------------------------------ 2. 새 메시지 유형과 인증 전 허용 목록
    @Test
    fun tv27_newTypesAndPreauthWhitelist() {
        val v = VectorFile.loadJson("tv27_types_and_mode.json")
        for (t in v["types"].a()) {
            val value = t.o()["value"].n().toInt()
            val mt = assertNotNull(MsgType.fromValue(value), "%#x 미정의".format(value))
            assertEquals(value, mt.value)
            assertFalse(mt.isData, "제어 채널")
            assertEquals(t.o()["channel"].s(), "control")
            for (st in v["states"].a()) {
                val s = st.s()
                val allowed = v["allowed"].o()[s].b()
                assertEquals(allowed, state(s).allows(mt), "${t.o()["name"].s()} in $s")
                val r = errOf { assertEquals(mt, header(value, 10).validate(state(s))) }
                if (allowed) assertNull(r, s) else assertEquals(ErrorCode.ERR_PRE_AUTH_TYPE.code, r, s)
            }
        }
    }

    @Test
    fun newTypesWithDataChannelBitAreMalformed() {
        assertEquals(
            ErrorCode.ERR_MALFORMED.code,
            errOf { header(0x0610, 10, Frame.FLAG_DATA).validate(ConnState.AUTHENTICATED) },
        )
    }

    @Test
    fun preAuth16KiBLimitAppliesBeforeWhitelistToNewTypes() {
        // 길이 검사가 먼저(1.4 3단계): 인증 전 16 KiB 초과는 유형과 상관없이 1003.
        assertEquals(
            ErrorCode.ERR_FRAME_TOO_LARGE.code,
            errOf { header(0x0601, 16 * 1024 + 1).validate(ConnState.NORMAL_PRE_DEVICE_INFO) },
        )
        // 인증 후에는 64 KiB까지.
        assertEquals(MsgType.SETTINGS_SYNC, header(0x0601, 64 * 1024).validate(ConnState.AUTHENTICATED))
        assertEquals(
            ErrorCode.ERR_FRAME_TOO_LARGE.code,
            errOf { header(0x0601, 64 * 1024 + 1).validate(ConnState.AUTHENTICATED) },
        )
    }

    // ------------------------------------------------------------ 3. 설정 메시지
    @Test
    fun tv23_settingsMessages() {
        val v = VectorFile.loadJson("tv23_settings_msgs.json")
        var okCount = 0
        for (cj in v["cases"].a()) {
            val c = cj.o()
            val name = c["name"].s()
            val t = assertNotNull(MsgType.fromValue(c["msg_type"].n().toInt()))
            val body = bodyOf(c)
            val expect = c["expect"]
            if (expect is Json.Str && expect.v == "ok") {
                val m = try {
                    Message.decode(t, body)
                } catch (e: FrameException) {
                    throw AssertionError("$name: ${e.error}")
                }
                // 왕복: 다시 직렬화해 디코드하면 같다.
                assertEquals(m, Message.decode(t, Message.encode(m)), name)
                val vk = c["valid_keys"]
                if (vk != null && m is SettingsSync) {
                    val (ok, bad) = m.partition()
                    assertEquals(vk.a().map { it.s() }, ok.map { it.k }, name)
                    assertEquals(c["invalid_keys"].a().map { it.s() }, bad, name)
                }
                okCount++
            } else {
                assertEquals(expect.o()["error"].n().toInt(), codeOf { Message.decode(t, body) }, name)
            }
        }
        assertTrue(okCount > 10 && v["cases"].a().size >= 36)
    }

    @Test
    fun settingsLimitsAndHelpers() {
        assertTrue(SettingsLimits.isValidKey("a"))
        assertTrue(SettingsLimits.isValidKey("A".repeat(128)))
        assertFalse(SettingsLimits.isValidKey("A".repeat(129)))
        assertFalse(SettingsLimits.isValidKey(""))
        assertFalse(SettingsLimits.isValidKey("a b"))
        assertFalse(SettingsLimits.isValidKey("키"))
        SettingsLimits.checkItemCount(2000)
        assertEquals(1004, codeOf { SettingsLimits.checkItemCount(2001) })
        assertTrue(SettingsLimits.valueWithinLimit(Json.Str("a".repeat(16382))))
        assertFalse(SettingsLimits.valueWithinLimit(Json.Str("a".repeat(16383))))
        // 타입으로 직접 만들어도 항목 100개 상한이 validate에 있다.
        val s = SettingsSync(
            "7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", SyncKind.REQUEST,
            entries = (0 until 101).map { SettingEntry("k$it") },
        )
        assertEquals(1004, codeOf { s.validate() })
    }

    @Test
    fun tv24_deviceStatusFieldwise() {
        val v = VectorFile.loadJson("tv24_device_status.json")
        for (cj in v["cases"].a()) {
            val c = cj.o()
            val name = c["name"].s()
            val body = bodyOf(c)
            val expectError = c["expect_error"]
            if (expectError != null) {
                assertEquals(expectError.n().toInt(), codeOf { Message.decode(MsgType.DEVICE_STATUS, body) }, name)
                continue
            }
            val st = Message.decode(MsgType.DEVICE_STATUS, body) as DeviceStatus
            val got = Json.parse(st.toBytes())
            assertEquals(c["expect_fields"], got, name)
            assertEquals(c["expect_network_unrecognized"].b(), st.networkUnrecognized, name)
            // 필드 단위 규칙: 어떤 잘못된 필드도 오류가 되지 않는다. 다시 읽어도 같다.
            assertEquals(st.batteryPct, DeviceStatus.fromJson(got.o()).batteryPct, name)
        }
    }

    @Test
    fun deviceStatusIsNotRejectedForSizeOfValidFields() {
        val en = (0 until 2000).map { Json.Str("x$it") } + Json.Str("file")
        val st = DeviceStatus.fromJson(Json.Obj(mapOf("enabled" to Json.Arr(en))))
        assertEquals(listOf("file"), st.enabled)
    }

    // ------------------------------------------------------------ 4. 앱 모드
    private fun deviceInfoWithMode(modeJson: String): ByteArray = (
        """{"device_id":"5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b","name":"n","platform":"macos","app_version":"0.1.0","proto_min":1,"proto_max":1,"session_nonce":"q83vF2kQ0m1x9Zs7bT4Wdg==","features":["file"],"max_parallel_transfers":4,"chunk_size_max":262144,"relay_enabled":true,"mode":$modeJson}"""
        ).toByteArray(Charsets.UTF_8)

    @Test
    fun tv27_unknownModeIsAllDevices() {
        val v = VectorFile.loadJson("tv27_types_and_mode.json")
        for (cj in v["mode_cases"].a()) {
            val c = cj.o()
            val name = c["name"].s()
            val body = deviceInfoWithMode(c["mode_json"].s())
            val expect = c["expect"]
            if (expect is Json.Str) {
                val d = Message.decode(MsgType.DEVICE_INFO, body) as DeviceInfo
                assertEquals(if (expect.v == "mac_only") AppMode.MAC_ONLY else AppMode.ALL_DEVICES, d.mode, name)
                // 검증도 통과하며 다시 보낼 때는 규격 이름으로 나간다.
                d.validate(uuidOrNull(d.deviceId)!!)
                val out = Json.parse(Message.encode(d)).o()
                assertEquals(if (expect.v == "mac_only") "mac_only" else "all_devices", out["mode"].s(), name)
            } else {
                assertEquals(expect.o()["error"].n().toInt(), codeOf { Message.decode(MsgType.DEVICE_INFO, body) }, name)
            }
        }
    }

    // ------------------------------------------------------------ 5. 폴더 전송
    private fun parseOffer(j: Json?): FileOffer = FileOffer.fromJson(j.o())

    @Test
    fun tv19_folderOffers() {
        val v = VectorFile.loadJson("tv19_folder.json")
        var n = 0
        for (cj in v["cases"].a()) {
            val c = cj.o()
            val name = c["name"].s()
            val max = c["chunk_size_max"].n().toLong()
            var asm: Result<FolderAssembly>? = null
            for ((si, stepJ) in c["steps"].a().withIndex()) {
                val step = stepJ.o()
                val offer = parseOffer(step["offer"])
                if (asm == null && offer.folder != null) asm = runCatching { FolderAssembly(offer.folder!!) }
                val viaAssembly: Result<ValidatedOffer> = when {
                    asm == null -> Result.failure(FrameException(ErrorCode.ERR_MALFORMED))
                    asm.isSuccess -> runCatching { asm!!.getOrThrow().addPart(offer, max) }
                    else -> Result.failure(asm.exceptionOrNull()!!)
                }
                // 첫 step은 단독 검증(validateOffer)과 같은 결과여야 한다.
                val solo = runCatching { Offers.validateOffer(offer, max) }
                if (si == 0) {
                    when {
                        solo.isSuccess && viaAssembly.isSuccess -> assertEquals(solo.getOrThrow(), viaAssembly.getOrThrow(), "$name: solo != assembly")
                        solo.isFailure && offer.folder == null -> {}
                        solo.isFailure && viaAssembly.isFailure ->
                            assertEquals(code(solo), code(viaAssembly), "$name: solo != assembly")
                        else -> throw AssertionError("$name: solo $solo vs assembly $viaAssembly")
                    }
                }
                val result = if (offer.folder == null) solo else viaAssembly
                val expErr = step["expect_error"]
                if (expErr != null) {
                    assertEquals(expErr.n().toInt(), code(result), "$name step $si")
                } else {
                    val got = result.getOrElse { throw AssertionError("$name step $si: $it") }
                    val f = assertNotNull(got.folder, "폴더 결과")
                    val ex = step["expect"].o()
                    fun strs(k: String) = ex[k].a().map { it.s() }
                    assertEquals(ex["root"].s(), f.root, "$name step $si root")
                    assertEquals(strs("saved_paths"), f.savedPaths, "$name step $si paths")
                    assertEquals(strs("saved_dirs"), f.savedDirs, "$name step $si dirs")
                    assertEquals(ex["renamed"].a().map { it.b() }, f.renamed, "$name step $si renamed")
                    assertEquals(ex["complete"].b(), f.complete, "$name step $si complete")
                    assertEquals(f.savedPaths.map { it.substringAfterLast('/') }, got.savedNames, "$name saved_names")
                }
                n++
            }
        }
        assertTrue(n > 100, "벡터 단계 수 $n")
        assertEquals(99, v["cases"].a().size)
    }

    private fun code(r: Result<*>): Int =
        (assertNotNull(r.exceptionOrNull(), "오류여야 함") as? FrameException ?: throw AssertionError("${r.exceptionOrNull()}")).error.code

    @Test
    fun folderOfferIsNeverProcessedAsPlainOffer() {
        val v = VectorFile.loadJson("tv19_folder.json")
        val case = v["cases"].a().first { it.o()["name"].s() == "basic_tree" }
        val offer = parseOffer(case.o()["steps"].a()[0].o()["offer"])
        val cs = 1L shl 20
        // folder 기능이 없는 쪽에서는 5003으로 거절한다(일반 offer로 받아 경로를 버리지 않는다).
        assertEquals(5003, codeOf { Offers.validateOfferWith(offer, cs, false) })
        assertNotNull(Offers.validateOfferWith(offer, cs, true).folder)
        // 일부만 있어도 폴더 offer다: folder 없이 rel_path만.
        val noFolder = offer.copy(folder = null)
        assertEquals(5003, codeOf { Offers.validateOfferWith(noFolder, cs, false) })
        assertEquals(3011, codeOf { Offers.validateOffer(noFolder, cs) })
        // folder는 있는데 rel_path가 없다.
        val noRel = offer.copy(files = offer.files.map { it.copy(relPath = null) })
        assertEquals(3011, codeOf { Offers.validateOffer(noRel, cs) })
        // dirs만 있다(folder 없음, rel_path 없음).
        val dirsOnly = noFolder.copy(files = noFolder.files.map { it.copy(relPath = null) }, dirs = listOf("x"))
        assertEquals(5003, codeOf { Offers.validateOfferWith(dirsOnly, cs, false) })
        assertEquals(3011, codeOf { Offers.validateOffer(dirsOnly, cs) })
        // 일반 offer는 folder 기능이 없어도 통과하고 folder 결과가 없다.
        val plain = noFolder.copy(files = noFolder.files.map { it.copy(relPath = null) })
        assertNull(Offers.validateOfferWith(plain, cs, false).folder)
    }

    @Test
    fun folderOfferJsonRoundtripKeepsNewFields() {
        val v = VectorFile.loadJson("tv19_folder.json")
        val case = v["cases"].a().first { it.o()["name"].s() == "empty_dirs" }
        val raw = case.o()["steps"].a()[0].o()["offer"]!!
        val m = Message.decode(MsgType.FILE_OFFER, raw.toBytes())
        assertEquals(raw, Json.parse(Message.encode(m)))
        // 일반 offer를 직렬화하면 새 필드는 나오지 않는다(구버전 호환).
        val plain = (m as FileOffer).let { it.copy(folder = null, dirs = null, files = it.files.map { f -> f.copy(relPath = null) }) }
        val s = String(Message.encode(plain), Charsets.UTF_8)
        assertTrue("folder" !in s && "dirs" !in s && "rel_path" !in s)
    }

    @Test
    fun acceptAndCompleteCarrySavedRootAndPath() {
        val a = """{"transfer_id":"00000000-0000-4000-8000-000000000001","accept":true,"saved_root":"Photos (2)"}"""
        val fa = Message.decode(MsgType.FILE_ACCEPT, a.toByteArray()) as FileAccept
        assertEquals("Photos (2)", fa.savedRoot)
        val c = """{"transfer_id":"00000000-0000-4000-8000-000000000001","file_index":0,"ok":true,"saved_path":"x (2)/a (2).txt"}"""
        val tc = Message.decode(MsgType.TRANSFER_COMPLETE, c.toByteArray()) as TransferComplete
        assertEquals("x (2)/a (2).txt", tc.savedPath)
        // 없으면 직렬화에서도 빠진다.
        assertFalse("saved_path" in String(Message.encode(tc.copy(savedPath = null)), Charsets.UTF_8))
        assertFalse("saved_root" in String(Message.encode(fa.copy(savedRoot = null)), Charsets.UTF_8))
        // have 한도 검사(5.6)는 FILE_ACCEPT 디코드에 포함된다.
        val dup = """{"transfer_id":"00000000-0000-4000-8000-000000000001","accept":true,"have":[{"file_index":0,"ranges":[[0,1]]},{"file_index":0,"ranges":[[2,3]]}]}"""
        assertEquals(1004, codeOf { Message.decode(MsgType.FILE_ACCEPT, dup.toByteArray()) })
    }

    @Test
    fun fullPathLimitsAreChecked() {
        FolderLimits.checkFullPathLimit("a".repeat(260), 260, null)
        assertEquals(3012, codeOf { FolderLimits.checkFullPathLimit("a".repeat(261), 260, null) })
        // UTF-16 코드 단위로 센다: 이모지 하나가 2단위.
        assertEquals(3012, codeOf { FolderLimits.checkFullPathLimit("😀".repeat(131), 260, null) })
        FolderLimits.checkFullPathLimit("😀".repeat(130), 260, null)
        assertEquals(3012, codeOf { FolderLimits.checkFullPathLimit("한".repeat(342), null, 1024) })
        FolderLimits.checkFullPathLimit("한".repeat(341), null, 1024)
    }

    @Test
    fun manySameNameFilesAcrossPartsStayUniqueAndFast() {
        val fid = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"
        var asm: FolderAssembly? = null
        val all = HashSet<String>()
        for (part in 0 until 25) {
            val files = (0 until 200).joinToString(",") {
                """{"file_index":$it,"name":"a.txt","size":"10","chunk_count":1,"rel_path":"a.txt"}"""
            }
            val text = """{"transfer_id":"00000000-0000-4000-8000-${"%012d".format(part + 1)}","files":[$files],"total_size":"2000",""" +
                """"chunk_size":262144,"route":"direct","origin":"manual",""" +
                """"folder":{"folder_id":"$fid","root":"R","part":$part,"part_count":25,"total_files":5000,"total_size":"50000"}}"""
            val o = FileOffer.fromJson(Json.parseObject(text.toByteArray()))
            val a = asm ?: FolderAssembly(o.folder!!).also { asm = it }
            for (p in a.addPart(o, 1 shl 20).folder!!.savedPaths) assertTrue(all.add(p.lowercase()))
        }
        assertEquals(5000, all.size)
    }

    // ------------------------------------------------------------ 6. TXT
    @Test
    fun tv25_txtValues() {
        val v = VectorFile.loadJson("tv25_txt.json")
        for (cj in v["f_cases"].a()) {
            val c = cj.o()
            val bits = Txt.featureBits(c["features"].a().map { it.s() }, c["relay_enabled"].b())
            assertEquals(c["bits"].n().toInt(), bits, c["name"].s())
            assertEquals(c["f"].s(), Txt.formatF(bits), c["name"].s())
        }
        for (cj in v["parse_f"].a()) {
            val c = cj.o()
            val want = (c["expect"] as? Json.Num)?.asU64()?.toInt()
            assertEquals(want, Txt.parseF(c["f"].s()), "f=${c["f"]}")
        }
        for (cj in v["ids"].a()) {
            val c = cj.o()
            val d = c["device_id"].s()
            assertEquals((c["id"] as? Json.Str)?.v, Txt.idPrefix(d), d)
            assertEquals((c["instance"] as? Json.Str)?.v, Txt.instanceName(d), d)
        }
        assertEquals(v["modes"].o()["pairing"].s(), Txt.modeValue(true))
        assertEquals(v["modes"].o()["ready"].s(), Txt.modeValue(false))
    }

    // ------------------------------------------------------------ 7. 사용량 분할
    @Test
    fun tv26_usageSplit() {
        val v = VectorFile.loadJson("tv26_usage_split.json")
        val k = v["constants"].o()
        assertEquals(k["file_increment_max"].n(), Usage.FILE_INCREMENT_MAX_BYTES)
        assertEquals(k["small_bytes_increment_max"].n(), Usage.SMALL_INCREMENT_MAX_BYTES)
        assertEquals(k["small_count_increment_max"].n(), Usage.SMALL_INCREMENT_MAX_COUNT)
        assertEquals(k["raw_piece_max"].n(), Usage.RESERVE_PIECE_MAX_RAW_BYTES)
        assertEquals(k["file_limit"].n(), Usage.FILE_LIMIT_BYTES)
        // 한 조각의 가산 예약량이 1회 증가 상한 안이다(상수 정의가 나눗셈 식과 같은지도 확인).
        assertEquals(Usage.FILE_INCREMENT_MAX_BYTES / 11uL * 10uL, Usage.RESERVE_PIECE_MAX_RAW_BYTES)
        assertTrue(Usage.withSurcharge(Usage.RESERVE_PIECE_MAX_RAW_BYTES) <= Usage.FILE_INCREMENT_MAX_BYTES)
        assertTrue(Usage.withSurcharge(Usage.RESERVE_PIECE_MAX_RAW_BYTES + 1uL) > Usage.FILE_INCREMENT_MAX_BYTES)

        for (cj in v["split"].a()) {
            val c = cj.o()
            val want = c["pieces"].a().map { it.n() }
            val max = c["max"].n()
            val got = Usage.splitIncrements(c["total"].n(), max).toList()
            assertEquals(want, got, "$c")
            assertTrue(got.all { it <= max })
        }
        for (cj in v["reserve"].a()) {
            val c = cj.o()
            val name = c["name"].s()
            val now = 1_800_000_000_000L
            val clock = LbClock { now }
            val month = Usage.kstMonthKey(now)
            val u = MonthlyUsage.restore(clock, month, c["reserved"].n(), c["down"].n(), 0uL, 0uL, false)
            val before = u.reservedBytes()
            val res = Reservation()
            val raw = c["raw"].n()
            val ee = c["expect_error"]
            if (ee != null) {
                val q = assertFailsWith<QuotaExceededException>(name) { u.reserveSplit(res, raw) }.q
                assertEquals(QuotaScope.FILE, q.scope)
                assertEquals(ee.o()["remaining_bytes"].n(), q.remainingBytes, name)
                // 실패하면 상태가 바뀌지 않는다.
                assertEquals(before, u.reservedBytes(), name)
                assertEquals(0uL, res.held, name)
            } else {
                val pieces = u.reserveSplit(res, raw)
                assertEquals(c["expect_pieces"].a().map { it.n() }, pieces, name)
                assertTrue(pieces.all { it <= Usage.FILE_INCREMENT_MAX_BYTES }, name)
                assertEquals(c["expect_reserved_after"].n(), u.reservedBytes(), name)
                // 전부 반환하면 이 전송의 보유량이 0이 되고 처음 상태로 돌아간다.
                u.release(res, raw)
                assertEquals(0uL, res.held, name)
                assertEquals(maxOf(c["reserved"].n(), c["down"].n()), u.reservedBytes(), name)
            }
        }
    }

    @Test
    fun reserveSplitMatchesSingleReserveDecision() {
        // 한 번에 예약하나 나눠 예약하나 월 한도 판정(9,000,000,000, 가산 +10%)은 같다.
        val clock = LbClock { 1_800_000_000_000L }
        for (raw in listOf(0uL, 1uL, 5_000_000uL, 2_000_000_000uL, 4_000_000_001uL, 8_181_818_181uL, 8_181_818_182uL)) {
            val a = MonthlyUsage(clock)
            val b = MonthlyUsage(clock)
            val one = runCatching { a.tryReserve(raw) }
            val split = runCatching { b.reserveSplit(Reservation(), raw) }
            assertEquals(one.isSuccess, split.isSuccess, "$raw")
            assertEquals(a.reservedBytes(), b.reservedBytes(), "$raw")
            if (split.isSuccess) assertEquals(one.getOrThrow(), split.getOrThrow().fold(0uL) { x, y -> x + y })
        }
    }

    @Test
    fun jsonParserIsStrict() {
        for (bad in listOf("{", "[1,2]", """{"a":1,"a":2}""", """{"a":{"b":1,"b":2}}""", """{"a":01}""", """{"a":1,}""", "{}x", "", "ï»¿{}")) {
            assertEquals(1004, codeOf { Json.parseObject(bad.toByteArray(Charsets.ISO_8859_1)) }, bad)
        }
        assertEquals(1004, codeOf { Json.parseObject(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), '}'.code.toByte())) }) // 잘못된 UTF-8
        // 숫자 원문 보존: 50.0은 정수 필드로 인정되지 않는다.
        assertNull((Json.parse("50.0".toByteArray()) as Json.Num).asU64())
        assertEquals(50uL, (Json.parse("50".toByteArray()) as Json.Num).asU64())
        assertEquals(ULong.MAX_VALUE, (Json.parse("18446744073709551615".toByteArray()) as Json.Num).asU64())
        assertNull((Json.parse("18446744073709551616".toByteArray()) as Json.Num).asU64())
        // 문자열 이스케이프 왕복
        val s = Json.Str("a\"b\\c\n\u0001한😀")
        assertEquals(s, Json.parse(s.toBytes()))
    }
}
