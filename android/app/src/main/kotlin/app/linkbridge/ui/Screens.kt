package app.linkbridge.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.linkbridge.R

@Composable
fun TransferScreen() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.transfer_title), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.transfer_empty), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.transfer_sec_send), style = MaterialTheme.typography.titleMedium)
        PageSendCard()
        Text(stringResource(R.string.transfer_sec_view), style = MaterialTheme.typography.titleMedium)
        ScreenViewCard()
        PhoneMouseCard()
        LayoutCard()
        WebControlCard()
        Text(stringResource(R.string.transfer_sec_allow), style = MaterialTheme.typography.titleMedium)
        ScreenShareCard()
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.transfer_coming), style = MaterialTheme.typography.bodySmall)
    }
}
