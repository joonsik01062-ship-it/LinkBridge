package app.linkbridge.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.core.Pairing
import app.linkbridge.core.tls.LbTls
import app.linkbridge.exp.KeystoreExperiment
import app.linkbridge.exp.NsdExperiment
import app.linkbridge.exp.PeerRow
import app.linkbridge.exp.TlsExperiment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 실험 화면(설정 안). 실기기 미검증: 모든 항목이 실제 갤럭시에서 처음 실행된다.
 * 결과 로그에는 개인키·서명 값·코드를 출력하지 않는다(지문 앞 8자, 길이, 성공/실패 원인만).
 */
@Composable
fun ExperimentScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val lines = remember { mutableStateListOf<String>() }
    val peers = remember { mutableStateListOf<PeerRow>() }
    fun log(s: String) { lines.add(0, s); while (lines.size > 200) lines.removeAt(lines.lastIndex) }

    val tls = remember { TlsExperiment { s -> log(s) } }
    val nsd = remember { NsdExperiment(ctx, { s -> log(s) }) { list -> peers.clear(); peers.addAll(list) } }
    var nsdOn by remember { mutableStateOf(false) }
    var hostIn by remember { mutableStateOf("") }
    var portIn by remember { mutableStateOf("") }
    var pinIn by remember { mutableStateOf("") }
    var allowPin by remember { mutableStateOf("") }
    var serverPort by remember { mutableStateOf<Int?>(null) }
    val request = rememberPermissionRequester()

    DisposableEffect(Unit) { onDispose { nsd.stop(); tls.stopServer() } }

    // 모바일 데이터가 켜져 있어도 같은 와이파이의 기기로 가는 통신이 모바일 쪽으로 가지 않도록, 이 화면에 있는 동안만 와이파이에 묶는다.
    DisposableEffect(Unit) {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
        if (wifi == null) log("와이파이 네트워크를 찾지 못함(와이파이에 연결돼 있는지 확인)")
        else log(if (cm.bindProcessToNetwork(wifi)) "이 화면의 통신을 와이파이로 고정함" else "와이파이 고정 실패(기본 네트워크 그대로 사용)")
        onDispose { cm.bindProcessToNetwork(null) }
    }

    /** 백그라운드 스레드에서 실행하고 예외는 종류만 기록한다(메시지에 비밀이 섞일 수 있어 원문 생략). */
    fun work(title: String, body: () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching(body).onFailure {
                    // 키가 없는 경우처럼 안내용으로 만든 문구는 보이게 한다(비밀 값은 담지 않는 것만 error()로 던진다).
                    val hint = if (it is IllegalStateException && it.message?.startsWith("키가 없어요") == true) " - ${it.message}" else ""
                    log("$title 실패: ${it.javaClass.simpleName}$hint")
                }
            }
        }
    }

    Column(
        // 아래 탭 막대에 결과 로그가 가려지지 않도록 아래쪽 여백을 넉넉히 둔다.
        Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 140.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row { TextButton(onClick = onBack) { Text(stringResource(R.string.exp_back)) } }
        Text(stringResource(R.string.exp_title), style = MaterialTheme.typography.headlineSmall)
        Text("빌드 ${app.linkbridge.BuildConfig.BUILD_ID}", style = MaterialTheme.typography.labelLarge)
        Text(stringResource(R.string.exp_banner), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)

        // (a)
        Section(R.string.exp_a_title) {
            Button(onClick = {
                work("키 생성") {
                    val r = KeystoreExperiment.create()
                    r.strongBoxNote?.let { n -> log(n) }
                    log("키 생성됨. 보관 수준: ${r.level}${if (r.strongBoxTried) " (StrongBox 시도함)" else " (이 Android 버전은 StrongBox 시도 안 함)"}")
                }
            }) { Text(stringResource(R.string.exp_a_create)) }
            OutlinedButton(onClick = {
                work("서명 시험") {
                    val s = KeystoreExperiment.signTest()
                    log("서명: DER ${s.derLen}바이트 -> r||s ${s.rsLen}바이트, 검증(DER)=${s.verifiedDer}, 검증(변환 왕복)=${s.verifiedAfterRoundTrip}, SPKI P-256 형식=${s.spkiIsP256}")
                }
            }) { Text(stringResource(R.string.exp_a_sign)) }
            OutlinedButton(onClick = { work("키 삭제") { KeystoreExperiment.delete(); log("키 삭제됨") } }) {
                Text(stringResource(R.string.exp_a_delete))
            }
        }

        // (b)
        Section(R.string.exp_b_title) {
            Button(onClick = {
                work("인증서 생성") {
                    val id = KeystoreExperiment.identity()
                    log("인증서 생성·자체서명 검증 통과. 길이 ${id.cert.encoded.size}바이트, 서명 알고리즘 ${id.cert.sigAlgName}")
                    log("지문(SPKI SHA-256): ${id.fingerprintHex}")
                    log("TXT용 앞 16자: ${Pairing.fingerprintPrefix(id.spkiDer, 16)}")
                }
            }) { Text(stringResource(R.string.exp_b_make)) }
        }

        // (c)
        Section(R.string.exp_c_title) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !nsdOn, onClick = {
                    val perms = if (Build.VERSION.SDK_INT >= 33) listOf(android.Manifest.permission.NEARBY_WIFI_DEVICES) else emptyList()
                    request(perms) { ok ->
                        if (!ok) { log(ctx.getString(R.string.exp_perm_denied)); return@request }
                        scope.launch {
                            val started = withContext(Dispatchers.IO) {
                                runCatching {
                                    val id = KeystoreExperiment.identity()
                                    val port = tls.serverPort ?: tls.startServer(id, allowPin).also { p -> serverPort = p }
                                    nsd.start(id.fingerprintHex.take(8), Pairing.fingerprintPrefix(id.spkiDer, 16), Build.MODEL, port)
                                }.onFailure { log("NSD 시작 실패: ${it.javaClass.simpleName} (먼저 (a) 키 만들기)") }.isSuccess
                            }
                            nsdOn = started
                        }
                    }
                }) { Text(stringResource(R.string.exp_c_start)) }
                OutlinedButton(enabled = nsdOn, onClick = { nsd.stop(); nsdOn = false }) { Text(stringResource(R.string.exp_c_stop)) }
            }
            if (peers.isEmpty()) Text(stringResource(R.string.exp_c_empty), style = MaterialTheme.typography.bodySmall)
            for (p in peers) {
                val txt = p.txt.entries.joinToString(" ") { (k, v) -> if (k == "fp") "fp=${v.take(8)}…" else "$k=$v" }
                val tag = if (p.self) " [${stringResource(R.string.exp_c_self)}]" else ""
                Text("${p.name}$tag\n${p.host}:${p.port}\n$txt", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                if (!p.self && p.host != null) {
                    TextButton(onClick = { hostIn = p.host; portIn = p.port.toString(); p.txt["fp"]?.let { f -> log("상대 지문 앞 ${f.length}자는 표시용입니다. 접속 시험엔 전체 지문을 직접 넣어야 해요.") } }) {
                        Text("${p.host}:${p.port} → 아래 접속 칸에 채우기")
                    }
                }
            }
        }

        // (d)
        Section(R.string.exp_d_title) {
            val running = serverPort != null && tls.running
            OutlinedTextField(allowPin, { allowPin = it }, label = { Text(stringResource(R.string.exp_d_allow_pin)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !running, onClick = {
                    work("서버 시작") {
                        val p = tls.startServer(KeystoreExperiment.identity(), allowPin)
                        serverPort = p
                        log("시험 서버 시작: 포트 $p, ALPN ${LbTls.ALPN_NORMAL}, TLS 1.3, 클라이언트 인증서 필수")
                    }
                }) { Text(stringResource(R.string.exp_d_server_start)) }
                OutlinedButton(enabled = running, onClick = { tls.stopServer(); serverPort = null; log("서버 중지") }) {
                    Text(stringResource(R.string.exp_d_server_stop))
                }
            }
            Button(onClick = {
                work("루프백") {
                    val id = KeystoreExperiment.identity()
                    val fp = id.fingerprintHex
                    val (c, s) = tls.loopback(id, fp, fp, listOf(LbTls.ALPN_NORMAL), listOf(LbTls.ALPN_NORMAL))
                    log("[루프백] 클라이언트: ${c.summary}")
                    log("[루프백] 서버: ${s.summary}")
                }
            }) { Text(stringResource(R.string.exp_d_loopback)) }
            OutlinedButton(onClick = {
                work("잘못된 지문") {
                    val id = KeystoreExperiment.identity()
                    val wrong = "00".repeat(32)
                    val (c, _) = tls.loopback(id, null, wrong, listOf(LbTls.ALPN_NORMAL), listOf(LbTls.ALPN_NORMAL))
                    log("[잘못된 지문] 클라이언트: ${c.summary}  (기대: PIN_MISMATCH 실패)")
                }
            }) { Text(stringResource(R.string.exp_d_wrongpin)) }
            OutlinedButton(onClick = {
                work("ALPN 불일치") {
                    val id = KeystoreExperiment.identity()
                    val (c, _) = tls.loopback(id, null, null, listOf(LbTls.ALPN_NORMAL), listOf(LbTls.ALPN_PAIR))
                    log("[ALPN 불일치] 클라이언트: ${c.summary}  (기대: ALPN_MISMATCH 실패)")
                }
            }) { Text(stringResource(R.string.exp_d_wrongalpn)) }

            OutlinedTextField(hostIn, { hostIn = it }, label = { Text(stringResource(R.string.exp_d_host)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            OutlinedTextField(portIn, { portIn = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.exp_d_port)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(pinIn, { pinIn = it }, label = { Text(stringResource(R.string.exp_d_pin)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Button(onClick = {
                work("접속") {
                    val port = portIn.toIntOrNull() ?: error("포트")
                    val r = tls.connect(hostIn.trim(), port, KeystoreExperiment.identity(), pinIn)
                    log("[접속] ${r.summary}")
                }
            }) { Text(stringResource(R.string.exp_d_connect)) }
        }

        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.exp_log_title), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { lines.clear() }) { Text(stringResource(R.string.exp_log_clear)) }
        }
        for (l in lines) Text(l, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Section(title: Int, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}
