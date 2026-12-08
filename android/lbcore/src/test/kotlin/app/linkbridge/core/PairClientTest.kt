package app.linkbridge.core

import app.linkbridge.core.tls.LbIdentityFactory
import app.linkbridge.core.tls.LbTlsIdentity
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 새 기기(PairClient)를 실제 TLS 1.3(Conscrypt, 루프백) 위의 시험용 기존 기기([FakeExistingDevice])와 맞붙인다.
 * 정상 흐름과, 코드 오답·commit 불일치·서명 오류·공개키 불일치·RELAY_KEY 규칙 위반 등 거부 경로를 확인한다.
 * 실기기(Android Keystore 서명, 번들 Conscrypt, 실제 Wi-Fi)는 미검증이다.
 */
class PairClientTest {
    private val me: LbTlsIdentity = LbIdentityFactory.generateSoftware()
    private val myId = java.util.UUID.randomUUID().toString()
    private val counter = RequestIdCounter(0) { }

    private class Tracking(val inner: PairConnector, val flipExporter: Boolean = false) : PairConnector {
        var channel: PairChannel? = null
        @Volatile var closed = false
        override fun connect(target: PairTarget, identity: LbTlsIdentity, timeouts: PairTimeouts, onOpen: (Closeable) -> Unit): ChannelResult {
            val r = inner.connect(target, identity, timeouts, onOpen)
            val c = r.channel ?: return r
            val wrapped = object : PairChannel by c {
                override val exporter: ByteArray get() = if (flipExporter) c.exporter.also { it[0] = (it[0].toInt() xor 1).toByte() } else c.exporter
                override fun close() { closed = true; c.close() }
            }
            channel = wrapped
            return ChannelResult(wrapped, r.failure)
        }
    }

    private class Run(val outcome: PairOutcome, val server: FakeExistingDevice.Result, val clientSas: String?, val tracking: Tracking, val stages: List<PairStage>)

    private fun runPair(
        dev: FakeExistingDevice,
        store: PairStore = MemoryStore(),
        qr: Boolean = true,
        code: String = dev.code,
        decide: Boolean? = true,
        timeouts: PairTimeouts = PairTimeouts(sasMs = 20_000),
        flipExporter: Boolean = false,
        pinFp: String? = null,
        signer: PairSigner? = null,
    ): Run {
        val f = dev.serveOnce()
        val tracking = Tracking(TlsPairConnector, flipExporter)
        val client = PairClient(
            me, myId, "테스트 폰", store, counter,
            signer = signer ?: PairSigner.from(me), timeouts = timeouts, connector = tracking,
        )
        var sas: String? = null
        val stages = ArrayList<PairStage>()
        val target = PairTarget("127.0.0.1", dev.port, code, if (qr) (pinFp ?: dev.identity.fingerprintHex) else null)
        val outcome = client.run(target, object : PairListener {
            override fun onStage(stage: PairStage) { stages += stage }
            override fun onSas(sas0: String, peerName: String, peerFingerprintPrefix: String, secondsLeft: Int) {
                sas = sas0
                if (decide != null) client.decide(decide)
            }
        })
        val sr = f.get(30, TimeUnit.SECONDS)
        return Run(outcome, sr, sas, tracking, stages)
    }

    private fun Run.failure(): PairFailure = (outcome as? PairOutcome.Failure)?.failure ?: fail("실패여야 하는데 $outcome")

    private fun assertNothingStored(store: MemoryStore) {
        assertEquals(0, store.saves)
        assertTrue(store.peers.isEmpty())
    }

    // ───────────── 정상 ─────────────

