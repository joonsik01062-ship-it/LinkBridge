package app.linkbridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import app.linkbridge.core.BigTransfer
import app.linkbridge.core.FindMessages
import app.linkbridge.core.QuickMessages
import app.linkbridge.core.ShareRoute
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.core.link.HandoffResult
import app.linkbridge.link.BigFiles
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs
import app.linkbridge.link.QuickClient
import app.linkbridge.link.ShareSend
import app.linkbridge.ui.LinkBridgeTheme
import app.linkbridge.ui.tools.QuickOpenStore

/**
 * 공유 메뉴([공유] -> LinkBridge)와 바로가기 [파일 보내기]의 창. 주소=노트북에서 열기, 글=노트북 클립보드, 사진·파일=큰 파일 보내기.
 *
 * - 다른 앱이 부를 수 있는 창이라 넘어온 값은 믿지 않는다([ShareRoute]). **큰 버튼을 누르기 전에는 아무것도 보내지 않는다.**
 * - 파일 읽기 허락은 이 창이 살아 있는 동안 유효하다. 보내는 중 [숨기기]는 창을 끝내지 않고 뒤로 보내며, 끝나면 알리고 닫는다.
 */
class ShareReceiverActivity : ComponentActivity() {
    private enum class Mode(val label: String) { FILES("파일 보내기"), URL("주소 열기"), CLIP("글 복사") }
    private enum class Phase { LOADING, CONFIRM, SENDING, DONE }

