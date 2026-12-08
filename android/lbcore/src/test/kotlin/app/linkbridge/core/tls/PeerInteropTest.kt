package app.linkbridge.core.tls

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 노트북 앱(Rust rustls)과 폰 앱(Kotlin Conscrypt)의 상호운용 시험.
 * 환경변수 LB_PEER_CLI에 `desktop/target/debug/examples/peer_cli` 경로가 있을 때만 돈다(없으면 건너뜀).
 * JVM의 Conscrypt 기준이며, 안드로이드 번들 Conscrypt·실제 와이파이는 실기기 미검증.
 */
class PeerInteropTest {
    private val cli: String? = System.getenv("LB_PEER_CLI")
    private val id = LbIdentityFactory.generateSoftware()

    private fun tag(s: String) = Regex("앞4바이트=([0-9a-f]{8})").find(s)?.groupValues?.get(1)

    @Test
    fun kotlinClientConnectsToRustServer() {
        assumeTrue(cli != null)
        val p = ProcessBuilder(cli, "serve").redirectErrorStream(true).start()
        try {
            val out = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
            val port = out.readLine().removePrefix("PORT ").trim().toInt()
            val r = LbTls.connect("127.0.0.1", port, id, null)
            assertTrue(r.ok, "Kotlin→Rust 접속 실패: ${r.summary}")
            val log = out.readLine()
            assertTrue(log.contains("성공"), "Rust 서버 로그: $log")
            assertEquals(r.exporterTag, tag(log), "exporter 해시 불일치: ${r.summary} / $log")
        } finally { p.destroy() }
    }

    @Test
    fun rustClientConnectsToKotlinServer() {
        assumeTrue(cli != null)
        val pool = Executors.newSingleThreadExecutor()
        LbTls.Server(id, null, bindAddress = "127.0.0.1").use { srv ->
            val s = pool.submit(Callable { srv.acceptOnce() })
            val p = ProcessBuilder(cli, "connect", "127.0.0.1", srv.port.toString()).redirectErrorStream(true).start()
            val line = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).readLine()
            val sr = s.get(15, TimeUnit.SECONDS)
            assertTrue(line.startsWith("RESULT"), "Rust→Kotlin 접속 실패: $line / ${sr.summary}")
            assertTrue(sr.ok, "Kotlin 서버 쪽 실패: ${sr.summary}")
            assertEquals(sr.exporterTag, tag(line), "exporter 해시 불일치: ${sr.summary} / $line")
        }
    }
}
