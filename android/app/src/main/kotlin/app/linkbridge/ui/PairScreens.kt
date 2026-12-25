package app.linkbridge.ui

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import app.linkbridge.R
import app.linkbridge.core.HostPort
import app.linkbridge.core.PairStage
import app.linkbridge.core.PairedDevice
import app.linkbridge.core.Platform
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.RelayRuntime
import app.linkbridge.pair.PairViewModel
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private tailrec fun Context.findActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** 기기 탭: 기기 등록(새 기기 역할)과 등록된 기기 목록. 화면을 벗어나면 진행 중인 등록·검색을 정리한다. */
@Composable
fun DevicesScreen(onOpenBattery: () -> Unit = {}) {
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() } ?: return
    val vm = remember(activity) { ViewModelProvider(activity)[PairViewModel::class.java] }

    DisposableEffect(vm) { onDispose { vm.leave() } }
    var askQuit by remember { mutableStateOf(false) }
    // 숫자 비교 화면에서 뒤로가기는 바로 그만두지 않고 확인을 받는다(숫자를 비교하던 중이라 실수로 날리기 쉽다).
    BackHandler(enabled = vm.screen != PairViewModel.Screen.HOME) {
        if (vm.screen == PairViewModel.Screen.SAS && !vm.decided) askQuit = true else vm.goHome()
    }
    if (askQuit && vm.screen == PairViewModel.Screen.SAS) {
        AlertDialog(
            onDismissRequest = { askQuit = false },
            title = { Text(stringResource(R.string.pair_quit_title)) },
            text = { Text(stringResource(R.string.pair_quit_msg)) },
            confirmButton = { TextButton(onClick = { askQuit = false; vm.goHome() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_quit_yes)) } },
            dismissButton = { TextButton(onClick = { askQuit = false }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_quit_no)) } },
        )
    }

    when (vm.screen) {
        PairViewModel.Screen.HOME -> PairHome(vm, onOpenBattery)
        PairViewModel.Screen.MANUAL -> PairManual(vm)
        PairViewModel.Screen.RUNNING -> PairRunning(vm)
        PairViewModel.Screen.SAS -> PairSas(vm)
        PairViewModel.Screen.RESULT -> PairResult(vm)
    }
}

/** 연결 탭 첫 화면의 덩어리(위에서부터). */
internal enum class PairSection { MINE, PENDING, ADD_TOGGLE, REGISTER }

/** 등록한 노트북이 있으면 '내 노트북'이 맨 위이고 등록은 접는다. 하나도 없으면 등록이 먼저다. */
internal fun pairHomeSections(devices: Int, pending: Int, addOpen: Boolean): List<PairSection> = buildList {
    if (devices > 0) add(PairSection.MINE)
    if (devices > 0 && pending > 0) add(PairSection.PENDING)
    if (devices > 0) add(PairSection.ADD_TOGGLE)
    if (devices == 0 || addOpen) add(PairSection.REGISTER)
    if (devices == 0 && pending > 0) add(PairSection.PENDING)
}

private fun platformLabel(p: Platform): Int = when (p) {
    Platform.ANDROID -> R.string.pair_platform_android
    Platform.MACOS -> R.string.pair_platform_macos
    Platform.WINDOWS -> R.string.pair_platform_windows
}