    private var phase by mutableStateOf(Phase.LOADING)
    private var mode by mutableStateOf(Mode.URL)
    private var files by mutableStateOf<List<ShareSend.File>>(emptyList())
    private var rejected by mutableStateOf<List<String>>(emptyList())
    private var plan by mutableStateOf<ShareRoute.TextPlan?>(null)
    private var title: String? = null
    private var message by mutableStateOf("")
    private var ok by mutableStateOf(false)
    private var target: String? = null
    private var targetName by mutableStateOf("")
    private var hidden = false
    private val main = Handler(Looper.getMainLooper())

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) finish() else load(uris, null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkRuntime.init(this)
        LinkRuntime.ensureStarted(this)
        if (!ShareSend.busy()) ShareSend.clear()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (phase == Phase.SENDING) hide() else finish() }
        })
        setContent { LinkBridgeTheme { Sheet() } }
        if (intent?.action == ACTION_PICK_FILES) {
            if (savedInstanceState == null) picker.launch(arrayOf("*/*"))
            return
        }
        // 다른 앱이 넣은 extras는 깨져 있을 수 있다: 읽기 실패는 빈 것으로 본다.
        val uris = runCatching { sharedUris(intent) }.getOrDefault(emptyList())
        val text = runCatching { intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.take(MAX_TEXT_READ)?.toString() }.getOrNull()
        title = runCatching { (intent?.getCharSequenceExtra(Intent.EXTRA_SUBJECT) ?: intent?.getCharSequenceExtra(Intent.EXTRA_TITLE))?.take(200)?.toString() }.getOrNull()
        load(uris, text)
    }

    private fun sharedUris(i: Intent?): List<Uri> {
        if (i == null || (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_SEND_MULTIPLE)) return emptyList()
        val extra: List<Uri> = if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
        } else listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
        if (extra.isNotEmpty() || !i.getCharSequenceExtra(Intent.EXTRA_TEXT).isNullOrBlank()) return extra
        val clip = i.clipData ?: return emptyList()
        return (0 until minOf(clip.itemCount, MAX_URIS)).mapNotNull { clip.getItemAt(it).uri }
    }

    /** 파일 정보는 다른 앱의 저장소에 묻는 일이라 백그라운드에서 읽는다. */
    private fun load(uris: List<Uri>, text: String?) {
        val app = applicationContext
        Thread({
            val bad = ArrayList<String>()
            val found = uris.distinct().take(MAX_URIS).mapNotNull { u ->
                ShareRoute.uriProblem(u.scheme, u.authority, app.packageName)?.let { bad += it; return@mapNotNull null }
                runCatching { read(app, u) }.getOrNull() ?: run { bad += "파일을 열지 못했어요."; null }
            }
            val problems = ShareRoute.fileProblems(found.map { ShareRoute.FileItem(it.name, it.size) })
            found.forEachIndexed { n, f -> problems[n]?.let { bad += "${f.name}: $it" } }
            if (uris.size > MAX_URIS) bad += "너무 많이 골라서 앞의 ${MAX_URIS}개만 확인했어요."
            val good = found.filterIndexed { n, _ -> problems[n] == null }
            val p = ShareRoute.text(text)
            main.post {
                files = good
                rejected = bad.distinct()
                plan = p
                mode = when {
                    uris.isNotEmpty() -> Mode.FILES
                    p.urlFirst || (p.url != null && p.clip == null) -> Mode.URL
                    else -> Mode.CLIP
                }
                when {
                    uris.isNotEmpty() && good.isEmpty() && p.url == null && p.clip == null -> finishWith(false, bad.distinct().joinToString("\n"))
                    uris.isEmpty() && p.url == null && p.clip == null -> finishWith(false, p.clipProblem ?: "보낼 것이 없어요.")
                    else -> phase = Phase.CONFIRM
                }
            }
        }, "lb-share-read").start()
    }

    private fun read(app: Context, u: Uri): ShareSend.File? {
        val meta = BigFiles.meta(app, u)
        // 열 수 있는지 지금 확인하고, 크기를 안 알려 주는 앱이면 파일에서 잰다.
        val statSize = app.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize } ?: return null
        val name = FindMessages.safeFileName(meta?.first ?: u.lastPathSegment ?: "file")
        val size = meta?.second?.takeIf { it >= 0 } ?: statSize
        return ShareSend.File(u, name, size, meta?.third ?: 0L)
    }

    // ───────────── 보내기 ─────────────

    private fun send(deviceId: String, name: String) {
        if (phase != Phase.CONFIRM) return
        target = deviceId
        targetName = name
        message = "보내는 중…"
        when (mode) {
            Mode.FILES -> {
                if (ShareSend.busy()) { Toast.makeText(this, "다른 파일을 보내는 중이에요. 끝난 뒤에 눌러 주세요.", Toast.LENGTH_LONG).show(); return }
                phase = Phase.SENDING
                ShareSend.start(this, deviceId, files, ::filesResult)
            }
            Mode.CLIP -> {
                val text = plan?.clip ?: return
                phase = Phase.SENDING
                val req = QuickMessages.newReq()
                QuickClient.send(deviceId, req, QuickMessages.text(req, QuickMessages.Kind.CLIP_TEXT, text)) { r ->
                    finishWith(r.ok, when {
                        r.ok -> "노트북 클립보드에 복사했어요. 노트북에서 Ctrl+V로 붙여 넣으세요."
                        r.status == "disabled" -> SWITCH_QUICK
                        else -> QuickMessages.easy(r.status)
                    })
                }
            }
            Mode.URL -> {
                val url = plan?.url ?: return
                phase = Phase.SENDING
                val app = applicationContext
                LinkRuntime.sendPageHandoffAsync(deviceId, url, title, onUpdate = { r -> main.post { urlResult(app, r) } }) { r ->
                    runCatching { QuickOpenStore.recordIfSent(app, url, r.outcome, false) }
                    main.post { urlResult(app, r) }
                }
            }
        }
    }

    private fun filesResult(s: ShareSend.State) {
        if (s.allSent) finishWith(true, "파일 ${s.files.size}개를 $targetName 의 다운로드\\LinkBridge에 보냈어요.")
        else finishWith(false, "${s.files[s.index].name} (${s.index + 1}/${s.files.size})\n" + if (s.status == "disabled") SWITCH_QUICK else s.error.orEmpty())
    }

    private fun urlResult(app: Context, r: HandoffResult) {
        val good = r.outcome == HandoffOutcome.OPENED || r.outcome == HandoffOutcome.CONFIRM_PENDING
        val msg = if (r.outcome == HandoffOutcome.OPENED) app.getString(R.string.handoff_moved) else HandoffMessages.text(app, r)
        finishWith(good, msg)
    }

    private fun finishWith(good: Boolean, msg: String) {
        ok = good
        message = msg
        phase = Phase.DONE
        if (hidden || isDestroyed) {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun hide() {
        hidden = true
        Toast.makeText(applicationContext, "뒤에서 계속 보내요. 끝나면 알려 드릴게요.", Toast.LENGTH_SHORT).show()
        moveTaskToBack(true)
    }

    override fun onResume() {
        super.onResume()
        hidden = false
    }

    // ───────────── 화면 ─────────────

    @Composable
    private fun Sheet() {
        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.BottomCenter) {
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
                Column(Modifier.navigationBarsPadding().padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("노트북으로 보내기", style = MaterialTheme.typography.titleLarge)
                    when (phase) {
                        Phase.LOADING -> { Text("확인하는 중…"); Close("취소") }
                        Phase.CONFIRM -> Confirm()
                        Phase.SENDING -> Sending()
                        Phase.DONE -> Done()
                    }
                }
            }
        }
    }

    @Composable
    private fun Confirm() {
        val p = plan
        val modes = listOfNotNull(Mode.FILES.takeIf { files.isNotEmpty() }, Mode.URL.takeIf { p?.url != null }, Mode.CLIP.takeIf { p?.clip != null })
        if (mode !in modes) modes.firstOrNull()?.let { m -> androidx.compose.runtime.SideEffect { mode = m } }
        if (modes.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (m in modes) {
                if (m == mode) Button(onClick = {}) { Text(m.label, maxLines = 1) } else OutlinedButton(onClick = { mode = m }) { Text(m.label, maxLines = 1) }
            }
        }
        val what = when (mode) {
            Mode.FILES -> {
                Text("파일 ${files.size}개 → 노트북 다운로드\\LinkBridge 폴더", style = MaterialTheme.typography.titleMedium)
                for (f in files.take(5)) Text("${f.name} (${mb(f.size)})", maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (files.size > 5) Text("그 밖에 ${files.size - 5}개")
                "파일 ${files.size}개 보내기"
            }
            Mode.URL -> {
                Text("이 주소를 노트북 브라우저에서 열어요", style = MaterialTheme.typography.titleMedium)
                Text(p?.url.orEmpty(), maxLines = 3, overflow = TextOverflow.Ellipsis)
                "주소 열기"
            }
            Mode.CLIP -> {
                Text("이 글을 노트북 클립보드에 복사해요", style = MaterialTheme.typography.titleMedium)
                Text(p?.clip.orEmpty(), maxLines = 4, overflow = TextOverflow.Ellipsis)
                "글 보내기"
            }
        }
        for (r in rejected.take(5)) Text("보내지 않음 — $r", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (p?.clip == null) p?.clipProblem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Targets(what)
        Close("취소")
    }

    /** 어디로 보낼지: 보낼 수 있는 노트북마다 큰 버튼 하나. 없으면 이유. 연결 상태가 바뀌면 다시 그려진다. */
    @Composable
    private fun Targets(what: String) {
        if (mode == Mode.URL && !PageHandoffPrefs.enabled(this)) { Problem(getString(R.string.handoff_disabled)); return }
        val reach = LinkRuntime.reachable()
        val feature = when (mode) { Mode.FILES -> BigTransfer.FEATURE; Mode.CLIP -> QuickMessages.FEATURE_CLIP; Mode.URL -> null }
        val direct = reach.filter { !it.viaRelay }
        val able = if (feature == null) reach else direct.filter { LinkRuntime.peerFeatures(it.deviceId)?.contains(feature) == true }
        if (mode == Mode.FILES && ShareSend.busy()) { Problem("다른 파일을 보내는 중이에요. 끝난 뒤에 다시 해 주세요."); return }
        for (r in able) {
            val name = if (r.viaRelay) getString(R.string.share_via_internet, r.name) else r.name
            Button(onClick = { send(r.deviceId, r.name) }, modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp)) {
                Text("$name 에 $what", style = MaterialTheme.typography.titleMedium)
            }
        }
        if (able.isNotEmpty()) {
            val switch = if (mode == Mode.URL) "폰에서 넘긴 페이지 받기" else "폰이 보낸 글·그림 받기"
            Text("노트북 앱 [도구 허용]의 '$switch'가 켜져 있어야 해요.", style = MaterialTheme.typography.bodySmall)
            return
        }
        Problem(
            when {
                !LinkPrefs.hasPeers(this) -> getString(R.string.handoff_no_peers)
                direct.isNotEmpty() -> "노트북 앱이 이 기능을 지원하지 않아요. 노트북 앱을 최신으로 바꿔 주세요."
                reach.isNotEmpty() -> "파일과 글은 같은 Wi-Fi에서만 보낼 수 있어요. 노트북과 같은 Wi-Fi에 연결해 주세요."
                LinkRuntime.connecting(this) -> "노트북에 연결하는 중… 연결되면 버튼이 나와요."
                else -> getString(R.string.handoff_not_connected) + ". 노트북의 LinkBridge가 켜져 있는지 확인해 주세요."
            },
        )
    }

    @Composable
    private fun Sending() {
        if (mode == Mode.FILES) {
            val s = ShareSend.state
            val up = BigFiles.up
            if (s != null) Text("$targetName 에 보내는 중 (${s.index + 1}/${s.files.size})", style = MaterialTheme.typography.titleMedium)
            if (up != null) {
                Text(up.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LinearProgressIndicator(progress = { if (up.total > 0) (up.done.toFloat() / up.total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
                Text("${mb(up.done)} / ${mb(up.total)}" + (up.rate?.let { " · $it" } ?: ""))
            }
            OutlinedButton(onClick = { ShareSend.cancel() }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text("보내기 취소") }
        } else {
            Text(message)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Button(onClick = { hide() }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text("숨기고 계속 보내기") }
    }

    @Composable
    private fun Done() {
        Text(if (ok) "✓ 성공" else "✕ 보내지 못했어요", style = MaterialTheme.typography.titleMedium, color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        Text(message)
        if (!ok && target != null) Button(
            onClick = {
                val id = target ?: return@Button
                if (mode == Mode.FILES && ShareSend.state?.error != null) { phase = Phase.SENDING; ShareSend.retry(this@ShareReceiverActivity, id, ::filesResult) }
                else { phase = Phase.CONFIRM }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        ) { Text("다시 보내기") }
        Close("닫기")
    }

    @Composable
    private fun Problem(text: String) = Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)

    @Composable
    private fun Close(label: String) = OutlinedButton(onClick = { finish() }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) { Text(label) }

    private fun mb(n: Long) = if (n >= 1024 * 1024) "${n / 1024 / 1024} MB" else "${n / 1024} KB"

    companion object {
        /** 바로가기 [파일 보내기]: 파일 고르기 창부터 연다(고르고 확인해야 보낸다). */
        const val ACTION_PICK_FILES = "app.linkbridge.action.PICK_FILES"
        private const val MAX_URIS = 50
        private const val MAX_TEXT_READ = 20_000
        private const val SWITCH_QUICK = "노트북에서 '폰이 보낸 글·그림 받기'가 꺼져 있어요. 노트북 앱 [도구 허용]에서 켜 주세요."
    }
}
