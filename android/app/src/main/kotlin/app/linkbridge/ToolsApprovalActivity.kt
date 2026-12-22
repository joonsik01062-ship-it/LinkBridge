package app.linkbridge

import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.linkbridge.link.ToolsBHub
import app.linkbridge.ui.LinkBridgeTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 지문으로 승인(⑦): 노트북 앱이 보낸 승인 요청을 보여 주고 지문(BiometricPrompt, API 28+의 프레임워크 클래스)으로 승인한다.
 * 지문 확인이 성공한 뒤에만 승인을 보내고, 취소·거절·30초 만료면 아무 일도 일어나지 않는다. 지문이 등록돼 있지 않으면 승인할 수 없고 거절만 된다.
 * 지문 정보는 이 폰 밖으로 나가지 않는다(시스템이 맞았는지만 알려 준다).
 */
class ToolsApprovalActivity : ComponentActivity() {
    private var cancel: CancellationSignal? = null
    private var message by mutableStateOf("")
    private var prompting by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setContent { LinkBridgeTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }

    override fun onDestroy() {
        cancel?.cancel()
        super.onDestroy()
    }

    private fun canBiometric(): Boolean {
        val bm = getSystemService(BiometricManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= 30) bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        else @Suppress("DEPRECATION") (bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS)
    }

    private fun authenticate(title: String) {
        if (prompting) return
        val b = BiometricPrompt.Builder(this)
            .setTitle("승인: $title")
            .setSubtitle("지문으로 확인하면 노트북에 승인이 전달돼요")
            .setNegativeButton("취소", mainExecutor) { _, _ ->
                ToolsBHub.decide(false, "지문 확인 취소")
                finish()
            }
        if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        val sig = CancellationSignal().also { cancel = it }
        prompting = true
        message = ""
        b.build().authenticate(sig, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                prompting = false
                ToolsBHub.decide(true, "지문")
                finish()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                prompting = false
                when (errorCode) {
                    BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED -> { ToolsBHub.decide(false, "지문 확인 취소"); finish() }
                    BiometricPrompt.BIOMETRIC_ERROR_CANCELED -> {}
                    else -> message = (errString?.toString() ?: "지문 확인을 하지 못했어요.") + " 다시 시도하거나 거절하세요."
                }
            }

            override fun onAuthenticationFailed() {
                message = "지문이 맞지 않아요. 다시 대 주세요."
            }
        })
    }

    @Composable
    private fun Screen() {
        val p = ToolsBHub.pendingApproval
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(p) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                ToolsBHub.expireApproval()
                delay(250)
            }
        }
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("지문으로 승인", style = MaterialTheme.typography.headlineMedium)
            if (p == null) {
                Text("처리할 승인 요청이 없어요. 이미 끝났거나 30초가 지나 사라졌어요. 아무 일도 실행되지 않았어요.", style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { finish() }, modifier = Modifier.fillMaxWidth()) { Text("닫기") }
                return@Column
            }
            val left = p.leftMs(now)
            Text(p.req.title, style = MaterialTheme.typography.titleMedium)
            if (p.req.detail.isNotBlank()) Text(p.req.detail, style = MaterialTheme.typography.bodyMedium)
            val at = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(System.currentTimeMillis() - (now - p.receivedAt)))
            Text("요청한 기기: ${p.deviceName}\n요청 시각: $at", style = MaterialTheme.typography.bodyMedium)
            Text("내가 시킨 일이 아니면 [거절]을 누르세요. 거절하거나 지문 확인을 취소하면 아무 일도 실행되지 않아요.", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(progress = { left / (p.req.expiresS * 1000f) }, modifier = Modifier.fillMaxWidth())
            Text("남은 시간 ${(left + 999) / 1000}초", style = MaterialTheme.typography.bodySmall)
            val can = canBiometric()
            if (!can) {
                Text("이 폰에는 지문(생체 인증)이 등록돼 있지 않아 승인할 수 없어요. 거절만 할 수 있어요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                OutlinedButton(
                    onClick = { runCatching { startActivity(android.content.Intent(Settings.ACTION_SECURITY_SETTINGS)) } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("폰 보안 설정 열기") }
            }
            if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Button(
                onClick = { authenticate(p.req.title) },
                enabled = can && left > 0 && !prompting,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            ) { Text("지문으로 승인") }
            OutlinedButton(
                onClick = { ToolsBHub.decide(false, "직접 거절"); finish() },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("거절") }
        }
    }
}
