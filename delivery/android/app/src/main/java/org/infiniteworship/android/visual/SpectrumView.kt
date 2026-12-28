package org.infiniteworship.android.visual

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Harmonic spectrum bars for the top-20 Fourier coefficients (v3 §5 /
 * OpenDesign drawSpectrum). Drawing reuses preallocated paints; only
 * setCharacter allocates the compact top-20 primitive arrays.
 */
class SpectrumView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val pad = 8f * density
    private val labelSpace = 17f * density
    private val gap = 3f * density
    private val barWidthMin = 2f * density
    private val minBarHeight = 1.5f * density
    private val borderWidth = 1f * density
    private val textSize = 8f * density
    private val emptyTextSize = 9f * density

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(31, 118, 179, 201)
        strokeWidth = 1f * density
        style = Paint.Style.STROKE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2976B3C9")
        strokeWidth = borderWidth
        style = Paint.Style.STROKE
    }
    private val backgroundPaint = Paint().apply { color = Color.parseColor("#05090F") }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#718896")
        textSize = this@SpectrumView.textSize
        typeface = Typeface.MONOSPACE
        letterSpacing = 0.08f
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#718896")
        textSize = emptyTextSize
        typeface = Typeface.MONOSPACE
        letterSpacing = 0.08f
    }
    private val barColors = intArrayOf(
        Color.parseColor("#FFB84D"),
        Color.parseColor("#45E6FF"),
    )

    private var ks = IntArray(0)
    private var radii = FloatArray(0)
    private var labels: Array<String?> = emptyArray()
    private var maxRadius = 0.001f
    private var empty = true
    private var dominantReadout = "DOMINANT —"
    private var radiusReadout = "|R| 0.000"

    fun setCharacter(character: FourierCharacter?) {
        val safe = character?.takeIf { it.isWellFormed() }
        if (safe == null) {
            ks = IntArray(0)
            radii = FloatArray(0)
            labels = emptyArray()
            maxRadius = 0.001f
            empty = true
            dominantReadout = "DOMINANT —"
            radiusReadout = "|R| 0.000"
            invalidate()
            return
        }
        val count = minOf(20, safe.coefficientCount)
        val newKs = IntArray(count)
        val newRadii = FloatArray(count)
        var max = 0.001f
        for (i in 0 until count) {
            newKs[i] = safe.coefficientK[i]
            val r = safe.coefficientRadius[i].toFloat()
            newRadii[i] = r
            if (r > max) max = r
        }
        val newLabels = Array<String?>(count) { i ->
            if (i % 5 == 0) "k${newKs[i]}" else null
        }
        ks = newKs
        radii = newRadii
        labels = newLabels
        maxRadius = max
        empty = count == 0
        val dominantIndex = if (count == 0) {
            -1
        } else {
            var found = 0
            for (i in 0 until count) {
                if (newKs[i] != 0) {
                    found = i
                    break
                }
            }
            found
        }
        if (dominantIndex < 0) {
            dominantReadout = "DOMINANT —"
            radiusReadout = "|R| 0.000"
        } else {
            dominantReadout = buildDominantReadout(newKs[dominantIndex])
            radiusReadout = buildRadiusReadout(newRadii[dominantIndex])
        }
        invalidate()
    }

    /** `DOMINANT k=+N` for the first non-zero-k coefficient (OpenDesign). */
    fun dominantReadoutText(): String = dominantReadout

    /** `|R| 0.000` using the same dominant coefficient selection. */
    fun radiusReadoutText(): String = radiusReadout

    private fun buildDominantReadout(k: Int): String {
        val builder = StringBuilder(16)
        builder.append("DOMINANT k=")
        if (k > 0) builder.append('+')
        builder.append(k)
        return builder.toString()
    }

    private fun buildRadiusReadout(value: Float): String {
        val builder = StringBuilder(12)
        builder.append("|R| ")
        val scaled = kotlin.math.floor(value.toDouble() * 1000.0 + 0.5).toLong()
        val negative = scaled < 0
        val absolute = kotlin.math.abs(scaled)
        if (negative) builder.append('-')
        builder.append(absolute / 1000)
        builder.append('.')
        val fraction = absolute % 1000
        if (fraction < 100) builder.append('0')
        if (fraction < 10) builder.append('0')
        builder.append(fraction)
        return builder.toString()
    }

    override fun onDraw(canvas: Canvas) {
        val width = width.toFloat()
        val height = height.toFloat()
        if (width <= 0f || height <= 0f) return
        canvas.drawRect(0f, 0f, width, height, backgroundPaint)

        val chartHeight = maxOf(10f * density, height - pad - labelSpace)
        val right = width - pad

        // Three faint horizontal rules (0%, 50%, 100%).
        for (i in 0..2) {
            val y = pad + chartHeight - (chartHeight * i) / 2f
            canvas.drawLine(pad, y, right, y, linePaint)
        }

        if (empty || ks.isEmpty()) {
            canvas.drawText("AWAITING PATH", pad, pad + chartHeight / 2f, emptyPaint)
            drawBorder(canvas, width, height)
            return
        }

        val count = ks.size
        val barWidth = maxOf(barWidthMin, (width - pad * 2f - gap * 19f) / 20f)
        for (i in 0 until count) {
            val x = pad + i * (barWidth + gap)
            val barHeight = maxOf(minBarHeight, (radii[i] / maxRadius) * chartHeight)
            barPaint.color = barColors[if (i == 0) 0 else 1]
            barPaint.alpha = ((maxOf(0.42f, 0.9f - i * 0.024f)) * 255f + 0.5f).toInt().coerceIn(0, 255)
            canvas.drawRect(x, pad + chartHeight - barHeight, x + barWidth, pad + chartHeight, barPaint)
            if (i < labels.size) {
                val label = labels[i]
                if (label != null) {
                    labelPaint.alpha = 255
                    canvas.drawText(label, x, height - 4f * density, labelPaint)
                }
            }
        }
        barPaint.alpha = 255
        drawBorder(canvas, width, height)
    }

    private fun drawBorder(canvas: Canvas, width: Float, height: Float) {
        val half = borderWidth / 2f
        canvas.drawRect(half, half, width - half, height - half, borderPaint)
    }
}
