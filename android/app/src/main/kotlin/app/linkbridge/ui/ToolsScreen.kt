@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedCard
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Box
import androidx.activity.compose.BackHandler
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.layout
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.BigTransfer
import app.linkbridge.core.MacroSafe
import app.linkbridge.core.Summon
import app.linkbridge.core.VaultAdmin
import app.linkbridge.core.FindMessages
import app.linkbridge.core.CapsuleMessages
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.ToolDeck
import app.linkbridge.core.ToolFilter
import app.linkbridge.core.NavTargets
import app.linkbridge.core.ToolsBMessages
import app.linkbridge.core.VaultMessages
import app.linkbridge.core.FeatureAvailability
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.tools.*

private val LIVE_IDS = listOf("dictation", "throw", "speech", "sticker", "knock", "noise", "situation")
private const val TOOL_WHERE = LaptopLabels.TAB_TOOLS
private val QUICK = Need(listOf(QuickMessages.FEATURE_FILE, QuickMessages.FEATURE_CLIP), LaptopLabels.QUICK, TOOL_WHERE)
private val HANDOFF = Need(listOf(PageHandoff.FEATURE), LaptopLabels.HANDOFF, TOOL_WHERE, needsDirect = false)
private val CAPSULE = Need(listOf(CapsuleMessages.FEATURE), LaptopLabels.CAPSULE, TOOL_WHERE)
private fun toolB(feature: String, name: String) = Need(listOf(feature), name, TOOL_WHERE)

/** 합친 줄 뒤에 접힌 카드처럼 줄에는 없지만 노트북 허용이 따로 있는 것. */
private val EXTRA_NEEDS = listOf("금고 관리" to listOf(VaultAdmin.FEATURE))

/** 기능 목록에서 뽑은 "노트북 허용 현황": 노트북이 알리는 기능마다 하나(같은 기능은 한 번). */
private fun allowChips(entries: List<HubEntry>): List<Pair<String, List<String>>> {
    val named = entries.mapNotNull { e -> e.need?.takeIf { it.laptopWhere == TOOL_WHERE && it.features.isNotEmpty() }?.let { e.title to it.features } }
    return (named + EXTRA_NEEDS).distinctBy { it.second }
}

