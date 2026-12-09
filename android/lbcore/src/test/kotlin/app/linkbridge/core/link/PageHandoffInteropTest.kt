package app.linkbridge.core.link

import app.linkbridge.core.MsgType
import app.linkbridge.core.PairClient
import app.linkbridge.core.PairListener
import app.linkbridge.core.PairOutcome
import app.linkbridge.core.PairTarget
import app.linkbridge.core.PairTimeouts
import app.linkbridge.core.Platform
import app.linkbridge.core.relay.RelaySendResult
import app.linkbridge.core.tls.LbIdentityFactory
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import org.junit.Assume.assumeTrue

/**
 * 폰 쪽 보내기 창구(Kotlin)와 노트북 쪽 `link_cli serve`(Rust)의 PAGE_HANDOFF 상호운용 시험.
 * `LB_PAIR_CLI`·`LB_LINK_CLI`가 있고 link_cli가 **페이지 넘기기를 아는 빌드**(출력에 `HANDOFF_OPEN`이 들어 있는 바이너리)일 때만 돈다
 * (낡은 바이너리면 건너뜀). 순서는 [LinkInteropTest]와 같다: pair_cli로 등록 -> 같은 저장 폴더로 link_cli -> Kotlin이 걸어 연결 ->
 * [PageHandoffSender]로 보내고 link_cli의 `HANDOFF_OPEN`/`HANDOFF_PENDING` 줄과 폰이 받은 ACK 결과를 확인한다.
 * link_cli는 실제 브라우저를 열지 않고 줄을 찍는다. 직접 연결(lb/1)만 본다(중계 상호운용은 `relay_mock`에 이 프레임 시험이 없어 못 했다).
 */
class PageHandoffInteropTest {
    private val pairCli: String? = System.getenv("LB_PAIR_CLI")
    private val linkCli: String? = System.getenv("LB_LINK_CLI")

    private class Proc(val p: Process) : AutoCloseable {
        val all = java.util.concurrent.CopyOnWriteArrayList<String>()
        init {
            Thread { BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).forEachLine { all += it } }.apply { isDaemon = true }.start()
        }

        fun line(prefix: String, timeoutS: Long = 20): String {
            val end = System.nanoTime() + timeoutS * 1_000_000_000
            while (System.nanoTime() < end) {
                all.firstOrNull { it.startsWith(prefix) }?.let { return it }
                Thread.sleep(50)
            }
            fail("'$prefix' 줄이 없음. 출력: $all")
        }

