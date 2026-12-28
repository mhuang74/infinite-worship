package org.infiniteworship.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.infiniteworship.android.R

/** Indeterminate progress card shown on the main stage while loading or computing. */
class LoadingOverlayView(context: Context) : LinearLayout(context) {
    private val label: TextView
    private val progressBar: IndeterminateBarView

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, 6f).toFloat()
            setColor(context.getColor(R.color.iw_panel_raised))
            setStroke(dp(context, 1f), context.getColor(R.color.iw_line))
        }
        setPadding(dp(context, 14f), dp(context, 10f), dp(context, 16f), dp(context, 10f))
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE

        progressBar = IndeterminateBarView(context)
        addView(
            progressBar,
            LinearLayout.LayoutParams(dp(context, 72f), dp(context, 6f)).apply {
                marginEnd = dp(context, 12f)
            },
        )
        label = monoText(context, "", 10f, R.color.iw_ink, tracking = 0.12f).apply {
            maxLines = 1
        }
        addView(label)
        visibility = View.GONE
    }

    fun setMessage(message: String?) {
        if (message.isNullOrBlank()) {
            visibility = View.GONE
            return
        }
        if (visibility == View.VISIBLE && label.text == message) return
        label.text = message
        visibility = View.VISIBLE
        progressBar.postInvalidateOnAnimation()
    }
}

/** Allocation-free thin indeterminate progress bar. */
private class IndeterminateBarView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val trackColor = context.getColor(R.color.iw_line)
    private val barColor = context.getColor(R.color.iw_cyan)
    private val barHeight = dp(context, 3f).toFloat()
    private val corner = barHeight / 2f

    init {
        setWillNotDraw(false)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val top = (h - barHeight) / 2f
        val bottom = top + barHeight
        paint.color = trackColor
        canvas.drawRoundRect(0f, top, w, bottom, corner, corner, paint)
        val segment = w * 0.32f
        val phase = (SystemClock.uptimeMillis() % 1100L) / 1100f
        val start = phase * (w + segment) - segment
        val left = start.coerceAtLeast(0f)
        val right = (start + segment).coerceAtMost(w)
        if (right > left) {
            paint.color = barColor
            canvas.drawRoundRect(left, top, right, bottom, corner, corner, paint)
        }
        if (isShown) postInvalidateOnAnimation()
    }
}
