package app.linkbridge.core.link

import app.linkbridge.core.PairClient
import app.linkbridge.core.PairListener
import app.linkbridge.core.PairOutcome
import app.linkbridge.core.PairTarget
import app.linkbridge.core.PairTimeouts
import app.linkbridge.core.Platform
import app.linkbridge.core.tls.LbIdentityFactory
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Assume.assumeTrue

/**
 * 폰 쪽 [LinkManager]/[LinkSession](Kotlin)과 노트북 쪽 `link_cli serve`(Rust)의 상호운용 시험.
 * 환경변수 `LB_PAIR_CLI`와 `LB_LINK_CLI`가 둘 다 있을 때만 돈다(없으면 건너뜀).
 *
 * 순서: pair_cli로 기기를 등록한다(PairInteropTest와 같은 방식) → 같은 저장 폴더로 link_cli를 띄운다 →
 * Kotlin이 걸어서 연결 → DEVICE_INFO 교환과 PING/PONG을 확인 → BYE로 끝내고 link_cli가 `CLOSED`를 내고 종료 코드 0인지 확인.
 *
 * link_cli 출력 계약: `LISTEN <ip:포트>`, `FP`, `ID`, `CONNECTED <device_id>`, `INFO ...`, `PONG_OK`, `UNPAIRED <device_id>`, `UNPAIR_ACKED <device_id>`,
 * 상대 BYE를 받으면 `CLOSED <reason>` 후 종료 코드 0. (link_cli는 스스로 UNPAIR를 보내는 명령이 없다: 노트북이 보낸 UNPAIR를 폰이 받는 방향은
 * 이 도구로는 시험할 수 없고, 같은 흐름은 Kotlin끼리 TlsLinkTest가 본다.)
 * 실행: `link_cli serve --store-dir DIR [--host IP] [--port N] [--timeout-secs N]` (포트는 `ADDR <ip:port>` 줄로도 알려 주면 그걸 쓰고,
 * 없으면 `--port`로 우리가 고른 포트를 쓴다).
 * JVM의 Conscrypt 기준이며 안드로이드 번들 Conscrypt·실제 Wi-Fi는 실기기 미검증.
 */
class LinkInteropTest {
    private val pairCli: String? = System.getenv("LB_PAIR_CLI")
    private val linkCli: String? = System.getenv("LB_LINK_CLI")

    private class Proc(val p: Process) : AutoCloseable {
        val all = java.util.concurrent.CopyOnWriteArrayList<String>()
        init {
            Thread { BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).forEachLine { all += it } }
                .apply { isDaemon = true }.start()
        }

        fun line(prefix: String, timeoutS: Long = 20): String {
            val end = System.nanoTime() + timeoutS * 1_000_000_000
            while (System.nanoTime() < end) {
                all.firstOrNull { it.startsWith(prefix) }?.let { return it }
                Thread.sleep(50)
            }
            fail("'$prefix' 줄이 없음. 출력: $all")
        }

