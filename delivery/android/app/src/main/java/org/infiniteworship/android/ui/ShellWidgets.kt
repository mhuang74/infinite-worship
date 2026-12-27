package org.infiniteworship.android.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.infiniteworship.android.Design
import org.infiniteworship.android.R
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal fun dp(context: Context, value: Float): Int =
    (value * context.resources.displayMetrics.density + 0.5f).toInt()

internal fun dpf(context: Context, value: Float): Float =
    value * context.resources.displayMetrics.density

internal fun resolveCjkTypeface(context: Context): Typeface =
    Design.resolveCjkTypeface(context.applicationContext, "齊")?.typeface
        ?: Typeface.create("serif", Typeface.NORMAL)

internal fun monoText(
    context: Context,
    text: String,
    sizeSp: Float,
    colorRes: Int,
    bold: Boolean = false,
    tracking: Float = 0f,
    allCaps: Boolean = false,
): TextView = TextView(context).apply {
    typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(context.getColor(colorRes))
    letterSpacing = tracking
    this.text = if (allCaps) text.uppercase(Locale.ROOT) else text
    includeFontPadding = false
}

internal fun sansText(
    context: Context,
    text: String,
    sizeSp: Float,
    colorRes: Int,
    medium: Boolean = false,
    tracking: Float = 0f,
    lineSpacing: Float = 1f,
): TextView = TextView(context).apply {
    typeface = Typeface.create(
        if (medium) "sans-serif-medium" else "sans-serif",
        Typeface.NORMAL,
    )
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(context.getColor(colorRes))
    letterSpacing = tracking
    setLineSpacing(0f, lineSpacing)
    this.text = text
}

internal fun helpText(context: Context, text: String): TextView =
    sansText(context, text, 10f, R.color.iw_muted_2, lineSpacing = 1.55f)

internal fun fieldLabel(context: Context, text: String): TextView =
    sansText(context, text, 13f, R.color.iw_ink_dim, medium = true)

internal fun ghostButton(
    context: Context,
    label: String,
    onClick: (() -> Unit)? = null,
): Button = shellButton(context, label, R.drawable.iw_btn_ghost, R.color.iw_ink_dim, onClick)

internal fun primaryButton(
    context: Context,
    label: String,
    onClick: (() -> Unit)? = null,
): Button = shellButton(context, label, R.drawable.iw_btn_primary, R.color.iw_primary_ink, onClick)

private fun shellButton(
    context: Context,
    label: String,
    backgroundRes: Int,
    textColorRes: Int,
    onClick: (() -> Unit)?,
): Button = Button(context).apply {
    text = label
    isAllCaps = true
    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    setTextColor(context.getColor(textColorRes))
    background = context.getDrawable(backgroundRes)
    gravity = Gravity.CENTER
    maxLines = 1
    includeFontPadding = false
    stateListAnimator = null
    elevation = 0f
    minimumWidth = 0
    minWidth = 0
    applyButtonMetrics(this, 38f, 12f, 8f, 10f, 0.11f)
    Design.applyFocusRing(this)
    setOnClickListener { onClick?.invoke() }
}

internal fun applyButtonMetrics(
    button: Button,
    minHeightDp: Float,
    hPadDp: Float,
    vPadDp: Float,
    textSp: Float,
    tracking: Float,
) {
    val context = button.context
    val heightPx = dp(context, minHeightDp)
    button.minHeight = heightPx
    button.minimumHeight = heightPx
    if (minHeightDp >= 44f) {
        button.minWidth = max(button.minWidth, heightPx)
        button.minimumWidth = max(button.minimumWidth, heightPx)
    }
    button.setPadding(
        dp(context, hPadDp),
        dp(context, vPadDp),
        dp(context, hPadDp),
        dp(context, vPadDp),
    )
    button.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
    button.letterSpacing = tracking
}

/** Horizontal wrap layout for HUD actions; wraps rows at any font scale. */
class FlowLayout(context: Context) : ViewGroup(context) {
    var hGapPx: Int = 0
    var vGapPx: Int = 0
    var alignEnd: Boolean = true

    private var posLefts = IntArray(0)
    private var posTops = IntArray(0)
    private var posRows = IntArray(0)
    private val rowWidths = ArrayList<Int>(4)
    private val rowHeights = ArrayList<Int>(4)

