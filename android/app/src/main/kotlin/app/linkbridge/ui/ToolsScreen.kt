@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.layout
import app.linkbridge.core.FrequentRank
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
import app.linkbridge.core.ToolFilter
import app.linkbridge.core.RecentUse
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

/** 도구 묶음에서 뽑은 "노트북 허용 현황" 칩: 노트북이 알리는 기능이 있는 기능마다 하나(같은 기능은 한 번). 새 기능을 목록에 추가하면 자동으로 따라온다. */
private fun allowChips(cats: List<HubCategory>): List<Pair<String, List<String>>> {
    val seen = HashSet<List<String>>()
    val out = ArrayList<Pair<String, List<String>>>()
    for (c in cats) for (e in c.entries) {
        val n = e.need ?: continue
        if (n.laptopWhere != TOOL_WHERE || n.features.isEmpty() || !seen.add(n.features)) continue
        out += e.title to n.features
    }
    return out
}

internal fun buildToolCategories(): List<HubCategory> = listOf(
    HubCategory(
        "send", "노트북에 보내기", "글·주소·그림·파일을 노트북으로 보내요.",
        listOf(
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
        ),
        advancedIds = setOf("signature", "throw", "preflight"),
    ),
    HubCategory(
        "guard", "노트북 지키기·상태·예약", "노트북을 지키고, 상태를 보고, 조건이 맞으면 알려 줘요.",
        listOf(
            HubEntry("guard", "노트북 지킴이", "노트북이 건드려지면 폰으로 경보를 보내요.", "도난 경보 잠금 마우스 충전선", toolB(ToolsBMessages.F_GUARD, LaptopLabels.GUARD)) { GuardCard() },
            HubEntry("watch", "끝나면 알림", "프로그램이나 다운로드가 끝나면 폰이 알려 줘요.", "완료 다운로드 감시", toolB(ToolsBMessages.F_WATCH, LaptopLabels.WATCH)) { WatchCard() },
            HubEntry("perf", "느린 노트북 진단", "무엇이 노트북을 느리게 하는지 찾아요.", "cpu 메모리 느림 종료 프로그램", toolB(ToolsBMessages.F_PERF, LaptopLabels.PERF)) { PerfCard() },
            HubEntry("rescue", "배터리 구조대", "배터리가 바닥나기 전에 복사한 글·주소를 폰에 지켜 둬요.", "배터리 백업", Need(emptyList(), LaptopLabels.RESCUE, TOOL_WHERE)) { RescueCard() },
            HubEntry("focus", "뒤집기 집중 모드", "폰을 엎어 두면 알림을 줄이고 집중해요.", "집중 방해금지 엎기", toolB(ToolsBMessages.F_FOCUS, LaptopLabels.FOCUS)) { FocusCard() },
            HubEntry("approve", "지문 열쇠", "위험한 동작을 폰 지문으로 승인해요.", "지문 승인 보안 잠금", toolB(ToolsBMessages.F_APPROVE, LaptopLabels.APPROVE)) { ApprovalCard() },
            HubEntry("doctor", "연결 주치의", "연결이 안 될 때 원인을 찾아 알려 줘요.", "진단 와이파이 권한 배터리 절약") { DoctorTool() },
            HubEntry("sched", "조건 예약", "배터리·CPU·시각 조건이 맞으면 폰이 알려 줘요.", "배터리 상태 예약 조건 알림", toolB(ToolsBMessages.F_SCHED, LaptopLabels.SCHED)) { PowerCard() },
            HubEntry("voicerule", "말로 규칙 만들기", "말로 '이럴 땐 알려 줘'라고 규칙을 만들어요.", "음성 규칙 자동화", toolB(ToolsBMessages.F_SCHED, LaptopLabels.SCHED)) { VoiceRuleCard() },
            HubEntry("situation", "상황 알아채기", "시간·연결·폰 엎음을 보고 집중 모드를 켤지 물어봐요.", "자동 추천 집중 공부 시간") { SituationCard() },
        ),
        advancedIds = setOf("perf", "approve", "voicerule", "situation"),
    ),
    HubCategory(
        "files", "내 파일·검색·보호", "노트북 파일을 찾고, 과제를 안전하게 지켜요.",
        listOf(
            HubEntry("find", "내 자료 찾기·질문", "내가 고른 폴더에서 파일을 찾고 내용을 물어봐요.", "검색 문서 질문 파일 찾기", Need(listOf(FindMessages.FEATURE_FIND), LaptopLabels.FIND, TOOL_WHERE)) { FindCard() },
            HubEntry("snap", "화면 조준해서 가져오기", "노트북 창·화면 영역을 원본 사진으로 가져와요.", "스크린샷 캡처 사진", Need(listOf(FindMessages.FEATURE_SNAP), LaptopLabels.SNAP, TOOL_WHERE)) { SnapCard() },
            HubEntry("vault", "과제 안전 금고", "과제 파일의 이전 버전을 폰에 보관하고 되돌려요.", "백업 복원 버전 실수", Need(listOf(VaultMessages.FEATURE), LaptopLabels.VAULT, TOOL_WHERE)) { VaultCard() },
            HubEntry("vaultadmin", "금고 관리", "금고의 버전·파일·폴더를 폰 지문으로 지워요.", "백업 삭제 정리", Need(listOf(VaultAdmin.FEATURE), LaptopLabels.VAULT, TOOL_WHERE)) { VaultAdminCard() },
            HubEntry("summon", "잊은 파일 소환", "폰 지문으로 노트북의 허용 폴더 파일을 찾아 가져와요.", "파일 찾기 지문 가져오기", Need(listOf(Summon.FEATURE), LaptopLabels.SUMMON, TOOL_WHERE)) { SummonCard() },
        ),
        advancedIds = setOf("vaultadmin", "summon"),
    ),
    HubCategory(
        "study", "공부·발표·정리", "공부하고 발표하고 작업을 정리해요.",
        listOf(
            HubEntry("speech", "발표 타이머", "발표 시간을 재고 목표 시간에 진동으로 알려 줘요.", "발표 연습 타이머 말속도") { SpeechCoachTool() },
            HubEntry("coach", "발표 코치(슬라이드·대본)", "슬라이드별 시간을 재고 대본을 따라가요.", "발표 대본 슬라이드 연습", Need(emptyList(), "발표 코치", TOOL_WHERE)) { PresentationCoachCard() },
            HubEntry("macro", "안전한 동작 묶음", "사이트 열기·프로그램 실행 같은 동작을 묶어 노트북에서 실행해요.", "매크로 자동화 단축키", Need(listOf(MacroSafe.FEATURE), LaptopLabels.MACRO, TOOL_WHERE)) { MacroSafeCard() },
            HubEntry("quiz", "복습 퀴즈", "내 글로 퀴즈를 만들어 정해진 때 복습해요.", "공부 문제 알림") { QuizCard() },
            HubEntry("notice", "공지 자동 일정", "공지 글을 붙여 넣으면 일정 후보로 정리해요.", "공지 일정 캘린더 날짜") { NoticeCard() },
            HubEntry("baton", "작업 바통", "자리를 뜨기 전 열려 있던 창·사이트를 목록으로 남겨요.", "인수인계 메모 창 사이트", CAPSULE) { BatonCard() },
            HubEntry("capsule", "작업 타임캡슐·동작 녹화", "열어 둔 사이트와 창 배치를 저장했다 한 번에 복원해요.", "복원 창 배치 매크로 녹화", CAPSULE) { CapsuleCard() },
            HubEntry("errorhelper", "오류 해결사", "오류 메시지를 쉬운 말로 풀어 해결 방법을 알려 줘요.", "에러 문제 해결") { ErrorHelperCard() },
        ),
        advancedIds = setOf("coach", "baton", "errorhelper"),
    ),
    HubCategory(
        "camera", "카메라·센서", "카메라·마이크·움직임 센서로 현실과 노트북을 이어요.",
        listOf(
            HubEntry("cutout", "현실 오려 붙이기", "사진 속 물건을 오려 노트북 문서에 붙여요.", "사진 오리기 스티커 누끼", QUICK) { CutoutCard() },
            HubEntry("color", "현실 색 뽑기", "카메라로 본 색을 뽑아 노트북으로 보내요.", "색상 스포이트 컬러 코드", QUICK) { ColorPickCard() },
            HubEntry("object", "실물 바로가기", "물건을 비추면 정해 둔 동작을 실행해요.", "사물 단축 인식", QUICK) { ObjectShortcutCard() },
            HubEntry("sticker", "책상 마법 스티커", "NFC·QR 스티커에 폰을 대면 정해 둔 동작을 해요.", "nfc qr 타이머 스티커") { StickerTool() },
            HubEntry("knock", "책상 두드리기", "책상을 두세 번 두드려 동작을 실행해요.", "노크 두드림 센서") { KnockTool() },
            HubEntry("noise", "소음 감지 안내", "주변 소리 크기만 재서 시끄러우면 알려 줘요.", "소리 크기 마이크 데시벨") { NoiseTool() },
            HubEntry("textcap", "현실 복붙(글자 인식)", "카메라로 비춘 글자를 골라 고친 뒤 노트북에 입력해요.", "글자 인식 ocr 복사 붙여넣기 교과서 칠판", QUICK) { app.linkbridge.ui.tools.cam.TextCaptureCard() },
            HubEntry("livecolor", "실시간 색 뽑기", "카메라 십자 표시 자리의 색을 바로 뽑아요.", "색상 스포이트 팔레트 컬러", QUICK) { app.linkbridge.ui.tools.cam.LiveColorCard() },
            HubEntry("objimg", "사진으로 실물 바로가기", "물건 사진을 비추면 찾아서 확인 후 동작을 실행해요.", "사물 인식 단축 사진") { app.linkbridge.ui.tools.cam.ObjectImageCard() },
            HubEntry("posture", "자세 지킴이", "카메라로 앉은 자세를 보고 부드럽게 알려 줘요(진단 아님).", "자세 거북목 어깨 스트레칭") { app.linkbridge.ui.tools.cam.PostureCard() },
            HubEntry("handremote", "손짓 리모컨", "손 인식을 시험해요. 실제 조작은 핸드폰 마우스 화면의 링 > 미래 > 허공·음성 > 카메라 손짓에서 해요.", "손 제스처 핸드 트래킹 카메라 미래") { app.linkbridge.ui.tools.cam.HandRemoteCard() },
        ),
        advancedIds = setOf("livecolor", "objimg", "handremote"),
    ),
)

