package app.linkbridge.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.linkbridge.R
import app.linkbridge.link.HandleOverlay
import app.linkbridge.link.HandlePrefs

/** 앱을 처음 켤 때 한 번: 옆 손잡이에 필요한 두 가지 허용(다른 앱 위에 표시 · 접근성)을 한꺼번에 안내한다. 나중에 설정 카드에서도 할 수 있다. */
@Composable
fun PermissionOnboarding() {
    val ctx = LocalContext.current
    var show by remember { mutableStateOf(!HandlePrefs.onboarded(ctx)) }
    if (!show) return
    fun close() { HandlePrefs.setOnboarded(ctx); show = false }
    AlertDialog(
        onDismissRequest = { close() },
        title = { Text(stringResource(R.string.onb_title)) },
        text = {
            Column {
                Text(stringResource(R.string.onb_body))
                OutlinedButton(onClick = { HandleOverlay.openPermissionSettings(ctx) }, modifier = Modifier.minTouch()) { Text(stringResource(R.string.onb_overlay)) }
                OutlinedButton(
                    onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                    modifier = Modifier.minTouch(),
                ) { Text(stringResource(R.string.onb_access)) }
                Text(stringResource(R.string.onb_after))
            }
        },
        confirmButton = { TextButton(onClick = { close() }) { Text(stringResource(R.string.onb_done)) } },
    )
}
