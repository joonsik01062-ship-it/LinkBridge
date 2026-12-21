package app.linkbridge.ui.tools

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.linkbridge.ui.minTouch

/**
 * 되돌릴 수 없는 지우기 단추: 누르면 바로 지우지 않고 확인창을 먼저 띄운다([label]로 이름을 정확히 말한다).
 * 자기 상태를 가지므로 목록 안에서 줄마다 써도 된다.
 */
@Composable
fun ConfirmButton(
    label: String,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    outlined: Boolean = false,
    onConfirm: () -> Unit,
) {
    var ask by remember { mutableStateOf(false) }
    if (outlined) OutlinedButton(onClick = { ask = true }, enabled = enabled, modifier = modifier.minTouch()) { Text(label) }
    else TextButton(onClick = { ask = true }, enabled = enabled, modifier = modifier.minTouch()) { Text(label) }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = { TextButton(onClick = { ask = false; onConfirm() }, modifier = Modifier.minTouch()) { Text(label) } },
            dismissButton = { TextButton(onClick = { ask = false }, modifier = Modifier.minTouch()) { Text("취소") } },
        )
    }
}
