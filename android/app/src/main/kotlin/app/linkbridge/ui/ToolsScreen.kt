package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import app.linkbridge.link.LinkRuntime
import app.linkbridge.ui.tools.*

private val LIVE_IDS = listOf("dictation", "throw", "coach", "sticker", "knock", "noise", "situation")
private const val TOOL_WHERE = LaptopLabels.TAB_TOOLS
private val QUICK = Need(listOf(QuickMessages.FEATURE_FILE, QuickMessages.FEATURE_CLIP), LaptopLabels.QUICK, TOOL_WHERE)
private val HANDOFF = Need(listOf(PageHandoff.FEATURE), LaptopLabels.HANDOFF, TOOL_WHERE, needsDirect = false)
private val CAPSULE = Need(listOf(CapsuleMessages.FEATURE), LaptopLabels.CAPSULE, TOOL_WHERE)
private fun toolB(feature: String, name: String) = Need(listOf(feature), name, TOOL_WHERE)

/** 합친 줄 뒤에 접힌 카드처럼 줄에는 없지만 노트북 허용이 따로 있는 것. */
private val EXTRA_NEEDS = listOf("금고 관리" to listOf(VaultAdmin.FEATURE), "파일 소환" to listOf(Summon.FEATURE))

/** 기능 목록에서 뽑은 "노트북 허용 현황": 노트북이 알리는 기능마다 하나(같은 기능은 한 번). */
private fun allowChips(entries: List<HubEntry>): List<Pair<String, List<String>>> {
    val named = entries.mapNotNull { e -> e.need?.takeIf { it.laptopWhere == TOOL_WHERE && it.features.isNotEmpty() }?.let { e.title to if (e.id == "find") listOf(FindMessages.FEATURE_FIND) else it.features } }
    return (named + EXTRA_NEEDS).distinctBy { it.second }
}

/** 작은 기능을 품은 큰 기능의 줄 이름과 설명([ToolDeck.PARTS]). */
private val BIG: Map<String, Pair<String, String>> = mapOf(
    "bigsend" to ("파일 주고받기" to "파일을 노트북에 보내고, 받은 파일을 저장하고, 내기 전에 검사해요."),
    "pocket" to ("복사·주머니" to "복사한 글을 바로 보내거나, 글·링크·그림을 모아 두고 보내요. 폰을 흔들어 보낼 수도 있어요."),
    "textcap" to ("카메라로 보내기" to "카메라나 사진에서 글자·물건·색을 뽑아 노트북으로 보내요."),
    "perf" to ("노트북 상태" to "느린 까닭을 찾고, 배터리가 바닥나기 전에 하던 것을 지켜요."),
    "focus" to ("집중" to "폰을 엎어 집중하고, 소음과 자세도 알려 줘요."),
    "sched" to ("알림 예약" to "시각·배터리 조건이 맞거나 작업이 끝나면 폰이 알려 줘요."),
    "sticker" to ("스티커·두드리기" to "스티커에 폰을 대거나 책상을 두드려 정해 둔 동작을 해요."),
)
internal fun bigTitle(e: HubEntry): String = BIG[e.id]?.first ?: e.title
internal fun bigPurpose(e: HubEntry): String = BIG[e.id]?.second ?: e.purpose

