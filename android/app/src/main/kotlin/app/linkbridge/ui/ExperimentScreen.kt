package app.linkbridge.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import android.content.ClipData
import android.content.ClipboardManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
fun ExperimentScreen(state: ExperimentState, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st = state
    fun log(s: String) = st.log(s)
    val peers = remember { mutableStateListOf<PeerRow>() }

    val tls = remember { TlsExperiment { s -> log(s) } }
    val nsd = remember { NsdExperiment(ctx, { s -> log(s) }) { list -> peers.clear(); peers.addAll(list) } }
    var nsdOn by remember { mutableStateOf(false) }
    var serverPort by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    var hasKey by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var addrTick by remember { mutableIntStateOf(0) }
    var permDenied by remember { mutableStateOf(false) }
    val request = rememberPermissionRequester()

    LaunchedEffect(Unit) { hasKey = withContext(Dispatchers.IO) { runCatching { KeystoreExperiment.exists() }.getOrDefault(false) } }

    // 이 화면을 나가면(탭 이동·뒤로) 시험 서버와 광고를 끈다. 껐다는 사실은 기록과 화면 안내에 남긴다.
    DisposableEffect(Unit) {
        onDispose {
            val wasOn = nsdOn || tls.running
            nsd.stop(); tls.stopServer()
            if (wasOn) { st.log(ctx.getString(R.string.exp_left_log)); st.leftNotice = true }
        }
    }

    // 모바일 데이터가 켜져 있어도 같은 와이파이의 기기로 가는 통신이 모바일 쪽으로 가지 않도록, 이 화면에 있는 동안만 와이파이에 묶는다.
    DisposableEffect(Unit) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        if (wifi == null) log("와이파이 네트워크를 찾지 못함(와이파이에 연결돼 있는지 확인)")
        else log(if (cm.bindProcessToNetwork(wifi)) "이 화면의 통신을 와이파이로 고정함" else "와이파이 고정 실패(기본 네트워크 그대로 사용)")
        onDispose { cm.bindProcessToNetwork(null) }
    }

    /**
     * 백그라운드 스레드에서 실행한다. 진행 중에는 모든 버튼을 잠근다(연타 방지).
     * 예외는 종류만 기록한다(메시지에 비밀이 섞일 수 있어 원문 생략). 본문이 [ExperimentState.result]를 안 불렀으면 '성공'으로 기록한다.
     */
    fun work(title: String, body: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val mark = st.resultSeq
                    runCatching(body).onSuccess {
                        if (st.resultSeq == mark) st.result(true, "$title 끝남")
                    }.onFailure {
                        // 키가 없는 경우처럼 안내용으로 만든 문구는 보이게 한다(비밀 값은 담지 않는 것만 error()로 던진다).
                        val hint = if (it is IllegalStateException && it.message?.startsWith("키가 없어요") == true) " - ${it.message}" else ""
                        st.result(false, "$title: ${it.javaClass.simpleName}$hint")
                    }
                    hasKey = runCatching { KeystoreExperiment.exists() }.getOrDefault(false)
                }
            } finally { busy = false }
        }
    }

    fun startServerNow(): Int {
        val p = tls.startServer(KeystoreExperiment.identity(), st.allowPin)
        serverPort = p
        st.leftNotice = false
        return p
    }

    val idle = !busy
    val keyReady = hasKey && idle

    Column(Modifier.imePadding().navigationBarsPadding()) {
        // 위쪽 고정 영역: 제목과 '마지막 결과'(스크롤해도 항상 보인다)
        Column(Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row { TextButton(onClick = onBack) { Text(stringResource(R.string.exp_back)) } }
            Text(stringResource(R.string.exp_title), style = MaterialTheme.typography.headlineSmall)
            LastResultCard(st, busy)
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("빌드 ${app.linkbridge.BuildConfig.BUILD_ID}", style = MaterialTheme.typography.labelLarge)
            Text(stringResource(R.string.exp_banner), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            if (st.leftNotice) {
                Text(stringResource(R.string.exp_left_notice), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            Text(stringResource(R.string.exp_leave_hint), style = MaterialTheme.typography.bodySmall)

            // 시험 순서
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.exp_guide_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.exp_guide_1))
                    Text(stringResource(R.string.exp_guide_2))
                    Text(stringResource(R.string.exp_guide_3))
                    Text(stringResource(R.string.exp_guide_reinstall), style = MaterialTheme.typography.bodySmall)
                }
            }

            // 내 주소
            val running = serverPort != null && tls.running
            val ip = remember(serverPort, nsdOn, addrTick) { wifiIpv4(ctx) }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.exp_mine_title), style = MaterialTheme.typography.titleMedium)
                    Text(if (ip != null) stringResource(R.string.exp_mine_ip, ip) else stringResource(R.string.exp_mine_noip), fontFamily = FontFamily.Monospace)
                    Text(
                        if (running) stringResource(R.string.exp_mine_port, serverPort!!) else stringResource(R.string.exp_mine_noport),
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(stringResource(R.string.exp_mine_hint), style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = ip != null && running, onClick = {
                            val text = "$ip:$serverPort"
                            ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("LinkBridge 주소", text))
                            log(ctx.getString(R.string.exp_mine_copied, text))
                        }) { Text(stringResource(R.string.exp_mine_copy)) }
                        TextButton(onClick = { addrTick++ }) { Text("새로고침") }
                    }
                }
            }

            // (a)
            Section(R.string.exp_a_title, R.string.exp_a_desc) {
                Button(enabled = idle && !hasKey, onClick = {
                    work("키 생성") {
                        val r = KeystoreExperiment.create()
                        r.strongBoxNote?.let { n -> log(n) }
                        log("키 생성됨. 보관 수준: ${r.level}${if (r.strongBoxTried) " (StrongBox 시도함)" else " (이 Android 버전은 StrongBox 시도 안 함)"}")
                        st.result(true, "키 만들기 (보관 수준: ${r.level})")
                    }
                }) { Text(stringResource(R.string.exp_a_create)) }
                if (hasKey) Text(stringResource(R.string.exp_key_exists), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = keyReady, onClick = {
                    work("서명 시험") {
                        val s = KeystoreExperiment.signTest()
                        log("서명: DER ${s.derLen}바이트 -> r||s ${s.rsLen}바이트, 검증(DER)=${s.verifiedDer}, 검증(변환 왕복)=${s.verifiedAfterRoundTrip}, SPKI P-256 형식=${s.spkiIsP256}")
                        val ok = s.verifiedDer && s.verifiedAfterRoundTrip && s.spkiIsP256
                        st.result(ok, if (ok) "서명 시험 통과" else "서명 검증이 맞지 않음")
                    }
                }) { Text(stringResource(R.string.exp_a_sign)) }
                OutlinedButton(enabled = keyReady, onClick = { confirmDelete = true }) {
                    Text(stringResource(R.string.exp_a_delete))
                }
            }

            // (b)
            Section(R.string.exp_b_title, R.string.exp_b_desc) {
                Button(enabled = keyReady, onClick = {
                    work("인증서 생성") {
                        val id = KeystoreExperiment.identity()
                        log("인증서 생성·자체서명 검증 통과. 길이 ${id.cert.encoded.size}바이트, 서명 알고리즘 ${id.cert.sigAlgName}")
                        log("지문(SPKI SHA-256): ${id.fingerprintHex}")
                        log("TXT용 앞 16자: ${Pairing.fingerprintPrefix(id.spkiDer, 16)}")
                        st.result(true, "인증서 만듦, 지문 앞 8자 ${id.fingerprintHex.take(8)}")
                    }
                }) { Text(stringResource(R.string.exp_b_make)) }
                NeedKey(hasKey)
            }

            // (c)
            Section(R.string.exp_c_title, R.string.exp_c_desc) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = keyReady && !nsdOn, onClick = {
                        val perms = if (Build.VERSION.SDK_INT >= 33) listOf(android.Manifest.permission.NEARBY_WIFI_DEVICES) else emptyList()
                        if (busy) return@Button
                        request(perms) { ok ->
                            if (!ok) {
                                st.result(false, ctx.getString(R.string.exp_perm_denied))
                                permDenied = true
                                return@request
                            }
                            permDenied = false
                            if (busy) return@request
                            busy = true
                            scope.launch {
                                try {
                                    val started = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val id = KeystoreExperiment.identity()
                                            val port = tls.serverPort ?: startServerNow()
                                            serverPort = port
                                            nsd.start(id.fingerprintHex.take(8), Pairing.fingerprintPrefix(id.spkiDer, 16), Build.MODEL, port)
                                        }.onFailure { st.result(false, "기기 찾기 시작: ${it.javaClass.simpleName} (먼저 (a) 키 만들기)") }.isSuccess
                                    }
                                    if (started) st.result(true, "광고·탐색 시작")
                                    nsdOn = started
                                } finally { busy = false }
                            }
                        }
                    }) { Text(stringResource(R.string.exp_c_start)) }
                    OutlinedButton(enabled = nsdOn && idle, onClick = { nsd.stop(); nsdOn = false; log("광고·탐색 중지") }) { Text(stringResource(R.string.exp_c_stop)) }
                }
                if (permDenied) {
                    Text(stringResource(R.string.perm_denied_reason), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = { ctx.openAppSettings() }) { Text(stringResource(R.string.perm_open_settings)) }
                }
                NeedKey(hasKey)
                if (peers.isEmpty()) Text(stringResource(R.string.exp_c_empty), style = MaterialTheme.typography.bodySmall)
                for (p in peers) {
                    val txt = p.txt.entries.joinToString(" ") { (k, v) -> if (k == "fp") "fp=${v.take(8)}…" else "$k=$v" }
                    val tag = if (p.self) " [${stringResource(R.string.exp_c_self)}]" else ""
                    Text("${p.name}$tag\n${p.host}:${p.port}\n$txt", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    if (!p.self && p.host != null) {
                        TextButton(onClick = { st.hostIn = p.host; st.portIn = p.port.toString(); p.txt["fp"]?.let { f -> log("상대 지문 앞 ${f.length}자는 표시용입니다. 접속 시험엔 전체 지문을 직접 넣어야 해요.") } }) {
                            Text("${p.host}:${p.port} → 아래 접속 칸에 채우기")
                        }
                    }
                }
            }

            // (d)
            Section(R.string.exp_d_title, R.string.exp_d_desc) {
                OutlinedTextField(st.allowPin, { st.allowPin = it }, label = { Text(stringResource(R.string.exp_d_allow_pin)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = keyReady && !running, onClick = {
                        work("서버 시작") {
                            val p = startServerNow()
                            log("시험 서버 시작: 포트 $p, ALPN ${LbTls.ALPN_NORMAL}, TLS 1.3, 클라이언트 인증서 필수")
                            st.result(true, "시험 서버 시작 (포트 $p)")
                        }
                    }) { Text(stringResource(R.string.exp_d_server_start)) }
                    OutlinedButton(enabled = running && idle, onClick = { tls.stopServer(); serverPort = null; log("서버 중지") }) {
                        Text(stringResource(R.string.exp_d_server_stop))
                    }
                }
                Button(enabled = keyReady, onClick = {
                    work("루프백") {
                        val id = KeystoreExperiment.identity()
                        val fp = id.fingerprintHex
                        val (c, s) = tls.loopback(id, fp, fp, listOf(LbTls.ALPN_NORMAL), listOf(LbTls.ALPN_NORMAL))
                        log("[루프백] 클라이언트: ${c.summary}")
                        log("[루프백] 서버: ${s.summary}")
                        st.result(c.ok && s.ok, "루프백 시험: 클라이언트 ${if (c.ok) "성공" else "실패"}, 서버 ${if (s.ok) "성공" else "실패"}")
                    }
                }) { Text(stringResource(R.string.exp_d_loopback)) }
                OutlinedButton(enabled = keyReady, onClick = {
                    work("잘못된 지문") {
                        val id = KeystoreExperiment.identity()
                        val wrong = "00".repeat(32)
                        val (c, _) = tls.loopback(id, null, wrong, listOf(LbTls.ALPN_NORMAL), listOf(LbTls.ALPN_NORMAL))
                        log("[잘못된 지문] 클라이언트: ${c.summary}  (기대: PIN_MISMATCH 실패)")
                        st.result(!c.ok, if (!c.ok) "잘못된 지문이 기대대로 거부됨" else "잘못된 지문인데 거부되지 않음(문제)")
                    }
                }) { Text(stringResource(R.string.exp_d_wrongpin)) }
                OutlinedButton(enabled = keyReady, onClick = {
                    work("ALPN 불일치") {
                        val id = KeystoreExperiment.identity()
                        val (c, _) = tls.loopback(id, null, null, listOf(LbTls.ALPN_NORMAL), listOf(LbTls.ALPN_PAIR))
                        log("[ALPN 불일치] 클라이언트: ${c.summary}  (기대: ALPN_MISMATCH 실패)")
                        st.result(!c.ok, if (!c.ok) "ALPN 불일치가 기대대로 거부됨" else "ALPN이 달라도 거부되지 않음(문제)")
                    }
                }) { Text(stringResource(R.string.exp_d_wrongalpn)) }
                NeedKey(hasKey)

                OutlinedTextField(st.hostIn, { st.hostIn = it }, label = { Text(stringResource(R.string.exp_d_host)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(st.portIn, { st.portIn = it.filter(Char::isDigit) }, label = { Text(stringResource(R.string.exp_d_port)) }, modifier = Modifier.fillMaxWidth(), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(st.pinIn, { st.pinIn = it }, label = { Text(stringResource(R.string.exp_d_pin)) }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Button(enabled = keyReady, onClick = {
                    work("접속") {
                        val port = st.portIn.toIntOrNull() ?: error("포트 칸에 숫자를 넣어 주세요")
                        val r = tls.connect(st.hostIn.trim(), port, KeystoreExperiment.identity(), st.pinIn)
                        log("[접속] ${r.summary}")
                        st.result(r.ok, "노트북 접속: ${if (r.ok) "성공" else "실패(${r.cause})"}")
                    }
                }) { Text(stringResource(R.string.exp_d_connect)) }
            }

            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.exp_log_title), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { st.lines.clear() }) { Text(stringResource(R.string.exp_log_clear)) }
            }
            for (l in st.lines) Text(l, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.exp_delete_title)) },
            text = { Text(stringResource(R.string.exp_delete_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    nsd.stop(); nsdOn = false; tls.stopServer(); serverPort = null
                    work("키 삭제") { KeystoreExperiment.delete(); st.result(true, "키를 지웠어요") }
                }) { Text(stringResource(R.string.exp_delete_ok)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.exp_cancel)) } },
        )
    }
}

