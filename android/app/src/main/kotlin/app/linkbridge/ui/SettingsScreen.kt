package app.linkbridge.ui

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R

@Composable
fun SettingsScreen(onOpenExperiment: () -> Unit) {
    LazyColumn(
        Modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { Text(stringResource(R.string.settings_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 16.dp)) }
        item { Text(stringResource(R.string.settings_features), style = MaterialTheme.typography.titleMedium) }
        items(Features.all, key = { it.id }) { FeatureRow(it) }
        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
        item { Text(stringResource(R.string.settings_dev), style = MaterialTheme.typography.titleMedium) }
        item {
            Card(Modifier.fillMaxWidth().clickable(onClick = onOpenExperiment)) {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.settings_experiment), style = MaterialTheme.typography.bodyLarge)
                    Text(stringResource(R.string.settings_experiment_desc), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/**
 * 기능 스위치 한 줄. [FeatureSpec.available]이 false이면 비활성 + '준비 중'(동작하는 척 하지 않음).
 * true가 되면 켤 때 그 기능의 권한만 요청하고, 허용돼야 켜진다.
 */
@Composable
private fun FeatureRow(f: FeatureSpec) {
    val ctx = LocalContext.current
    val request = rememberPermissionRequester()
    var checked by remember { mutableStateOf(false) }
    var tick by remember { mutableIntStateOf(0) }
    val perms = f.permissions(Build.VERSION.SDK_INT)
    val permsGranted = run { tick; ctx.hasPermissions(perms) } // 권한 대화상자 뒤 다시 읽기
    val permText = when {
        f.special != SpecialAccess.NONE -> R.string.perm_special
        perms.isEmpty() -> R.string.perm_none
        permsGranted -> R.string.perm_granted
        else -> R.string.perm_needed
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(f.title), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(f.desc), style = MaterialTheme.typography.bodySmall)
                val extra = if (f.lanOnly) " · ${stringResource(R.string.lan_only)}" else ""
                Text(
                    stringResource(R.string.perm_status_label, stringResource(permText)) + extra,
                    style = MaterialTheme.typography.labelSmall,
                )
                if (!f.available) {
                    Text(stringResource(R.string.not_ready), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            Switch(
                checked = checked,
                enabled = f.available,
                onCheckedChange = { on ->
                    if (!on) checked = false
                    else request(perms) { granted -> checked = granted; tick++ }
                },
            )
        }
    }
}