        override fun close() { p.destroyForcibly() }
    }

    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

    /** link_cli 바이너리가 페이지 넘기기를 아는 빌드인가(출력 문구가 바이너리에 들어 있다). */
    private fun knowsHandoff(path: String): Boolean {
        val marker = "HANDOFF_OPEN".toByteArray()
        File(path).inputStream().buffered(1 shl 16).use { ins ->
            var matched = 0
            while (true) {
                val b = ins.read()
                if (b < 0) return false
                matched = if (b.toByte() == marker[matched]) matched + 1 else if (b.toByte() == marker[0]) 1 else 0
                if (matched == marker.size) return true
            }
        }
    }

    private fun run(extraArgs: List<String>, body: (lc: Proc, sender: PageHandoffSender, peerId: String) -> Unit) {
        assumeTrue(pairCli != null && linkCli != null && knowsHandoff(linkCli))
        val dir = createTempDirectory("handoffcli").toFile()
        val ts = TestStore()
        val identity = LbIdentityFactory.generateSoftware()
        Proc(ProcessBuilder(pairCli, "serve", "--store-dir", dir.path, "--timeout-secs", "60").redirectErrorStream(true).start()).use { pc ->
            val code = pc.line("CODE ").removePrefix("CODE ").trim()
            val addr = pc.line("ADDR ").removePrefix("ADDR ").trim()
            val fp = pc.line("FP ").removePrefix("FP ").trim()
            val cl = PairClient(identity, ts.deviceId, "interop 폰", ts.store, ts.counter(), timeouts = PairTimeouts(sasMs = 30_000, idleMs = 15_000))
            val outcome = cl.run(
                PairTarget(addr.substringBeforeLast(':'), addr.substringAfterLast(':').toInt(), code, fp),
                object : PairListener {
                    override fun onSas(sas: String, peerName: String, peerFingerprintPrefix: String, secondsLeft: Int) { cl.decide(true) }
                },
            )
            outcome as? PairOutcome.Success ?: fail("등록 실패: $outcome / pair_cli: ${pc.all}")
            pc.line("PAIRED ")
        }
        val peer = ts.store.list().single()
        val port = freePort()
        val args = listOf(linkCli!!, "serve", "--store-dir", dir.path, "--host", "127.0.0.1", "--port", port.toString(), "--timeout-secs", "90") + extraArgs
        Proc(ProcessBuilder(args).redirectErrorStream(true).start()).use { lc ->
            val mgr = LinkManager(
                deviceId = ts.deviceId, store = ts.store, state = ts.store, requestIds = ts.counter(),
                localInfo = { LinkManager.deviceInfo(ts.deviceId, "interop 폰", Platform.ANDROID, "JVM", "0.0.0-test", features = listOf("page_handoff")) },
                connector = TlsLinkConnector(identity), pingPolicy = { PingPolicy(500, 8_000) }, dialRule = DialRule { _, _, _ -> true },
            )
            val sender = PageHandoffSender(
                direct = object : DirectPort {
                    override fun isConnected(deviceId: String) = mgr.isDirectConnected(deviceId)
                    override fun send(deviceId: String, type: MsgType, body: ByteArray) = mgr.sendFrame(deviceId, type, body)
                },
                relay = object : RelayPort {
                    override fun isConnected(deviceId: String) = false
                    override fun send(deviceId: String, type: MsgType, body: ByteArray) = RelaySendResult.NOT_CONNECTED
                },
                peerFeatures = { mgr.peerInfo(it)?.features },
                timing = PageHandoffSender.Timing(ackWaitMs = 20_000),
            )
            mgr.frameHandler = LinkFrameHandler { id, t, h, b -> sender.onFrame(id, t, h, b) }
            mgr.start()
            try {
                mgr.onEndpoint(peer.deviceId.take(8), null, "127.0.0.1", port)
                waitUntil(20_000, "연결됨") { mgr.isDirectConnected(peer.deviceId) }
                lc.line("CONNECTED ")
                body(lc, sender, peer.deviceId)
            } finally {
                mgr.stop("user_quit")
            }
        }
    }

    @Test
    fun trustedSiteIsOpenedAtOnceAndAckedShown() {
        run(listOf("--handoff-trust", "trusted.example")) { lc, sender, peerId ->
            val r = sender.sendPageHandoff(peerId, "https://www.trusted.example/page?x=1", "제목")
            assertEquals(HandoffOutcome.OPENED, r.outcome, "link_cli 출력: ${lc.all}")
            assertEquals(HandoffRoute.DIRECT, r.route)
            assertEquals("HANDOFF_OPEN https://www.trusted.example/page?x=1", lc.line("HANDOFF_OPEN "))
            lc.line("HANDOFF_ACK ${r.handoffId} true")
        }
    }

    @Test
    fun unknownSiteAsksTheUserThenOpensWhenDecided() {
        run(listOf("--handoff-decide", "open_once")) { lc, sender, peerId ->
            val update = java.util.concurrent.CompletableFuture<HandoffResult>()
            val r = sender.sendPageHandoff(peerId, "https://new-site.example/a", onUpdate = { update.complete(it) })
            // 새 노트북: 곧바로 {shown:false,state:"asked"} -> 확인 대기, 사용자가 고르면 두 번째 ACK {shown:true,state:"opened"}로 갱신.
            // 옛 노트북: 확인 창을 띄운 뒤 shown=true 한 번으로 "열었어요".
            val final = when (r.outcome) {
                HandoffOutcome.CONFIRM_PENDING -> update.get(40, java.util.concurrent.TimeUnit.SECONDS)
                else -> r
            }
            assertEquals(HandoffOutcome.OPENED, final.outcome, "link_cli 출력: ${lc.all}")
            assertEquals(r.handoffId, final.handoffId)
            lc.line("HANDOFF_PENDING ")
            assertEquals("HANDOFF_OPEN https://new-site.example/a", lc.line("HANDOFF_OPEN "))
            lc.line("HANDOFF_ACK ${r.handoffId} true") // 새 출력은 뒤에 state가 붙는다: `HANDOFF_ACK <id> true opened`
        }
    }
}
