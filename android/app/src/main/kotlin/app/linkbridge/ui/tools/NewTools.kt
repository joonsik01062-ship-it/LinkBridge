package app.linkbridge.ui.tools

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.BigTransfer
import app.linkbridge.link.BigFiles
import app.linkbridge.link.FinClient
import app.linkbridge.link.LinkRuntime

/*
 * 완성 라운드(제작팀 R)의 새 도구 화면 모음. 도구 목록(재설계 중인 ToolsScreen/링)에는 이 파일의 @Composable만 등록하면 된다.
 *   BigSendCard()      — 큰 파일 노트북으로 보내기(이어 보내기·취소)           [1]
 *   PushInboxCard()    — 노트북이 보내자고 한 파일 받기/거절                   [2]
 *   VaultAdminCard()   — 금고 보관 현황·버전/폴더 삭제                         [3]
 *   PresentationCoachCard() — 발표 코치(슬라이드별 시간·대본 따라가기·연습 기록) [4]
 *   SignaturePlaceCard()   — 서명을 노트북에서 클릭한 위치마다 붙이기          [5]
 *   MacroSafeCard()    — 안전 동작 묶음(주소·프로그램·창 배치·단축키)           [6]
 *   SummonCard()       — 잊은 파일 소환(지문 서명, 기본 꺼짐)                  [7]
 */

private fun mb(n: Long) = if (n >= 1024 * 1024) "${n / 1024 / 1024} MB" else "${n / 1024} KB"

@Composable
private fun ProgressBlock(p: BigFiles.Progress) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${p.title} — ${mb(p.done)} / ${mb(p.total)}", style = MaterialTheme.typography.bodyMedium)
        if (p.running || p.done > 0) LinearProgressIndicator(progress = { if (p.total > 0) (p.done.toFloat() / p.total).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
        p.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}

/** 큰 파일(2 GB까지)을 노트북 다운로드\LinkBridge로 보낸다. 끊기면 [이어 보내기]. 노트북 앱의 '폰이 보낸 글·그림 받기'가 켜져 있어야 한다. */
@Composable
fun BigSendCard() {
    val ctx = LocalContext.current
    val peer = LinkRuntime.directPeer(BigTransfer.FEATURE)
    val big = peer != null && FinClient.supports(peer.deviceId, BigTransfer.FEATURE)
    var msg by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || peer == null) return@rememberLauncherForActivityResult
        val m = BigFiles.meta(ctx, uri)
        if (m == null || m.second <= 0) { msg = "파일 정보를 읽지 못했어요."; return@rememberLauncherForActivityResult }
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        msg = null
        BigFiles.startUpload(ctx, peer.deviceId, uri, m.first, m.second, m.third)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("큰 파일 보내기", style = MaterialTheme.typography.titleMedium)
            Text("2 GB까지, 조각으로 나눠 보내요. 끊기면 받은 곳부터 이어 보내고, 노트북은 임시 파일에 받다가 해시가 맞을 때만 새 이름으로 저장해요. 노트북의 남은 공간이 모자라면 시작 전에 알려 줘요. 노트북 앱의 '폰이 보낸 글·그림 받기'가 켜져 있어야 해요(기본 꺼짐).", style = MaterialTheme.typography.bodyMedium)
            if (peer == null) Text("같은 Wi-Fi로 노트북에 직접 연결돼 있어야 해요.", style = MaterialTheme.typography.bodyMedium)
            else if (!big) Text("노트북 앱이 큰 파일 전송을 아직 지원하지 않아요(앱을 최신으로). 20 MB 이하는 다른 카드에서 보낼 수 있어요.", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { picker.launch(arrayOf("*/*")) }, enabled = big && BigFiles.up?.running != true) { Text("파일 고르기") }
                if (BigFiles.up?.running == true) OutlinedButton(onClick = { BigFiles.cancelUpload() }) { Text("보내기 취소") }
                if (BigFiles.up?.resumable == true && BigFiles.up?.running != true) Button(onClick = { BigFiles.resumeUpload(ctx) }) { Text("이어 보내기") }
            }
            BigFiles.up?.let { ProgressBlock(it) }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

/** 노트북에서 '폰으로 보내기'(끌어다 놓기 포함)를 누르면 여기에 제안이 떠요. [받기]를 눌러야 전송이 시작돼요. */
@Composable
fun PushInboxCard() {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val v = FinClient.pushVersion
    val offers = FinClient.pushOffers()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("노트북이 보내는 파일", style = MaterialTheme.typography.titleMedium)
            Text("노트북 앱에서 파일을 끌어다 놓거나 [폰으로 보내기]를 누르면 여기에 나타나요. 받기를 누르기 전에는 아무것도 저장되지 않고, 받은 파일은 다운로드/LinkBridge에 저장돼요. (손가락이 화면 위에 '올려 두기'만 하는 호버는 터치 화면에 없어서 지원하지 않아요.)", style = MaterialTheme.typography.bodyMedium)
            if (offers.isEmpty()) Text("지금 도착한 제안이 없어요.", style = MaterialTheme.typography.bodyMedium)
            for ((dev, o) in offers) {
                Text("${o.name} (${mb(o.size)})", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { BigFiles.accept(ctx, dev, o) }, enabled = BigFiles.down?.running != true) { Text("받기") }
                    OutlinedButton(onClick = { BigFiles.decline(dev, o) }) { Text("거절") }
                }
            }
            if (BigFiles.down?.running == true) OutlinedButton(onClick = { BigFiles.cancelDownload() }) { Text("받기 취소") }
            BigFiles.down?.let { ProgressBlock(it) }
        }
    }
}
