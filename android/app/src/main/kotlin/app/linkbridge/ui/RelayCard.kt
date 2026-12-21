package app.linkbridge.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.core.relay.RelayInputCheck
import app.linkbridge.core.relay.RelayPhase
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.RelayRuntime
import java.text.NumberFormat
import java.util.Locale

/**
 * 설정의 '인터넷으로 연결(Firebase)' 카드. 같은 Wi-Fi 직접 연결이 안 될 때만 쓰는 예비 길이다.
 * 비밀번호·Web API Key는 입력 칸에만 있고(화면 회전 시 저장되지 않는 `remember`), 로그인 확인이 성공하면 암호화 저장소로 가고 칸을 비운다.
 */
@Composable
fun RelayCard() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { RelayRuntime.refresh(ctx) }
    val sum = RelayRuntime.summary
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var touched by remember { mutableStateOf(false) }
    var pasteEmpty by remember { mutableStateOf(false) }
    var showPw by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    val verify = RelayRuntime.verify

    // 저장된 이메일을 처음 한 번 채운다(비밀번호·키는 채우지 않는다).
    LaunchedEffect(sum?.email) { if (email.isEmpty() && !sum?.email.isNullOrEmpty()) email = sum!!.email }
    // 성공하면 비밀 칸을 비운다.
    LaunchedEffect(verify) { if (verify == RelayRuntime.Verify.Ok) { password = ""; apiKey = "" } }

    val liveProblems = if (touched) problemsOf(email, password, apiKey, sum) else emptyList()

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.relay_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.relay_desc), style = MaterialTheme.typography.bodyMedium)

            OutlinedTextField(
                value = email, onValueChange = { email = it; touched = true; RelayRuntime.clearVerify() },
                label = { Text(stringResource(R.string.relay_email)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
                supportingText = { Text(stringResource(R.string.relay_email_help)) },
                isError = RelayInputCheck.Problem.EMAIL_EMPTY in liveProblems || RelayInputCheck.Problem.EMAIL_FORMAT in liveProblems,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = password, onValueChange = { password = it; touched = true; RelayRuntime.clearVerify() },
                label = { Text(stringResource(R.string.relay_password)) }, singleLine = true,
                visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
                trailingIcon = {
                    TextButton(onClick = { showPw = !showPw }, modifier = Modifier.minTouch()) {
                        Text(stringResource(if (showPw) R.string.relay_pw_hide else R.string.relay_pw_show))
                    }
                },
                // 다시 로그인이 필요할 때는 '저장돼 있어요' 대신 해야 할 일을 보인다(저장된 비밀번호는 이미 거부된 값이다).
                supportingText = when {
                    sum?.needsRelogin == true && password.isEmpty() -> ({ Text(stringResource(R.string.relay_password_relogin)) })
                    sum?.hasPassword == true && password.isEmpty() -> ({ Text(stringResource(R.string.relay_password_saved)) })
                    else -> null
                },
                isError = RelayInputCheck.Problem.PASSWORD_SHORT in liveProblems || RelayInputCheck.Problem.PASSWORD_LONG in liveProblems,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = apiKey, onValueChange = { apiKey = it; touched = true; RelayRuntime.clearVerify() },
                label = { Text(stringResource(R.string.relay_apikey)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None), // 긴 키는 [붙여넣기]로 넣는다. 맞게 넣었는지 보이도록 가리지 않는다.
                supportingText = {
                    val clean = RelayInputCheck.cleanKey(apiKey)
                    Text(
                        when {
                            clean.isNotEmpty() -> stringResource(
                                if (clean.startsWith("AIza")) R.string.relay_key_count else R.string.relay_key_count_bad_prefix, clean.length,
                            )
                            !sum?.apiKeyHint.isNullOrEmpty() -> stringResource(R.string.relay_apikey_saved, sum!!.apiKeyHint)
                            else -> stringResource(R.string.relay_apikey_help)
                        },
                    )
                },
                isError = RelayInputCheck.Problem.KEY_EMPTY in liveProblems || RelayInputCheck.Problem.KEY_FORMAT in liveProblems,
                trailingIcon = {
                    TextButton(onClick = {
                        val t = pasteText(ctx)
                        if (t.isNullOrBlank()) pasteEmpty = true else { apiKey = RelayInputCheck.cleanKey(t); touched = true; pasteEmpty = false; RelayRuntime.clearVerify() }
                    }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.relay_paste)) }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (pasteEmpty) Text(stringResource(R.string.relay_paste_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            for (p in liveProblems) Text(problemText(p), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { touched = true; if (problemsOf(email, password, apiKey, sum).isEmpty()) RelayRuntime.verifyAndSave(ctx, email, password, apiKey) },
                    enabled = verify != RelayRuntime.Verify.Working, modifier = Modifier.minTouch(),
                ) { Text(stringResource(if (verify == RelayRuntime.Verify.Working) R.string.relay_verifying else R.string.relay_verify)) }
            }
            when (verify) {
                RelayRuntime.Verify.Ok -> Text(stringResource(R.string.relay_verify_ok), style = MaterialTheme.typography.bodyMedium)
                is RelayRuntime.Verify.Failed -> Text(verify.reason.userMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                RelayRuntime.Verify.StoreError -> Text(stringResource(R.string.relay_store_error), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                else -> {}
            }

            // 현재 상태
            Text(stringResource(R.string.relay_state_label), style = MaterialTheme.typography.labelMedium)
            Text(stateText(sum), style = MaterialTheme.typography.bodyMedium)

            // 사용 스위치(설정이 끝난 뒤에만 켤 수 있다. 끝나면 기본 켜짐)
            val canSwitch = sum?.configured == true && sum.verified
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.relay_enable_switch), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Switch(checked = canSwitch && sum?.enabled == true, enabled = canSwitch, onCheckedChange = { RelayRuntime.setEnabled(ctx, it) })
            }

            // 월 사용량(소형)
            val st = RelayRuntime.status.usage
            val count = st?.count ?: sum?.usageCount
            val bytes = st?.bytes ?: sum?.usageBytes
            if (count != null && bytes != null && sum?.verified == true) {
                val nf = NumberFormat.getIntegerInstance(Locale.KOREA)
                Text(stringResource(R.string.relay_usage, nf.format(count), megabytes(bytes)), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.relay_usage_note), style = MaterialTheme.typography.bodyMedium)
            }

            Text(stringResource(R.string.relay_security_note), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.relay_battery_note), style = MaterialTheme.typography.bodyMedium)
            if (sum?.configured == true) {
                OutlinedButton(onClick = { confirmForget = true }, modifier = Modifier.minTouch()) {
                    Text(stringResource(R.string.relay_forget))
                }
                if (confirmForget) {
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { confirmForget = false },
                        title = { Text(stringResource(R.string.relay_forget)) },
                        text = { Text(stringResource(R.string.relay_forget_confirm)) },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = { confirmForget = false; RelayRuntime.forget(ctx); email = ""; password = ""; apiKey = "" }) { Text(stringResource(R.string.relay_forget)) }
                        },
                        dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmForget = false }) { Text(stringResource(android.R.string.cancel)) } },
                    )
                }
            }
        }
    }
}

