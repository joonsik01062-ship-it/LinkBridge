package app.linkbridge.core

import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** core/tests/vectors 의 공유 벡터로 Rust 코어와 같은 결과를 내는지 검증한다(규격 부록 C). */
class VectorsTest {
    private fun state(s: String) = when (s) {
        "pairing_preauth" -> ConnState.PAIRING_PRE_AUTH
        "pairing_confirmed" -> ConnState.PAIRING_CONFIRMED
        "normal_first_frame" -> ConnState.NORMAL_FIRST_FRAME
        "normal_pre_device_info" -> ConnState.NORMAL_PRE_DEVICE_INFO
        "authenticated" -> ConnState.AUTHENTICATED
        else -> error("모르는 state $s")
    }

    @Test
    fun errorCodesMatchSpecTable() {
        val d = VectorFile.load("error_codes.json")
        val codes = d.getJSONArray("codes").objects()
        assertEquals(codes.size, ErrorCode.entries.size)
        for (c in codes) {
            val e = assertNotNull(ErrorCode.fromCode(c.getInt("code")), "코드 ${c.getInt("code")}")
            assertEquals(c.getString("name"), e.name)
            assertEquals(c.getBoolean("fatal"), e.fatal, e.name)
            assertEquals(c.getString("user_message"), e.userMessage, e.name)
        }
        assertEquals(d.getString("relay_small_message"), ErrorCode.RELAY_QUOTA_SMALL_MESSAGE)
    }

    @Test
    fun tv01_headerEncodeDecode() {
        for (c in VectorFile.load("tv01_header.json").getJSONArray("cases").objects()) {
            val name = c.getString("name")
            val h = Header(
                c.getInt("flags"), c.getInt("msg_type"), Bytes.uuidToBytes(c.getString("sender_id")),
                java.lang.Long.parseUnsignedLong(c.getString("request_id")), c.getLong("length"),
            )
            assertEquals(c.getString("header_hex"), Bytes.toHex(h.encode()), name)
            val d = Header.decode(hex(c.getString("header_hex")))
            assertEquals(c.getString("request_id"), d.requestIdString, name)
            assertEquals(c.getLong("length"), d.length, name)
            assertEquals(c.getInt("msg_type"), d.msgType, name)
            assertEquals(c.getInt("flags"), d.flags, name)
        }
    }

    @Test
    fun tv02_headerChecks() {
        val cases = VectorFile.load("tv02_header_errors.json").getJSONArray("cases").objects()
        assertTrue(cases.size >= 30)
        for (c in cases) {
            val name = c.getString("name")
            val buf = hex(c.getString("header_hex"))
            val expect = c.getJSONObject("expect")
            val result: Pair<String, Int> = try {
                val h = Header.decode(buf)
                val t = h.validate(state(c.getString("state")))
                "ok" to t.value
            } catch (e: FrameException) {
                "error" to e.error.code
            } catch (e: IncompleteException) {
                "incomplete" to e.needed
            }
            val key = expect.keys().next()
            assertEquals(key, result.first, name)
            assertEquals(expect.getInt(key), result.second, name)
        }
    }

    @Test
    fun tv03_dataPrelude() {
        val d = VectorFile.load("tv03_data_prelude.json")
        for (c in d.getJSONArray("cases").objects()) {
            val name = c.getString("name")
            val body = DataBody(
                Bytes.uuidToBytes(c.getString("transfer_id")), c.getLong("file_index"), c.getLong("chunk_index"),
                hex(c.getString("chunk_sha256_hex")), hex(c.getString("data_hex")),
            )
            assertEquals(c.getString("body_hex"), Bytes.toHex(body.encode()), name)
            val p = DataBody.parse(hex(c.getString("body_hex")))
            assertEquals(c.getLong("file_index"), p.fileIndex, name)
            assertEquals(c.getLong("chunk_index"), p.chunkIndex, name)
            assertEquals(c.getBoolean("hash_omitted"), p.hashOmitted, name)
            assertEquals(c.getString("data_hex"), Bytes.toHex(p.data), name)
        }
        assertEquals(d.getInt("max_chunk_data"), Frame.MAX_CHUNK_DATA)
        for (c in d.getJSONArray("errors").objects()) {
            val name = c.getString("name")
            val body = ByteArray(c.getInt("body_len"))
            if (c.has("expect_error")) {
                val e = assertFailsWith<FrameException>(name) { DataBody.parse(body) }
                assertEquals(c.getInt("expect_error"), e.error.code, name)
            } else {
                assertEquals(c.getInt("expect_ok_data_len"), DataBody.parse(body).data.size, name)
            }
        }
    }

    @Test
    fun tv05_lengthPrefix() {
        for (c in VectorFile.load("tv05_length_prefix.json").getJSONArray("cases").objects()) {
            val fields = c.getJSONArray("fields_hex").let { a -> (0 until a.length()).map { hex(a.getString(it)) } }
            assertEquals(c.getString("expect_hex"), Bytes.toHex(Pairing.lp(*fields.toTypedArray())), c.getString("name"))
        }
    }

    private fun binding(c: JSONObject, exporter: String = c.getString("tls_exporter_hex")) = Pairing.SessionBinding(
        hex(c.getString("spki_new_hex")), hex(c.getString("spki_existing_hex")),
        hex(c.getString("nonce_a_hex")), hex(c.getString("nonce_b_hex")),
        Bytes.uuidToBytes(c.getString("device_id_new")), Bytes.uuidToBytes(c.getString("device_id_existing")),
        hex(exporter),
    )

