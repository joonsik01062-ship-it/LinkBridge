package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import app.linkbridge.core.FeatureAvailability
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.core.AudioCastMessages
import app.linkbridge.core.CmdMessages
import app.linkbridge.core.LayoutMessages
import app.linkbridge.core.WebMessages
import app.linkbridge.link.LinkRuntime

private const val SCREEN_SWITCH = LaptopLabels.SCREEN

private const val CONTROL_HELP = "• [마우스]는 폰을 터치패드로, [노트북 화면]은 노트북 화면을 보면서, [파일 보내기]는 사진·파일을 골라 노트북으로 보내요.\n" +
    "• [🎤 말로 조작]은 폰을 내려놓고 “구글 열어서 유튜브 검색”처럼 말하면 바로 해요. 한 번 켜면 끌 때까지 앱 안에서 계속 듣고, 앱에서 나가면 마이크를 놓아요. 노트북 앱 [${LaptopLabels.TAB_CONTROL}]에서 '${LaptopLabels.VOICE}'을 켜야 해요.\n" +
    "• [눕히면 마우스]를 켜면 폰을 책상에 눕힐 때 저절로 마우스가 열리고, 들면 돌아와요.\n" +
    "• 마우스·화면 안의 둥근 [기능] 버튼(링)에는 노트북을 만지는 동안 바로 누르는 것만 있어요. 웹 페이지·글과 명령·창 카드·미래 도구·폰 쓰기는 [도구] 탭의 [조종]에 있어요.\n" +
    "• 링은 화면 옆에 펼쳐져요: 화면·창 / 글자·복사 / 마우스 / 미래 / 소리. 손가락을 대고 위아래로 돌리고, 누르면 그 안의 작은 기능이 나와요.\n" +
    "• 마우스 손동작: 밀기=커서, 톡=클릭, 두 손가락 톡=오른쪽 클릭, 두 손가락 밀기=위아래, 길게 눌렀다 밀기=끌기.\n" +
    "• [기능]이 있던 자리는 [✕ 닫기](안쪽에서는 [← 뒤로]), 노트북 화면 보기를 끝낼 때는 [기능]을 누르고 [나가기]를 눌러요. 핸드폰 마우스는 왼쪽 위 [← 나가기]예요. 아래 구석의 ● 숫자는 노트북까지 왕복 시간이에요.\n" +
    "• 회색 항목은 지금 못 쓴다는 뜻이고 누르면 이유가 나와요. 처음에는 노트북 앱에서 허용 스위치가 모두 꺼져 있어요.\n" +
    "• 같은 Wi-Fi로 직접 연결돼 있어야 해요(인터넷으로만 연결되면 조종은 안 돼요)."