private const val TOOLS_HELP = "• 도구는 5개 묶음으로 나뉘어 있어요. 줄의 [열기]를 누르면 그 도구가 화면 가득 열려요. 자주 안 쓰거나 비슷한 도구는 묶음 끝의 [더 보기] 안에 있어요(찾기 상자로는 바로 찾아져요).\n" +
    "• 맨 위 찾기 상자: 기능 이름·비슷한 말·초성(ㅈㅋㅇ)으로 찾아요. 다른 탭(화면 열기·설정 등)에 있는 것은 [이동]으로 가요. 바로 아래 '최근 쓴 기능'은 마지막에 연 3개예요.\n" +
    "• 줄 아래 점은 상태예요: 파란 점은 쓸 수 있음/지원함, 빨간 점은 지금 못 씀(이유와 켜는 곳이 바로 아래 나와요).\n" +
    "• '지원함'은 노트북이 지원한다는 뜻이고 허용이 켜졌는지는 처음 쓸 때 알려 줘요. 처음에는 허용이 모두 꺼져 있어요(노트북 앱 [도구 허용]·[조종 허용]).\n" +
    "• 도구를 연 화면 위쪽 ☆로 자주 쓰는 기능에 고정할 수 있어요. 센서·마이크를 쓰는 도구는 화면을 닫아도 계속 돌고, 맨 위 '지금 동작 중' 줄에서 끌 수 있어요."

