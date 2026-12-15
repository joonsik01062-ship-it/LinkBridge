package app.linkbridge.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** 도구 탭 구역 F(배치 A): 카메라·사진으로 현실과 잇기. 5·35·36은 필요한 라이브러리·모델이 앱에 없어 설명 카드만 둔다(버튼 없음). */
@Composable
fun BatchASection() {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("카메라·사진으로 현실과 잇기", style = MaterialTheme.typography.titleLarge)
        Text("사진은 폰 안에서만 처리하고 저장하지 않아요. 노트북으로 보내려면 노트북 앱에서 '폰이 보낸 글·그림 받기'를 켜 두세요.", style = MaterialTheme.typography.bodyMedium)
        CutoutCard()
        ColorPickCard()
        ObjectShortcutCard()
        UnavailableCard(
            "현실 복붙(글자 인식)",
            "카메라로 비춘 글자를 읽어 노트북에 입력하는 기능이에요. 한국어 글자 인식 모델(ML Kit text-recognition-korean)이 이 앱에 들어 있지 않아 만들지 않았어요.",
            "추가해야 할 것: com.google.mlkit:text-recognition-korean(앱에 번들, 오프라인) + 카메라 미리보기용 CameraX.",
        )
        UnavailableCard(
            "자세 지킴이",
            "카메라로 앉은 자세를 보고 알려 주는 기능이에요(진단용이 아니에요). 자세 인식 모델(ML Kit pose-detection)이 이 앱에 들어 있지 않아 만들지 않았어요.",
            "추가해야 할 것: com.google.mlkit:pose-detection(번들) + CameraX. 영상은 저장하지 않고 카메라가 켜진 동안 표시를 항상 보여 줘야 해요.",
        )
        UnavailableCard(
            "손짓 리모컨",
            "손 모양을 1초 유지하면 노트북 동작을 실행하는 기능이에요. 손 모양 인식 모델(MediaPipe 제스처 인식 .task 파일과 tasks-vision 라이브러리)이 이 앱에 들어 있지 않아 만들지 않았어요.",
            "추가해야 할 것: com.google.mediapipe:tasks-vision + gesture_recognizer.task(assets) + CameraX.",
        )
    }
}

@Composable
private fun UnavailableCard(title: String, why: String, need: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text("지금은 쓸 수 없어요.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Text(why, style = MaterialTheme.typography.bodyMedium)
            Text(need, style = MaterialTheme.typography.bodySmall)
        }
    }
}