/** 큰 기능 안에서 작은 기능을 고르는 단추 줄. 고른 것의 설명과 노트북 허용 상태를 그 아래에 보인다. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PartPicker(parts: List<HubEntry>, selected: String, onPick: (String) -> Unit) {
    if (parts.size < 2) return
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        var all by rememberSaveable { mutableStateOf(false) }
        // 고른 것이 접힌 것이면(찾기로 들어온 때) 펼친 채로 보인다.
        val showAll = all || selected in ToolDeck.RARE_PARTS
        for (p in parts) if (showAll || p.id !in ToolDeck.RARE_PARTS) androidx.compose.material3.FilterChip(selected = p.id == selected, onClick = { onPick(p.id) }, label = { Text(p.title) }, modifier = Modifier.minTouch())
        if (!showAll && parts.any { it.id in ToolDeck.RARE_PARTS }) TextButton(onClick = { all = true }, modifier = Modifier.minTouch()) { Text("더 보기 ▾") }
    }
    val now = parts.first { it.id == selected }
    Text(now.purpose, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    StatusLine(rememberAvailability(now.need))
}

/** 도구 탭의 기능 카드 전부(작은 기능 포함). 어느 구역에 어떤 순서로 나오는지는 [ToolDeck.ITEMS], 무엇이 무엇 안에 있는지는 [ToolDeck.PARTS]. */
internal fun buildToolEntries(): List<HubEntry> = listOf(
    HubEntry("pagesend", "주소·검색 보내기", "보던 페이지 주소나 검색어를 노트북 브라우저로 열어요.", "링크 url 이어보기 핸드오프 웹 페이지 주소 열기 검색 브라우저", HANDOFF) { PageWithSearch() },
    HubEntry("clipsend", "복사한 글 보내기", "폰에 복사해 둔 글을 노트북 클립보드로 보내요.", "클립보드 복사 붙여넣기 글", QUICK) { QuickClipDetail() },
    HubEntry("pocket", "작업 주머니", "글·링크·그림을 담아 두고 노트북으로 보내요.", "클립보드 복사 붙여넣기 메모", QUICK) { PocketCard() },
    HubEntry("dictation", "받아쓰기", "말한 내용을 노트북 커서 자리에 글로 넣어요.", "음성 받아쓰기 입력 마이크 속삭임", QUICK) { DictationCard() },
    HubEntry("signature", "손 서명", "손으로 쓴 서명을 노트북 문서에 붙여넣어요.", "사인 도장 그림 손 서명 배달", QUICK) { SignatureCard() },
    HubEntry("throw", "흔들어 보내기", "폰을 던지듯 흔들어 주머니 항목을 보내요.", "흔들기 센서 전송 휙 던지기", QUICK) { ThrowTool() },
    HubEntry("preflight", "보내기 전 검사", "파일을 보내기 전에 빠뜨린 것·위험한 것을 검사해요.", "제출 체크 용량 개인정보", QUICK) { PreflightCard() },
    HubEntry("bigsend", "큰 파일 보내기", "큰 파일(최대 2GB)을 이어받기로 노트북에 보내요.", "대용량 파일 전송 이어받기", Need(listOf(BigTransfer.FEATURE), LaptopLabels.QUICK, TOOL_WHERE)) { BigSendCard() },
    HubEntry("pushinbox", "받은 파일", "노트북이 폰으로 보낸 파일을 받고 다운로드 폴더에 저장해요.", "받기 수락 푸시 파일 노트북에서 받은 파일", Need(listOf(BigTransfer.FEATURE), LaptopLabels.QUICK, TOOL_WHERE)) { PushInboxCard() },
    HubEntry("guard", "노트북 지킴이", "노트북이 건드려지면 폰으로 경보를 보내요(노트북의 지킴이 스위치).", "노트북 도난 경보 잠금 마우스 충전선 지킴이", toolB(ToolsBMessages.F_GUARD, LaptopLabels.GUARD)) { GuardCard() },
    HubEntry("watch", "끝나면 알림", "프로그램이나 다운로드가 끝나면 폰이 알려 줘요.", "완료 다운로드 감시", toolB(ToolsBMessages.F_WATCH, LaptopLabels.WATCH)) { WatchCard() },
    HubEntry("perf", "느린 노트북 진단", "무엇이 노트북을 느리게 하는지 찾아요.", "cpu 메모리 느림 종료 프로그램", toolB(ToolsBMessages.F_PERF, LaptopLabels.PERF)) { PerfCard() },
    HubEntry("rescue", "배터리 구조대", "배터리가 바닥나기 전에 복사한 글·주소를 폰에 지켜 둬요.", "배터리 백업 배터리 구조", Need(emptyList(), LaptopLabels.RESCUE, TOOL_WHERE)) { RescueCard() },
    HubEntry("focus", "집중 모드", "폰을 엎어 두면 알림을 줄이고 집중해요.", "집중 방해금지 엎기 뒤집기 엎으면 집중", toolB(ToolsBMessages.F_FOCUS, LaptopLabels.FOCUS)) { FocusCard() },
    HubEntry("approve", "지문으로 승인", "위험한 동작을 폰 지문으로 승인해요.", "지문 승인 보안 잠금 지문 열쇠", toolB(ToolsBMessages.F_APPROVE, LaptopLabels.APPROVE)) { ApprovalCard() },
    HubEntry("doctor", "연결 문제 찾기", "연결이 안 될 때 원인을 찾아 알려 줘요.", "진단 와이파이 권한 배터리 절약 연결 주치의") { DoctorTool() },
    HubEntry("sched", "조건 예약", "배터리·CPU·시각 조건이 맞으면 폰이 알려 줘요. 말로 만들 수도 있어요.", "배터리 상태 예약 조건 알림 말로 규칙 만들기 음성", toolB(ToolsBMessages.F_SCHED, LaptopLabels.SCHED)) { SchedCard() },
    HubEntry("situation", "집중 모드 추천", "시간·연결·폰 엎음을 보고 집중 모드를 켤지 물어봐요.", "자동 추천 집중 공부 시간 상황 알아채기") { SituationCard() },
    HubEntry("find", "파일 찾기", "노트북 자료를 찾아 묻거나, 지문 확인 뒤 파일을 가져와요.", "검색 문서 질문 파일 찾기 내 자료 찾기 질문 잊은 파일 소환 지문 가져오기", Need(listOf(FindMessages.FEATURE_FIND, Summon.FEATURE), LaptopLabels.FIND, TOOL_WHERE, needsDirect = false)) { FindAll() },
    HubEntry("snap", "노트북 화면 사진 가져오기", "노트북 창·화면 영역을 원본 사진으로 가져와요.", "스크린샷 캡처 사진 화면 가져오기 화면 조준해서 가져오기", Need(listOf(FindMessages.FEATURE_SNAP), LaptopLabels.SNAP, TOOL_WHERE)) { SnapCard() },
    HubEntry("vault", "과제 금고", "과제 파일의 이전 버전을 폰에 보관하고 되돌려요.", "백업 복원 버전 실수 금고 관리 삭제 정리 과제 안전 금고", Need(listOf(VaultMessages.FEATURE), LaptopLabels.VAULT, TOOL_WHERE)) { VaultWithAdmin() },
    HubEntry("coach", "발표", "발표 시간을 재거나 슬라이드·대본을 따라가요.", "발표 대본 슬라이드 연습 슬라이드 대본 발표 타이머 발표 코치 말속도 연습", Need(emptyList(), "발표 연습", TOOL_WHERE)) { SpeechAll() },
    HubEntry("macro", "동작 묶음", "사이트 열기·프로그램 실행 같은 동작을 묶어 노트북에서 실행해요.", "매크로 자동화 단축키 안전한 동작 묶음", Need(listOf(MacroSafe.FEATURE), LaptopLabels.MACRO, TOOL_WHERE)) { MacroSafeCard() },
    HubEntry("quiz", "복습 퀴즈", "내 글로 퀴즈를 만들어 정해진 때 복습해요.", "공부 문제 알림") { QuizCard() },
    HubEntry("notice", "공지 일정", "공지 글을 붙여 넣으면 일정 후보로 정리해요.", "공지 일정 캘린더 날짜 공지 자동 일정") { NoticeCard() },
    HubEntry("capsule", "타임캡슐", "열어 둔 사이트와 창 배치를 저장했다 복원하거나, 목록만 남겨요(작업 바통).", "복원 창 배치 매크로 녹화 작업 타임캡슐 동작 녹화 바통 인수인계 메모 창 사이트", CAPSULE) { CapsuleWithBaton() },
    HubEntry("errorhelper", "오류 해결사", "오류 메시지를 쉬운 말로 풀어 해결 방법을 알려 줘요.", "에러 문제 해결") { ErrorHelperCard() },
    HubEntry("cutout", "사진 오려 붙이기", "사진 속 물건을 오려 노트북 문서에 붙여요.", "사진 오리기 스티커 누끼 현실 오려 붙이기", QUICK) { CutoutCard() },
    HubEntry("color", "색 뽑기", "사진이나 실시간 카메라로 색을 뽑아 노트북으로 보내요.", "현실 색 뽑기 실시간 색상 스포이트 팔레트 컬러 코드", QUICK) { ColorCard() },
    HubEntry("object", "실물 바로가기", "물건의 QR이나 사진을 비추면 정해 둔 동작을 실행해요.", "사진으로 실물 바로가기 사물 단축 인식 QR", QUICK) { ObjectCard() },
    HubEntry("sticker", "NFC 스티커", "NFC·QR 스티커에 폰을 대면 정해 둔 동작을 해요.", "nfc qr 타이머 스티커 책상 마법 스티커") { StickerTool() },
    HubEntry("knock", "책상 두드리기", "책상을 두세 번 두드려 동작을 실행해요.", "노크 두드림 센서") { KnockTool() },
    HubEntry("noise", "소음 알림", "주변 소리 크기만 재서 시끄러우면 알려 줘요.", "소리 크기 마이크 데시벨 소음 감지 안내") { NoiseTool() },
    HubEntry("textcap", "사진에서 글자 가져오기", "카메라로 비춘 글자를 골라 고친 뒤 노트북에 입력해요.", "글자 인식 ocr 복사 붙여넣기 교과서 칠판 현실 복붙 글자 인식", QUICK) { app.linkbridge.ui.tools.cam.TextCaptureCard() },
    HubEntry("posture", "자세 알림", "카메라로 앉은 자세를 보고 부드럽게 알려 줘요(진단 아님).", "자세 거북목 어깨 스트레칭 자세 지킴이") { app.linkbridge.ui.tools.cam.PostureCard() },
    HubEntry("handremote", "손짓 인식 시험", "손 인식을 시험해요. 실제 조작은 핸드폰 마우스 화면의 [기능] 링 > 미래 > 손짓·카메라에서 해요.", "손 제스처 핸드 트래킹 카메라 미래 손짓 리모컨") { app.linkbridge.ui.tools.cam.HandRemoteCard() },
)

