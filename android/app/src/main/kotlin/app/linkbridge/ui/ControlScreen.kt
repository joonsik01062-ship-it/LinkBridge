package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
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

/**
 * "조종" 탭: 조종과 관련된 기능을 전부 여기에 모은다(핸드폰 마우스·미래 터치·화면 보기·화면 나누기·웹 조작·글과 명령·통합 입력·소리 넘겨받기).
 * 기능마다 접힌 한 줄(이름·한 줄 설명·상태)이고, 누르면 기존 카드가 펼쳐진다. 한 번에 하나만 펼친다.
 */
@Composable
fun ControlScreen() {
    var open by rememberSaveable { mutableStateOf<String?>("mouse") }
    val reach = LinkRuntime.reachable()
    val direct = reach.firstOrNull { !it.viaRelay }

    val mouse = HubEntry(
        "mouse", "핸드폰 마우스", "폰 화면을 터치패드처럼 써서 노트북 마우스를 움직여요.", "터치패드 커서 클릭 스크롤 다이얼",
        Need(listOf("remote_control"), SCREEN_SWITCH, "조종 허용"),
    ) { PhoneMouseCard() }
    val future = HubEntry(
        "future", "미래 터치", "핸드폰 마우스 안에서 여러 손가락·기울기·흔들기로 조종해요.", "제스처 기울기 흔들기 카메라 손짓",
        Need(listOf("remote_control"), SCREEN_SWITCH, "조종 허용"),
    ) { FutureTouchGuideCard() }
    val view = HubEntry(
        "view", "노트북 화면 보기", "노트북 화면을 폰 가로 화면으로 보면서 터치로 조작해요.", "화면 미러 원격 보기",
        Need(listOf("screen_view"), SCREEN_SWITCH, "조종 허용"),
    ) { ScreenViewCard() }
    val layout = HubEntry(
        "layout", "화면 나누기", "손가락으로 그려서 노트북 창을 나눠 배치해요.", "창 배치 분할 레이아웃",
        Need(listOf(LayoutMessages.FEATURE), SCREEN_SWITCH, "조종 허용"),
    ) { LayoutCard() }
    val web = HubEntry(
        "web", "웹 조작", "노트북 브라우저 페이지 안쪽의 버튼·링크를 폰에서 눌러요.", "브라우저 크롬 엣지 탭 스크롤",
        Need(listOf(WebMessages.FEATURE), "폰이 웹 페이지 조작 허용", "조종 허용"),
    ) { WebControlCard() }
    val cmd = HubEntry(
        "cmd", "글과 명령", "폰에서 친 명령을 노트북이 대신 실행해요(승인 필요).", "명령어 실행 터미널 잠금 소리",
        Need(listOf(CmdMessages.FEATURE), "폰이 보낸 명령 실행 허용", "조종 허용"),
    ) { app.linkbridge.ui.tools.CmdCard() }
    val uni = HubEntry(
        "uni", "통합 입력", "노트북 키보드·마우스로 이 폰을 조작하게 허용해요(시작은 노트북에서).", "키보드 마우스 폰 조작 가상 커서",
    ) { app.linkbridge.ui.tools.UniInputCard() }
    val share = HubEntry(
        "share", "내 폰 보여 주기 허용", "노트북이 내 폰 화면을 보고 조작해도 되는지 정해요.", "폰 화면 공유 허용 접근성",
    ) { ScreenShareCard() }
    val audio = HubEntry(
        "audio", "소리 넘겨받기", "노트북에서 나는 소리를 폰 이어폰·스피커로 들어요.", "오디오 이어폰 스피커 음량",
        Need(listOf(AudioCastMessages.FEATURE), "폰의 소리 넘겨받기 허용", "조종 허용"),
    ) { app.linkbridge.ui.tools.AudioCastCard() }

    HubPage(stringResource(R.string.transfer_title), stringResource(R.string.transfer_empty)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    when {
                        direct != null -> "연결된 노트북: ${direct.name} (같은 Wi-Fi)"
                        reach.isNotEmpty() -> "연결된 노트북: ${reach.first().name} (인터넷으로만 — 조종은 같은 Wi-Fi에서만 돼요)"
                        else -> "연결된 노트북이 없어요"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "'허용 꺼짐'이면 노트북 앱의 [조종 허용] 탭에서 해당 스위치를 켜 주세요. '지원함 · 노트북에서 허용 필요'는 노트북이 지원한다는 뜻이고, 허용이 켜졌는지는 처음 쓸 때 알려 줘요. 처음에는 모두 꺼져 있어요.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        RunningBanner()
        val groups = listOf(
            Triple("폰으로 노트북 조종", "폰을 마우스·화면·명령 창구로 써요.", listOf(mouse, future, view, layout, web, cmd)),
            Triple("노트북으로 폰 조종", "노트북 키보드·마우스로 폰을 움직이게 허용해요.", listOf(uni, share)),
            Triple("소리", "노트북 소리를 폰으로 가져와요.", listOf(audio)),
        )
        for ((title, desc, list) in groups) {
            HubSectionTitle(title, desc)
            for (e in list) HubEntryCard(e, expanded = open == e.id, onToggle = { open = toggled(open, e.id) })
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
            Text("여러 손가락 제스처·기울기·흔들기로 조종하는 모드예요. 켜는 곳은 핸드폰 마우스 화면의 다이얼 메뉴 [미래 터치]이고, 켜면 항상 잠금으로 시작해요. 아래 값은 다음에 마우스 화면을 열 때 적용돼요.", style = MaterialTheme.typography.bodyMedium)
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
