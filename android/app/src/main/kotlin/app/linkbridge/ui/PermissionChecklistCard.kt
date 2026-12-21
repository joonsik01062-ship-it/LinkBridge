package app.linkbridge.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.PermissionChecklist
import app.linkbridge.core.PermissionChecklist.Id
import app.linkbridge.link.HandleOverlay
import app.linkbridge.link.HandlePrefs
import app.linkbridge.link.NotificationMirrorService

private fun Context.startSafe(i: Intent): Boolean = runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

private fun Context.wifiConnected(): Boolean {
    val cm = getSystemService(ConnectivityManager::class.java) ?: return false
    return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
}

/** 지금 허용된 상태(실제 시스템 값을 읽는다). */
internal fun Context.permissionStatus(): Map<Id, Boolean> = mapOf(
    Id.WIFI to wifiConnected(),
    Id.NOTIFICATIONS to notificationsAllowed(),
    Id.BATTERY to isIgnoringBatteryOptimizations(),
    Id.ACCESSIBILITY to specialAccessGranted(SpecialAccess.ACCESSIBILITY),
    Id.OVERLAY to Settings.canDrawOverlays(this),
    Id.NOTIFICATION_ACCESS to NotificationMirrorService.accessGranted(this),
    Id.MICROPHONE to hasPermissions(listOf(Manifest.permission.RECORD_AUDIO)),
)

/**
 * 첫 실행(그리고 설정에서 다시) 보이는 권한 점검표. 항목마다 상태(허용됨/아직)와 [열기] 한 번으로 그 설정 화면(또는 시스템 허용 창)을 연다.
 * 설정 앱에서 돌아오면(ON_RESUME) 상태를 다시 읽는다. 실기기에서는 확인하지 못했다(제조사별 설정 화면 차이 가능).
 */
@Composable
fun PermissionChecklistBody(onDone: (() -> Unit)? = null) {
    val ctx = LocalContext.current
    val tick = rememberResumeTick()
    var bump by remember { mutableStateOf(0) }
    var showOptional by remember { mutableStateOf(false) }
    val st = run { tick; bump; ctx.permissionStatus() }
    val request = rememberPermissionRequester()

    fun open(id: Id) {
        when (id) {
            Id.WIFI -> ctx.startSafe(Intent(Settings.ACTION_WIFI_SETTINGS))
            Id.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) {
                request(listOf(Manifest.permission.POST_NOTIFICATIONS)) { ok -> if (!ok) ctx.startSafe(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)); bump++ }
            } else ctx.startSafe(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
            Id.BATTERY -> {
                val req = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                if (!ctx.startSafe(req)) ctx.startSafe(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
            Id.ACCESSIBILITY -> ctx.startSafe(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Id.OVERLAY -> HandleOverlay.openPermissionSettings(ctx)
            Id.NOTIFICATION_ACCESS -> ctx.startSafe(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            Id.MICROPHONE -> request(listOf(Manifest.permission.RECORD_AUDIO)) { ok -> if (!ok) ctx.openAppSettings(); bump++ }
        }
    }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(PermissionChecklist.summary(st), style = MaterialTheme.typography.titleSmall)
        for (it in PermissionChecklist.visible(showOptional)) {
            val ok = st[it.id] == true
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(it.title + if (it.required) "" else " (선택)", style = MaterialTheme.typography.bodyLarge)
                        Text(if (ok) "허용됨" else "아직이에요", style = MaterialTheme.typography.titleSmall, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                        Text(it.why, style = MaterialTheme.typography.bodySmall)
                    }
                    // 허용된 항목에도 [열기]는 둔다(끄거나 확인하러 갈 수 있게). 모두 실제 설정 화면으로 간다.
                    if (ok) OutlinedButton(onClick = { open(it.id) }, modifier = Modifier.minTouch()) { Text("열기") }
                    else Button(onClick = { open(it.id) }, modifier = Modifier.minTouch()) { Text("열기") }
                }
            }
        }
        TextButton(onClick = { showOptional = !showOptional }, modifier = Modifier.minTouch()) {
            Text(if (showOptional) "선택 항목 접기" else "선택 항목 ${PermissionChecklist.optionalCount()}개 더 보기(없어도 연결돼요)")
        }
        if (onDone != null) TextButton(onClick = onDone, modifier = Modifier.minTouch()) { Text("닫기") }
    }
}

/** 설정 탭 카드: 점검표를 다시 연다. */
@Composable
fun PermissionChecklistEntryCard() {
    var open by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("권한 점검", style = MaterialTheme.typography.titleMedium)
            Text("연결과 기능에 필요한 허용 상태를 한눈에 보고, 안 된 것은 한 번에 설정 화면으로 가요.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = { open = true }, modifier = Modifier.minTouch()) { Text("권한 점검 열기") }
        }
    }
    if (open) ChecklistDialog { open = false }
}

@Composable
private fun ChecklistDialog(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("권한 점검") },
        text = { PermissionChecklistBody() },
        confirmButton = { TextButton(onClick = onClose) { Text("닫기") } },
    )
}

/** 앱을 처음 켤 때 한 번 자동으로 뜬다(예전 손잡이 안내를 대체: 같은 항목을 포함한다). */
@Composable
fun PermissionChecklistFirstRun() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(!HandlePrefs.onboarded(ctx)) }
    if (!show) return
    ChecklistDialog { HandlePrefs.setOnboarded(ctx); show = false }
}