@Composable
private fun PairHome(vm: PairViewModel, onOpenBattery: () -> Unit) {
    val ctx = LocalContext.current
    val request = rememberPermissionRequester()
    var nearbyDenied by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<PairedDevice?>(null) }
    var addOpen by rememberSaveable { mutableStateOf(false) } // 등록돼 있으면 등록 카드는 접어 둔다

    fun scan() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(ctx, opts).startScan()
            .addOnSuccessListener { vm.startFromQr(it.rawValue) }
            .addOnCanceledListener { /* 사용자가 스캐너를 닫음: 아무것도 하지 않는다 */ }
            .addOnFailureListener { vm.notice = ctx.getString(R.string.pair_scan_unavailable) } // Play 서비스가 없거나 모듈을 못 받은 경우
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text(stringResource(R.string.devices_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 16.dp)) }

        if (vm.storeWasReset) item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(12.dp)) {
                    Text(stringResource(R.string.pair_store_reset), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { vm.dismissReset() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_dismiss)) }
                }
            }
        }

        if (vm.storeUnavailable) item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.padding(12.dp)) {
                    Text(stringResource(R.string.pair_store_unavailable), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { vm.refreshDevices() }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_store_retry)) }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LinkBanners(hasPeers = vm.devices.isNotEmpty(), onOpenBattery = onOpenBattery)
                vm.removeNotice?.let { msg ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(msg, style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = { vm.removeNotice = null }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_dismiss)) }
                        }
                    }
                }
            }
        }

        // 지웠지만 상대에게 아직 못 알린 기기(보류됨). 엔진이 돌면 엔진의 값, 아니면 저장소의 값.
        val pend = if (LinkRuntime.snapshot.running) LinkRuntime.snapshot.pending else vm.pending
        for (section in pairHomeSections(vm.devices.size, pend.size, addOpen)) when (section) {
            PairSection.MINE -> {
                item { SectionTitle(stringResource(R.string.pair_registered_title)) }
                items(vm.devices, key = { it.deviceId }) { d ->
                    val snap = LinkRuntime.snapshot
                    val view = snap.peers.firstOrNull { it.deviceId.equals(d.deviceId, ignoreCase = true) }
                    DeviceStatusCard(
                        d, view, snap.networkAvailable, d.deviceId in vm.removing,
                        stringResource(platformLabel(d.platform)), onDelete = { deleting = d },
                        relay = RelayRuntime.status.peers[d.deviceId.lowercase()],
                    )
                }
                item { Text(stringResource(R.string.pair_registered_note), style = MaterialTheme.typography.bodySmall) }
            }
            PairSection.PENDING -> items(pend, key = { "pending-" + it.deviceId }) { p -> PendingUnpairRow(p.name) }
            PairSection.ADD_TOGGLE -> item {
                OutlinedButton(onClick = { addOpen = !addOpen; if (!addOpen) vm.stopDiscovery() }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Text(stringResource(if (addOpen) R.string.pair_add_close else R.string.pair_add_open), style = MaterialTheme.typography.titleMedium)
                }
            }
            PairSection.REGISTER -> {
                // 눈에 띄는 '기기 등록' 카드
                item {
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(stringResource(R.string.pair_card_title), style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.pair_card_desc), style = MaterialTheme.typography.bodyMedium)
                            Button(onClick = { vm.notice = null; scan() }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                                Text(stringResource(R.string.pair_btn_qr), style = MaterialTheme.typography.titleMedium)
                            }
                            OutlinedButton(onClick = { vm.notice = null; vm.openManual() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                                Text(stringResource(R.string.pair_btn_code), style = MaterialTheme.typography.titleMedium)
                            }
                            vm.notice?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                }

                // 주변에서 찾기(mDNS m=pairing)
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.pair_nearby_title), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(R.string.pair_nearby_desc), style = MaterialTheme.typography.bodySmall)
                            if (vm.discovering) {
                                OutlinedButton(onClick = { vm.stopDiscovery() }) { Text(stringResource(R.string.pair_nearby_stop)) }
                                if (vm.nearby.isEmpty()) Text(stringResource(R.string.pair_nearby_searching), style = MaterialTheme.typography.bodyMedium)
                                for (n in vm.nearby) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(n.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${n.host}:${n.port}", style = MaterialTheme.typography.bodySmall)
                                        }
                                        Button(onClick = {
                                            vm.stopDiscovery()
                                            vm.codeInput = ""
                                            vm.openManual(HostPort(n.host, n.port))
                                        }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.pair_nearby_pick)) }
                                    }
                                }
                            } else {
                                Button(onClick = {
                                    nearbyDenied = false
                                    val perms = if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.NEARBY_WIFI_DEVICES) else emptyList()
                                    request(perms) { granted -> if (granted) vm.startDiscovery() else nearbyDenied = true }
                                }) { Text(stringResource(R.string.pair_nearby_start)) }
                            }
                            if (nearbyDenied) {
                                Text(stringResource(R.string.pair_nearby_denied), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                OutlinedButton(onClick = { ctx.openAppSettings() }) { Text(stringResource(R.string.perm_open_settings)) }
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }

    LaunchedEffect(LinkRuntime.peersVersion) { vm.refreshDevices() }

    deleting?.let { d ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.pair_delete_title)) },
            text = { Text("${d.name}\n\n${stringResource(R.string.pair_delete_msg)}", maxLines = 8, overflow = TextOverflow.Ellipsis) },
            confirmButton = { TextButton(onClick = { vm.removeDevice(d.deviceId); deleting = null }) { Text(stringResource(R.string.pair_delete)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.exp_cancel)) } },
        )
    }
}