    private fun ensureCapacity(count: Int) {
        if (posLefts.size < count) {
            posLefts = IntArray(count)
            posTops = IntArray(count)
            posRows = IntArray(count)
        }
    }

    private fun arrange(available: Int, measureChildren: Boolean, widthMode: Int): IntArray {
        val count = childCount
        ensureCapacity(count)
        rowWidths.clear()
        rowHeights.clear()
        var x = 0
        var y = 0
        var lineHeight = 0
        var lineHasChild = false
        var rowIndex = 0
        var maxWidth = 0
        for (i in 0 until count) {
            val child = getChildAt(i)
            if (child.visibility == GONE) {
                if (i < posRows.size) posRows[i] = -1
                continue
            }
            if (measureChildren) {
                child.measure(
                    MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                )
            }
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            val gap = if (lineHasChild) hGapPx else 0
            if (lineHasChild && x + gap + cw > available) {
                rowWidths.add(x)
                rowHeights.add(lineHeight)
                y += lineHeight + vGapPx
                x = 0
                lineHeight = 0
                lineHasChild = false
                rowIndex += 1
            }
            val left = if (lineHasChild) x + hGapPx else x
            posLefts[i] = left
            posTops[i] = y
            posRows[i] = rowIndex
            x = left + cw
            lineHeight = max(lineHeight, ch)
            lineHasChild = true
            if (x > maxWidth) maxWidth = x
        }
        if (lineHasChild) {
            rowWidths.add(x)
            rowHeights.add(lineHeight)
        }
        val totalHeight = if (rowHeights.isEmpty()) 0 else y + rowHeights.last()
        return intArrayOf(maxWidth, totalHeight)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val padH = paddingLeft + paddingRight
        val padV = paddingTop + paddingBottom
        val available = if (widthMode == MeasureSpec.UNSPECIFIED) {
            100_000
        } else {
            (widthSize - padH).coerceAtLeast(0)
        }
        val measured = arrange(available, true, widthMode)
        setMeasuredDimension(
            resolveSize(measured[0] + padH, widthMeasureSpec),
            resolveSize(measured[1] + padV, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val padH = paddingLeft + paddingRight
        val available = (r - l - padH).coerceAtLeast(0)
        arrange(available, false, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val row = if (i < posRows.size) posRows[i] else -1
            if (row < 0 || row >= rowWidths.size) continue
            val rowStart = if (alignEnd) {
                paddingLeft + (available - rowWidths[row]).coerceAtLeast(0)
            } else {
                paddingLeft
            }
            val left = rowStart + posLefts[i]
            val top = paddingTop + posTops[i]
            child.layout(left, top, left + child.measuredWidth, top + child.measuredHeight)
        }
    }
}

/** Vertical scroll container clamped between minHeightPx and maxHeightPx. */
class MaxHeightScrollView(context: Context) : ScrollView(context) {
    var minHeightPx: Int = 0
    var maxHeightPx: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        var target = measuredHeight
        if (minHeightPx > 0) target = max(target, minHeightPx)
        if (maxHeightPx > 0) target = min(target, maxHeightPx)
        setMeasuredDimension(measuredWidth, resolveSize(target, heightMeasureSpec))
    }
}

/** 5dp status/panel dot with pulse or static-cyan state. */
class LiveDotView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dotRadius = 2.5f * density
    private val shadowRadius = 9f * density
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var pulseStartNs = 0L
    private var pulsePhase = 0f
    private var playing = false
    private var staticCyan = false
    private var animate = true
    private var pulseActive = false
    private var animationsEnabled = true

    init {
        setWillNotDraw(false)
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        animationsEnabled = Design.animationsEnabled(context)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = dp(context, 5f)
        setMeasuredDimension(
            resolveSize(size, widthMeasureSpec),
            resolveSize(size, heightMeasureSpec),
        )
    }

    fun setPlaying(playing: Boolean, animate: Boolean = true) {
        if (this.playing == playing && this.animate == animate && !staticCyan) return
        this.playing = playing
        this.animate = animate
        staticCyan = false
        updatePulse()
        invalidate()
    }