/** 입력이 비어 있어도 이미 저장된 값이 있으면 그 값을 쓰므로 문제로 보지 않는다. */
private fun problemsOf(email: String, password: String, key: String, sum: RelayRuntime.Summary?): List<RelayInputCheck.Problem> = listOfNotNull(
    (if (email.isBlank() && !sum?.email.isNullOrEmpty()) null else RelayInputCheck.email(email)),
    (if (password.isEmpty() && sum?.hasPassword == true) null else RelayInputCheck.password(password)),
    (if (key.isBlank() && !sum?.apiKeyHint.isNullOrEmpty()) null else RelayInputCheck.apiKey(key)),
)

@Composable
private fun problemText(p: RelayInputCheck.Problem): String = stringResource(
    when (p) {
        RelayInputCheck.Problem.EMAIL_EMPTY -> R.string.relay_err_email_empty
        RelayInputCheck.Problem.EMAIL_FORMAT -> R.string.relay_err_email_format
        RelayInputCheck.Problem.PASSWORD_SHORT -> R.string.relay_err_password_short
        RelayInputCheck.Problem.PASSWORD_LONG -> R.string.relay_err_password_long
        RelayInputCheck.Problem.KEY_EMPTY -> R.string.relay_err_key_empty
        RelayInputCheck.Problem.KEY_FORMAT -> R.string.relay_err_key_format
    },
)

@Composable
private fun stateText(sum: RelayRuntime.Summary?): String {
    val phase = RelayRuntime.status.phase
    val id = when {
        sum == null || !sum.configured || !sum.verified -> R.string.relay_state_unset
        sum.needsRelogin || phase == RelayPhase.NEEDS_LOGIN -> R.string.relay_state_relogin
        !sum.enabled -> R.string.relay_state_off
        !LinkRuntime.running -> R.string.relay_state_service_off
        else -> when (phase) {
            RelayPhase.QUOTA -> R.string.relay_state_quota
            RelayPhase.NO_INTERNET -> R.string.relay_state_nonet
            RelayPhase.SERVER_ERROR -> R.string.relay_state_server
            RelayPhase.RATE_LIMITED -> R.string.relay_state_rate_limited
            RelayPhase.ACCESS_DENIED -> R.string.relay_state_denied
            RelayPhase.CONNECTING -> R.string.relay_state_connecting
            RelayPhase.RUNNING -> R.string.relay_state_running
            else -> R.string.relay_state_ready
        }
    }
    return stringResource(id)
}

private fun megabytes(b: Long): String = String.format(Locale.KOREA, "%.1fMB", b / 1_000_000.0)

private fun pasteText(ctx: Context): String? {
    val cm = ctx.getSystemService(ClipboardManager::class.java)
    return cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
}
