package app.linkbridge.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import app.linkbridge.core.FtDir
import app.linkbridge.core.FtMotion

/**
 * 카메라로 손의 큰 움직임 방향만 본다(간이). **손가락·관절(랜드마크) 인식이 아니다** — MediaPipe 모델이 이 환경에 없어 만들지 않았다.
 * Camera2(OS 기본 API, 새 의존성 없음) + 작은 밝기 프레임(약 160x120)만 쓰고, 화면에 미리보기를 그리지 않으며 영상을 저장·전송하지 않는다.
 * 켜는 쪽(컨트롤러)이 권한·안내·표시 칩을 책임진다. [stop] 은 몇 번 불러도 안전하다.
 */
class MotionCamera(private val ctx: Context, private val displayRotationDeg: () -> Int, private val onSwipe: (FtDir) -> Unit, private val onFail: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    @Volatile private var gen = 0
    val running: Boolean get() = thread != null

    /** 쓸 수 있는 카메라가 하나라도 있는지(전면 우선). */
    fun available(): Boolean = pick() != null

    private fun pick(): Pair<String, CameraCharacteristics>? {
        val m = cm ?: return null
        val list = runCatching { m.cameraIdList.map { it to m.getCameraCharacteristics(it) } }.getOrNull() ?: return null
        return list.firstOrNull { it.second.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT } ?: list.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        val (id, ch) = pick() ?: run { onFail("카메라를 찾지 못했어요"); return }
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val size = map?.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width >= 160 && it.height >= 120 }?.minByOrNull { it.width * it.height }
        if (size == null) { onFail("이 카메라는 작은 영상을 지원하지 않아요"); return }
        val front = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val my = ++gen
        val th = HandlerThread("lb-motion-cam").also { it.start() }
        thread = th
        val h = Handler(th.looper)
        val motion = FtMotion()
        val buf = arrayOfNulls<ByteArray>(1)
        var lastT = 0L
        val rd = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
        reader = rd
        rd.setOnImageAvailableListener({ r ->
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val now = android.os.SystemClock.uptimeMillis()
                if (my != gen || now - lastT < 90) return@setOnImageAvailableListener // 약 10fps 로 줄여 배터리를 아낀다
                lastT = now
                val p = img.planes[0]; val bb = p.buffer
                var b = buf[0]
                if (b == null || b.size < bb.remaining()) { b = ByteArray(bb.remaining()); buf[0] = b }
                bb.get(b, 0, bb.remaining())
                val v = motion.feed(now, b, img.width, img.height, p.rowStride)
                if (v != null) {
                    val dir = FtMotion.direction(v.first, v.second, sensor, displayRotationDeg(), front)
                    main.post { if (my == gen) onSwipe(dir) }
                }
            } finally { img.close() }
        }, h)
        try {
            cm!!.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (my != gen) { d.close(); return }
                    device = d
                    try {
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(rd.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (my != gen) { s.close(); return }
                                session = s
                                runCatching {
                                    val rq = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(rd.surface) }
                                    s.setRepeatingRequest(rq.build(), null, h)
                                }.onFailure { main.post { fail(my, "카메라를 시작하지 못했어요") } }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { main.post { fail(my, "카메라를 시작하지 못했어요") } }
                        }, h)
                    } catch (_: Exception) { main.post { fail(my, "카메라를 시작하지 못했어요") } }
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); main.post { fail(my, "카메라 연결이 끊겼어요") } }
                override fun onError(d: CameraDevice, error: Int) { d.close(); main.post { fail(my, "다른 앱이 카메라를 쓰고 있거나 열 수 없어요") } }
            }, h)
        } catch (_: SecurityException) { stop(); onFail("카메라 권한이 없어요") }
        catch (_: Exception) { stop(); onFail("카메라를 열지 못했어요") }
    }

    private fun fail(my: Int, msg: String) { if (my != gen) return; stop(); onFail(msg) }

    fun stop() {
        gen++
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { reader?.setOnImageAvailableListener(null, null); reader?.close() }; reader = null
        thread?.quitSafely(); thread = null
    }
}