/**
 * "조종" 탭: 연결 상태 한 줄 + 큰 버튼 넷([마우스]·[노트북 화면]·[말로 조작]·[파일 보내기]), [눕히면 마우스] 스위치와 동작 중 배너만 둔다.
 * 마우스·키보드·화면 나누기·창 목록·웹·명령, 미래(미래 터치·공중 마우스·폰으로 가리키기·카메라 손짓·미래 도구), 소리·통합 입력(폰 이동)·내 폰 보여 주기는 모두 화면 안의 링에 있다([ControlFeatures]).
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ControlScreen() {
    val ctx = LocalContext.current
    val reach = LinkRuntime.reachable()
    val direct = reach.firstOrNull { !it.viaRelay }
    // 화면 열기 대상: 화면 보기를 지원하는 직접 연결 노트북 → 없으면 조작만 되는(터치패드) 노트북.
    val viewer = reach.firstOrNull { !it.viaRelay && LinkRuntime.screenSupport(it.deviceId).first }
    val pad = reach.firstOrNull { !it.viaRelay && LinkRuntime.screenSupport(it.deviceId).second }
    val target = viewer ?: pad
    fun offReason(deviceId: String?) = FeatureAvailability.offText(
        SCREEN_SWITCH, LaptopLabels.TAB_CONTROL,
        when (deviceId?.let { LinkRuntime.peerPlatform(it) }) {
            app.linkbridge.core.Platform.MACOS -> "맥"
            app.linkbridge.core.Platform.WINDOWS -> "윈도"
            else -> ""
        },
    )
    val status = when {
        direct != null -> "같은 Wi-Fi로 직접 연결됨" // 노트북 이름은 위쪽 머리줄(DeviceHeader)에 있다
        reach.isNotEmpty() -> "인터넷으로만 연결됨"
        else -> "연결된 노트북이 없어요"
    }
    val reason: String? = when {
        target != null -> null
        direct != null -> offReason(direct.deviceId)
        reach.isNotEmpty() -> "조종은 같은 Wi-Fi에서만 돼요. 노트북과 같은 Wi-Fi에 연결해 주세요."
        else -> "먼저 [연결] 탭에서 노트북을 연결해 주세요."
    }

    HubPage("조종", help = CONTROL_HELP) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(if (direct != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape))
            Text(status, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        val viewerOn = rememberViewerActive() // 상태로 읽어 세션이 끝나면 글자·활성이 바로 돌아온다
        fun tell(text: String) = android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_LONG).show()
        fun busy() = tell(ctx.getString(R.string.screenview_busy))
        // 연결돼 있으면 항상 누를 수 있다: 열 수 없으면 눌렀을 때 이유를 한 문장으로 보여 준다(허용 스위치를 켠 직후 회색으로 막히지 않게).
        BigButton(stringResource(R.string.control_btn_mouse), enabled = reach.isNotEmpty()) {
            val d = pad
            if (busyNow()) busy()
            else if (d != null) ctx.startActivity(app.linkbridge.TouchpadActivity.intent(ctx, d.deviceId))
            else tell(reason ?: offReason(direct?.deviceId))
        }
        FlatMouseSwitch()
        BigButton(ControlTools.screenButtonLabel(viewerOn), enabled = ControlTools.screenButtonEnabled(viewerOn, reach.isNotEmpty())) {
            // 눌린 순간의 세션 상태로 정한다(낡은 값으로 돌아가기를 보내 첫 클릭이 먹통이 되지 않게).
            when (ControlTools.screenAction(app.linkbridge.link.ScreenViewer.active, viewer != null)) {
                ControlTools.ScreenAction.RESUME -> ctx.startActivity(app.linkbridge.ScreenViewerActivity.resumeIntent(ctx))
                ControlTools.ScreenAction.START_VIEWER ->
                    if (busyNow()) busy() else viewer?.let { ctx.startActivity(app.linkbridge.ScreenViewerActivity.intent(ctx, it.deviceId, true)) }
                ControlTools.ScreenAction.NONE -> tell(reason ?: if (pad != null) ctx.getString(R.string.control_no_view) else offReason(direct?.deviceId))
            }
        }
        // 말로 조작은 연결이 안 돼 있어도 열린다(무엇을 해야 하는지 그 화면이 알려 준다).
        val voice = app.linkbridge.ui.voice.VoiceControl.ui
        BigButton(if (voice.on) "🎤 말로 조작 (듣는 중)" else "🎤 말로 조작", enabled = true, desc = "폰을 내려놓고 말로 시켜요. 예: “구글 열어서 유튜브 검색”") { ctx.startActivity(app.linkbridge.VoiceActivity.intent(ctx)) }
        // 파일은 화면 세션과 무관하다. 연결 안 됨 같은 이유는 보내기 창이 알려 준다.
        BigButton(stringResource(R.string.transfer_send_file), enabled = true) {
            if (!app.linkbridge.link.LinkPrefs.hasPeers(ctx)) tell(ctx.getString(R.string.handoff_no_peers))
            else ctx.startActivity(android.content.Intent(ctx, app.linkbridge.ShareReceiverActivity::class.java).setAction(app.linkbridge.ShareReceiverActivity.ACTION_PICK_FILES))
        }
        if (reason != null) Text(reason, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        else Text(stringResource(R.string.control_ring_hint), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // 방금 화면 보기가 왜 끝났는지 한 줄(유예 만료·와이파이 끊김·노트북이 끝냄 등). 사용자가 직접 닫은 경우는 없다.
        val endNote = if (!viewerOn && System.currentTimeMillis() - app.linkbridge.link.ScreenViewer.lastEndAtMs < 10 * 60_000L) app.linkbridge.core.ScreenGrace.endText(app.linkbridge.link.ScreenViewer.lastEndReason) else null
        if (endNote != null) Text(endNote, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // 화면 열기가 안 되는 노트북이어도 바로가기 칩은 두지 않는다. 쓸 수 있는 조종 기능은 도구 탭 '조종' 구역에 있다.
        if (target == null && direct != null) TextButton(onClick = { AppNav.openTools(app.linkbridge.core.ToolDeck.zoneTarget(app.linkbridge.core.ToolDeck.Zone.CONTROL)) }, modifier = Modifier.minTouch()) { Text("도구 탭 > 조종에서 쓸 수 있는 기능 보기", maxLines = 2) }
        RunningBanner()
    }
}

@Composable
private fun BigButton(label: String, enabled: Boolean, desc: String? = null, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, style = MaterialTheme.typography.titleLarge, maxLines = 2)
            if (desc != null) Text(desc, style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

/** '눕히면 마우스' 스위치: 미래 도구 화면의 것과 같은 값이라 어느 쪽에서 바꿔도 함께 바뀐다. 앱 안 어느 화면에서나 동작한다. */
@Composable
private fun FlatMouseSwitch() {
    val c = app.linkbridge.ui.future.FxRuntime.controller()
    val able = c.sensors.hasAccel
    val voiceOn = app.linkbridge.ui.voice.VoiceControl.ui.on
    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.toggleable(value = c.autoOn, enabled = able, role = androidx.compose.ui.semantics.Role.Switch) { c.userSet("auto", it) }
                .fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text("눕히면 마우스", style = MaterialTheme.typography.titleMedium)
                Text(
                    when {
                        !able -> "이 폰에는 기울기 센서가 없어 쓸 수 없어요."
                        c.autoOn && voiceOn -> "켜져 있어요. 지금은 말로 조작 중이라 눕혀도 마우스로 바뀌지 않아요."
                        c.autoOn -> "켜져 있어요. 폰을 책상에 눕히면 마우스가 되고, 들면 돌아와요."
                        else -> "켜면 폰을 책상에 눕힐 때 마우스가 되고, 들면 돌아와요."
                    },
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            androidx.compose.material3.Switch(checked = c.autoOn, onCheckedChange = null, enabled = able)
        }
    }
}