/** 찾기 결과의 작은 글씨: 어느 구역의 어느 큰 기능 안에 있는지. */
private fun foundIn(e: HubEntry, z: ToolDeck.Zone, byId: Map<String, HubEntry>): String {
    val big = ToolDeck.canonical(e.id)
    return if (ToolDeck.partsOf(big).size == 1) z.title else z.title + " › " + bigTitle(byId.getValue(big))
}

private const val TOOLS_HELP = "• 위 6칸은 바로 쓰기예요(고정한 것, 최근에 쓴 것 순서). 누르면 바로 열려요.\n" +
    "• 아래 6개 그림을 누르면 그 종류만 보여요. 줄을 누르면 펼쳐지고, 비슷한 작은 기능은 그 안의 단추로 골라요(예: [파일 주고받기] 안에 받은 파일·보내기 전 검사).\n" +
    "• 길게 누르면 바로 쓰기에 고정·해제해요(6개까지). 펼친 줄의 ☆ 로도 돼요.\n" +
    "• 찾기 상자: 기능 이름·비슷한 말·초성(ㅈㅋㅇ)으로 찾아요. 다른 탭(화면 열기·설정 등)에 있는 것은 [이동]으로 가요.\n" +
    "• 줄 끝의 빨간 점은 지금 못 쓴다는 뜻이에요(펼치거나 누르면 이유가 나와요). 처음에는 노트북 허용이 모두 꺼져 있어요.\n" +
    "• 노트북에서 켜야 하는 것은 각 종류 화면 맨 아래 '안 되는 것'에 있어요.\n" +
    "• 센서·마이크를 쓰는 기능은 접어도 계속 돌고, 맨 위 '지금 동작 중' 줄에서 끌 수 있어요."