/** 도구 탭의 기능 카드 전부. 어느 구역에 어떤 순서로 나오는지는 [ToolDeck.ITEMS]. */
internal fun buildToolEntries(): List<HubEntry> = listOf(
    HubEntry("pagesend", "웹 페이지 주소 보내기", "보던 페이지 주소를 노트북 브라우저로 넘겨요.", "링크 url 이어보기 핸드오프", HANDOFF) { PageSendCard() },
    HubEntry("opensearch", "노트북에서 열기·검색", "주소나 검색어를 노트북 새 탭으로 열어요.", "검색 브라우저 열기", HANDOFF) { OpenSearchCard() },
    HubEntry("clipsend", "복사한 글 보내기", "폰에 복사해 둔 글을 노트북 클립보드로 보내요.", "클립보드 복사 붙여넣기 글", QUICK) { QuickClipDetail() },
    HubEntry("pocket", "작업 주머니", "글·링크·그림을 담아 두고 노트북으로 보내요.", "클립보드 복사 붙여넣기 메모", QUICK) { PocketCard() },
    HubEntry("dictation", "속삭임 받아쓰기", "말한 내용을 노트북 커서 자리에 글로 넣어요.", "음성 받아쓰기 입력 마이크", QUICK) { DictationCard() },
    HubEntry("signature", "손 서명 배달", "손으로 쓴 서명을 노트북 문서에 붙여넣어요.", "사인 도장 그림", QUICK) { SignatureCard() },
    HubEntry("throw", "휙 던지기", "폰을 던지듯 흔들어 주머니 항목을 보내요.", "흔들기 센서 전송", QUICK) { ThrowTool() },
    HubEntry("preflight", "보내기 전 검사", "파일을 보내기 전에 빠뜨린 것·위험한 것을 검사해요.", "제출 체크 용량 개인정보", QUICK) { PreflightCard() },
    HubEntry("bigsend", "큰 파일 보내기", "큰 파일(최대 2GB)을 이어받기로 노트북에 보내요.", "대용량 파일 전송 이어받기", Need(listOf(BigTransfer.FEATURE), LaptopLabels.QUICK, TOOL_WHERE)) { BigSendCard() },
    HubEntry("pushinbox", "노트북에서 받은 파일", "노트북이 폰으로 보낸 파일을 받고 다운로드 폴더에 저장해요.", "받기 수락 푸시 파일", Need(listOf(BigTransfer.FEATURE), LaptopLabels.QUICK, TOOL_WHERE)) { PushInboxCard() },
    HubEntry("guard", "노트북 지킴이", "노트북이 건드려지면 폰으로 경보를 보내요.", "도난 경보 잠금 마우스 충전선", toolB(ToolsBMessages.F_GUARD, LaptopLabels.GUARD)) { GuardCard() },
    HubEntry("watch", "끝나면 알림", "프로그램이나 다운로드가 끝나면 폰이 알려 줘요.", "완료 다운로드 감시", toolB(ToolsBMessages.F_WATCH, LaptopLabels.WATCH)) { WatchCard() },
    HubEntry("perf", "느린 노트북 진단", "무엇이 노트북을 느리게 하는지 찾아요.", "cpu 메모리 느림 종료 프로그램", toolB(ToolsBMessages.F_PERF, LaptopLabels.PERF)) { PerfCard() },
    HubEntry("rescue", "배터리 구조대", "배터리가 바닥나기 전에 복사한 글·주소를 폰에 지켜 둬요.", "배터리 백업", Need(emptyList(), LaptopLabels.RESCUE, TOOL_WHERE)) { RescueCard() },
    HubEntry("focus", "뒤집기 집중 모드", "폰을 엎어 두면 알림을 줄이고 집중해요.", "집중 방해금지 엎기", toolB(ToolsBMessages.F_FOCUS, LaptopLabels.FOCUS)) { FocusCard() },
    HubEntry("approve", "지문 열쇠", "위험한 동작을 폰 지문으로 승인해요.", "지문 승인 보안 잠금", toolB(ToolsBMessages.F_APPROVE, LaptopLabels.APPROVE)) { ApprovalCard() },
    HubEntry("doctor", "연결 주치의", "연결이 안 될 때 원인을 찾아 알려 줘요.", "진단 와이파이 권한 배터리 절약") { DoctorTool() },
    HubEntry("sched", "조건 예약", "배터리·CPU·시각 조건이 맞으면 폰이 알려 줘요. 말로 만들 수도 있어요.", "배터리 상태 예약 조건 알림 말로 규칙 만들기 음성", toolB(ToolsBMessages.F_SCHED, LaptopLabels.SCHED)) { SchedCard() },
    HubEntry("situation", "상황 알아채기", "시간·연결·폰 엎음을 보고 집중 모드를 켤지 물어봐요.", "자동 추천 집중 공부 시간") { SituationCard() },
    HubEntry("find", "내 자료 찾기·질문", "내가 고른 폴더에서 파일을 찾고 내용을 물어봐요.", "검색 문서 질문 파일 찾기", Need(listOf(FindMessages.FEATURE_FIND), LaptopLabels.FIND, TOOL_WHERE)) { FindCard() },
    HubEntry("snap", "화면 조준해서 가져오기", "노트북 창·화면 영역을 원본 사진으로 가져와요.", "스크린샷 캡처 사진", Need(listOf(FindMessages.FEATURE_SNAP), LaptopLabels.SNAP, TOOL_WHERE)) { SnapCard() },
    HubEntry("vault", "과제 안전 금고", "과제 파일의 이전 버전을 폰에 보관하고 되돌려요.", "백업 복원 버전 실수 금고 관리 삭제 정리", Need(listOf(VaultMessages.FEATURE), LaptopLabels.VAULT, TOOL_WHERE)) { VaultWithAdmin() },
    HubEntry("summon", "잊은 파일 소환", "폰 지문으로 노트북의 허용 폴더 파일을 찾아 가져와요.", "파일 찾기 지문 가져오기", Need(listOf(Summon.FEATURE), LaptopLabels.SUMMON, TOOL_WHERE)) { SummonCard() },
    HubEntry("speech", "발표 타이머", "발표 시간을 재고 목표 시간에 진동으로 알려 줘요.", "발표 연습 타이머 말속도") { SpeechCoachTool() },
    HubEntry("coach", "발표 코치(슬라이드·대본)", "슬라이드별 시간을 재고 대본을 따라가요.", "발표 대본 슬라이드 연습", Need(emptyList(), "발표 코치", TOOL_WHERE)) { PresentationCoachCard() },
    HubEntry("macro", "안전한 동작 묶음", "사이트 열기·프로그램 실행 같은 동작을 묶어 노트북에서 실행해요.", "매크로 자동화 단축키", Need(listOf(MacroSafe.FEATURE), LaptopLabels.MACRO, TOOL_WHERE)) { MacroSafeCard() },
    HubEntry("quiz", "복습 퀴즈", "내 글로 퀴즈를 만들어 정해진 때 복습해요.", "공부 문제 알림") { QuizCard() },
    HubEntry("notice", "공지 자동 일정", "공지 글을 붙여 넣으면 일정 후보로 정리해요.", "공지 일정 캘린더 날짜") { NoticeCard() },
    HubEntry("baton", "작업 바통", "자리를 뜨기 전 열려 있던 창·사이트를 목록으로 남겨요.", "인수인계 메모 창 사이트", CAPSULE) { BatonCard() },
    HubEntry("capsule", "작업 타임캡슐·동작 녹화", "열어 둔 사이트와 창 배치를 저장했다 한 번에 복원해요.", "복원 창 배치 매크로 녹화", CAPSULE) { CapsuleCard() },
    HubEntry("errorhelper", "오류 해결사", "오류 메시지를 쉬운 말로 풀어 해결 방법을 알려 줘요.", "에러 문제 해결") { ErrorHelperCard() },
    HubEntry("cutout", "현실 오려 붙이기", "사진 속 물건을 오려 노트북 문서에 붙여요.", "사진 오리기 스티커 누끼", QUICK) { CutoutCard() },
    HubEntry("color", "색 뽑기", "사진이나 실시간 카메라로 색을 뽑아 노트북으로 보내요.", "현실 색 뽑기 실시간 색상 스포이트 팔레트 컬러 코드", QUICK) { ColorCard() },
    HubEntry("object", "실물 바로가기", "물건의 QR이나 사진을 비추면 정해 둔 동작을 실행해요.", "사진으로 실물 바로가기 사물 단축 인식 QR", QUICK) { ObjectCard() },
    HubEntry("sticker", "책상 마법 스티커", "NFC·QR 스티커에 폰을 대면 정해 둔 동작을 해요.", "nfc qr 타이머 스티커") { StickerTool() },
    HubEntry("knock", "책상 두드리기", "책상을 두세 번 두드려 동작을 실행해요.", "노크 두드림 센서") { KnockTool() },
    HubEntry("noise", "소음 감지 안내", "주변 소리 크기만 재서 시끄러우면 알려 줘요.", "소리 크기 마이크 데시벨") { NoiseTool() },
    HubEntry("textcap", "현실 복붙(글자 인식)", "카메라로 비춘 글자를 골라 고친 뒤 노트북에 입력해요.", "글자 인식 ocr 복사 붙여넣기 교과서 칠판", QUICK) { app.linkbridge.ui.tools.cam.TextCaptureCard() },
    HubEntry("posture", "자세 지킴이", "카메라로 앉은 자세를 보고 부드럽게 알려 줘요(진단 아님).", "자세 거북목 어깨 스트레칭") { app.linkbridge.ui.tools.cam.PostureCard() },
    HubEntry("handremote", "손짓 리모컨", "손 인식을 시험해요. 실제 조작은 핸드폰 마우스 화면의 링 > 미래 허공·음성 > 카메라 손짓에서 해요.", "손 제스처 핸드 트래킹 카메라 미래") { app.linkbridge.ui.tools.cam.HandRemoteCard() },
)

