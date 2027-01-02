package app.linkbridge.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material.icons.filled.Build
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.ui.unit.dp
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
    CONTROL(R.string.tab_transfer, Icons.Filled.PlayArrow),
    TOOLS(R.string.tab_tools, Icons.Filled.Build),
    SETTINGS(R.string.tab_settings, Icons.Filled.Settings),
}

/** 다른 화면(화면 보기 링 등)이 앱의 탭을 바꿔 달라고 요청하는 곳. */
object AppNav {
    var requestTools by mutableStateOf(false)
    /** 도구 탭 안의 목적지([app.linkbridge.core.ToolDeck.route]의 값, ""=덱 첫 화면). [openTools]로만 정한다. */
    var toolsTarget by mutableStateOf<String?>(null)
    fun openTools(target: String = "") { toolsTarget = target; requestTools = true }
    /** 찾기 상자 등에서 다른 하단 탭으로 가 달라는 요청([app.linkbridge.core.NavTargets]의 탭 이름). */
    var requestTab by mutableStateOf<String?>(null)
}

/** 하단 탭 4개(연결 / 조종 / 도구 / 설정). */
@Composable
fun AppRoot() {
    var tab by rememberSaveable { mutableStateOf(Tab.DEVICES) }
    var inBattery by rememberSaveable { mutableStateOf(false) }

    androidx.compose.runtime.LaunchedEffect(AppNav.requestTools) {
        if (AppNav.requestTools) { tab = Tab.TOOLS; inBattery = false; AppNav.requestTools = false }
    }
    androidx.compose.runtime.LaunchedEffect(AppNav.requestTab) {
        val t = when (AppNav.requestTab) {
            app.linkbridge.core.NavTargets.DEVICES -> Tab.DEVICES
            app.linkbridge.core.NavTargets.CONTROL -> Tab.CONTROL
            app.linkbridge.core.NavTargets.TOOLS -> Tab.TOOLS
            app.linkbridge.core.NavTargets.SETTINGS -> Tab.SETTINGS
            else -> null
        }
        if (t != null) { tab = t; inBattery = false }
        AppNav.requestTab = null
    }

    if (inBattery) {
        Scaffold { padding -> Box(Modifier.padding(padding)) { BatteryScreen(onBack = { inBattery = false }) } }
        return
    }

    Scaffold(
        containerColor = LB.Bg,
        // 조종·도구 탭 공통 머리줄: 현재 노트북 · 연결 상태 · [기기 변경](1대면 [기기 추가/관리] → 연결 탭)
        topBar = { if (tab == Tab.CONTROL || tab == Tab.TOOLS) DeviceHeader(onManage = { tab = Tab.DEVICES }) },
        bottomBar = {
            NavigationBar(containerColor = LB.Surface, contentColor = LB.Text, tonalElevation = 0.dp) {
                for (t in Tab.entries) {
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Icon(t.icon, contentDescription = null) },
                        label = { Text(stringResource(t.label), maxLines = 1) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = LB.Accent, selectedTextColor = LB.Accent, indicatorColor = LB.AccentSoft,
                            unselectedIconColor = LB.TextMuted, unselectedTextColor = LB.TextMuted,
                        ),
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding)) {
            // 도구에서 켠 센서·마이크 기능은 다른 탭에서도 계속 돌고, 여기에 늘 보인다(눌러서 끈다). 몰래 돌지 않게.
            val live = LiveMarks.active.isNotEmpty()
            if (tab != Tab.TOOLS && live) LiveStrip(onOpen = { AppNav.openTools(it) })
            if (tab == Tab.TOOLS || live) Box(if (tab == Tab.TOOLS) Modifier.weight(1f) else Modifier) { ToolsScreen(visible = tab == Tab.TOOLS) }
            if (tab != Tab.TOOLS) Box(Modifier.weight(1f)) { when (tab) {
                Tab.DEVICES -> DevicesScreen(onOpenBattery = { inBattery = true })
                Tab.CONTROL -> ControlScreen()
                Tab.TOOLS -> Unit
                Tab.SETTINGS -> SettingsScreen(onOpenBattery = { inBattery = true })
            } }
        }
    }
}
