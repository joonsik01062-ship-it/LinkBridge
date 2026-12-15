package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import app.linkbridge.ui.tools.cam.HandRemoteCard
import app.linkbridge.ui.tools.cam.LiveColorCard
import app.linkbridge.ui.tools.cam.ObjectImageCard
import app.linkbridge.ui.tools.cam.PostureCard
import app.linkbridge.ui.tools.cam.TextCaptureCard

/**
 * 도구 탭 구역 F(배치 A + 제작-카메라): 카메라·사진으로 현실과 잇기.
 * 5·15·21·26·35·36 모두 CameraX + 번들 모델(ML Kit·MediaPipe)로 폰 안에서 처리한다. 모든 카메라 기능은 켤 때만 권한을 요청하고, 켜진 동안 표시가 보이며, 화면을 떠나면 꺼진다.
 * 구현은 ui/tools/cam 폴더, 문서는 docs/제작-카메라.md.
 */
@Composable
fun BatchASection() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("카메라·사진으로 현실과 잇기", style = MaterialTheme.typography.titleLarge)
        Text("사진·영상은 폰 안에서만 처리하고 저장하지 않아요. 노트북으로 보내려면 노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요. 카메라는 켠 기능을 쓰는 동안만 켜지고 배터리를 많이 써요.", style = MaterialTheme.typography.bodyMedium)
        TextCaptureCard()
        CutoutCard()
        LiveColorCard()
        ColorPickCard()
        ObjectImageCard()
        ObjectShortcutCard()
        PostureCard()
        HandRemoteCard()
    }
}