    fun setStaticCyan() {
        playing = false
        animate = false
        staticCyan = true
        pulseActive = false
        pulsePhase = 0f
        invalidate()
    }

    /**
     * Advance the pulse from the stage's 30 fps draw gate. No ValueAnimator or
     * independent Choreographer callback, so steady play cannot exceed 30 fps.
     */
    fun onDrawTick(frameTimeNanos: Long) {
        if (!isPulseActive()) return
        if (!pulseActive || pulseStartNs == 0L || frameTimeNanos < pulseStartNs) {
            pulseStartNs = frameTimeNanos
            pulseActive = true
        }
        val period = PULSE_PERIOD_MS * 1_000_000L
        val elapsed = (frameTimeNanos - pulseStartNs) % period
        val half = period / 2L
        val fraction = elapsed.toFloat() / period.toFloat()
        val raw = if (elapsed < half) fraction * 2f else (1f - fraction) * 2f
        pulsePhase = (0.5f - 0.5f * kotlin.math.cos(Math.PI.toFloat() * raw.coerceIn(0f, 1f)))
            .coerceIn(0f, 1f)
        invalidate()
    }

    private fun isPulseActive(): Boolean =
        playing && animate && !staticCyan && isAttachedToWindow && animationsEnabled

    private fun updatePulse() {
        animationsEnabled = Design.animationsEnabled(context)
        if (isPulseActive()) {
            if (!pulseActive) {
                pulseStartNs = 0L
                pulseActive = true
            }
        } else {
            pulseActive = false
            pulsePhase = 0f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animationsEnabled = Design.animationsEnabled(context)
        if (playing) updatePulse()
    }

    override fun onDetachedFromWindow() {
        pulseActive = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val animated = isPulseActive()
        val scale = if (animated) 0.88f + 0.27f * pulsePhase else 1f
        val alpha = when {
            animated -> 0.55f + 0.45f * pulsePhase
            playing || staticCyan -> 1f
            else -> 0.8f
        }.coerceIn(0f, 1f)
        val baseColor = context.getColor(if (playing || staticCyan) R.color.iw_cyan else R.color.iw_amber)
        val glowColor = context.getColor(
            if (playing || staticCyan) R.color.iw_cyan_glow else R.color.iw_amber_glow,
        )
        val scaledAlpha = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
        val glowAlpha = ((Color.alpha(glowColor) * alpha) + 0.5f).toInt().coerceIn(0, 255)
        dotPaint.setShadowLayer(
            shadowRadius,
            0f,
            0f,
            Color.argb(glowAlpha, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor)),
        )
        dotPaint.color = Color.argb(scaledAlpha, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.save()
        canvas.scale(scale, scale, cx, cy)
        canvas.drawCircle(cx, cy, dotRadius, dotPaint)
        canvas.restore()
    }

    companion object {
        // 1100 ms per direction, matching the former reversing ValueAnimator.
        private const val PULSE_PERIOD_MS = 2200L
    }
}

/** OpenDesign switch (40×22dp track; 44dp square in touch mode). */
class IwSwitch(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackWidth = 40f * density
    private val trackHeight = 22f * density
    private val knobSize = 14f * density
    private val knobTravel = 18f * density
    private val borderWidth = 1f * density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderWidth
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val trackRect = RectF()
    private val interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private var checked = false
    private var knobFraction = 0f
    private var animator: ValueAnimator? = null
    private var touchMode = false

    var onCheckedChange: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        setWillNotDraw(false)
        Design.applyFocusRing(this)
    }

    val isChecked: Boolean get() = checked