/**
 * "도구" 탭(덱). 첫 화면: 찾기 상자 · 바로 쓰기 6칸 · 구역 타일 6개. 타일을 누르면 그 구역의 큰 기능 줄만 보이고, 작은 기능은 줄을 펼친 뒤 [PartPicker] 로 고른다.
 * 바로 쓰기·찾기 결과에서 누른 기능은 구역을 거치지 않고 화면 가득 열린다.
 */
@Composable
fun ToolsScreen(visible: Boolean = true) {
    val ctx = LocalContext.current
    var openEntry by rememberSaveable { mutableStateOf<String?>(null) }
    var zoneName by rememberSaveable { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var moreOpen by rememberSaveable { mutableStateOf(false) }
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
    // 큰 기능마다 안에서 고른 작은 기능("큰 아이디=작은 아이디"). 고른 적이 없으면 첫째.
    var picked by rememberSaveable { mutableStateOf(listOf<String>()) }
    fun partOf(big: String): String = picked.firstOrNull { it.startsWith("$big=") }?.substringAfter('=') ?: big
    fun pick(id: String) { val big = ToolDeck.canonical(id); picked = picked.filterNot { it.startsWith("$big=") } + "$big=${ToolDeck.part(id)}" }
    val body: @Composable (HubEntry) -> Unit = { big ->
        val now = partOf(big.id)
        PartPicker(ToolDeck.partsOf(big.id).map(byId::getValue), now) { pick(it) }
        key(now) {
            val move = movers[now]
            if (move != null) move() else CompositionLocalProvider(LocalHubEmbedded provides true, LocalEntryId provides now) { byId.getValue(now).content() }
        }
    }
    fun open(id: String) { openEntry = ToolDeck.canonical(id); HubPrefs.pushRecent(ctx, id); refreshRecents() }
    fun toggle(id: String) {
        if (expanded == id) { expanded = null; return }
        expanded = id; HubPrefs.pushRecent(ctx, id); refreshRecents()
    }
    fun show(z: ToolDeck.Zone?, item: String? = null) { zoneName = z?.name; expanded = item; openEntry = null; query = ""; moreOpen = false }
    // 다른 화면(알림·조종 탭·링)에서 온 목적지.
    LaunchedEffect(AppNav.toolsTarget) {
        val target = AppNav.toolsTarget ?: return@LaunchedEffect
        val r = ToolDeck.route(target)
        show(r.zone, r.expanded)
        r.part?.let(::pick)
        AppNav.toolsTarget = null
    }

    val current = openEntry?.let { byId[it] }
    val q = query.trim()
    // 지금 화면에 실제로 그려지는 기능(나머지 센서 기능은 화면 밖에서 돈다).
    val shownId = (current?.id ?: expanded.takeIf { q.isEmpty() && zone != null && it != null && ToolDeck.zoneOf(it) == zone })?.let(::partOf)

    // 다른 탭에 있는 동안: 화면은 그리지 않고 켜 둔 센서·마이크 기능만 이어 돌린다(맨 위 띠에 보인다).
    // '집중 모드 추천'은 도구 탭을 보고 있을 때만 묻는 것이라 뺀다.
    if (!visible) {
        Box(Modifier.layout { m, c -> m.measure(c); layout(0, 0) {} }) {
            for (id in LIVE_IDS) if (id != "situation") movers.getValue(id)()
        }
        return
    }

    Box(Modifier.fillMaxSize()) {
        if (current != null) {
            SubScreen(
                bigTitle(current), onBack = { openEntry = null },
                actions = { PinStar(current.id in pins) { pin(current.id) } },
            ) {
                PhoneTimerBar()
                // 알림으로 알려 주는 기능은 알림이 꺼져 있으면 여기서도 알려 준다(바로 쓰기에서 구역을 거치지 않고 열 수 있다).
                if (ToolDeck.zoneOf(current.id).let { it == ToolDeck.Zone.GUARD || it == ToolDeck.Zone.AUTO }) ToolsBNotifyNotice()
                Text(bigPurpose(current), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (ToolDeck.partsOf(current.id).size == 1) StatusLine(rememberAvailability(current.need))
                body(current)
            }
        } else key(zoneName) {
            if (zone != null) {
                BackHandler { show(null) }
                ZonePage(zone, onBack = { show(null) }) {
                    PhoneTimerBar()
                    LiveStrip(onOpen = { pick(it); open(it) })
                    ScreenOpenBanner()
                    if (zone == ToolDeck.Zone.GUARD || zone == ToolDeck.Zone.AUTO) ToolsBNotifyNotice()
                    // 펼칠 목적지가 '더 보기' 안에 있으면 열어 둔다.
                    val showMore = moreOpen || expanded?.let(ToolDeck::isMore) == true
                    @Composable
                    fun rows(more: Boolean) {
                        if (zone == ToolDeck.Zone.CONTROL) ControlToolsSection(pins, ::pin, ::refreshRecents) { ToolDeck.isMore(ToolDeck.CONTROL_PREFIX + it.id) == more }
                        for (id in ToolDeck.ITEMS.getValue(zone).filter { ToolDeck.isMore(it) == more }) {
                            val e = byId.getValue(id)
                            key(id) { DeckRow(e, expanded = expanded == id, pinned = id in pins, onToggle = { toggle(id) }, onPin = { pin(id) }) { body(e) } }
                        }
                    }
                    rows(false)
                    val hasMore = ToolDeck.ITEMS.getValue(zone).any(ToolDeck::isMore) || zone == ToolDeck.Zone.CONTROL
                    if (hasMore) {
                        MoreToggle(showMore) {
                            if (showMore && expanded?.let(ToolDeck::isMore) == true) expanded = null
                            moreOpen = !showMore
                        }
                        if (showMore) rows(true)
                    }
                    if (zone == ToolDeck.Zone.GUARD) ToolsBRecentCard()
                    AllowSummaryCard(chips)
                }
            } else HubPage("도구", help = TOOLS_HELP) {
                PhoneTimerBar()
                LiveStrip(onOpen = { pick(it); open(it) })
                ScreenOpenBanner()
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("기능 찾기 (예: 지킴이, 사진, 서명)", maxLines = 1) },
                    trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }, modifier = Modifier.minTouch()) { Text("지우기") } },
                )
                if (q.isEmpty()) {
                    val viewerActive = rememberViewerActive()
                    val ctl = ControlTools.ALL.associateBy { ToolDeck.CONTROL_PREFIX + it.id }
                    QuickGrid(
                        ToolDeck.quick(pins, recents, byId.keys + ctl.keys).map { id ->
                            val t = ctl[id]
                            QuickItem(id, t?.title ?: bigTitle(byId.getValue(id)), onPin = { pin(id) }) {
                                if (t == null) open(id)
                                else {
                                    val st = ControlTools.status(t, viewerActive)
                                    if (st is ControlTools.Status.Conflict) Toast.makeText(ctx, st.reason, Toast.LENGTH_LONG).show()
                                    else { openControlTool(ctx, t); refreshRecents() }
                                }
                            }
                        },
                    )
                    ZoneGrid(onOpen = { show(it) })
                } else {
                    val order = ToolDeck.Zone.entries.flatMap { z -> ToolDeck.ITEMS.getValue(z).flatMap(ToolDeck::partsOf).map { byId.getValue(it) to z } }
                    val hits = order.filter { (e, z) -> ToolFilter.matches(q, e.title, e.purpose, e.keywords, z.title, bigTitle(byId.getValue(ToolDeck.canonical(e.id)))) }
                    val ctlHit: (ControlTools.Tool) -> Boolean = { ToolFilter.matches(q, it.title, it.purpose, it.keywords, "조종", "조종 도구") }
                    val ctlHits = ControlTools.ALL.count(ctlHit)
                    val navHits = NavTargets.search(q)
                    if (hits.isNotEmpty() || ctlHits > 0) Text("${hits.size + ctlHits}개 찾았어요", style = MaterialTheme.typography.titleMedium)
                    for ((e, z) in hits) DeckRow(e, expanded = false, pinned = ToolDeck.canonical(e.id) in pins, onToggle = { pick(e.id); open(e.id) }, onPin = { pin(e.id) }, zoneLabel = foundIn(e, z, byId)) {}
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

/** 구역 화면 맨 아래 접힌 한 줄 "안 되는 것 N개": 누르면 그 이름들과 켜는 곳. 안 되는 것이 없거나 직접 연결이 없으면 아무것도 없다. */
@Composable
private fun AllowSummaryCard(chips: List<Pair<String, List<String>>>) {
    val direct = LinkRuntime.reachable().firstOrNull { !it.viaRelay }
    val feats = direct?.let { LinkRuntime.peerFeatures(it.deviceId) } ?: return
    val missing = chips.filter { (_, f) -> f.none { it in feats } }
    if (missing.isEmpty()) return
    var more by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { more = !more }, modifier = Modifier.fillMaxWidth().minTouch()) {
            Text("안 되는 것 ${missing.size}개 " + if (more) "▴" else "▾", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (more) {
            Text(missing.joinToString("\n") { it.first }, style = MaterialTheme.typography.bodyMedium)
            Text("켜는 곳: 노트북 앱 [도구 허용]·[조종 허용]", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