private const val TOOLS_HELP = "• 맨 위 '바로 쓰기'는 고정한 것, 최근에 쓴 것 순서로 6개예요. 누르면 바로 열려요. 처음에는 자주 쓸 만한 것이 들어 있어요.\n" +
    "• 그 아래 구역 6개(보내기·찾기·보관·지키기·자동화·공부·발표·조종)를 누르면 그 구역 기능만 보여요. 줄을 누르면 그 자리에서 펼쳐지고, 한 번에 하나만 펼쳐져요.\n" +
    "• ☆ 버튼이나 길게 누르기로 바로 쓰기에 고정·해제해요(6개까지).\n" +
    "• 찾기 상자: 기능 이름·비슷한 말·초성(ㅈㅋㅇ)으로 구역에 상관없이 찾아요. 다른 탭(화면 열기·설정 등)에 있는 것은 [이동]으로 가요.\n" +
    "• 줄의 점은 상태예요: 파란 점은 쓸 수 있음/지원함, 빨간 점은 지금 못 씀(펼치면 이유와 켜는 곳이 나와요).\n" +
    "• '지원함'은 노트북이 지원한다는 뜻이고 허용이 켜졌는지는 처음 쓸 때 알려 줘요. 처음에는 허용이 모두 꺼져 있어요(노트북 앱 [도구 허용]·[조종 허용]).\n" +
    "• 센서·마이크를 쓰는 기능은 접어도 계속 돌고, 맨 위 '지금 동작 중' 줄에서 끌 수 있어요."

