package org.infiniteworship.android.visual

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.infiniteworship.android.Design

/**
 * Android-only CJK glyph rasterizer (v3 §4). Reuses one 384×384 ARGB bitmap,
 * one Canvas, one Paint, and one IntArray pixel buffer across rasterizations
 * on the repository's single-thread executor. The returned Boolean mask is a
 * local value; neither the bitmap nor the mask is retained by
 * [FourierCharacter].
 */
class GlyphRasterizer(private val context: Context? = null) : AutoCloseable {

    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private val pixels = IntArray(SIZE * SIZE)
    private val paint: Paint by lazy {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            textAlign = Paint.Align.CENTER
        }
    }

    /** Family resolved for the most recent [rasterize] call, or null when unresolved. */
    @Volatile
    var lastResolvedFamily: String? = null
        private set

    /**
     * Rasterize [char] into a fresh Boolean ink mask, or null when no CJK
     * typeface resolves the glyph or fewer than [MIN_INK] pixels are inked.
     */
    @Synchronized
    fun rasterize(char: Char): BooleanArray? {
        val resolved = Design.resolveCjkTypeface(context?.applicationContext, char.toString())
        lastResolvedFamily = resolved?.family
        if (resolved == null) return null

        val target = bitmap ?: Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888).also {
            bitmap = it
            canvas = Canvas(it)
        }
        val targetCanvas = canvas ?: return null
        target.eraseColor(Color.TRANSPARENT)

        paint.typeface = resolved.typeface
        paint.textSize = TEXT_SIZE
        val metrics = paint.fontMetrics
        // CSS textBaseline = 'middle', offset downward by 2% of the raster.
        val centerY = SIZE / 2f + Y_OFFSET
        val baselineY = centerY - (metrics.ascent + metrics.descent) / 2f
        targetCanvas.drawText(char.toString(), SIZE / 2f, baselineY, paint)

        target.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        return extractMask(pixels, SIZE)
    }

    @Synchronized
    override fun close() {
        bitmap?.recycle()
        bitmap = null
        canvas = null
        pixels.fill(0)
    }

    companion object {
        const val SIZE: Int = FourierCharacter.CJK_RASTER
        const val TEXT_SIZE: Float = 307f
        val Y_OFFSET: Float = SIZE * 0.02f
        const val ALPHA_THRESHOLD: Int = 96
        const val MIN_INK: Int = 40

        /** OpenDesign CJK_PATTERN: CJK Unified Ideographs + Compatibility Ideographs. */
        fun isCjk(char: Char): Boolean {
            val code = char.code
            return code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF ||
                code in 0xF900..0xFAFF
        }

        /**
         * Pure mask extraction: alpha > [alphaThreshold] marks ink; fewer than
         * [minInk] inked pixels returns null. Never retains [pixels].
         */
        fun extractMask(
            pixels: IntArray,
            size: Int = SIZE,
            alphaThreshold: Int = ALPHA_THRESHOLD,
            minInk: Int = MIN_INK,
        ): BooleanArray? {
            val count = size * size
            if (pixels.size < count) return null
            val mask = BooleanArray(count)
            var ink = 0
            for (i in 0 until count) {
                val alpha = (pixels[i] ushr 24) and 0xFF
                if (alpha > alphaThreshold) {
                    mask[i] = true
                    ink += 1
                }
            }
            return if (ink < minInk) null else mask
        }
    }
}