/** 지금 돌고 있는 조종·소리 세션이 있으면 카드를 접어 두어도 보이는 안내와 끄는 버튼(보이지 않는 곳에서 계속 도는 일을 막는다). */
@Composable
private fun RunningBanner() {
    val ctx = LocalContext.current
    val uni = app.linkbridge.link.UniInput.ui
    val audio = app.linkbridge.link.AudioCastPlayer.ui
    val uniOn = uni.phase == app.linkbridge.link.UniInput.Phase.ACTIVE
    val audioOn = audio.phase != app.linkbridge.link.AudioCastPlayer.Phase.IDLE
    if (!uniOn && !audioOn) return
    // 위험 동작을 바로 끄는 안전 기능: 한 줄 상태 배너(● 문구 + 끄기 버튼 하나)로만 둔다.
    Card(Modifier.fillMaxWidth(), colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            if (uniOn) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("● 노트북이 이 폰을 조작 중", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                TextButton(onClick = { app.linkbridge.link.UniInput.userStop(ctx) }, modifier = Modifier.minTouch()) { Text("중단", maxLines = 1, softWrap = false) }
            }
            if (audioOn) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("● 노트북 소리 받는 중", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
                TextButton(onClick = { app.linkbridge.link.AudioCastPlayer.stop() }, modifier = Modifier.minTouch()) { Text("끄기", maxLines = 1, softWrap = false) }
            }
        }
    }
}

