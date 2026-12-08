package app.linkbridge.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R

/** 연결 상태 6종(규격 11.1) + 아직 페어링된 기기가 없는 상태. 지금은 NONE만 쓴다(연결 기능 미구현). */
enum class ConnStatus(val text: Int, val dot: Color) {
    NONE(R.string.status_none, Color(0xFF9E9E9E)),
    DIRECT(R.string.status_direct, Color(0xFF2E7D32)),
    SEARCHING(R.string.status_searching, Color(0xFF9E9E9E)),
    PEER_OFF(R.string.status_peer_off, Color(0xFF9E9E9E)),
    AUTH_FAILED(R.string.status_auth_failed, Color(0xFFC62828)),
    ISOLATED(R.string.status_isolated, Color(0xFFF9A825)),
}

@Composable
fun DevicesScreen() {
    // 연결 기능이 아직 없으므로 항상 NONE. 연결된 척 하지 않는다.
    val status = ConnStatus.NONE
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.devices_title), style = MaterialTheme.typography.headlineMedium)
        Card(Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(12.dp).background(status.dot, CircleShape))
                Spacer(Modifier.size(12.dp))
                Text(stringResource(status.text), style = MaterialTheme.typography.bodyLarge)
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.devices_connect_hint), style = MaterialTheme.typography.bodyMedium)
                Button(onClick = {}, enabled = false) {
                    Text("${stringResource(R.string.devices_connect_phone)} · ${stringResource(R.string.not_ready)}")
                }
            }
        }
    }
}

@Composable
fun TransferScreen() {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.transfer_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.transfer_empty), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(4.dp))
        Button(onClick = {}, enabled = false) {
            Text("${stringResource(R.string.transfer_send_file)} · ${stringResource(R.string.not_ready)}")
        }
    }
}