/**
 * "도구" 탭(덱). 첫 화면: 찾기 상자 · 바로 쓰기 6칸 · 구역 타일 6개. 타일을 누르면 그 구역의 줄만 보이고 줄은 그 자리에서 펼쳐진다(하나만).
 * 바로 쓰기·찾기 결과에서 누른 기능은 구역을 거치지 않고 화면 가득 열린다.
 */
@Composable
fun ToolsScreen() {
    val ctx = LocalContext.current
    var openEntry by rememberSaveable { mutableStateOf<String?>(null) }
    var zoneName by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val zone = zoneName?.let { ToolDeck.Zone.valueOf(it) }

    val entries = remember { buildToolEntries() }
    val byId = remember(entries) { entries.associateBy { it.id } }
    val chips = remember(entries) { allowChips(entries) }
    var pins by remember { mutableStateOf(HubPrefs.pinned(ctx)) }
    var recents by remember { mutableStateOf(HubPrefs.recent(ctx)) }
    fun refreshRecents() { recents = HubPrefs.recent(ctx) }
    fun pin(id: String) {
        if (!HubPrefs.togglePin(ctx, id)) Toast.makeText(ctx, "바로 쓰기는 ${ToolDeck.SLOTS}개까지 고정돼요. 다른 것을 먼저 해제해 주세요.", Toast.LENGTH_LONG).show()
        pins = HubPrefs.pinned(ctx)
    }
    // 센서·마이크 기능은 접거나 닫아도 버리지 않고 화면 밖에서 이어 돌린다(movableContentOf로 자리만 옮김).
    val movers = LIVE_IDS.associateWith { id ->
        val src = byId.getValue(id)
        remember(id) { movableContentOf { CompositionLocalProvider(LocalHubEmbedded provides true, LocalEntryId provides id) { src.content() } } }
    }
    val body: @Composable (HubEntry) -> Unit = { e ->
        val move = movers[e.id]
        if (move != null) move() else CompositionLocalProvider(LocalHubEmbedded provides true, LocalEntryId provides e.id) { e.content() }
    }
    fun open(id: String) { openEntry = ToolDeck.canonical(id); HubPrefs.pushRecent(ctx, id); refreshRecents() }
    fun toggle(id: String) {
        if (expanded == id) { expanded = null; return }
        expanded = id; HubPrefs.pushRecent(ctx, id); refreshRecents()
    }
    fun show(z: ToolDeck.Zone?, item: String? = null) { zoneName = z?.name; expanded = item; openEntry = null; query = "" }
    // 다른 화면(알림·조종 탭·링)에서 온 목적지.
    LaunchedEffect(AppNav.toolsTarget) {
        val target = AppNav.toolsTarget ?: return@LaunchedEffect
        val r = ToolDeck.route(target)
        show(r.zone, r.expanded)
        AppNav.toolsTarget = null
    }

    val current = openEntry?.let { byId[it] }
    val q = query.trim()
    // 지금 화면에 실제로 그려지는 기능(나머지 센서 기능은 화면 밖에서 돈다).
    val shownId = current?.id ?: expanded.takeIf { q.isEmpty() && zone != null && it != null && ToolDeck.zoneOf(it) == zone }

    Box(Modifier.fillMaxSize()) {
        if (current != null) {
            SubScreen(
                current.title, onBack = { openEntry = null },
                actions = { PinStar(current.id in pins) { pin(current.id) } },
            ) {
                PhoneTimerBar()
                // 알림으로 알려 주는 기능은 알림이 꺼져 있으면 여기서도 알려 준다(바로 쓰기에서 구역을 거치지 않고 열 수 있다).
                if (ToolDeck.zoneOf(current.id).let { it == ToolDeck.Zone.GUARD || it == ToolDeck.Zone.AUTO }) ToolsBNotifyNotice()
                Text(current.purpose, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatusLine(rememberAvailability(current.need))
                body(current)
            }
        } else key(zoneName) {
            if (zone != null) {
                BackHandler { show(null) }
                ZonePage(zone, onBack = { show(null) }) {
                    PhoneTimerBar()
                    LiveStrip(onOpen = { open(it) })
                    ScreenOpenBanner()
                    if (zone == ToolDeck.Zone.GUARD || zone == ToolDeck.Zone.AUTO) ToolsBNotifyNotice()
                    if (zone == ToolDeck.Zone.CONTROL) ControlToolsSection(pins, ::pin, ::refreshRecents)
                    for (id in ToolDeck.ITEMS.getValue(zone)) {
                        if (zone == ToolDeck.Zone.SEND && id == ToolDeck.CAMERA.first()) HubSectionTitle(ToolDeck.CAMERA_TITLE)
                        val e = byId.getValue(id)
                        DeckRow(e, expanded = expanded == id, pinned = id in pins, onToggle = { toggle(id) }, onPin = { pin(id) }) { body(e) }
                    }
                    if (zone == ToolDeck.Zone.GUARD) ToolsBRecentCard()
                }
            } else HubPage("도구", help = TOOLS_HELP) {
                PhoneTimerBar()
                LiveStrip(onOpen = { open(it) })
                ScreenOpenBanner()
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("기능 찾기 (예: 지킴이, 사진, 서명)", maxLines = 1) },
                    trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }, modifier = Modifier.minTouch()) { Text("지우기") } },
                )
                if (q.isEmpty()) {
                    val viewerActive = rememberViewerActive()
                    val ctl = ControlTools.ALL.associateBy { ToolDeck.CONTROL_PREFIX + it.id }
                    HubSectionTitle("바로 쓰기")
                    QuickGrid(
                        ToolDeck.quick(pins, recents, byId.keys + ctl.keys).map { id ->
                            val t = ctl[id]
                            QuickItem(t?.title ?: byId.getValue(id).title, ToolDeck.zoneOf(id)!!, id in pins, onPin = { pin(id) }) {
                                if (t == null) open(id)
                                else {
                                    val st = ControlTools.status(t, viewerActive)
                                    if (st is ControlTools.Status.Conflict) Toast.makeText(ctx, st.reason, Toast.LENGTH_LONG).show()
                                    else { openControlTool(ctx, t); refreshRecents() }
                                }
                            }
                        },
                    )
                    ZoneGrid(
                        count = { z -> ToolDeck.ITEMS.getValue(z).size + if (z == ToolDeck.Zone.CONTROL) ControlTools.ALL.size else 0 },
                        onOpen = { show(it) },
                    )
                    AllowSummaryCard(chips)
                } else {
                    val order = ToolDeck.Zone.entries.flatMap { z -> ToolDeck.ITEMS.getValue(z).map { byId.getValue(it) to z } }
                    val hits = order.filter { (e, z) -> ToolFilter.matches(q, e.title, e.purpose, e.keywords, z.title) }
                    val ctlHit: (ControlTools.Tool) -> Boolean = { ToolFilter.matches(q, it.title, it.purpose, "조종", "조종 도구") }
                    val ctlHits = ControlTools.ALL.count(ctlHit)
                    val navHits = NavTargets.search(q)
                    if (hits.isNotEmpty() || ctlHits > 0) Text("${hits.size + ctlHits}개 찾았어요", style = MaterialTheme.typography.titleMedium)
                    for ((e, z) in hits) DeckRow(e, expanded = false, pinned = e.id in pins, onToggle = { open(e.id) }, onPin = { pin(e.id) }, zoneLabel = z.title) {}
                    if (ctlHits > 0) ControlToolsSection(pins, ::pin, ::refreshRecents, ctlHit)
                    if (navHits.isNotEmpty()) {
                        HubSectionTitle("다른 탭에 있어요")
                        for (n in navHits) NavRow(n)
                    }
                    if (hits.isEmpty() && ctlHits == 0 && navHits.isEmpty()) Text("'$q'에 맞는 기능이 없어요. 다른 낱말로 찾아 보세요.", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        // 지금 화면에 나와 있지 않은 센서·마이크 기능은 크기 0으로 여기서 계속 돈다(표시등은 맨 위 띠에 나온다).
        Box(Modifier.layout { m, c -> m.measure(c); layout(0, 0) {} }) {
            for (id in LIVE_IDS) if (id != shownId) movers.getValue(id)()
        }
    }
}