        fun has(prefix: String) = all.any { it.startsWith(prefix) }
        override fun close() { p.destroyForcibly() }
    }

    private fun freePort(): Int = java.net.ServerSocket(0).use { it.localPort }

    private class Reg(val dir: java.io.File, val ts: TestStore, val identity: app.linkbridge.core.tls.LbTlsIdentity)

    /** pair_cli(노트북 역할)로 기기를 등록한다. */
    private fun register(): Reg {
        val dir = createTempDirectory("linkcli").toFile()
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
        return Reg(dir, ts, identity)
    }

    @Test
    fun kotlinUnpairIsAckedByRustLinkCli() {
        assumeTrue(pairCli != null && linkCli != null)
        val r = register()
        val peer = r.ts.store.list().single()
        val port = freePort()
        Proc(
            ProcessBuilder(linkCli, "serve", "--store-dir", r.dir.path, "--host", "127.0.0.1", "--port", port.toString(), "--timeout-secs", "60")
                .redirectErrorStream(true).start(),
        ).use { lc ->
            val mgr = LinkManager(
                deviceId = r.ts.deviceId, store = r.ts.store, state = r.ts.store, requestIds = r.ts.counter(),
                localInfo = { LinkManager.deviceInfo(r.ts.deviceId, "interop 폰", Platform.ANDROID, "JVM", "0.0.0-test") },
                connector = TlsLinkConnector(r.identity), pingPolicy = { PingPolicy(500, 8_000) },
                dialRule = DialRule { _, _, _ -> true },
            )
            mgr.start()
            try {
                mgr.onEndpoint(peer.deviceId.take(8), null, "127.0.0.1", port)
                waitUntil(15_000, "연결됨") { mgr.snapshot().connectedCount == 1 }
                lc.line("CONNECTED ")
                // 폰이 노트북을 해제한다: UNPAIR -> 노트북이 처리하고 ACK -> 폰은 보류 없이 끝
                assertEquals(UnpairOutcome.DELIVERED, mgr.unpair(peer.deviceId), "link_cli가 ACK해야 함: ${lc.all}")
                assertEquals(r.ts.deviceId.lowercase(), lc.line("UNPAIRED ", 15).removePrefix("UNPAIRED ").trim().lowercase())
                assertTrue(r.ts.store.pendingUnpairs().isEmpty(), "ACK를 받았으니 보류가 없다")
                assertTrue(r.ts.store.list().isEmpty())
                lc.line("CLOSED", 15)
            } finally {
                mgr.stop("user_quit")
            }
        }
    }

    @Test
    fun kotlinDialsRustLinkCliAndExchangesInfoAndPing() {
        assumeTrue(pairCli != null && linkCli != null)
        val dir = createTempDirectory("linkcli").toFile()

        // 1) 등록: pair_cli가 노트북 역할, Kotlin이 폰 역할
        val ts = TestStore()
        val identity = LbIdentityFactory.generateSoftware()
        val myId = ts.deviceId
        Proc(ProcessBuilder(pairCli, "serve", "--store-dir", dir.path, "--timeout-secs", "60").redirectErrorStream(true).start()).use { pc ->
            val code = pc.line("CODE ").removePrefix("CODE ").trim()
            val addr = pc.line("ADDR ").removePrefix("ADDR ").trim()
            val fp = pc.line("FP ").removePrefix("FP ").trim()
            val cl = PairClient(identity, myId, "interop 폰", ts.store, ts.counter(), timeouts = PairTimeouts(sasMs = 30_000, idleMs = 15_000))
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

        // 2) link_cli를 같은 저장 폴더로 띄운다
        val port = freePort()
        val lc = Proc(
            ProcessBuilder(linkCli, "serve", "--store-dir", dir.path, "--host", "127.0.0.1", "--port", port.toString(), "--timeout-secs", "60")
                .redirectErrorStream(true).start(),
        )
        lc.use {
            // 3) Kotlin이 건다(규칙과 상관없이 바로 걸도록 대기 시간을 없앤다)
            val snaps = java.util.concurrent.CopyOnWriteArrayList<LinkSnapshot>()
            val mgr = LinkManager(
                deviceId = myId, store = ts.store, state = ts.store, requestIds = ts.counter(),
                localInfo = { LinkManager.deviceInfo(myId, "interop 폰", Platform.ANDROID, "JVM", "0.0.0-test") },
                connector = TlsLinkConnector(identity),
                listener = object : LinkListener { override fun onSnapshot(snapshot: LinkSnapshot) { snaps += snapshot } },
                pingPolicy = { PingPolicy(500, 8_000) },
                dialRule = DialRule { _, _, _ -> true },
            )
            mgr.start()
            try {
                mgr.onEndpoint(peer.deviceId.take(8), null, "127.0.0.1", port)
                waitUntil(15_000, "연결됨") { mgr.snapshot().connectedCount == 1 }
                val view = mgr.snapshot().peers.single()
                assertEquals(LinkState.CONNECTED, view.state)
                assertTrue(!view.peerAppVersion.isNullOrBlank(), "상대 DEVICE_INFO의 app_version을 받아야 함")

                // link_cli 쪽: 연결을 알리고 DEVICE_INFO를 받았다
                assertEquals(myId.lowercase(), lc.line("CONNECTED ").removePrefix("CONNECTED ").trim().lowercase())
                lc.line("INFO ")
                // PING/PONG(우리가 0.5초마다 PING을 보낸다)
                lc.line("PONG_OK", 20)

                // 4) 정상 종료: BYE → 상대가 CLOSED를 내고 종료 코드 0
                mgr.stop("user_quit")
                lc.line("CLOSED", 15)
                assertTrue(lc.p.waitFor(15, TimeUnit.SECONDS), "link_cli가 종료해야 함: ${lc.all}")
                assertEquals(0, lc.p.exitValue(), "종료 코드 0이어야 함: ${lc.all}")
            } finally {
                mgr.stop("user_quit")
            }
        }
    }
}
