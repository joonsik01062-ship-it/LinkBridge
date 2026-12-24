package app.linkbridge.ui.tools.cam

import androidx.compose.runtime.getValue
import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.view.View
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.linkbridge.ui.hasPermissions
import app.linkbridge.ui.minTouch
import app.linkbridge.ui.rememberPermissionRequester
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 제작팀(카메라·ML) 공통: CameraX 카메라 층.
 * - 카메라 권한은 기능을 켤 때만 요청한다([rememberCameraStarter]).
 * - 화면을 떠나거나 앱이 뒤로 가면(생명주기가 STOPPED) CameraX 가 자동으로 멈추고, 컴포저블이 사라질 때는 직접 묶음을 푼다.
 * - 영상은 저장하지 않는다(분석 프레임은 처리 뒤 버림). 사용자가 [저장]을 누른 결과물만 메모리에서 다룬다.
 */

val camBg: ExecutorService by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "lb-cam-analyze").apply { isDaemon = true } } }

/** 한 장을 [rotation]만큼 돌려 똑바로 세운 비트맵으로(RGBA 분석 프레임용). 원본은 호출 쪽이 닫는다. */
fun ImageProxy.uprightBitmap(): Bitmap {
    val b = toBitmap()
    val r = imageInfo.rotationDegrees
    if (r == 0) return b
    val m = Matrix().apply { postRotate(r.toFloat()) }
    return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true).also { if (it !== b) b.recycle() }
}

/** 묶인 카메라를 조작하는 손잡이. [imageCapture] 는 사진 찍기를 요청했을 때만 있다. */
class CameraHandle(val camera: Camera, val imageCapture: ImageCapture?)

/** 카메라 권한이 있으면 바로, 없으면 요청한 뒤 [go] 한다. 거부하면 [denied]. */
@Composable
fun rememberCameraStarter(denied: () -> Unit = {}): (go: () -> Unit) -> Unit {
    val ctx = LocalContext.current
    val request = rememberPermissionRequester()
    return remember(ctx) {
        { go: () -> Unit ->
            if (ctx.hasPermissions(listOf(Manifest.permission.CAMERA))) go()
            else request(listOf(Manifest.permission.CAMERA)) { ok -> if (ok) go() else denied() }
        }
    }
}

/**
 * CameraX 미리보기(+선택: 분석, 사진). [analyze] 는 분석 스레드에서 불리며 프레임을 직접 닫지 않는다(여기서 닫는다).
 * [front] 가 true 면 앞 카메라(미리보기는 거울처럼 뒤집혀 보인다). 컴포저블이 사라지면 묶음을 푼다.
 */
@Composable
fun CameraView(
    modifier: Modifier,
    front: Boolean,
    analyze: ((ImageProxy) -> Unit)? = null,
    withCapture: Boolean = false,
    onBound: (CameraHandle?) -> Unit = {},
    onError: (String) -> Unit = {},
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val pv = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER; implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    val analyzeNow by androidx.compose.runtime.rememberUpdatedState(analyze)
    val onBoundNow by androidx.compose.runtime.rememberUpdatedState(onBound)
    val onErrorNow by androidx.compose.runtime.rememberUpdatedState(onError)
    val hasAnalyze = analyze != null
    // 이 미리보기가 떠 있는 동안 자리 지킴이 카메라는 놓는다(카메라는 한 번에 하나).
    DisposableEffect(Unit) {
        val who = Any()
        app.linkbridge.ui.future.FxRuntime.holdCamera(who, true)
        onDispose { app.linkbridge.ui.future.FxRuntime.holdCamera(who, false) }
    }
    DisposableEffect(owner, front, withCapture, hasAnalyze) {
        var provider: ProcessCameraProvider? = null
        var disposed = false
        var bound: Array<androidx.camera.core.UseCase> = emptyArray()
        val fut = ProcessCameraProvider.getInstance(ctx)
        val main = ContextCompat.getMainExecutor(ctx)
        fut.addListener({
            if (disposed) return@addListener
            runCatching {
                val p = fut.get(); provider = p
                val sel = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                if (!p.hasCamera(sel)) { onErrorNow(if (front) "앞 카메라를 찾지 못했어요" else "카메라를 찾지 못했어요"); return@addListener }
                val prev = Preview.Builder().build().also { it.surfaceProvider = pv.surfaceProvider }
                val cases = ArrayList<androidx.camera.core.UseCase>().apply { add(prev) }
                if (hasAnalyze) {
                    val an = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()
                    an.setAnalyzer(camBg) { img -> try { if (!disposed) analyzeNow?.invoke(img) } finally { img.close() } }
                    cases += an
                }
                val cap = if (withCapture) ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build().also { cases += it } else null
                val arr = cases.toTypedArray()
                val cam = p.bindToLifecycle(owner, sel, *arr)
                bound = arr
                if (disposed) { p.unbind(*arr); return@addListener }
                onBoundNow(CameraHandle(cam, cap))
            }.onFailure { if (!disposed) onErrorNow("카메라를 시작하지 못했어요(다른 앱이 쓰는 중일 수 있어요)") }
        }, main)
        onDispose {
            disposed = true
            runCatching { if (bound.isNotEmpty()) provider?.unbind(*bound) }
            onBoundNow(null)
        }
    }
    AndroidView(factory = { (pv.parent as? android.view.ViewGroup)?.removeView(pv); pv }, modifier = modifier)
}

/** 카메라가 켜진 동안 항상 보이는 표시와 끄기 버튼. */
@Composable
fun CameraOnBadge(what: String, onStop: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color(0xFFB71C1C)).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(Color.White))
        Text("카메라 켜짐 · $what · 영상은 저장하지 않아요", color = Color.White, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = onStop, modifier = Modifier.minTouch()) { Text("끄기", color = Color.White) }
    }
}

@Composable
fun CameraNotice() {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("카메라는 켠 동안만 쓰고, 이 화면을 나가거나 앱이 뒤로 가면 자동으로 꺼져요. 카메라를 오래 켜 두면 배터리를 많이 써요.", style = MaterialTheme.typography.bodySmall)
    }
}

/** 영상 좌표 → 화면 좌표 도우미를 쓰는 오버레이의 공통 크기 기억. */
class FrameSize { @Volatile var w = 0; @Volatile var h = 0 }

fun Context.cameraAvailable(): Boolean = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
