package app.linkbridge.ui.tools.cam

import android.content.Context
import android.graphics.Bitmap
import app.linkbridge.core.Cutout
import app.linkbridge.core.MaskTools
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter

/** 번들 모델로 하는 사진 처리(폰 안에서만, 인터넷 없음). 모두 메인 스레드가 아닌 곳에서 부른다. */

/** 자동 오리기(아이디어 15): MediaPipe ImageSegmenter 의 카테고리 마스크에서 "배경이 아닌 것"을 앞으로 본다. */
object SubjectSegmenter {
    enum class Model(val label: String, val asset: String) {
        DEEPLAB("물건·사람(DeepLab, 21종)", "models/deeplab_v3.tflite"),
        SELFIE("사람 전용(Selfie)", "models/selfie_segmenter.tflite"),
    }

    class Out(val cut: Cutout.Result, val foregroundFrac: Float)

    /**
     * [bmp] 를 자동으로 오린다. [limit](이미지 픽셀 좌표 윤곽)를 주면 그 안쪽만 남겨 손으로 다듬는다.
     * 실패하면 이유(쉬운 말)를 [Result.failure] 로 준다. 앞이 거의 없거나 전체면 실패로 본다.
     */
    fun cut(ctx: Context, bmp: Bitmap, model: Model, limit: List<Cutout.Pt>? = null): Result<Out> = runCatching {
        val opts = ImageSegmenter.ImageSegmenterOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(model.asset).build())
            .setRunningMode(RunningMode.IMAGE)
            .setOutputCategoryMask(true).setOutputConfidenceMasks(false)
            .build()
        val seg = ImageSegmenter.createFromOptions(ctx.applicationContext, opts)
        try {
            val res = seg.segment(BitmapImageBuilder(bmp).build())
            val mpMask = res.categoryMask().orElse(null) ?: error("분할 결과가 비었어요")
            val mw = mpMask.width; val mh = mpMask.height
            val buf = ByteBufferExtractor.extract(mpMask).also { it.rewind() }
            var m = BooleanArray(mw * mh) { buf.get(it).toInt() != 0 }
            if (limit != null && limit.size >= Cutout.MIN_POINTS) {
                for (y in 0 until mh) for (x in 0 until mw) if (m[y * mw + x]) {
                    val ix = (x + 0.5f) * bmp.width / mw; val iy = (y + 0.5f) * bmp.height / mh
                    if (!Cutout.inside(limit, ix, iy)) m[y * mw + x] = false
                }
            }
            m = MaskTools.largestComponent(m, mw, mh) ?: error("앞에 있는 물건을 찾지 못했어요. 윤곽을 직접 그려 보세요.")
            val frac = m.count { it }.toFloat() / m.size
            if (frac > 0.97f && limit == null) error("배경과 물건을 나누지 못했어요. 윤곽을 직접 그려 보세요.")
            val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
            val r = MaskTools.apply(px, bmp.width, bmp.height, m, mw, mh) ?: error("오린 영역이 너무 작아요")
            Out(r, frac)
        } finally { runCatching { seg.close() } }
    }
}

/** 실물 인식(아이디어 26): MediaPipe ImageEmbedder(MobileNetV3 small)로 사진을 벡터로 바꾼다. */
object ObjectEmbedder {
    private var emb: ImageEmbedder? = null
    private const val ASSET = "models/mobilenet_v3_small.tflite"

    @Synchronized
    fun embed(ctx: Context, bmp: Bitmap): Result<FloatArray> = runCatching {
        val e = emb ?: ImageEmbedder.createFromOptions(
            ctx.applicationContext,
            ImageEmbedder.ImageEmbedderOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(ASSET).build())
                .setRunningMode(RunningMode.IMAGE).setL2Normalize(true).build(),
        ).also { emb = it }
        val r = e.embed(BitmapImageBuilder(bmp).build())
        r.embeddingResult().embeddings().firstOrNull()?.floatEmbedding() ?: error("특징을 뽑지 못했어요")
    }

    @Synchronized fun close() { runCatching { emb?.close() }; emb = null }

    /** 가운데 정사각형(짧은 변의 [frac])만 잘라 낸다 — 사용자가 물건을 가운데 틀에 맞춰 찍는다. */
    fun centerCrop(b: Bitmap, frac: Float = 0.6f): Bitmap {
        val s = (minOf(b.width, b.height) * frac).toInt().coerceAtLeast(16)
        return Bitmap.createBitmap(b, (b.width - s) / 2, (b.height - s) / 2, s, s)
    }
}