/** 노트북 허용 현황: 작게 접힌 한 줄("허용할 것 N개"), 누르면 목록(노트북이 알리는 기능 목록 기준이라 허용 스위치 상태 그대로는 아니다). */
@Composable
private fun AllowSummaryCard(chips: List<Pair<String, List<String>>>) {
    val direct = LinkRuntime.reachable().firstOrNull { !it.viaRelay }
    val feats = direct?.let { LinkRuntime.peerFeatures(it.deviceId) }
    var more by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val missing = feats?.let { have -> chips.count { (_, f) -> f.none { it in have } } }
        TextButton(onClick = { more = !more }, enabled = feats != null, modifier = Modifier.fillMaxWidth().minTouch()) {
            Text(
                when (missing) {
                    null -> "노트북 허용 현황: 같은 Wi-Fi 연결 필요"
                    0 -> "노트북 허용 현황 " + if (more) "▴" else "▾"
                    else -> "노트북에서 허용할 것 ${missing}개 " + if (more) "▴" else "▾"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (feats != null && more) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for ((label, f) in chips) {
                    val ok = f.any { it in feats }
                    val hides = f.any { it in FeatureAvailability.HIDES_WHEN_OFF }
                    Text(
                        (if (ok) "● " else "○ ") + label + (if (!ok && hides) " (허용 꺼짐)" else ""),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                "●는 노트북이 지원한다는 뜻이고 허용이 켜졌다는 뜻은 아니에요. ○는 지원하지 않거나 허용이 꺼진 것이에요. 노트북 앱 [도구 허용]·[조종 허용]에서 켜면 연결을 다시 맺을 때 반영돼요.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 찾기 결과 중 다른 하단 탭에 있는 것: 이름 · 어느 탭 · [이동] 버튼(누르면 그 탭으로 바뀐다). */
@Composable
private fun NavRow(n: NavTargets.Target) {
    OutlinedCard(Modifier.fillMaxWidth().clickable(role = Role.Button) { AppNav.requestTab = n.tab }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(n.title, style = MaterialTheme.typography.titleMedium)
                Text(n.where, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            androidx.compose.material3.FilledTonalButton(onClick = { AppNav.requestTab = n.tab }, modifier = Modifier.widthIn(min = 72.dp).heightIn(min = 48.dp)) { Text("이동", maxLines = 1, softWrap = false) }
        }
    }
}
