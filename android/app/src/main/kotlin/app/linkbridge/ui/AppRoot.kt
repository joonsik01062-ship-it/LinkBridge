package app.linkbridge.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material.icons.filled.Build
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.vector.ImageVector
import app.linkbridge.R

private enum class Tab(val label: Int, val icon: ImageVector) {
    DEVICES(R.string.tab_devices, Icons.Filled.Phone),
    TRANSFER(R.string.tab_transfer, Icons.AutoMirrored.Filled.Send),
    TOOLS(R.string.tab_tools, Icons.Filled.Build),
    SETTINGS(R.string.tab_settings, Icons.Filled.Settings),
}

/** 하단 탭 3개(기기 / 전송 / 설정). 실험 화면은 설정 탭 안에서 연다. */
@Composable
fun AppRoot() {
    var tab by rememberSaveable { mutableStateOf(Tab.DEVICES) }
    var inExperiment by rememberSaveable { mutableStateOf(false) }
    var inBattery by rememberSaveable { mutableStateOf(false) }
    // 입력 칸과 결과 로그는 탭을 옮겨도 남도록 여기서 들고 있는다(서버·광고는 화면을 나가면 꺼진다).
    val exp = rememberSaveable(saver = ExperimentState.Saver) { ExperimentState() }

    BackHandler(enabled = inExperiment) { inExperiment = false }

    if (inBattery) {
        Scaffold { padding -> Box(Modifier.padding(padding)) { BatteryScreen(onBack = { inBattery = false }) } }
        return
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t; if (t != Tab.SETTINGS) inExperiment = false },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(stringResource(t.label)) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (tab) {
                Tab.DEVICES -> DevicesScreen(onOpenBattery = { inBattery = true })
                Tab.TRANSFER -> TransferScreen()
                Tab.TOOLS -> ToolsScreen()
                Tab.SETTINGS ->
                    if (inExperiment) ExperimentScreen(state = exp, onBack = { inExperiment = false })
                    else SettingsScreen(onOpenExperiment = { inExperiment = true }, onOpenBattery = { inBattery = true })
            }
        }
    }
}
