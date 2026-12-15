package app.linkbridge.ui.tools.cam

import android.graphics.Bitmap
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import app.linkbridge.core.Cutout
import app.linkbridge.ui.minTouch

/** CameraX 로 사진 한 장을 찍어 메모리 비트맵으로만 준다(저장 안 함). 긴 변을 [max] 이하로 줄인다. */
@Composable
fun CameraCaptureDialog(max: Int, onBitmap: (Bitmap) -> Unit, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var handle by remember { mutableStateOf<CameraHandle?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("사진 찍기")
                CameraOnBadge("미리보기") { onClose() }
                Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(Color.Black)) {
                    CameraView(Modifier.fillMaxSize(), front = false, withCapture = true, onBound = { handle = it }, onError = { err = it })
                }
                err?.let { Text(it) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val cap: ImageCapture = handle?.imageCapture ?: return@Button
                        busy = true
                        cap.takePicture(ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageCapturedCallback() {
                            override fun onCaptureSuccess(image: ImageProxy) {
                                val b = runCatching { image.uprightBitmap() }.getOrNull(); image.close()
                                busy = false
                                if (b == null) { err = "사진을 읽지 못했어요"; return }
                                val (w, h) = Cutout.fitSize(b.width, b.height, max)
                                onBitmap(if (w == b.width) b else Bitmap.createScaledBitmap(b, w, h, true).also { b.recycle() })
                                onClose()
                            }
                            override fun onError(e: ImageCaptureException) { busy = false; err = "사진을 찍지 못했어요" }
                        })
                    }, enabled = handle?.imageCapture != null && !busy, modifier = Modifier.minTouch()) { Text(if (busy) "찍는 중…" else "찍기") }
                    OutlinedButton(onClick = onClose, modifier = Modifier.minTouch()) { Text("닫기(카메라 끄기)") }
                }
                Text("찍은 사진은 파일로 저장되지 않고 메모리에서만 써요.")
            }
        }
    }
}
