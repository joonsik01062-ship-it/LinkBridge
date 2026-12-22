package app.linkbridge.ui.tools

import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.ToolsApprovalActivity
import app.linkbridge.core.ApprovalHistory
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.link.ToolsBFocus
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.minTouch
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ⑥ 뒤집기 집중 모드: 폰을 엎어 3초 두면 타이머가 시작되고 노트북 앱 안의 폰 알림 보여 주기가 멈춘다. 다시 들면 끝. */
@Composable
fun FocusCard() {
    val ctx = LocalContext.current
    val t = directTarget()
    ToolsBCard(
        "뒤집기 집중 모드",
        "폰을 화면이 아래로 가게 엎어 3초 두면 집중 타이머가 시작돼요. 다시 들면 멈춰요. 켜진 동안 노트북 앱이 폰 알림 보여 주기를 멈춰요. 노트북 앱에서 '집중 중 노트북 알림 끄기'를 따로 켜 두면(Windows만) 집중 동안 노트북의 Windows 알림 설정도 꺼요. 끝나면 원래대로 돌려놓지만 바로 반영되지 않을 수 있어요.",
        t, null,
    ) {
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(ToolsBFocus.active) { while (ToolsBFocus.active) { now = SystemClock.elapsedRealtime(); delay(500) } }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Switch(checked = ToolsBFocus.armed, onCheckedChange = { ToolsBFocus.setArmed(ctx, it) }, enabled = !ToolsBFocus.sensorMissing)
            Text(if (ToolsBFocus.armed) "엎으면 시작: 켜짐" else "엎으면 시작: 꺼짐", style = MaterialTheme.typography.bodyMedium)
        }
        if (ToolsBFocus.sensorMissing) Text("이 폰에는 가속도 센서가 없어 엎기 감지를 쓸 수 없어요. 아래 버튼으로 직접 시작할 수 있어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (ToolsBFocus.active) {
            val s = ((now - ToolsBFocus.startedAt).coerceAtLeast(0)) / 1000
            Text("집중 중 ${s / 60}분 ${s % 60}초", style = MaterialTheme.typography.headlineMedium)
            Button(onClick = { ToolsBFocus.manualEnd() }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("집중 끝내기") }
        } else {
            Button(onClick = { ToolsBFocus.manualStart() }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("지금 집중 시작") }
        }
        Text("오늘 집중한 시간 ${ToolsBFocus.todaySecs / 60}분", style = MaterialTheme.typography.bodyMedium)
        val feats = t?.features.orEmpty()
        val st = ToolsBHub.status["focus"].orEmpty()
        when {
            t == null -> Text("노트북이 연결돼 있지 않아도 타이머는 돌아요(노트북 알림 멈춤만 안 돼요).", style = MaterialTheme.typography.bodySmall)
            ToolsBMessages.F_FOCUS !in feats -> Text("연결된 노트북 앱이 집중 모드를 지원하지 않아요.", style = MaterialTheme.typography.bodySmall)
            st.isNotEmpty() -> Text(st, style = MaterialTheme.typography.bodySmall)
        }
        Text("연결이 끊기면 노트북은 30초 뒤 알림을 다시 켜고, 노트북 앱 [집중 모드 끝내기]로도 바로 풀 수 있어요. 노트북 앱의 '집중 모드' 허용도 켜야 해요. 화면이 꺼진 채로는 엎기 감지가 늦거나 안 될 수 있어요(실기기 확인 필요).", style = MaterialTheme.typography.bodySmall)
    }
}

/** ⑦ 지문으로 승인: 노트북 앱이 보낸 승인 요청을 지문으로 승인·거절. 여기서는 상태와 기록을 보여 준다. */
@Composable
fun ApprovalCard() {
    val ctx = LocalContext.current
    val t = directTarget()
    ToolsBCard(
        "지문으로 승인",
        "노트북 앱이 승인이 필요한 일을 요청하면 폰에 승인 창이 떠요. 지문을 대면 승인, 거절·취소·30초 경과면 아무 일도 실행되지 않아요. 노트북 앱에서 골라 둔 위험한 동작(프로그램 종료·안전 금고 복원·통합 입력 시작·글/서명 받기·지킴이 해제)에만 걸려요. 윈도우·맥 로그인 해제는 못 해요.",
        t, null,
    ) {
        val p = ToolsBHub.pendingApproval
        if (p != null) {
            Text("승인을 기다리는 요청: ${p.req.title}", style = MaterialTheme.typography.titleSmall)
            Button(onClick = { ctx.startActivity(Intent(ctx, ToolsApprovalActivity::class.java)) }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("승인 창 열기") }
        } else {
            Text("지금 대기 중인 요청이 없어요. 노트북 앱 [보안·기록] 화면에서 '이 동작은 폰 지문 승인이 필요해요'를 고르면, 그 동작을 할 때 여기로 승인 요청이 와요.", style = MaterialTheme.typography.bodySmall)
        }
        if (ToolsBHub.approvalHistory.isNotEmpty()) {
            var all by remember { mutableStateOf(false) }
            val fmt = remember { SimpleDateFormat("M월 d일 HH:mm:ss", Locale.KOREA) }
            Text("승인 기록 (최근 ${ApprovalHistory.MAX}개까지, 내용은 남기지 않아요)", style = MaterialTheme.typography.titleSmall)
            ToolsBHub.approvalHistory.take(if (all) ApprovalHistory.MAX else 8).forEach {
                Text("${fmt.format(Date(it.atMs))} · ${it.title} · ${ApprovalHistory.resultText(it.result)}", style = MaterialTheme.typography.bodySmall)
            }
            if (ToolsBHub.approvalHistory.size > 8) TextButton(onClick = { all = !all }, modifier = Modifier.minTouch()) { Text(if (all) "접기" else "전체 보기(${ToolsBHub.approvalHistory.size}개)") }
        }
        val bm = ctx.getSystemService(android.hardware.biometrics.BiometricManager::class.java)
        val ok = bm != null && (if (android.os.Build.VERSION.SDK_INT >= 30) bm.canAuthenticate(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG) else @Suppress("DEPRECATION") bm.canAuthenticate()) == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
        if (!ok) {
            Text("이 폰에는 지문(생체 인증)이 등록돼 있지 않아 승인할 수 없어요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) } }, modifier = Modifier.fillMaxWidth().minTouch()) { Text("폰 보안 설정 열기") }
        }
        Text(PERMISSION_HINT + " 지문 정보는 폰 밖으로 나가지 않아요.", style = MaterialTheme.typography.bodySmall)
    }
}
