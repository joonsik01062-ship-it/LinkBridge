package app.linkbridge.core

import app.linkbridge.core.tls.LbIdentityFactory
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Assume.assumeTrue

/**
 * 폰 쪽 [PairClient](Kotlin)와 노트북 쪽 기존 기기(Rust, `pair_cli serve`)의 상호운용 시험.
 * 환경변수 `LB_PAIR_CLI`에 pair_cli 실행 파일 경로가 있을 때만 돈다(없으면 건너뜀).
 * pair_cli 출력 계약: `CODE <16자>`, `ADDR <ip:port>`, `FP <hex64>`, `SAS <6자리>`, 성공 시 `PAIRED <device_id>`, 실패 시 `FAILED <사유>`.
 * JVM의 Conscrypt 기준이며, 안드로이드 번들 Conscrypt·Keystore 서명·실제 Wi-Fi는 실기기 미검증.
 */
class PairInteropTest {
    private val cli: String? = System.getenv("LB_PAIR_CLI")

    private class Cli(cli: String, dir: java.io.File) : AutoCloseable {
        val p: Process = ProcessBuilder(cli, "serve", "--store-dir", dir.path, "--timeout-secs", "60").redirectErrorStream(true).start()
        val lines = LinkedBlockingQueue<String>()
        val all = java.util.concurrent.CopyOnWriteArrayList<String>()
        init {
            Thread {
                BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).forEachLine { all += it; lines += it }
            }.apply { isDaemon = true }.start()
        }

        fun value(key: String, timeoutS: Long = 20): String {
            val end = System.nanoTime() + timeoutS * 1_000_000_000
            while (System.nanoTime() < end) {
                all.firstOrNull { it.startsWith("$key ") }?.let { return it.removePrefix("$key ").trim() }
                Thread.sleep(50)
            }
            fail("pair_cli가 '$key' 줄을 내지 않음. 출력: $all")
        }

        fun has(key: String) = all.any { it.startsWith("$key ") }
        override fun close() { p.destroyForcibly() }
    }

    private fun client(store: PairStore, id: app.linkbridge.core.tls.LbTlsIdentity, deviceId: String) =
        PairClient(id, deviceId, "interop 폰", store, RequestIdCounter(0) { }, timeouts = PairTimeouts(sasMs = 30_000, idleMs = 15_000))

    private fun runTest(pin: Boolean, code: String? = null): Triple<PairOutcome, String?, Pair<Cli, MemoryStore>> {
        val dir = createTempDirectory("paircli").toFile()
        val c = Cli(cli!!, dir)
        val realCode = c.value("CODE")
        val addr = c.value("ADDR")
        val fp = c.value("FP")
        val (host, port) = addr.substringBeforeLast(':') to addr.substringAfterLast(':').toInt()
        val id = LbIdentityFactory.generateSoftware()
        val myId = java.util.UUID.randomUUID().toString()
        val store = MemoryStore()
        val cl = client(store, id, myId)
        var sas: String? = null
        val outcome = cl.run(PairTarget(host, port, code ?: realCode, if (pin) fp else null), object : PairListener {
            override fun onSas(sas: String, peerName: String, peerFingerprintPrefix: String, secondsLeft: Int) {
                // 화면의 SAS를 기록하고 "같아요" 처리
                lastSas = sas
                cl.decide(true)
            }
        })
        sas = lastSas
        lastSas = null
        mine = myId
        return Triple(outcome, sas, c to store)
    }

    @Volatile private var lastSas: String? = null
    @Volatile private var mine: String = ""

    @Test
    fun qrPathPairsWithRustAndSasMatches() {
        assumeTrue(cli != null)
        val (outcome, sas, pair) = runTest(pin = true)
        val (c, store) = pair
        c.use {
            val ok = outcome as? PairOutcome.Success ?: fail("성공이어야 함: ${(outcome as? PairOutcome.Failure)?.failure} / pair_cli: ${c.all}")
            assertNotNull(sas)
            assertEquals(sas, c.value("SAS"), "SAS가 양쪽에서 같아야 함")
            assertEquals(mine, c.value("PAIRED"), "pair_cli가 새 기기를 등록해야 함")
            val saved = store.peers.values.single()
            assertEquals(32, saved.relayKey.size)
            assertTrue(saved.device.keyEpoch >= 1)
            assertTrue(ok.ackSent)
            assertTrue(!c.has("FAILED"), c.all.toString())
        }
    }

    @Test
    fun manualPathNoPinPairsWithRust() {
        assumeTrue(cli != null)
        val (outcome, sas, pair) = runTest(pin = false)
        val (c, store) = pair
        c.use {
            outcome as? PairOutcome.Success ?: fail("성공이어야 함: ${(outcome as? PairOutcome.Failure)?.failure} / pair_cli: ${c.all}")
            assertEquals(sas, c.value("SAS"))
            assertEquals(mine, c.value("PAIRED"))
            assertEquals(1, store.peers.size)
        }
    }

    @Test
    fun wrongCodeIsRejectedByRust() {
        assumeTrue(cli != null)
        val (outcome, sas, pair) = runTest(pin = true, code = "0000000000000000")
        val (c, store) = pair
        c.use {
            val f = (outcome as? PairOutcome.Failure)?.failure ?: fail("실패여야 함: $outcome")
            assertEquals(ErrorCode.ERR_PAIR_CODE_INVALID, f.code, "$f / ${c.all}")
            assertEquals(null, sas, "코드가 틀리면 SAS가 나오면 안 됨")
            assertEquals(0, store.peers.size)
            assertTrue(!c.has("PAIRED"))
        }
    }
}