/**
 * 미래 · 제스처·센서 카드: 핸드폰 마우스 화면 위에서 켜는 미래 터치 모드의 설정(미래 민감도·기울기·세 손가락·흔들기)을 여기서 미리 고르고, 제스처 목록과 카메라 안내를 보고,
 * 바로 핸드폰 마우스를 연다. 값은 핸드폰 마우스와 같은 저장소("touchpad")에 써서 다음에 마우스 화면을 열 때 적용된다.
 * 켜고 끄기와 카메라 손짓은 안전을 위해 마우스 화면 안에서 직접 해야 한다(켜면 항상 잠금으로 시작, 카메라는 켤 때마다 확인창).
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun FutureTouchGuideCard() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("touchpad", android.content.Context.MODE_PRIVATE) }
    var sens by remember { mutableStateOf(prefs.getInt("ft_sens", 3).coerceIn(1, 5)) }
    var tilt by remember { mutableStateOf(prefs.getInt("ft_tilt", 0).coerceIn(0, 2)) }
    var swipe by remember { mutableStateOf(prefs.getInt("ft_swipe3", 0).coerceIn(0, 1)) }
    var shake by remember { mutableStateOf(prefs.getInt("ft_shake", 0).coerceIn(0, 1)) }
    val direct = LinkRuntime.reachable().firstOrNull { !it.viaRelay && LinkRuntime.screenSupport(it.deviceId).second }
    val tilts = app.linkbridge.core.FtTiltMode.values()
    val swipes = app.linkbridge.core.FtSwipe3Map.values()
    val shakes = app.linkbridge.core.FtShakeMap.values()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("미래 터치는 여러 손가락 제스처·기울기·흔들기로 조종하는 미래 모드예요(손가락 커서 이동·속도는 마우스 쪽이에요). 켜는 곳은 핸드폰 마우스 화면의 둥근 [기능] 버튼(링) > 미래 > 기울기·흔들기 > [미래 터치]이고, 켜면 항상 잠금으로 시작해요. 아래 값은 다음에 마우스 화면을 열 때 적용돼요.", style = MaterialTheme.typography.bodyMedium)
            Text("미래 민감도 (1 낮음 ~ 5 높음, 커서 속도와는 별개)", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (v in 1..5) androidx.compose.material3.FilterChip(selected = sens == v, onClick = { sens = v; prefs.edit().putInt("ft_sens", v).apply() }, label = { Text("$v") }, modifier = Modifier.minTouch())
            }
            Text("폰 기울이기", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in tilts) androidx.compose.material3.FilterChip(selected = tilt == m.ordinal, onClick = { tilt = m.ordinal; prefs.edit().putInt("ft_tilt", m.ordinal).apply() }, label = { Text(m.label) }, modifier = Modifier.minTouch())
            }
            Text("세 손가락 좌우 밀기", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in swipes) androidx.compose.material3.FilterChip(selected = swipe == m.ordinal, onClick = { swipe = m.ordinal; prefs.edit().putInt("ft_swipe3", m.ordinal).apply() }, label = { Text(m.label) }, modifier = Modifier.minTouch())
            }
            Text("폰 흔들기", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in shakes) androidx.compose.material3.FilterChip(selected = shake == m.ordinal, onClick = { shake = m.ordinal; prefs.edit().putInt("ft_shake", m.ordinal).apply() }, label = { Text(m.label) }, modifier = Modifier.minTouch())
            }
            HubDesc(
                "• 두 손가락 벌리기/모으기: 커서 아래 창 확대/축소\n• 세 손가락 좌우 밀기: 위에서 고른 동작\n• 네 손가락 모으기: 원래 크기, 펼치기: 전체 화면\n" +
                    "• 기울기: 끔·스크롤·커서 (링 > 미래 > 기울기·흔들기 > [기울기 맞추기]로 기준 자세 설정)\n• 흔들기: 위에서 고른 동작\n• 폰 가리기(근접 센서): 잠금\n• 두 손가락 길게 누르기: 방사형 메뉴\n" +
                    "• 1분 동안 안 만지면 자동 잠김\n\n[카메라 손짓]은 앞 카메라로 손가락 관절 21곳을 읽어(MediaPipe, 폰 안에서만) 검지=커서, 집기=클릭, 손 펴기·주먹=멈춤으로 조종해요. 화면 아래 미리보기에 관절 점과 상태가 보여요. 카메라를 쓰므로 마우스 화면의 링 > 미래 > 손짓·카메라 > [카메라 손짓]에서 켤 때마다 확인창이 떠요.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = {
                    if (busyNow()) android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show()
                    else direct?.let { ctx.startActivity(app.linkbridge.TouchpadActivity.intent(ctx, it.deviceId)) }
                },
                enabled = direct != null,
                modifier = Modifier.minTouch(),
            ) { Text(if (direct != null) "핸드폰 마우스 열기" else "핸드폰 마우스를 쓸 수 없어요") }
        }
    }
}
