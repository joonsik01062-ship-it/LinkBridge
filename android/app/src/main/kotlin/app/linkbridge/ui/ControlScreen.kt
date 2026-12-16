package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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

private const val SCREEN_SWITCH = "폰이 화면 보기·조작 허용"

private const val CONTROL_HELP = "• [화면 열기]를 누르면 노트북 화면(또는 터치패드)이 열리고, 화면 안의 둥근 [기능] 버튼(링)에서 모든 조종 기능을 골라요.\n" +
    "• 링 안: 마우스·터치 / 키보드·단축키 / 창·화면(화면 나누기·노트북 화면) / 웹 조작 / 글·명령 / 미래 터치(기울기·흔들기·카메라 손짓) / 소리 받기 / 보기·설정 / 연결 끝내기.\n" +
    "• 회색 항목은 지금 못 쓴다는 뜻이고 누르면 이유가 나와요. 처음에는 노트북 앱에서 허용 스위치가 모두 꺼져 있어요.\n" +
    "• 같은 Wi-Fi로 직접 연결돼 있어야 해요(인터넷으로만 연결되면 조종은 안 돼요)."

/**
 * "조종" 탭: 연결 상태 한 줄 + 큰 [화면 열기] 버튼 하나. 마우스·키보드·화면 나누기·웹·명령·미래 터치·소리는 모두 화면 안의 링에 있다.
 * 링으로 못 옮기는 것(노트북이 폰을 조종하는 허용, 소리 설정, 미래 터치 설정)만 아래 작은 줄 세 개로 둔다.
 */
@Composable
fun ControlScreen() {
    var sub by rememberSaveable { mutableStateOf<String?>(null) }
    when (sub) {
        "pc" -> SubScreen("노트북으로 폰 조종", onBack = { sub = null }) {
            ScreenShareCard()
            app.linkbridge.ui.tools.UniInputCard()
        }
        "audio" -> SubScreen("소리 넘겨받기", onBack = { sub = null }) { app.linkbridge.ui.tools.AudioCastCard() }
        "future" -> SubScreen("미래 터치 설정", onBack = { sub = null }) { FutureTouchGuideCard() }
        else -> ControlMain(open = { sub = it })
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ControlMain(open: (String) -> Unit) {
    val ctx = LocalContext.current
    val reach = LinkRuntime.reachable()
    val direct = reach.firstOrNull { !it.viaRelay }
    // 화면 열기 대상: 화면 보기를 지원하는 직접 연결 노트북 → 없으면 조작만 되는(터치패드) 노트북.
    val viewer = reach.firstOrNull { !it.viaRelay && LinkRuntime.screenSupport(it.deviceId).first }
    val pad = reach.firstOrNull { !it.viaRelay && LinkRuntime.screenSupport(it.deviceId).second }
    val target = viewer ?: pad
    val others = if (target == null && direct != null) {
        val f = LinkRuntime.peerFeatures(direct.deviceId).orEmpty()
        listOf(
            Triple("화면 나누기", LayoutMessages.FEATURE, "app.linkbridge.LayoutActivity"),
            Triple("웹 조작", WebMessages.FEATURE, "app.linkbridge.WebControlActivity"),
            Triple("글과 명령", CmdMessages.FEATURE, "app.linkbridge.CmdActivity"),
        ).filter { it.second in f }
    } else emptyList()

    val status = when {
        direct != null -> "연결됨 · ${direct.name} (같은 Wi-Fi)"
        reach.isNotEmpty() -> "인터넷으로만 연결됨 · ${reach.first().name}"
        else -> "연결된 노트북이 없어요"
    }
    val reason: String? = when {
        target != null -> null
        direct != null && others.isEmpty() -> FeatureAvailability.offText(SCREEN_SWITCH, "조종 허용", LinkRuntime.peerPlatform(direct.deviceId)?.let { if (it == app.linkbridge.core.Platform.MACOS) "맥" else if (it == app.linkbridge.core.Platform.WINDOWS) "윈도" else "" }.orEmpty())
        direct != null -> "화면 보기·조작은 꺼져 있어요. 노트북 앱 [조종 허용] 탭에서 '$SCREEN_SWITCH'을 켜 주세요."
        reach.isNotEmpty() -> "조종은 같은 Wi-Fi에서만 돼요. 노트북과 같은 Wi-Fi에 연결해 주세요."
        else -> "먼저 [연결] 탭에서 노트북을 연결해 주세요."
    }

    HubPage("조종", help = CONTROL_HELP) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(if (direct != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape))
            Text(status, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        Button(
            onClick = {
                val t = target
                if (busyNow()) android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show()
                else if (viewer != null) ctx.startActivity(app.linkbridge.ScreenViewerActivity.intent(ctx, viewer.deviceId, true))
                else if (t != null) ctx.startActivity(app.linkbridge.TouchpadActivity.intent(ctx, t.deviceId))
            },
            enabled = target != null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp),
        ) { Text("화면 열기", style = MaterialTheme.typography.titleLarge, maxLines = 1) }
        if (reason != null) Text(reason, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        else Text("열리면 [기능] 버튼(링)에서 마우스·키보드·화면 나누기·웹·명령·미래 터치·소리를 골라요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (target != null && viewer != null && pad != null) {
            TextButton(onClick = { if (busyNow()) android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show() else ctx.startActivity(app.linkbridge.TouchpadActivity.intent(ctx, pad.deviceId)) }, modifier = Modifier.minTouch()) {
                Text("화면 없이 터치패드만 열기")
            }
        }
        if (others.isNotEmpty()) {
            Text("지금 쓸 수 있는 조종", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, _, cls) in others) {
                    OutlinedButton(onClick = {
                        val i = direct?.let { app.linkbridge.ui.DialMenuView.build(ctx, cls, it.deviceId) }
                        if (busyNow()) android.widget.Toast.makeText(ctx, R.string.screenview_busy, android.widget.Toast.LENGTH_LONG).show()
                        else if (i != null) ctx.startActivity(i)
                    }, modifier = Modifier.minTouch()) { Text(label, maxLines = 1) }
                }
            }
        }
        RunningBanner()
        HubSectionTitle("더 보기")
        SmallRow("노트북으로 폰 조종", "통합 입력 · 내 폰 보여 주기 허용", "열기") { open("pc") }
        AudioRow(direct != null, onSettings = { open("audio") })
        SmallRow("미래 터치 설정", "민감도·기울기·세 손가락·흔들기", "열기") { open("future") }
    }
}

