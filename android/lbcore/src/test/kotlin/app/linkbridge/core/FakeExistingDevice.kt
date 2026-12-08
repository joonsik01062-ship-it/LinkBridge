package app.linkbridge.core

import app.linkbridge.core.tls.LbIdentityFactory
import app.linkbridge.core.tls.LbTls
import app.linkbridge.core.tls.LbTlsIdentity
import app.linkbridge.core.tls.TlsSession
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * 시험용 "기존 기기"(노트북 역할). 규격 4.1~4.4·4.8의 서버 쪽을 Rust와 같은 계산으로 구현하고,
 * [Opts]로 일부러 어긋난 동작을 만든다. 실제 TLS(Conscrypt) 위에서 돈다.
 */
class FakeExistingDevice(
    val identity: LbTlsIdentity = LbIdentityFactory.generateSoftware(),
    val code: String = Pairing.encodeCode(ByteArray(10).also { SecureRandom().nextBytes(it) }),
    val opts: Opts = Opts(),
    val alpn: List<String> = listOf(LbTls.ALPN_PAIR),
) : AutoCloseable {
    class Opts(
        /** nonce_b 공개 때 커밋과 다른 값을 보낸다. */
        val badCommit: Boolean = false,
        /** PAIR_ACCEPT.public_key를 TLS 키와 다른 키로. */
        val acceptWrongKey: Boolean = false,
        val acceptKeyAlg: String = "p256",
        /** 내 PAIR_CONFIRM 서명을 깨뜨린다. */
        val corruptSignature: Boolean = false,
        /** 내 PAIR_CONFIRM을 `sas_ok:false`로. */
        val confirmSasNo: Boolean = false,
        val relayKeyEpoch: Long = 1,
        val relayKeyBytes: Int = 32,
        val skipRelayKey: Boolean = false,
        /** PAIR_ACCEPT.name(화면 표시 정리 시험용). */
        val acceptName: String = "테스트 노트북",
        /** nonce_b 직후(PAIR_CONFIRM 검증 전)에 RELAY_KEY를 보낸다. */
        val relayKeyEarly: Boolean = false,
        /** PAIR_REQUEST를 받으면 이 오류를 보내고 닫는다. */
        val errorOnRequest: ErrorCode? = null,
        val rejectOnRequest: Boolean = false,
        /** nonce_b 대신 이 유형의 프레임을 보낸다. */
        val unexpectedType: MsgType? = null,
        /** 인증 전 한도(16 KiB)를 넘는 길이를 헤더에 적는다. */
        val oversize: Boolean = false,
        /** nonce_b를 보낸 직후 연결을 끊는다. */
        val dropAfterReveal: Boolean = false,
        /** 새 기기가 PAIR_CONFIRM을 보내기 전에 내 것을 먼저 보낸다(기본은 새 기기 뒤에). */
        val confirmFirst: Boolean = true,
        val pairedCount: Int = 0,
    )

    val deviceIdBytes: ByteArray = ByteArray(16).also { SecureRandom().nextBytes(it); it[6] = ((it[6].toInt() and 0x0f) or 0x40).toByte(); it[8] = ((it[8].toInt() and 0x3f) or 0x80).toByte() }
    val deviceId: String get() = uuidToString(deviceIdBytes)
    private val ss = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = ss.localPort
    private val pool: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "fake-existing").apply { isDaemon = true } }
    private var rid = 0L
    private val nonceB = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val relayKey: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }

    class Result(
        /** 서버가 계산한 SAS(성공적으로 nonce_b를 공개한 경우). */
        val sas: String?,
        /** 코드 증거가 틀려 2003을 보냈는지. */
        val codeRejected: Boolean,
        val newConfirmVerified: Boolean,
        /** 새 기기가 보낸 RELAY_KEY 응답의 ok 값(없으면 null). */
        val relayAck: Boolean?,
        /** 새 기기에게서 마지막으로 받은 유형(디버그). */
        val received: List<MsgType>,
        val error: String?,
        val sawConnection: Boolean,
        val tlsExporterTag: String?,
    )

    /** 연결 한 번을 처리한다. */
    fun serveOnce(): Future<Result> = pool.submit(Callable { serve() })

    private fun nextRid() = ++rid

    private fun send(s: TlsSession, type: MsgType, body: ByteArray, lenOverride: Long? = null) {
        val h = Header(0, type.value, deviceIdBytes, nextRid(), lenOverride ?: body.size.toLong())
        s.socket.outputStream.write(h.encode() + body)
        s.socket.outputStream.flush()
    }

    private fun read(s: TlsSession, state: ConnState): Pair<MsgType, ByteArray> {
        val ins: InputStream = s.socket.inputStream
        val hdr = ins.readNBytes(Frame.HEADER_LEN)
        if (hdr.size < Frame.HEADER_LEN) error("EOF")
        val h = Header.decode(hdr)
        val t = h.validate(state)
        val body = ins.readNBytes(h.length.toInt())
        if (body.size != h.length.toInt()) error("EOF body")
        return t to body
    }

    private fun serve(): Result {
        val got = ArrayList<MsgType>()
        var sas: String? = null
        var codeRejected = false
        var verified = false
        var ack: Boolean? = null
        var err: String? = null
        var seen = false
        var tag: String? = null
        try {
            ss.soTimeout = 15_000
            val raw = ss.accept()
            seen = true
            val r = LbTls.acceptSession(raw, identity, null, alpn)
            val s = r.session ?: return Result(null, false, false, null, got, "tls: ${r.failure?.summary}", true, null)
            tag = app.linkbridge.core.tls.LbConscrypt.hashTag(s.exporter)
            s.use {
                s.socket.soTimeout = 15_000
                // PAIR_REQUEST
                val (t0, b0) = read(s, ConnState.PAIRING_PRE_AUTH); got += t0
                check(t0 == MsgType.PAIR_REQUEST)
                val req = Json.parseObject(b0)
                val newSpki = Base64.getDecoder().decode((req["public_key"] as Json.Str).v)
                val newId = uuidOrNull((req["device_id"] as Json.Str).v)!!
                check(newSpki.contentEquals(s.peerSpki)) { "공개키가 TLS 키와 다름" }
                check((req["key_alg"] as Json.Str).v == "p256")
                if (opts.errorOnRequest != null) {
                    send(s, MsgType.ERROR, errorBody(opts.errorOnRequest, 0, "x")); return Result(null, false, false, null, got, null, true, tag)
                }
                if (opts.rejectOnRequest) {
                    send(s, MsgType.PAIR_REJECT, reasonBody("no")); return Result(null, false, false, null, got, null, true, tag)
                }
                if (opts.oversize) {
                    send(s, MsgType.PAIR_ACCEPT, ByteArray(0), lenOverride = 20_000); Thread.sleep(300)
                    return Result(null, false, false, null, got, null, true, tag)
                }
                // PAIR_ACCEPT(커밋)
                val mySpki = identity.spkiDer
                val commit = Pairing.commitNonceB(nonceB, mySpki)
                val shownKey = if (opts.acceptWrongKey) LbIdentityFactory.generateSoftware().spkiDer else mySpki
                val accept = Json.Obj(
                    linkedMapOf(
                        "device_id" to Json.Str(deviceId),
                        "name" to Json.Str(opts.acceptName),
                        "platform" to Json.Str("macos"),
                        "public_key" to Json.Str(Base64.getEncoder().encodeToString(shownKey)),
                        "key_alg" to Json.Str(opts.acceptKeyAlg),
                        "commit_b" to Json.Str(Base64.getEncoder().encodeToString(commit)),
                    ),
                ).toBytes()
                send(s, MsgType.PAIR_ACCEPT, accept)
                // PAIR_REVEAL(nonce_a, proof)
                val (t1, b1) = read(s, ConnState.PAIRING_PRE_AUTH); got += t1
                check(t1 == MsgType.PAIR_REVEAL)
                val ro = Json.parseObject(b1)
                val nonceA = Base64.getDecoder().decode((ro["nonce_a"] as Json.Str).v)
                val proof = Base64.getDecoder().decode((ro["pair_code_proof"] as Json.Str).v)
                val ok = Pairing.verifyPairCodeProof(
                    code,
                    Pairing.ProofInput(newId, commit, nonceA, newSpki, Pairing.fingerprint(mySpki), s.exporter),
                    proof,
                )
                if (!ok) {
                    codeRejected = true
                    send(s, MsgType.ERROR, errorBody(ErrorCode.ERR_PAIR_CODE_INVALID, 0, "code"))
                    return Result(null, true, false, null, got, null, true, tag)
                }
                if (opts.unexpectedType != null) {
                    send(s, opts.unexpectedType, "{}".toByteArray()); Thread.sleep(300)
                    return Result(null, false, false, null, got, null, true, tag)
                }
                val sentNonceB = if (opts.badCommit) ByteArray(16).also { SecureRandom().nextBytes(it) } else nonceB
                send(s, MsgType.PAIR_REVEAL, Json.Obj(linkedMapOf("nonce_b" to Json.Str(Base64.getEncoder().encodeToString(sentNonceB)))).toBytes())
                if (opts.dropAfterReveal) return Result(null, false, false, null, got, null, true, tag)
                val binding = Pairing.SessionBinding(newSpki, mySpki, nonceA, nonceB, newId, deviceIdBytes, s.exporter)
                sas = Pairing.computeSas(binding).digits
                if (opts.relayKeyEarly) {
                    send(s, MsgType.RELAY_KEY, relayKeyBody())
                    Thread.sleep(300)
                    return Result(sas, false, false, null, got, null, true, tag)
                }
                fun sendMyConfirm() {
                    if (opts.confirmSasNo) {
                        send(s, MsgType.PAIR_CONFIRM, PairConfirmMsg.rejected().toBytes()); return
                    }
                    val sigDer = java.security.Signature.getInstance("SHA256withECDSA").run {
                        initSign(identity.privateKey); update(Pairing.confirmSignTarget(Pairing.Role.EXISTING, binding)); sign()
                    }
                    val rs = EcdsaSig.derToRs(sigDer)
                    if (opts.corruptSignature) rs[10] = (rs[10].toInt() xor 0x01).toByte()
                    send(s, MsgType.PAIR_CONFIRM, PairConfirmMsg.accepted(rs).toBytes())
                }
                if (opts.confirmFirst) sendMyConfirm()
                val (t2, b2) = read(s, ConnState.PAIRING_PRE_AUTH); got += t2
                if (t2 == MsgType.PAIR_CONFIRM) {
                    val c = PairConfirmMsg.parse(b2)
                    if (c.sasOk) {
                        verified = runCatching { verifyPeerConfirm(JcaSigVerifier, Pairing.Role.NEW, binding, c) }.isSuccess
                    }
                } else if (t2 == MsgType.ERROR || t2 == MsgType.BYE) {
                    return Result(sas, false, false, null, got, "peer ended $t2", true, tag)
                }
                if (!opts.confirmFirst) sendMyConfirm()
                if (!verified || opts.confirmSasNo || opts.corruptSignature || opts.skipRelayKey) {
                    runCatching { s.socket.soTimeout = 1500; read(s, ConnState.PAIRING_PRE_AUTH).also { got += it.first } }
                    return Result(sas, false, verified, null, got, null, true, tag)
                }
                send(s, MsgType.RELAY_KEY, relayKeyBody())
                val (t3, b3) = read(s, ConnState.PAIRING_CONFIRMED); got += t3
                if (t3 == MsgType.RELAY_KEY) ack = (Json.parseObject(b3)["ok"] as? Json.Bool)?.v
            }
        } catch (e: Exception) {
            err = e.javaClass.simpleName + ": " + e.message
        }
        return Result(sas, codeRejected, verified, ack, got, err, seen, tag)
    }

    private fun relayKeyBody(): ByteArray {
        val key = if (opts.relayKeyBytes == 32) relayKey else ByteArray(opts.relayKeyBytes) { 7 }
        return Json.Obj(
            linkedMapOf(
                "key_epoch" to Json.num(opts.relayKeyEpoch),
                "relay_key" to Json.Str(Base64.getEncoder().encodeToString(key)),
            ),
        ).toBytes()
    }

    override fun close() {
        runCatching { ss.close() }
        pool.shutdownNow()
    }
}

/** 메모리 안 저장소(시험용). */
class MemoryStore(val failOnSave: Boolean = false) : PairStore {
    val peers = LinkedHashMap<String, StoredPeer>()
    var saves = 0
    override fun list() = peers.values.map { it.device }
    override fun find(deviceId: String) = peers[deviceId]
    override fun save(peer: StoredPeer) {
        if (failOnSave) throw StoreException("disk full")
        saves++
        peers[peer.device.deviceId] = peer
    }
    override fun remove(deviceId: String) = peers.remove(deviceId) != null
}