@Composable
private fun PairManual(vm: PairViewModel) {
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.pair_manual_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.pair_manual_desc), style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = vm.addrInput, onValueChange = { vm.addrInput = it.take(60) }, singleLine = true,
            label = { Text(stringResource(R.string.pair_addr_label)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = vm.codeInput, onValueChange = { vm.codeInput = it.take(40) }, singleLine = true,
            label = { Text(stringResource(R.string.pair_code_label)) },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii),
            textStyle = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.fillMaxWidth(),
        )
        vm.formError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        Text(stringResource(R.string.pair_manual_warn), style = MaterialTheme.typography.bodySmall)
        Button(onClick = { vm.startManual() }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(stringResource(R.string.pair_manual_connect)) }
        OutlinedButton(onClick = { vm.goHome() }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.pair_back)) }
    }
}

private val STEPS = listOf(
    R.string.pair_step_connect to PairStage.CONNECTING,
    R.string.pair_step_request to PairStage.REQUESTING,
    R.string.pair_step_code to PairStage.PROVING_CODE,
    R.string.pair_step_sas to PairStage.CONFIRM_SAS,
    R.string.pair_step_confirm to PairStage.WAITING_PEER,
    R.string.pair_step_save to PairStage.SAVING,
)

/** 진행 단계 표시(지금 단계는 ●, 끝난 단계는 ✓). */
@Composable
private fun Steps(stage: PairStage) {
    // WAITING_PEER와 RECEIVING_KEY는 같은 '서로 확인' 단계로 본다.
    val cur = when (stage) {
        PairStage.RECEIVING_KEY -> PairStage.WAITING_PEER
        else -> stage
    }
    val idx = STEPS.indexOfFirst { it.second == cur }.let { if (stage == PairStage.DONE) STEPS.size else it }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        STEPS.forEachIndexed { i, (label, _) ->
            val mark = when {
                i < idx -> "✓"
                i == idx -> "●"
                else -> "·"
            }
            Text(
                "$mark  ${stringResource(label)}",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (i == idx) FontWeight.Bold else FontWeight.Normal,
            )
        }
    }
}

@Composable
private fun PairRunning(vm: PairViewModel) {
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.pair_running_title), style = MaterialTheme.typography.headlineMedium)
        CircularProgressIndicator()
        Steps(vm.stage)
        Text(stringResource(R.string.pair_running_hint), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = { vm.cancel() }) { Text(stringResource(R.string.pair_cancel)) }
    }
}

@Composable
private fun PairSas(vm: PairViewModel) {
    val sas = vm.sas ?: return
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(sas) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(500)
        }
    }
    val left = ((sas.deadlineMs - now) / 1000).toInt().coerceAtLeast(0)
    val grouped = sas.digits.chunked(3).joinToString(" ")
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.pair_sas_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.pair_sas_desc), style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
        Text(
            grouped,
            fontSize = 60.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = sas.digits.toList().joinToString(", ") },
        )
        Text(
            stringResource(R.string.pair_sas_peer_name, sas.peerName), style = MaterialTheme.typography.bodyMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        // 기기 확인 번호(지문 앞 8자)는 보안 수단이 아니라 참고용이라 접어 둔다. 숫자 6자리 비교가 본체다.
        var showFp by remember { mutableStateOf(false) }
        TextButton(onClick = { showFp = !showFp }, modifier = Modifier.minTouch()) {
            Text(stringResource(if (showFp) R.string.pair_sas_fp_hide else R.string.pair_sas_fp_show), style = MaterialTheme.typography.bodySmall)
        }
        if (showFp) Text(stringResource(R.string.pair_sas_fp, sas.peerFpPrefix), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Text(stringResource(R.string.pair_sas_left, left), style = MaterialTheme.typography.bodyMedium)
        if (vm.decided) {
            CircularProgressIndicator()
            Text(stringResource(R.string.pair_sas_waiting), style = MaterialTheme.typography.bodyMedium)
        } else {
            Button(onClick = { vm.decide(true) }, modifier = Modifier.fillMaxWidth().height(60.dp)) {
                Text(stringResource(R.string.pair_sas_same), style = MaterialTheme.typography.titleLarge)
            }
            OutlinedButton(onClick = { vm.decide(false) }, modifier = Modifier.fillMaxWidth().height(60.dp)) {
                Text(stringResource(R.string.pair_sas_diff), style = MaterialTheme.typography.titleLarge)
            }
        }
    }
}

@Composable
private fun PairResult(vm: PairViewModel) {
    val r = vm.result ?: return
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("${if (r.ok) "✓" else "✕"}  ${r.title}", style = MaterialTheme.typography.headlineMedium)
        r.deviceName?.let { Text(it, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        Text(r.message, style = MaterialTheme.typography.bodyLarge)
        if (!r.ok) Text(stringResource(R.string.pair_fail_hint), style = MaterialTheme.typography.bodyMedium)
        Button(onClick = { vm.goHome() }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text(stringResource(R.string.pair_done)) }
    }
}