/** 작은 줄 하나: 제목·설명(가로 전체) + 오른쪽 버튼. */
@Composable
private fun SmallRow(title: String, desc: String, action: String, onClick: () -> Unit) {
    androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth().clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(desc, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            androidx.compose.material3.FilledTonalButton(onClick = onClick, modifier = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp)) { Text(action, maxLines = 1, softWrap = false) }
        }
    }
}

/** 소리 넘겨받기: 시작·끄기를 줄에서 바로, 음량·지연 같은 세부는 [설정]. 링에서도 같은 시작·끄기가 있다. */
@Composable
private fun AudioRow(linked: Boolean, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val ui = app.linkbridge.link.AudioCastPlayer.ui
    val idle = ui.phase == app.linkbridge.link.AudioCastPlayer.Phase.IDLE
    val d = LinkRuntime.directPeer(AudioCastMessages.FEATURE)
    val ok = d != null && app.linkbridge.link.AudioCastPlayer.supported(d.deviceId)
    androidx.compose.material3.OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("소리 넘겨받기", style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            !idle -> "노트북 소리를 받는 중"
                            ok -> "노트북 소리를 폰으로 들어요"
                            !linked -> "연결된 노트북이 없어요"
                            else -> "허용 필요: 노트북 앱 [조종 허용]에서 '폰의 소리 넘겨받기 허용'"
                        },
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                androidx.compose.material3.FilledTonalButton(
                    onClick = { if (idle) d?.let { app.linkbridge.link.AudioCastPlayer.start(ctx.applicationContext, it.deviceId) } else app.linkbridge.link.AudioCastPlayer.stop() },
                    enabled = ok || !idle,
                    modifier = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp),
                ) { Text(if (idle) "시작" else "끄기", maxLines = 1, softWrap = false) }
            }
            TextButton(onClick = onSettings, modifier = Modifier.minTouch()) { Text("음량·지연 설정") }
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
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("지금 동작 중", style = MaterialTheme.typography.titleMedium)
            if (uniOn) {
                Text("노트북 키보드·마우스가 이 폰을 조작하고 있어요.", style = MaterialTheme.typography.bodyMedium)
                androidx.compose.material3.OutlinedButton(onClick = { app.linkbridge.link.UniInput.userStop(ctx) }, modifier = Modifier.minTouch()) { Text("조작 중단") }
            }
            if (audioOn) {
                Text("노트북 소리를 폰으로 받는 중이에요.", style = MaterialTheme.typography.bodyMedium)
                androidx.compose.material3.OutlinedButton(onClick = { app.linkbridge.link.AudioCastPlayer.stop() }, modifier = Modifier.minTouch()) { Text("소리 끄기") }
            }
        }
    }
}

/**
 * 미래 터치 카드: 핸드폰 마우스 화면 위에서 켜는 모드의 설정(민감도·기울기·세 손가락·흔들기)을 여기서 미리 고르고, 제스처 목록과 카메라 안내를 보고,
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
            Text("여러 손가락 제스처·기울기·흔들기로 조종하는 모드예요. 켜는 곳은 핸드폰 마우스 화면의 링(둥근 [기능] 버튼) > [미래 터치]이고, 켜면 항상 잠금으로 시작해요. 아래 값은 다음에 마우스 화면을 열 때 적용돼요.", style = MaterialTheme.typography.bodyMedium)
            Text("민감도 (1 낮음 ~ 5 높음)", style = MaterialTheme.typography.titleSmall)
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
                "• 두 손가락 벌리기/모으기: 확대/축소\n• 세 손가락 좌우 밀기: 위에서 고른 동작\n• 네 손가락 모으기: 원래 크기, 펼치기: 전체 화면\n" +
                    "• 기울기: 끔·스크롤·커서 (다이얼 [기울기 맞추기]로 기준 자세 설정)\n• 흔들기: 위에서 고른 동작\n• 폰 가리기(근접 센서): 잠금\n• 두 손가락 길게 누르기: 방사형 메뉴\n" +
                    "• 1분 동안 안 만지면 자동 잠김\n\n[카메라 손짓]은 앞 카메라로 손이 움직이는 방향만 봐요(손가락 인식 아님). 카메라를 쓰므로 마우스 화면의 다이얼에서 켤 때마다 확인창이 떠요.",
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
