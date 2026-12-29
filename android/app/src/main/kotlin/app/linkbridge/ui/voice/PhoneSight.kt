package app.linkbridge.ui.voice

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import app.linkbridge.core.PhoneAiEngine
import app.linkbridge.core.VoiceLook
import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.sqrt

/** 노트북이 보낸 단추 그림에 번호를 붙여 폰 안의 AI에게 보인다. 그림은 메모리에만 있고 저장하지 않는다. */
class PhoneSight(private val ai: PhoneAiEngine) : VoiceSight {
    override fun ready() = ai.ready() && ai.canSee()
    override fun stop() = ai.stop()
    override fun list(pic: VoiceLook.Pic, end: (String?) -> Unit) = look(VoiceLook.LIST, grid(pic), VoiceLook.LIST_ASK, VoiceLook.LIST_TOKENS, end)
    override fun again(pic: VoiceLook.Pic, no: Int, end: (String?) -> Unit) = look(VoiceLook.NAME, one(pic, no), VoiceLook.NAME_ASK, VoiceLook.NAME_TOKENS, end)

    private fun look(system: String, png: ByteArray?, text: String, tokens: Int, end: (String?) -> Unit) = if (png == null) end(null) else ai.see(system, png, text, tokens, end)

    private fun sheet(pic: VoiceLook.Pic): Bitmap? {
        // 머리글만 먼저 보고, 말한 크기가 아니면 풀지 않는다.
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(pic.sheet, 0, pic.sheet.size, o)
        val rows = (pic.n + pic.cols - 1) / pic.cols
        if (o.outWidth != pic.cols * pic.cell || o.outHeight != rows * pic.cell) return null
        return BitmapFactory.decodeByteArray(pic.sheet, 0, pic.sheet.size)
    }

    private fun cell(pic: VoiceLook.Pic, no: Int) = pic.cellAt(no).let { (x, y) -> Rect(x, y, x + pic.cell, y + pic.cell) }

    private fun png(b: Bitmap) = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /** 시험 도구(tools/talk-ai/see/See.java 의 grid)와 같은 모양. */
    private fun grid(pic: VoiceLook.Pic): ByteArray? {
        val src = sheet(pic) ?: return null
        val cols = maxOf(2, ceil(sqrt(pic.n.toDouble())).toInt())
        val side = maxOf(cols, (pic.n + cols - 1) / cols)
        val cw = SIZE / side
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val g = Canvas(out)
        g.drawColor(Color.WHITE)
        val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
        val word = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFCC0000.toInt(); textSize = cw / 6f; typeface = Typeface.DEFAULT_BOLD }
        val line = Paint().apply { color = Color.LTGRAY; style = Paint.Style.STROKE }
        val size = cw * 2 / 3
        for (i in 0 until pic.n) {
            val x = i % cols * cw
            val y = i / cols * cw
            val left = x + (cw - size) / 2
            g.drawBitmap(src, cell(pic, i + 1), Rect(left, y + cw / 4, left + size, y + cw / 4 + size), smooth)
            g.drawText("${i + 1}", x + 8f, y + cw / 5f, word)
            g.drawRect(x.toFloat(), y.toFloat(), x + cw - 1f, y + cw - 1f, line)
        }
        return png(out)
    }

    private fun one(pic: VoiceLook.Pic, no: Int): ByteArray? {
        val src = sheet(pic) ?: return null
        val out = Bitmap.createBitmap(ONE, ONE, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, cell(pic, no), Rect(0, 0, ONE, ONE), Paint(Paint.FILTER_BITMAP_FLAG))
        return png(out)
    }

    private companion object {
        const val SIZE = 768
        const val ONE = 256
    }
}