/**
 * "도구" 탭. 6개 묶음이 머리글로 항상 보이고, 도구 하나는 한 줄(제목·한 줄 설명·[열기]·상태)이다. 열기는 전체 화면 하위 화면이라 안에서 접고 펴는 칸이 없다.
 * 맨 위: 폰 타이머(돌 때만), 동작 중 띠, 찾기 상자, 자주 쓰는 기능, 노트북 지원 현황(한 줄).
 */
@Composable
fun ToolsScreen() {
    val ctx = LocalContext.current
    var openEntry by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }

    val cats = remember { buildToolCategories() }
    val all = cats.flatMap { c -> c.entries.map { it to c } }
    val chips = remember(cats) { allowChips(cats) }
    var pins by remember { mutableStateOf(HubPrefs.pinned(ctx)) }
    var recents by remember { mutableStateOf(HubPrefs.recent(ctx)) }
    var expanded by rememberSaveable { mutableStateOf("") } // 더 보기를 편 묶음 아이디(쉼표로 구분)
    fun pin(id: String) { HubPrefs.togglePin(ctx, id); pins = HubPrefs.pinned(ctx) }
    // 센서·마이크 기능은 하위 화면을 닫아도 버리지 않고 화면 밖에서 이어 돌린다(movableContentOf로 자리만 옮김).
    val movers = LIVE_IDS.associateWith { id ->
        val src = all.first { it.first.id == id }.first
        remember(id) { movableContentOf { CompositionLocalProvider(LocalHubEmbedded provides true, LocalEntryId provides id) { src.content() } } }
    }
    fun live(e: HubEntry): HubEntry = movers[e.id]?.let { e.withContent(it) } ?: e
    fun open(id: String) { openEntry = id; HubPrefs.bump(ctx, id); HubPrefs.pushRecent(ctx, id); recents = HubPrefs.recent(ctx) }

    val current = openEntry?.let { id -> all.firstOrNull { it.first.id == id }?.first }
    Box(Modifier.fillMaxSize()) {
        if (current != null) {
            val e = live(current)
            SubScreen(
                e.title, onBack = { openEntry = null },
                actions = {
                    TextButton(onClick = { pin(e.id) }, modifier = Modifier.minTouch()) { Text(if (e.id in pins) "★ 고정됨" else "☆ 고정", maxLines = 1) }
                },
            ) {
                Text(e.purpose, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                StatusLine(rememberAvailability(e.need))
                CompositionLocalProvider(LocalHubEmbedded provides true, LocalEntryId provides e.id) { e.content() }
            }
        } else {
            HubPage("도구", help = TOOLS_HELP) {
                PhoneTimerBar()
                LiveStrip(onOpen = { open(it) })
                ScreenOpenBanner()
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text("기능 찾기 (예: 지킴이, 사진, 서명)") },
                    trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }, modifier = Modifier.minTouch()) { Text("지우기") } },
                )
                val q = query.trim()
                if (q.isEmpty()) {
                    // 최근 쓴 기능 3개(도구 카드와 조종 도구 모두). 지워진 기능은 걸러낸다.
                    val knownIds = all.map { it.first.id }.toSet() + ControlTools.ALL.map { "ctl:" + it.id }
                    val recentIds = RecentUse.known(recents, knownIds)
                    if (recentIds.isNotEmpty()) {
                        HubSectionTitle("최근 쓴 기능")
                        HubChipRow(recentIds.mapNotNull { id ->
                            if (id.startsWith("ctl:")) ControlTools.ALL.firstOrNull { "ctl:" + it.id == id }?.let { t -> t.title to { openControlTool(ctx, t) } }
                            else all.firstOrNull { it.first.id == id }?.first?.let { e -> e.title to { open(e.id) } }
                        })
                    }
                    HubSectionTitle("조종 도구", "조종과 관련된 기능이에요. 줄을 누르면 바로 그 화면으로 가요. 화면 열기가 켜져 있으면 줄마다 바로 갈 수 있는지 표시돼요.")
                    ControlToolsSection()
                    val freq = remember(pins, openEntry) { FrequentRank.pick(pins, HubPrefs.counts(ctx), 5, all.map { it.first.id }.toSet()) }
                        .filter { "ctl:" + it !in recentIds && it !in recentIds }
                        .mapNotNull { id -> all.firstOrNull { it.first.id == id }?.first }
                    if (freq.isNotEmpty()) {
                        HubSectionTitle("고정·자주 쓰는 기능")
                        HubChipRow(freq.map { e -> e.title to { open(e.id) } })
                    }
                    AllowSummaryCard(chips)
                    for (c in cats) {
                        HubSectionTitle(c.title, c.desc)
                        if (c.id == "guard") ToolsBNotifyNotice()
                        val (main, more) = c.entries.partition { it.id !in c.advancedIds }
                        for (e in main) ToolRow(e, onOpen = { open(e.id) }, pinned = e.id in pins)
                        if (more.isNotEmpty()) {
                            val on = c.id in expanded.split(',')
                            TextButton(
                                onClick = { expanded = if (on) expanded.split(',').filter { it != c.id }.joinToString(",") else (expanded.split(',').filter { it.isNotEmpty() } + c.id).joinToString(",") },
                                modifier = Modifier.fillMaxWidth().minTouch(),
                            ) { Text(if (on) "더 보기 접기" else "더 보기 (${more.size}개)", maxLines = 1, softWrap = false) }
                            if (on) for (e in more) ToolRow(e, onOpen = { open(e.id) }, pinned = e.id in pins)
                        }
                        if (c.id == "guard") ToolsBRecentCard()
                    }
                } else {
                    val hits = all.filter { (e, c) -> ToolFilter.matches(q, e.title, e.purpose, e.keywords, c.title) }
                    val ctlHit: (ControlTools.Tool) -> Boolean = { ToolFilter.matches(q, it.title, it.purpose, "조종", "조종 도구") }
                    val ctlHits = ControlTools.ALL.count(ctlHit)
                    val navHits = NavTargets.search(q)
                    if (ctlHits > 0) ControlToolsSection(ctlHit)
                    if (navHits.isNotEmpty()) {
                        HubSectionTitle("다른 탭에 있어요")
                        for (n in navHits) NavRow(n)
                    }
                    if (hits.isEmpty()) {
                        if (ctlHits == 0 && navHits.isEmpty()) Text("'$q'에 맞는 기능이 없어요. 다른 낱말로 찾아 보세요.", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Text("${hits.size}개 찾았어요", style = MaterialTheme.typography.titleMedium)
                        for ((e, c) in hits) ToolRow(e, onOpen = { open(e.id) }, categoryLabel = c.title, pinned = e.id in pins)
                    }
                }
            }
        }
        // 지금 하위 화면에 나와 있지 않은 센서·마이크 기능은 크기 0으로 여기서 계속 돈다(표시등은 맨 위 띠에 나온다).
        Box(Modifier.layout { m, c -> m.measure(c); layout(0, 0) {} }) {
            for (id in LIVE_IDS) if (id != current?.id) movers.getValue(id)()
        }
    }
}

/** 노트북이 지원하는 도구 현황: 한 줄 요약 + [자세히]로 목록을 펼친다(노트북이 알리는 기능 목록 기준이라 허용 스위치 상태는 아니다). */
@Composable
private fun AllowSummaryCard(chips: List<Pair<String, List<String>>>) {
    val direct = LinkRuntime.reachable().firstOrNull { !it.viaRelay }
    val feats = direct?.let { LinkRuntime.peerFeatures(it.deviceId) }
    var more by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (feats == null) "노트북이 지원하는 도구: 같은 Wi-Fi 연결 필요"
                    else "노트북이 지원하는 도구 ${chips.count { (_, f) -> f.any { it in feats } }}/${chips.size}",
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                )
                if (feats != null) TextButton(onClick = { more = !more }, modifier = Modifier.minTouch()) { Text(if (more) "접기" else "자세히", maxLines = 1, softWrap = false) }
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
