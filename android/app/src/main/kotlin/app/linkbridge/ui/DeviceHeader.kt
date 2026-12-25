package app.linkbridge.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.core.DeviceChoice
import app.linkbridge.link.AudioCastPlayer
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.ScreenViewer
import app.linkbridge.link.UniInput

/** 다리 모양 로고(벡터 한 장). 앱 아이콘과 같은 그림이다. */
@Composable
fun LbLogo(size: androidx.compose.ui.unit.Dp = 32.dp) {
    androidx.compose.foundation.Image(painterResource(R.drawable.ic_logo_bridge), contentDescription = null, modifier = Modifier.size(size))
}

/** 지금 끊어야 하는 세션 이름들(화면 보기·폰 이동·소리 받기). 비어 있으면 기기를 바로 바꿔도 된다. */
private fun activeSessions(): List<String> = buildList {
    if (ScreenViewer.active) add("노트북 화면 보기")
    if ((UniInput.ui.phase != UniInput.Phase.IDLE)) add("노트북 키보드로 폰 쓰기")
    if (AudioCastPlayer.ui.phase != AudioCastPlayer.Phase.IDLE) add("소리 받기")
}

private fun endSessions(ctx: android.content.Context) {
    if (ScreenViewer.active) ScreenViewer.stop()
    if ((UniInput.ui.phase != UniInput.Phase.IDLE)) UniInput.userStop(ctx)
    if (AudioCastPlayer.ui.phase != AudioCastPlayer.Phase.IDLE) AudioCastPlayer.stop()
}

/**
 * 조종·도구 탭 공통 머리줄: [로고] 현재 노트북 이름 + 연결 상태 한 줄 + [기기 변경].
 * 등록된 노트북이 2대 이상이면 [기기 변경]이 고르는 목록을 열고, 0~1대면 [기기 추가/관리]가 되어 연결 탭([onManage])으로 간다.
 * 고른 기기는 저장되고, 조종·도구·화면 보기·웹 조작 등이 모두 그 기기를 향한다(LinkRuntime.reachable). 세션이 진행 중이면 끊을지 먼저 묻는다.
 */
@Composable
fun DeviceHeader(onManage: () -> Unit) {
    val ctx = LocalContext.current
    val registered = LinkRuntime.registered()
    val all = LinkRuntime.reachableAll()
    val curId = DeviceChoice.current(LinkRuntime.resolvedDevice(), all.map { it.deviceId }, registered.map { it.deviceId })
    val cur = registered.firstOrNull { it.deviceId == curId }
    val reach = all.firstOrNull { it.deviceId == curId }
    val count = registered.size
    val choose = DeviceChoice.action(count) == DeviceChoice.Action.CHOOSE
    var showPicker by rememberSaveable { mutableStateOf(false) }
    var pending by remember { mutableStateOf<String?>(null) }

    val title = cur?.name ?: "노트북 없음"
    val state = when {
        cur != null -> DeviceChoice.stateText(reach != null, reach?.viaRelay == true)
        app.linkbridge.link.LinkPrefs.hasPeers(ctx) -> "연결 확인 중"
        else -> "등록된 노트북이 없어요"
    }
    val ok = reach != null

    BoxWithConstraints(Modifier.fillMaxWidth().background(LB.Bg).statusBarsPadding()) {
        val narrow = maxWidth < 340.dp
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = LB.PagePad, vertical = LB.GapSm),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!narrow) LbLogo(32.dp)
            Column(Modifier.weight(1f).semantics { contentDescription = "현재 노트북 $title, $state" }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).background(if (ok) LB.Accent else LB.LineStrong, CircleShape))
                    Text(state, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            OutlinedButton(
                onClick = { if (choose) showPicker = true else onManage() },
                modifier = Modifier.heightIn(min = LB.Touch).widthIn(min = 72.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            ) { Text(DeviceChoice.buttonLabel(count), maxLines = 1, softWrap = false) }
        }
    }

    fun apply(id: String) {
        endSessions(ctx)
        LinkRuntime.selectDevice(ctx, id)
        val name = registered.firstOrNull { it.deviceId == id }?.name.orEmpty()
        Toast.makeText(ctx, "이제 '$name'(으)로 보내요", Toast.LENGTH_SHORT).show()
    }

    if (showPicker) {
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text("연결할 노트북 고르기") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("조종·도구·화면 보기·웹 조작이 고른 노트북으로 가요.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for (d in registered) {
                        val r = all.firstOrNull { it.deviceId == d.deviceId }
                        val isCur = d.deviceId == curId
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .border(1.dp, if (isCur) LB.Accent else LB.Line, MaterialTheme.shapes.medium)
                                .clickable(role = Role.RadioButton) {
                                    showPicker = false
                                    if (isCur) return@clickable
                                    if (DeviceChoice.needsConfirm(activeSessions().isNotEmpty(), curId, d.deviceId)) pending = d.deviceId else apply(d.deviceId)
                                }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(Modifier.size(10.dp).background(if (r != null) LB.Accent else LB.LineStrong, CircleShape))
                            Column(Modifier.weight(1f)) {
                                Text(d.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(DeviceChoice.stateText(r != null, r?.viaRelay == true), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (isCur) Text("현재", style = MaterialTheme.typography.labelMedium, color = LB.Accent, maxLines = 1)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showPicker = false; onManage() }, modifier = Modifier.heightIn(min = LB.Touch)) { Text("기기 추가/관리", maxLines = 1) } },
            dismissButton = { TextButton(onClick = { showPicker = false }, modifier = Modifier.heightIn(min = LB.Touch)) { Text("닫기") } },
        )
    }

    val p = pending
    if (p != null) {
        val name = registered.firstOrNull { it.deviceId == p }?.name.orEmpty()
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("진행 중인 걸 끝내고 바꿀까요?") },
            text = { Text("지금 ${activeSessions().joinToString(", ")}이(가) 켜져 있어요. '$name'(으)로 바꾸려면 먼저 끝내야 해요.") },
            confirmButton = { TextButton(onClick = { pending = null; apply(p) }, modifier = Modifier.heightIn(min = LB.Touch)) { Text("끝내고 바꾸기", maxLines = 1) } },
            dismissButton = { TextButton(onClick = { pending = null }, modifier = Modifier.heightIn(min = LB.Touch)) { Text("취소") } },
        )
    }
}