@Composable
private fun LastResultCard(st: ExperimentState, busy: Boolean) {
    val ok = st.lastOk
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.exp_last_title), style = MaterialTheme.typography.labelMedium)
            when {
                busy -> Text(stringResource(R.string.exp_busy), style = MaterialTheme.typography.bodyMedium)
                ok == null -> Text(stringResource(R.string.exp_last_none), style = MaterialTheme.typography.bodyMedium)
                else -> Text(
                    "${stringResource(if (ok) R.string.exp_last_ok else R.string.exp_last_fail)} · ${st.lastText}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun NeedKey(hasKey: Boolean) {
    if (!hasKey) Text(stringResource(R.string.exp_need_key), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/** 폰의 Wi-Fi IPv4 주소. ConnectivityManager의 LinkProperties에서 IPv4만 고른다(IPv6 링크로컬 제외). */
@Suppress("DEPRECATION")
private fun wifiIpv4(ctx: android.content.Context): String? {
    val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
    val wifi = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    val nets = wifi.ifEmpty { listOfNotNull(cm.activeNetwork) }
    for (n in nets) {
        val a = cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
        if (a != null) return a.hostAddress
    }
    return null
}

@Composable
private fun Section(title: Int, desc: Int, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(desc), style = MaterialTheme.typography.bodySmall)
            content()
        }
    }
}