    @Test
    fun happyPathQrPinned() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, qr = true)
            val ok = r.outcome as? PairOutcome.Success ?: fail("성공이어야 함: ${(r.outcome as? PairOutcome.Failure)?.failure} / ${r.server.error}")
            assertTrue(ok.ackSent)
            assertEquals(r.clientSas, r.server.sas, "양쪽 SAS가 같아야 함")
            assertEquals(6, r.clientSas!!.length)
            assertTrue(r.server.newConfirmVerified)
            assertEquals(true, r.server.relayAck, "저장 후 ok:true 응답")
            val saved = store.find(dev.deviceId) ?: fail("저장돼야 함")
            assertEquals(dev.identity.fingerprintHex, saved.device.fingerprintHex)
            assertContentEquals(dev.relayKey, saved.relayKey)
            assertEquals(1, saved.device.keyEpoch)
            assertEquals(PairStage.DONE, r.stages.last())
            assertTrue(r.tracking.closed, "소켓을 닫아야 함")
        }
    }

    @Test
    fun happyPathManualNoPin() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, qr = false)
            assertTrue(r.outcome is PairOutcome.Success, "${(r.outcome as? PairOutcome.Failure)?.failure}")
            assertEquals(r.clientSas, r.server.sas)
            assertNotNull(store.find(dev.deviceId))
        }
    }

    @Test
    fun happyPathCodeTypedLowerCaseWithAliases() {
        // 사용자가 소문자·하이픈·O/I/L 별칭으로 입력해도 정규화되어 통과한다(4.3).
        val dev0 = FakeExistingDevice(code = "Q7K29XMD4P8RZT3V")
        dev0.use { dev ->
            val typed = "q7k2-9xmd-4p8r-zt3v".replace('0', 'o')
            val r = runPair(dev, MemoryStore(), qr = false, code = typed)
            assertTrue(r.outcome is PairOutcome.Success, "${(r.outcome as? PairOutcome.Failure)?.failure}")
        }
    }

    @Test
    fun peerConfirmArrivingAfterOurs() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(confirmFirst = false)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertTrue(r.outcome is PairOutcome.Success, "${(r.outcome as? PairOutcome.Failure)?.failure}")
            assertNotNull(store.find(dev.deviceId))
        }
    }

    @Test
    fun repairingSameDeviceWithHigherEpochReplaces() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(relayKeyEpoch = 3)).use { dev ->
            val store = MemoryStore()
            val old = PairedDevice(dev.deviceId, "옛 이름", Platform.MACOS, dev.identity.spkiDer, 1, 2)
            store.save(StoredPeer(old, ByteArray(32) { 1 }))
            store.saves = 0
            val r = runPair(dev, store)
            assertTrue(r.outcome is PairOutcome.Success, "${(r.outcome as? PairOutcome.Failure)?.failure}")
            assertEquals(3, store.find(dev.deviceId)!!.device.keyEpoch)
            assertContentEquals(dev.relayKey, store.find(dev.deviceId)!!.relayKey)
        }
    }

    // ───────────── 거부 경로 ─────────────

    @Test
    fun wrongCodeIsRejectedAndNothingSaved() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val wrong = Pairing.encodeCode(ByteArray(10) { 9 })
            val r = runPair(dev, store, code = wrong)
            assertEquals(ErrorCode.ERR_PAIR_CODE_INVALID, r.failure().code)
            assertTrue(r.server.codeRejected)
            assertNull(r.clientSas, "코드가 틀리면 SAS를 보여주면 안 됨")
            assertNothingStored(store)
            assertTrue(r.tracking.closed)
        }
    }

    @Test
    fun badCodeFormatNeverConnects() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            for (bad in listOf("", "ABC", "Q7K2-9XMD-4P8R-ZT3U", "Q7K2９XMD4P8RZT3V", "Q7K2 9XMD 4P8R ZT3V X")) {
                val f = dev.serveOnce()
                val c = PairClient(me, myId, "폰", store, counter)
                val o = c.run(PairTarget("127.0.0.1", dev.port, bad, null))
                assertEquals(PairFailKind.CODE_FORMAT, (o as PairOutcome.Failure).failure.kind, "입력 '$bad'")
                f.cancel(true)
            }
            assertNothingStored(store)
        }
    }

    @Test
    fun commitMismatchIsRejected() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(badCommit = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertNull(r.clientSas, "commit이 맞지 않으면 SAS를 보여주면 안 됨")
            assertNothingStored(store)
            assertTrue(r.tracking.closed)
        }
    }

    @Test
    fun acceptPublicKeyDifferentFromTlsKeyIsRejected() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(acceptWrongKey = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertNothingStored(store)
        }
    }

    @Test
    fun acceptWithOtherKeyAlgIsRejected() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(acceptKeyAlg = "ed25519")).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_MALFORMED, r.failure().code)
            assertNothingStored(store)
        }
    }

    @Test
    fun peerSignatureCorruptedIsRejectedAndNothingSaved() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(corruptSignature = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertNotNull(r.clientSas)
            assertNothingStored(store)
            assertTrue(r.tracking.closed)
        }
    }

    @Test
    fun peerSaysSasDifferentAbortsWithoutSaving() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(confirmSasNo = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_PAIR_SAS_MISMATCH, r.failure().code)
            assertNothingStored(store)
        }
    }

    @Test
    fun userSaysDifferentSendsRejectAndSavesNothing() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, decide = false)
            assertEquals(ErrorCode.ERR_PAIR_SAS_MISMATCH, r.failure().code)
            assertNothingStored(store)
            assertTrue(r.tracking.closed)
            assertFalse(r.server.newConfirmVerified)
            assertTrue(r.server.received.contains(MsgType.PAIR_CONFIRM), "상대에게 sas_ok:false를 알려야 함")
        }
    }

    @Test
    fun userSignatureWithWrongKeyIsRejectedByPeer() {
        // Keystore 서명이 엉뚱한 키로 만들어지면 상대가 거부해 RELAY_KEY가 오지 않는다 -> 저장 금지
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val other = LbIdentityFactory.generateSoftware()
            val r = runPair(dev, store, signer = PairSigner.from(other), timeouts = PairTimeouts(sasMs = 20_000, idleMs = 1_500))
            assertTrue(r.outcome is PairOutcome.Failure)
            assertFalse(r.server.newConfirmVerified)
            assertNothingStored(store)
        }
    }

    @Test
    fun relayKeyBeforeConfirmIsAuthFailed() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(relayKeyEarly = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, decide = null)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertNothingStored(store)
        }
    }

    @Test
    fun relayKeyEpochRules() {
        // 저장된 epoch가 더 크면 거부(옛 키 유지)
        FakeExistingDevice(opts = FakeExistingDevice.Opts(relayKeyEpoch = 1)).use { dev ->
            val store = MemoryStore()
            val old = PairedDevice(dev.deviceId, "옛", Platform.MACOS, dev.identity.spkiDer, 1, 5)
            val oldKey = ByteArray(32) { 3 }
            store.save(StoredPeer(old, oldKey)); store.saves = 0
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertContentEquals(oldKey, store.find(dev.deviceId)!!.relayKey)
            assertEquals(0, store.saves)
        }
        // 같은 epoch에 다른 키면 거부
        FakeExistingDevice(opts = FakeExistingDevice.Opts(relayKeyEpoch = 2)).use { dev ->
            val store = MemoryStore()
            store.save(StoredPeer(PairedDevice(dev.deviceId, "옛", Platform.MACOS, dev.identity.spkiDer, 1, 2), ByteArray(32) { 3 })); store.saves = 0
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertEquals(0, store.saves)
        }
        // epoch 0은 무효, 키 길이 31도 무효
        FakeExistingDevice(opts = FakeExistingDevice.Opts(relayKeyEpoch = 0)).use { dev ->
            val store = MemoryStore()
            assertEquals(ErrorCode.ERR_MALFORMED, runPair(dev, store).failure().code)
            assertNothingStored(store)
        }
        FakeExistingDevice(opts = FakeExistingDevice.Opts(relayKeyBytes = 31)).use { dev ->
            val store = MemoryStore()
            assertEquals(ErrorCode.ERR_MALFORMED, runPair(dev, store).failure().code)
            assertNothingStored(store)
        }
    }

    @Test
    fun missingRelayKeyMeansNotSaved() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(skipRelayKey = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, timeouts = PairTimeouts(sasMs = 20_000, idleMs = 1_200))
            assertTrue(r.outcome is PairOutcome.Failure)
            assertNothingStored(store)
        }
    }

    @Test
    fun deviceLimitFromPeerAndFromOwnStore() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(errorOnRequest = ErrorCode.ERR_DEVICE_LIMIT)).use { dev ->
            val store = MemoryStore()
            assertEquals(ErrorCode.ERR_DEVICE_LIMIT, runPair(dev, store).failure().code)
            assertNothingStored(store)
        }
        // 이 폰의 저장소가 8대로 가득 찬 경우(새 기기를 더 받지 않는다)
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            repeat(MAX_PAIRED_DEVICES) {
                val id = java.util.UUID.randomUUID().toString()
                store.save(StoredPeer(PairedDevice(id, "x$it", Platform.WINDOWS, LbIdentityFactory.generateSoftware().spkiDer, 1, 1), ByteArray(32)))
            }
            store.saves = 0
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_DEVICE_LIMIT, r.failure().code)
            assertEquals(0, store.saves)
            assertEquals(MAX_PAIRED_DEVICES, store.peers.size)
        }
    }

    @Test
    fun peerErrorsAndRejectAreMapped() {
        for ((code, expect) in listOf(
            ErrorCode.ERR_PAIR_NOT_IN_MODE to ErrorCode.ERR_PAIR_NOT_IN_MODE,
            ErrorCode.ERR_PAIR_BUSY to ErrorCode.ERR_PAIR_BUSY,
            ErrorCode.ERR_PAIR_TIMEOUT to ErrorCode.ERR_PAIR_TIMEOUT,
        )) {
            FakeExistingDevice(opts = FakeExistingDevice.Opts(errorOnRequest = code)).use { dev ->
                assertEquals(expect, runPair(dev).failure().code)
            }
        }
        FakeExistingDevice(opts = FakeExistingDevice.Opts(rejectOnRequest = true)).use { dev ->
            assertEquals(ErrorCode.ERR_PAIR_REJECTED, runPair(dev).failure().code)
        }
    }

    @Test
    fun frameWhitelistIsEnforced() {
        // 페어링 연결에서 허용되지 않은 유형(FILE_OFFER)은 1009
        FakeExistingDevice(opts = FakeExistingDevice.Opts(unexpectedType = MsgType.FILE_OFFER)).use { dev ->
            val store = MemoryStore()
            assertEquals(ErrorCode.ERR_PRE_AUTH_TYPE, runPair(dev, store).failure().code)
            assertNothingStored(store)
        }
        // 허용 목록 안이지만 순서가 틀린 유형(PAIR_REQUEST를 받음)은 1004
        FakeExistingDevice(opts = FakeExistingDevice.Opts(unexpectedType = MsgType.PAIR_REQUEST)).use { dev ->
            assertEquals(ErrorCode.ERR_MALFORMED, runPair(dev).failure().code)
        }
        // 인증 전 한도(16 KiB) 초과 길이는 본문을 읽기 전에 1003
        FakeExistingDevice(opts = FakeExistingDevice.Opts(oversize = true)).use { dev ->
            assertEquals(ErrorCode.ERR_FRAME_TOO_LARGE, runPair(dev).failure().code)
        }
    }

    @Test
    fun connectionDropIsReported() {
        FakeExistingDevice(opts = FakeExistingDevice.Opts(dropAfterReveal = true)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, decide = null)
            assertEquals(PairFailKind.CONNECTION_LOST, r.failure().kind)
            assertNothingStored(store)
            assertTrue(r.tracking.closed)
        }
    }

    @Test
    fun sasTimeoutAfterNoDecision() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val t0 = System.nanoTime()
            val r = runPair(dev, store, decide = null, timeouts = PairTimeouts(sasMs = 900))
            assertEquals(ErrorCode.ERR_PAIR_TIMEOUT, r.failure().code)
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 8_000)
            assertNothingStored(store)
            assertTrue(r.tracking.closed)
        }
    }

    @Test
    fun channelBindingMismatchMakesCodeProofFail() {
        // exporter가 다르면(중간자가 TLS를 따로 맺은 경우) 코드 증거가 맞지 않는다.
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, flipExporter = true)
            assertEquals(ErrorCode.ERR_PAIR_CODE_INVALID, r.failure().code)
            assertNothingStored(store)
        }
    }

    @Test
    fun qrPinMismatchStopsBeforeAnyFrame() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store, pinFp = LbIdentityFactory.generateSoftware().fingerprintHex)
            assertEquals(ErrorCode.ERR_AUTH_FAILED, r.failure().code)
            assertTrue(r.server.received.isEmpty(), "고정이 맞지 않으면 PAIR_REQUEST도 보내면 안 됨: ${r.server.received}")
            assertNothingStored(store)
        }
    }

    @Test
    fun peerNotInPairAlpnMeansNotInMode() {
        FakeExistingDevice(alpn = listOf("lb/1")).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertEquals(ErrorCode.ERR_PAIR_NOT_IN_MODE, r.failure().code, "${r.failure()}")
            assertNothingStored(store)
        }
    }

    @Test
    fun connectionRefusedIsFriendly() {
        val dead = java.net.ServerSocket(0).use { it.localPort } // 곧바로 닫은 포트
        val store = MemoryStore()
        val c = PairClient(me, myId, "폰", store, counter)
        val o = c.run(PairTarget("127.0.0.1", dead, "Q7K29XMD4P8RZT3V", null))
        assertEquals(PairFailKind.CONNECT_FAILED, (o as PairOutcome.Failure).failure.kind)
    }

    @Test
    fun peerNameIsSanitizedBeforeStoreAndScreen() {
        val evil = "노트북\u202Eexe.txt\u200B\u0007\n" + "가".repeat(40)
        FakeExistingDevice(opts = FakeExistingDevice.Opts(acceptName = evil)).use { dev ->
            val store = MemoryStore()
            val r = runPair(dev, store)
            assertTrue(r.outcome is PairOutcome.Success)
            val saved = store.peers.values.single().device.name
            assertEquals(saved, PeerName.sanitize(evil))
            assertTrue(saved.none { it == '\u202E' || it == '\u200B' || it == '\u0007' || it == '\n' }, saved)
            assertTrue(saved.toByteArray(Charsets.UTF_8).size <= 64)
        }
    }

    @Test
    fun storeUnavailableOnReadFailsFriendlyWithoutSaving() {
        FakeExistingDevice().use { dev ->
            val inner = MemoryStore()
            val flaky = object : PairStore by inner {
                override fun find(deviceId: String): StoredPeer? = throw StoreUnavailableException("일시")
            }
            val r = runPair(dev, flaky)
            assertEquals(PairFailKind.STORE_UNAVAILABLE, r.failure().kind)
            assertTrue(r.failure().message.contains("잠시 후 다시 시도"))
            assertEquals(0, inner.saves)
        }
    }

    @Test
    fun pairingMessagesUseUnifiedTerms() {
        // 등록 화면에 나오는 모든 문구: 옛 용어('폰 연결'·'기기 추가'·'페어링'·'지문 앞 8자')가 없어야 한다.
        val texts = ArrayList<String>()
        PairFailKind.entries.forEach { texts += it.message }
        QrError.entries.forEach { texts += it.message }
        ErrorCode.entries.filter { it.code in 2001..2009 }.forEach { texts += PairTexts.forCode(it) }
        texts += PairTexts.forCode(ErrorCode.ERR_DEVICE_LIMIT, "store full")
        for (t in texts) for (old in listOf("폰 연결", "기기 추가", "페어링", "지문 앞")) assertFalse(t.contains(old), "'$old' in: $t")
        assertTrue(PairFailKind.CONNECT_FAILED.message.contains("새 코드"))
        assertTrue(PairFailKind.CONNECT_FAILED.message.contains("방화벽"))
        assertTrue(QrError.NOT_PRIVATE_ADDRESS.message.startsWith("같은 Wi-Fi가 아닌 주소예요."))
        assertTrue(PairTexts.forCode(ErrorCode.ERR_DEVICE_LIMIT).contains("8대까지"))
        assertTrue(PairTexts.forCode(ErrorCode.ERR_AUTH_FAILED).contains("노트북에서 이 폰을 지우고"))
        assertTrue(PairTexts.forCode(ErrorCode.ERR_PAIR_NOT_IN_MODE).contains("[폰 등록 시작]"))
    }

    @Test
    fun storeFailureSendsNegativeAckAndFails() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore(failOnSave = true)
            val r = runPair(dev, store)
            assertEquals(PairFailKind.STORE_FAILED, r.failure().kind)
            assertEquals(false, r.server.relayAck)
            assertTrue(store.peers.isEmpty())
        }
    }

    @Test
    fun cancelDuringSasSendsByeAndSavesNothing() {
        FakeExistingDevice().use { dev ->
            val store = MemoryStore()
            val f = dev.serveOnce()
            val client = PairClient(me, myId, "폰", store, counter, timeouts = PairTimeouts(sasMs = 20_000))
            val o = client.run(PairTarget("127.0.0.1", dev.port, dev.code, dev.identity.fingerprintHex), object : PairListener {
                override fun onSas(sas: String, peerName: String, peerFingerprintPrefix: String, secondsLeft: Int) {
                    Thread { Thread.sleep(200); client.cancel() }.start()
                }
            })
            assertTrue(o is PairOutcome.Cancelled, "$o")
            val sr = f.get(15, TimeUnit.SECONDS)
            assertTrue(sr.received.contains(MsgType.BYE) || sr.error != null, "BYE 또는 연결 종료: ${sr.received} ${sr.error}")
            assertNothingStored(store)
        }
    }

    @Test
    fun cancelWhileHandshakeStuckReturnsPromptly() {
        // TCP는 받아 주지만 TLS를 시작하지 않는 상대
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { silent ->
            val c = PairClient(me, myId, "폰", MemoryStore(), counter, timeouts = PairTimeouts(connectMs = 20_000))
            var out: PairOutcome? = null
            val t = Thread { out = c.run(PairTarget("127.0.0.1", silent.localPort, "Q7K29XMD4P8RZT3V", null)) }
            t.start()
            Thread.sleep(500)
            val t0 = System.nanoTime()
            c.cancel()
            t.join(5_000)
            assertFalse(t.isAlive, "취소 뒤 바로 끝나야 함")
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 4_000)
            assertTrue(out is PairOutcome.Cancelled, "$out")
        }
    }

    @Test
    fun sasIsSixDigitsAndMatchesBothSidesEveryTime() {
        repeat(3) {
            FakeExistingDevice().use { dev ->
                val r = runPair(dev)
                assertTrue(r.clientSas!!.matches(Regex("\\d{6}")))
                assertEquals(r.clientSas, r.server.sas)
            }
        }
    }

    @Test
    fun requestIdsOfOurFramesAreIncreasingAcrossRuns() {
        val c = RequestIdCounter(10) { }
        assertEquals(11, c.next())
        assertEquals(12, c.next())
    }
}
