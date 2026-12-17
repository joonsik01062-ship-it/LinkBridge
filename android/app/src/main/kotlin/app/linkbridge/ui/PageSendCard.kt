package app.linkbridge.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.linkbridge.R
import app.linkbridge.core.PageHandoff
import app.linkbridge.core.link.HandoffOutcome
import app.linkbridge.link.HandoffMessages
import app.linkbridge.link.LinkPrefs
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.PageHandoffPrefs

/**
 * 전송 탭의 "페이지 주소 보내기" 카드. 주소를 붙여 넣고 [노트북으로 보내기]를 누르면 연결된 노트북(같은 Wi-Fi 또는 인터넷)으로 보낸다.
 * 연결된 노트북이 없으면 기다리지 않고 그렇게 알린다. 결과 문구는 공유 메뉴와 같다([HandoffMessages]).
 */
@Composable
fun PageSendCard() {
    val ctx = LocalContext.current
    val tick = rememberResumeTick() // 설정에서 스위치를 바꾸고 돌아오면 다시 읽는다
    val enabled = run { tick; PageHandoffPrefs.enabled(ctx) }
    var input by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var pasteEmpty by remember { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val reach = LinkRuntime.reachable() // 화면 상태를 읽으므로 연결이 바뀌면 다시 그려진다
    val target = reach.firstOrNull { it.deviceId == picked } ?: reach.firstOrNull()
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            HubTitle(stringResource(R.string.pagesend_title), style = MaterialTheme.typography.titleMedium)
            HubDesc(stringResource(R.string.pagesend_desc), style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = input,
                onValueChange = { input = it; result = null },
                label = { Text(stringResource(R.string.pagesend_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, capitalization = KeyboardCapitalization.None),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = {
                        val t = clipboardText(ctx)
                        if (t.isNullOrBlank()) pasteEmpty = true else { input = t.trim(); pasteEmpty = false; result = null }
                    },
                    modifier = Modifier.minTouch(),
                ) { Text(stringResource(R.string.pagesend_paste)) }
                Button(
                    onClick = {
                        // 공유 메뉴처럼 글 속의 첫 주소를 쓴다(주소만 붙여 넣어도 되고, 앞뒤에 글이 있어도 된다).
                        val url = PageHandoff.extractFirstUrl(input) ?: input.trim()
                        val t = target
                        if (t == null) {
                            result = ctx.getString(noTargetRes(ctx))
                        } else {
                            sending = true; result = null
                            val sent = input
                            // 노트북이 열었으면 이 카드의 입력칸(원본 사본)을 비운다. 그사이 사용자가 고쳐 썼으면 건드리지 않는다.
                            fun settle(r: app.linkbridge.core.link.HandoffResult) {
                                if (r.outcome == HandoffOutcome.OPENED) {
                                    if (input == sent) input = ""
                                    result = ctx.getString(R.string.handoff_moved_card)
                                } else result = HandoffMessages.text(ctx, r)
                            }
                            LinkRuntime.sendPageHandoffAsync(
                                t.deviceId, url,
                                // 노트북 사용자가 확인 창에서 고른 뒤 도착하는 두 번째 ACK: 카드를 최종 상태로 바꾼다.
                                onUpdate = { r -> mainHandler.post { settle(r) } },
                            ) { r ->
                                mainHandler.post { sending = false; settle(r) }
                            }
                        }
                    },
                    enabled = enabled && !sending && input.isNotBlank(),
                    modifier = Modifier.minTouch(),
                ) { Text(stringResource(R.string.pagesend_button)) }
            }
            if (pasteEmpty) Text(stringResource(R.string.pagesend_paste_empty), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            if (reach.size > 1) {
                Text(stringResource(R.string.pagesend_pick), style = MaterialTheme.typography.bodyLarge)
                for (r in reach) {
                    Row(
                        Modifier.fillMaxWidth().selectable(selected = r.deviceId == target?.deviceId, role = Role.RadioButton, onClick = { picked = r.deviceId }).minTouch(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = r.deviceId == target?.deviceId, onClick = null)
                        val label = if (r.viaRelay) stringResource(R.string.share_via_internet, r.name) else r.name
                        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
            when {
                !enabled -> Text(stringResource(R.string.pagesend_off), style = MaterialTheme.typography.bodyMedium)
                sending -> Text(stringResource(R.string.pagesend_sending), style = MaterialTheme.typography.bodyMedium)
                result != null -> Text(result!!, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
                target == null -> Text(stringResource(if (!LinkPrefs.hasPeers(ctx)) R.string.handoff_no_peers else if (LinkRuntime.connecting(ctx)) R.string.handoff_connecting else R.string.pagesend_waiting), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private fun noTargetRes(ctx: Context): Int = when {
    !LinkPrefs.hasPeers(ctx) -> R.string.handoff_no_peers
    LinkRuntime.connecting(ctx) -> R.string.handoff_connecting
    else -> R.string.handoff_not_connected
}

private fun clipboardText(ctx: Context): String? =
    ctx.getSystemService(ClipboardManager::class.java)?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()

