package app.linkbridge.link

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import android.widget.Toast
import app.linkbridge.core.MediaBrowse
import app.linkbridge.core.MsgType
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * 노트북이 폰의 최근 사진·영상을 보고 가져간다([MediaBrowse]). 기본 꺼짐: 폰의 스위치를 켠 때만 답한다.
 * MediaStore의 사진·영상만 읽고, 보낼 때는 [ShareSend](큰 파일 보내기)를 쓴다. 파일 이름·내용은 기록하지 않는다.
 */
object MediaServer {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "lb-media").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("lb_media", Context.MODE_PRIVATE)
    fun enabled(c: Context) = sp(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, v: Boolean) {
        sp(c).edit().putBoolean("enabled", v).apply()
        // 끄면 보내던 사진도 바로 멈춘다.
        if (!v && sending) ShareSend.cancel()
    }
    @Volatile private var sending = false

    /** 설정 화면에서 물을 권한. */
    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** 0=못 읽음, 1=고른 것만, 2=전부. */
    fun access(c: Context): Int = when {
        Build.VERSION.SDK_INT >= 33 && (granted(c, Manifest.permission.READ_MEDIA_IMAGES) || granted(c, Manifest.permission.READ_MEDIA_VIDEO)) -> 2
        Build.VERSION.SDK_INT >= 34 && granted(c, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> 1
        Build.VERSION.SDK_INT < 33 && granted(c, Manifest.permission.READ_EXTERNAL_STORAGE) -> 2
        else -> 0
    }

    fun onFrame(ctx: Context, deviceId: String, body: ByteArray) {
        val r = MediaBrowse.parse(body) ?: return
        val app = ctx.applicationContext
        io.execute {
            val reply = { b: ByteArray -> LinkRuntime.sendScreenFrame(deviceId, MsgType.MEDIA_RES, b); Unit }
            runCatching {
                when {
                    !enabled(app) -> reply(MediaBrowse.result(r.req, "off"))
                    access(app) == 0 -> reply(MediaBrowse.result(r.req, "permission"))
                    r is MediaBrowse.Req.List -> reply(list(app, r))
                    r is MediaBrowse.Req.Thumb -> reply(thumb(app, r))
                    r is MediaBrowse.Req.Send -> send(app, deviceId, r, reply)
                }
            }.onFailure { reply(MediaBrowse.result(r.req, "failed")) }
        }
    }

    private val files: Uri get() = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
    private val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
    private val kinds = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE},${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"

    private fun uri(id: MediaBrowse.Id): Uri = ContentUris.withAppendedId(if (id.video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.n)

    private fun list(app: Context, r: MediaBrowse.Req.List): ByteArray {
        val out = ArrayList<MediaBrowse.Item>()
        var more = false
        app.contentResolver.query(files, cols, kinds, null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC, ${MediaStore.MediaColumns._ID} DESC")?.use { c ->
            if (c.moveToPosition(r.page * MediaBrowse.PAGE)) {
                do {
                    val video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    out += MediaBrowse.Item(MediaBrowse.Id(video, c.getLong(0)), c.getString(2) ?: "", c.getLong(3), c.getLong(4))
                } while (out.size < MediaBrowse.PAGE && c.moveToNext())
                more = c.moveToNext()
            }
        } ?: return MediaBrowse.result(r.req, "failed")
        return MediaBrowse.list(r.req, out, more, access(app) == 1)
    }

    private fun thumb(app: Context, r: MediaBrowse.Req.Thumb): ByteArray {
        val bmp = app.contentResolver.loadThumbnail(uri(r.id), Size(200, 200), null)
        val out = ByteArrayOutputStream()
        for (q in intArrayOf(75, 55, 35)) {
            out.reset()
            bmp.compress(Bitmap.CompressFormat.JPEG, q, out)
            if (out.size() * 4 / 3 + 4 <= MediaBrowse.MAX_THUMB) break
        }
        return MediaBrowse.thumb(r.req, Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
    }

    private fun send(app: Context, deviceId: String, r: MediaBrowse.Req.Send, reply: (ByteArray) -> Unit) {
        val found = r.ids.mapNotNull { id ->
            app.contentResolver.query(uri(id), arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED), null, null, null)?.use { c ->
                if (c.moveToFirst()) ShareSend.File(uri(id), c.getString(0) ?: "$id", c.getLong(1), c.getLong(2) * 1000) else null
            }
        }
        if (found.isEmpty()) return reply(MediaBrowse.result(r.req, "failed"))
        main.post {
            if (ShareSend.busy()) { io.execute { reply(MediaBrowse.result(r.req, "busy")) }; return@post }
            Toast.makeText(app, "노트북이 사진·영상 ${found.size}개를 가져가요.", Toast.LENGTH_SHORT).show()
            sending = true
            ShareSend.start(app, deviceId, found) { s ->
                if (!s.running) sending = false
                val done = if (s.allSent) s.files.size else s.index
                io.execute { reply(MediaBrowse.result(r.req, if (s.allSent) "ok" else "failed", done)) }
            }
        }
    }
}