    @Test
    fun tv06_sasAndCommit() {
        val d = VectorFile.load("tv06_sas.json")
        for (c in d.getJSONArray("cases").objects()) {
            val name = c.getString("name")
            val sas = Pairing.computeSas(binding(c))
            assertEquals(c.getString("hash_hex"), Bytes.toHex(sas.hash), name)
            assertEquals(c.getInt("value20"), sas.value20, name)
            assertEquals(c.getString("sas"), sas.digits, name)
            assertEquals(6, sas.digits.length, name)
        }
        for (c in d.getJSONArray("commit_cases").objects()) {
            val name = c.getString("name")
            val spki = hex(c.getString("spki_existing_hex"))
            val commit = hex(c.getString("commit_hex"))
            // 일부 사례는 검증용 SPKI가 커밋 때와 달라서(expect_valid=false) 직접 계산값과 같지 않다.
            if (c.getBoolean("expect_valid")) {
                assertEquals(c.getString("commit_hex"), Bytes.toHex(Pairing.commitNonceB(hex(c.getString("nonce_b_hex")), spki)), name)
            }
            assertEquals(
                c.getBoolean("expect_valid"),
                Pairing.verifyCommit(commit, hex(c.getString("reveal_nonce_b_hex")), spki), name,
            )
        }
    }

    @Test
    fun sasRejectsWrongLengths() {
        val c = VectorFile.load("tv06_sas.json").getJSONArray("cases").objects()[0]
        assertFailsWith<IllegalArgumentException> { binding(c, exporter = "00") }
    }

    @Test
    fun tv07_pairCodeProof() {
        val d = VectorFile.load("tv07_pair_code_proof.json")
        val input = Pairing.ProofInput(
            Bytes.uuidToBytes(d.getString("device_id_new")), hex(d.getString("commit_b_hex")),
            hex(d.getString("nonce_a_hex")), hex(d.getString("spki_new_hex")),
            hex(d.getString("fp_existing_hex")), hex(d.getString("tls_exporter_hex")),
        )
        for (c in d.getJSONArray("cases").objects()) {
            val name = c.getString("name")
            assertEquals(c.getString("normalized"), Pairing.normalizeCode(c.getString("code")), name)
            val proof = assertNotNull(Pairing.pairCodeProof(c.getString("code"), input), name)
            assertEquals(c.getString("proof_hex"), Bytes.toHex(proof), name)
        }
        for (c in d.getJSONArray("rejected_codes").objects()) {
            assertNull(Pairing.normalizeCode(c.getString("code")), c.getString("name"))
            assertNull(Pairing.pairCodeProof(c.getString("code"), input), c.getString("name"))
        }
        for (c in d.getJSONArray("mismatch_cases").objects()) {
            assertEquals(
                c.getBoolean("expect_valid"),
                Pairing.verifyPairCodeProof(c.getString("code"), input, hex(c.getString("against_proof_hex"))),
                c.getString("name"),
            )
        }
    }

    @Test
    fun tv08_confirmTarget() {
        val d = VectorFile.load("tv08_confirm_target.json")
        val b = binding(d)
        for (c in d.getJSONArray("cases").objects()) {
            val role = if (c.getString("role") == "new") Pairing.Role.NEW else Pairing.Role.EXISTING
            assertEquals(c.getString("target_hex"), Bytes.toHex(Pairing.confirmSignTarget(role, b)), c.getString("role"))
        }
    }

    @Test
    fun tv09_fingerprint() {
        for (c in VectorFile.load("tv09_fingerprint.json").getJSONArray("cases").objects()) {
            val spki = hex(c.getString("spki_hex"))
            val name = c.getString("name")
            assertEquals(c.getString("fingerprint_hex"), Pairing.fingerprintHex(spki), name)
            assertEquals(c.getString("prefix8"), Pairing.fingerprintPrefix(spki, 8), name)
            assertEquals(c.getString("prefix16"), Pairing.fingerprintPrefix(spki, 16), name)
        }
    }

    @Test
    fun tv10_txtNameTruncation() {
        for (c in VectorFile.load("tv10_txt_name.json").getJSONArray("cases").objects()) {
            val out = Pairing.truncateTxtName(c.getString("name_utf8"))
            assertEquals(c.getString("expect"), out, c.getString("name"))
            assertEquals(c.getInt("expect_len_bytes"), out.toByteArray(Charsets.UTF_8).size, c.getString("name"))
        }
    }

    @Test
    fun tv16_versionNegotiation() {
        for (c in VectorFile.load("tv16_version.json").getJSONArray("cases").objects()) {
            val l = c.getJSONArray("local")
            val p = c.getJSONArray("peer")
            val r = Version.negotiate(l.getInt(0), l.getInt(1), p.getInt(0), p.getInt(1))
            val e = c.getJSONObject("expect")
            if (e.has("version")) assertEquals(e.getInt("version"), r, c.toString()) else assertNull(r, c.toString())
        }
    }

    @Test
    fun tv18_codeFormat() {
        for (c in VectorFile.load("tv18_code_format.json").getJSONArray("cases").objects()) {
            val name = c.getString("name")
            val code = Pairing.encodeCode(hex(c.getString("random_hex")))
            assertEquals(c.getString("code"), code, name)
            assertEquals(c.getString("display"), Pairing.displayCode(code), name)
            assertEquals(code, Pairing.normalizeCode(c.getString("display")), name)
        }
    }

    @Test
    fun p256SpkiShape() {
        val spki = hex(VectorFile.load("tv06_sas.json").getJSONArray("cases").objects()[0].getString("spki_new_hex"))
        assertTrue(Pairing.isP256Spki(spki))
        assertFalse(Pairing.isP256Spki(spki.copyOf(90)))
    }
}
