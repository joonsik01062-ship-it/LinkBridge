package app.linkbridge.ui.tools

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.linkbridge.core.Summon
import app.linkbridge.link.LinkRuntime
import app.linkbridge.link.SummonClient
import app.linkbridge.link.SummonKey

private fun Context.activity(): Activity? { var c = this; while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }; return null }

private fun prefs(ctx: Context) = ctx.getSharedPreferences("lb_summon", Context.MODE_PRIVATE)

/**
 * 잊은 파일 소환(규격 2.35, 7번). 밖에서도(같은 Wi-Fi가 아니어도 인터넷 연결이 켜져 있으면) 노트북의 허용 폴더에서 파일 이름을 찾고
 * 2 MB 이하 파일 하나를 받는다. 요청마다 지문 확인이 필요하다(Keystore 키 서명). 노트북 앱에서 스위치(기본 꺼짐)와 허용 폴더, [폰 등록 시작]이 필요하다.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SummonCard() {
    val ctx = LocalContext.current
    val act = ctx.activity()
    val laptop = LinkRuntime.registered().firstOrNull()
    var query by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var enrolled by remember { mutableStateOf(SummonKey.exists() && prefs(ctx).getString("dev", null) == laptop?.deviceId) }
    val items = remember { mutableStateListOf<Summon.Item>() }

    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("잊은 파일 소환 (지문으로 확인)", style = MaterialTheme.typography.titleMedium)
            Text("노트북이 켜져 있고 앱이 실행 중이면, 밖에서도 노트북의 허용 폴더에서 파일 이름으로 찾아 받을 수 있어요. 파일은 2 MB까지만 인터넷으로 받아요(더 크면 같은 Wi-Fi에서). 요청마다 지문을 확인해요.", style = MaterialTheme.typography.bodySmall)
            if (laptop == null || act == null) { Text("연결(등록)된 노트북이 없어요.", style = MaterialTheme.typography.bodyMedium); return@Column }
            if (!enrolled) {
                Text("먼저 노트북 앱에서 '잊은 파일 소환'을 켜고 [폰 등록 시작]을 누른 뒤(2분 안에) 아래 버튼을 눌러 주세요.", style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    if (!SummonKey.canBiometric(act)) { msg = "지문(생체 인증)이 등록돼 있어야 해요. 폰 설정에서 지문을 먼저 등록해 주세요."; return@Button }
                    busy = true; msg = "노트북에 등록하는 중…"
                    SummonClient.enroll(laptop.deviceId, android.os.Build.MODEL ?: "폰") { st ->
                        busy = false
                        if (st == "ok") { prefs(ctx).edit().putString("dev", laptop.deviceId).apply(); enrolled = true; msg = "등록했어요." } else msg = Summon.easy(st)
                    }
                }, enabled = !busy) { Text("이 폰 등록 (지문 열쇠 만들기)") }
            } else {
                OutlinedTextField(value = query, onValueChange = { query = it.take(80) }, label = { Text("파일 이름(일부)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        busy = true; msg = "지문을 확인해 주세요…"; items.clear()
                        SummonClient.authed(act, laptop.deviceId, "search", query.trim(), "이름: ${query.trim()}") { rep, st ->
                            busy = false
                            if (rep != null && st == "ok") { items.addAll(Summon.items(rep)); msg = if (items.isEmpty()) "찾은 파일이 없어요." else "${items.size}개 찾았어요." } else msg = Summon.easy(st)
                        }
                    }, enabled = !busy && query.isNotBlank()) { Text("찾기") }
                    ConfirmButton("지문 열쇠 지우기", "지문 열쇠를 지울까요?", "이 폰의 지문 열쇠를 지워요. 다시 쓰려면 새로 등록해야 해요. 노트북 앱의 등록은 따로 지워야 해요.", enabled = !busy, outlined = true) { SummonKey.delete(); prefs(ctx).edit().remove("dev").apply(); enrolled = false; items.clear(); msg = "이 폰의 지문 열쇠를 지웠어요. 노트북 앱에서도 등록을 지워 주세요." }
                }
                items.forEach { it0 ->
                    Column(Modifier.fillMaxWidth()) {
                        Text("${it0.name}  (${it0.size / 1024} KB)", style = MaterialTheme.typography.titleSmall)
                        Text(it0.dir, style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            if (it0.size > Summon.MAX_FETCH) { msg = Summon.easy("too_big"); return@Button }
                            busy = true; msg = "지문을 확인해 주세요…"
                            SummonClient.authed(act, laptop.deviceId, "fetch", it0.id, "파일: ${it0.name}") { rep, st ->
                                val info = rep?.takeIf { st == "ok" }?.let { r -> Summon.fetchInfo(r) }
                                if (info == null) { busy = false; msg = if (st == "ok") "노트북이 받지 못했어요." else Summon.easy(st); return@authed }
                                SummonClient.download(laptop.deviceId, info, { d, n -> msg = "받는 중 $d/$n" }) { data, why ->
                                    busy = false
                                    msg = if (data == null) (if (why == "bad_hash") "받은 파일이 어긋나서 저장하지 않았어요. 다시 해 주세요." else Summon.easy(why))
                                    else if (SummonClient.save(ctx, info.name, data)) "다운로드\\LinkBridge에 '${Summon.safeName(info.name)}' 파일을 저장했어요." else "저장하지 못했어요."
                                }
                            }
                        }, enabled = !busy && it0.size <= Summon.MAX_FETCH) { Text(if (it0.size > Summon.MAX_FETCH) "너무 커요(같은 Wi-Fi에서)" else "받기") }
                    }
                }
            }
            msg?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
        }
    }
}