    fun setChecked(value: Boolean, notify: Boolean = false) {
        val changed = checked != value
        if (!changed && animator == null) return
        checked = value
        val target = if (value) 1f else 0f
        animator?.cancel()
        animator = null
        val from = knobFraction
        val duration = Design.motionDuration(context, 190L)
        if (duration <= 0L || from == target) {
            knobFraction = target
            invalidate()
        } else {
            val anim = ValueAnimator.ofFloat(from, target)
            anim.duration = duration
            anim.interpolator = interpolator
            anim.addUpdateListener {
                knobFraction = it.animatedValue as Float
                invalidate()
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) animator = null
                }
            })
            animator = anim
            anim.start()
        }
        if (notify && changed) onCheckedChange?.invoke(checked)
    }

    fun toggleFromUser() {
        setChecked(!checked, notify = true)
    }

    fun setTouchTarget(touch: Boolean) {
        if (touchMode == touch) return
        touchMode = touch
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = if (touchMode) dp(context, 44f) else dp(context, 40f)
        val height = if (touchMode) dp(context, 44f) else dp(context, 22f)
        setMeasuredDimension(
            resolveSize(size, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec),
        )
    }

    override fun performClick(): Boolean {
        super.performClick()
        toggleFromUser()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_SPACE ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        ) {
            if (event.repeatCount == 0) performClick()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = checked
        if (Build.VERSION.SDK_INT >= 30) {
            info.stateDescription = if (checked) "On" else "Off"
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val left = cx - trackWidth / 2f
        val top = cy - trackHeight / 2f
        trackRect.set(left, top, left + trackWidth, top + trackHeight)
        val radius = trackHeight / 2f
        fillPaint.color = context.getColor(
            if (checked) R.color.iw_chorus_active_bg else R.color.iw_switch_bg,
        )
        canvas.drawRoundRect(trackRect, radius, radius, fillPaint)
        borderPaint.color = context.getColor(if (checked) R.color.iw_cyan else R.color.iw_line_strong)
        val half = borderWidth / 2f
        canvas.save()
        canvas.clipRect(trackRect)
        canvas.drawRoundRect(
            trackRect.left + half,
            trackRect.top + half,
            trackRect.right - half,
            trackRect.bottom - half,
            radius,
            radius,
            borderPaint,
        )
        canvas.restore()

        val knobLeft = trackRect.left + density + 3f * density + knobFraction * knobTravel
        val knobTop = trackRect.top + density + 3f * density
        val knobCx = knobLeft + knobSize / 2f
        val knobCy = knobTop + knobSize / 2f
        val glowColor = context.getColor(R.color.iw_cyan_glow)
        if (checked) {
            glowPaint.color = Color.argb(64, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
            canvas.drawCircle(knobCx, knobCy, knobSize * 0.85f, glowPaint)
        }
        knobPaint.color = context.getColor(if (checked) R.color.iw_cyan else R.color.iw_switch_off_knob)
        canvas.drawCircle(knobCx, knobCy, knobSize / 2f, knobPaint)
    }
}

/** OpenDesign range slider with custom drawing and platform accessibility. */
class IwSlider(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
        color = context.getColor(R.color.iw_cyan)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = context.getColor(R.color.iw_cyan)
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private var maxValue = 100
    private var progressValue = 0
    private var label = ""
    private var touchMode = false
    private var tracking = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    var onValueChanged: ((Int) -> Unit)? = null
    var valueLabel: ((Int) -> String)? = null
        set(value) {
            field = value
            updateContentDescription()
        }

    init {
        isFocusable = true
        isClickable = false
        setWillNotDraw(false)
        Design.applyFocusRing(this)
        applyTouchMetrics()
    }

    val currentValue: Int get() = progressValue

    fun setLabel(label: String) {
        this.label = label
        updateContentDescription()
    }

    fun setRange(maxValue: Int, initial: Int) {
        this.maxValue = maxValue.coerceAtLeast(1)
        progressValue = initial.coerceIn(0, this.maxValue)
        updateContentDescription()
        invalidate()
    }

    fun setProgressValue(newValue: Int, notify: Boolean = false) {
        val clamped = newValue.coerceIn(0, maxValue)
        if (clamped == progressValue) return
        progressValue = clamped
        updateContentDescription()
        invalidate()
        if (notify) {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
            onValueChanged?.invoke(progressValue)
        }
    }

    fun setTouchTarget(touch: Boolean) {
        if (touchMode == touch) return
        touchMode = touch
        requestLayout()
        invalidate()
    }

    private fun applyTouchMetrics() {
        minimumHeight = dp(context, if (touchMode) 44f else 24f)
    }

    private fun formattedValue(): String = valueLabel?.invoke(progressValue) ?: progressValue.toString()

    private fun updateContentDescription() {
        contentDescription = if (label.isEmpty()) formattedValue() else "$label, ${formattedValue()}"
    }

    private fun thumbRadiusPx(): Float = dpf(context, if (touchMode) 8f else 6f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        applyTouchMetrics()
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val width = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            dp(context, 200f)
        } else {
            widthSize
        }
        val height = dp(context, if (touchMode) 44f else 24f)
        setMeasuredDimension(
            resolveSize(width, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cy = h / 2f
        val radius = thumbRadiusPx()
        val fraction = progressValue.toFloat() / maxValue.toFloat()
        val travel = (w - radius * 2f).coerceAtLeast(0f)
        val thumbCx = radius + fraction * travel

        val trackStroke = dpf(context, 2f)
        trackPaint.strokeWidth = trackStroke
        trackPaint.color = Color.argb(61, 118, 179, 201)
        canvas.drawLine(0f, cy, w, cy, trackPaint)
        progressPaint.strokeWidth = trackStroke
        canvas.drawLine(0f, cy, thumbCx, cy, progressPaint)

        val glowColor = context.getColor(R.color.iw_cyan_glow)
        glowPaint.color = Color.argb(51, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
        canvas.drawCircle(thumbCx, cy, radius + dpf(context, 2.5f), glowPaint)
        fillPaint.color = context.getColor(R.color.iw_background)
        canvas.drawCircle(thumbCx, cy, radius, fillPaint)
        val borderWidth = dpf(context, 2f)
        borderPaint.strokeWidth = borderWidth
        borderPaint.color = context.getColor(R.color.iw_background)
        fillPaint.color = context.getColor(R.color.iw_cyan)
        canvas.drawCircle(thumbCx, cy, (radius - borderWidth).coerceAtLeast(0f), fillPaint)
        ringPaint.strokeWidth = dpf(context, 1f)
        canvas.drawCircle(thumbCx, cy, radius + dpf(context, 0.5f), ringPaint)
    }

    private fun updateFromTouch(x: Float) {
        val w = width.toFloat()
        if (w <= 0f) return
        val radius = thumbRadiusPx()
        val travel = (w - radius * 2f).coerceAtLeast(1f)
        val fraction = ((x - radius) / travel).coerceIn(0f, 1f)
        val next = (fraction * maxValue + 0.5f).toInt().coerceIn(0, maxValue)
        setProgressValue(next, notify = true)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Let an enclosing ScrollView keep vertical drags; only claim
                // the gesture once horizontal movement beats touch slop.
                tracking = true
                dragging = false
                downX = event.x
                downY = event.y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return super.onTouchEvent(event)
                val dx = kotlin.math.abs(event.x - downX)
                val dy = kotlin.math.abs(event.y - downY)
                if (!dragging && dx > touchSlop && dx > dy) {
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) updateFromTouch(event.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (tracking) {
                    val dx = kotlin.math.abs(event.x - downX)
                    val dy = kotlin.math.abs(event.y - downY)
                    if (dragging) {
                        updateFromTouch(event.x)
                    } else if (dx <= touchSlop && dy <= touchSlop) {
                        updateFromTouch(event.x)
                    }
                    tracking = false
                    dragging = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                tracking = false
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isEnabled) return super.onKeyDown(keyCode, event)
        val delta = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP -> 1
            KeyEvent.KEYCODE_PAGE_DOWN -> -10
            KeyEvent.KEYCODE_PAGE_UP -> 10
            else -> 0
        }
        if (delta != 0) {
            setProgressValue(progressValue + delta, notify = true)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MOVE_HOME) {
            setProgressValue(0, notify = true)
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MOVE_END) {
            setProgressValue(maxValue, notify = true)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.className = "android.widget.SeekBar"
        event.itemCount = maxValue
        event.setCurrentItemIndex(progressValue)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
            0f,
            maxValue.toFloat(),
            progressValue.toFloat(),
        )
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        if (Build.VERSION.SDK_INT >= 30) {
            info.stateDescription = formattedValue()
        }
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> {
                setProgressValue(progressValue + 1, notify = true)
                return true
            }
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                setProgressValue(progressValue - 1, notify = true)
                return true
            }
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                if (args != null && args.containsKey(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)) {
                    val next = args.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE)
                    setProgressValue(next.roundToInt(), notify = true)
                    return true
                }
            }
        }
        return super.performAccessibilityAction(action, args)
    }
}
