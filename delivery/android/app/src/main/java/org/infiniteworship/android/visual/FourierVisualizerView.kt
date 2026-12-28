package org.infiniteworship.android.visual

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.PowerManager
import android.util.AttributeSet
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Telemetry callback; primitive arguments avoid per-emission boxing. */
fun interface TelemetryListener {
    fun onTelemetry(
        theta: Double,
        activeK: Int,
        fps: Int,
        tracePoints: Int,
        omega: Double,
    )
}

/** Character-advance callback; primitive argument avoids boxing. */
fun interface CharacterAdvanceListener {
    fun onCharacterAdvance(index: Int)
}

/** Draw-gate tick callback; invoked only when the stage actually draws. */
fun interface StageDrawTickListener {
    fun onDrawTick(frameTimeNanos: Long)
}

/**
 * Choreographer-driven Fourier epicycle stage matching OpenDesign render()
 * (index.html ~3424-3835): grid/axes, beat radial glow, epicycle circles,
 * linkage arms, variable-width traced ribbon, focal point, jump bridges, and
 * pan/pinch/wheel zoom. 30 fps steady, 60 fps only during active gestures or
 * host transitions (and not under system power-save).
 *
 * Per-frame path: onDraw/advance reuse every Paint/Path/gradient/scratch array
 * built in onSizeChanged, setCharacter, or setActiveK. No allocations in steady
 * rendering.
 */
class FourierVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val choreographer = Choreographer.getInstance()
    private val timeline = FourierTimeline()
    private val trace = TraceRingBuffer()
    private var character: FourierCharacter? = null
    private var awaitingCharacter = true
    private var closed = false

    var onTelemetry: TelemetryListener? = null
    var onCharacterAdvance: CharacterAdvanceListener? = null
    var onDrawTick: StageDrawTickListener? = null

    var activeK: Int = FourierCharacter.DEFAULT_K
        private set
    var showCircles: Boolean = true
    var showArms: Boolean = true
    var showGlyphBridges: Boolean = false
    private var beatGlow: Boolean = true
    private var reduceMotion: Boolean = false

    private var gestureActive = false
    private var scrollGestureActive = false
    private var transitionActive = false
    private var started = false
    private var resumed = false
    private var framePosted = false
    private var lastFrameNs = 0L
    private var fps = 0f
    private var lastTelemetryNs = 0L
    private var beatLevel = 0f
    private var beatTarget = 0f
    private var focalBeatLevel = 0f
    private var focalBeatTarget = 0f

    private var viewWidth = 0
    private var viewHeight = 0
    private var centerX = 0f
    private var centerY = 0f
    private var scale = 1f
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var gridDirty = true
    private var gridMinor = 0f
    private var gridMajor = 0f
    private var gridMinorXs = FloatArray(GRID_CAPACITY)
    private var gridMinorYs = FloatArray(GRID_CAPACITY)
    private var gridMajorXs = FloatArray(GRID_CAPACITY)
    private var gridMajorYs = FloatArray(GRID_CAPACITY)
    private var gridMinorXCount = 0
    private var gridMinorYCount = 0
    private var gridMajorXCount = 0
    private var gridMajorYCount = 0

    private var tipX = DoubleArray(FourierCharacter.DEFAULT_K + 1)
    private var tipY = DoubleArray(FourierCharacter.DEFAULT_K + 1)
    private var tipScreenX = FloatArray(FourierCharacter.DEFAULT_K + 1)
    private var tipScreenY = FloatArray(FourierCharacter.DEFAULT_K + 1)
    private var activeCount = 0

    private var penUx = 0.0
    private var penUy = -1.0
    private var penW = FourierCharacter.PEN_MIN * 1.2
    private var penMin = FourierCharacter.PEN_MIN
    private var penMax = FourierCharacter.PEN_MAX

    // Preallocated to the trace cap so steady drawing never grows scratch arrays.
    private var runLeftX = FloatArray(FourierCharacter.MAX_POINTS)
    private var runLeftY = FloatArray(FourierCharacter.MAX_POINTS)
    private var runRightX = FloatArray(FourierCharacter.MAX_POINTS)
    private var runDistance = FloatArray(FourierCharacter.MAX_POINTS)
    private var runSize = 0

    // Interaction state.
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var panStartX = 0f
    private var panStartY = 0f
    private var panStartPanX = 0f
    private var panStartPanY = 0f
    private var pinching = false
    private var pinchStartDistance = 1f
    private var pinchStartZoom = 1f
    private var pinchStartWorldX = 0f
    private var pinchStartWorldY = 0f
    private var pointerId1 = MotionEvent.INVALID_POINTER_ID
    private var pointerId2 = MotionEvent.INVALID_POINTER_ID

    private val backgroundPaint = Paint().apply { color = Color.parseColor("#05070B") }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint().apply { style = Paint.Style.FILL }
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(33, 69, 230, 255)
    }
    private val circleHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(77, 154, 245, 255)
    }
    private val armPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(97, 164, 226, 240)
    }
    private val lastArmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(179, 255, 184, 77)
    }
    private val bridgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(61, 255, 184, 77)
    }
    private val ribbonGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ribbonInkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var inkGradient: LinearGradient? = null
    private var beatGradient: RadialGradient? = null
    private var focalGradient: RadialGradient? = null
    private val focalGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val focalCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val gridPath = Path()
    private val bridgePath = Path()
    private val circlePath = Path()
    private val circleHighlightPath = Path()
    private val armPath = Path()
    private val lastArmPath = Path()
    private val ribbonPath = Path()

    init {
        isFocusable = false
        val dash = floatArrayOf(3f * density, 5f * density)
        bridgePaint.pathEffect = DashPathEffect(dash, 0f)
        bridgePaint.strokeWidth = 1f * density
        circlePaint.strokeWidth = 0.7f * density
        circleHighlightPaint.strokeWidth = 0.8f * density
        armPaint.strokeWidth = 0.8f * density
        lastArmPaint.strokeWidth = 1.15f * density
        gridPaint.strokeWidth = 1f * density
        focalCorePaint.color = Color.WHITE
    }

    // ---------------------------------------------------------------------
    // Lifecycle and host hooks
    // ---------------------------------------------------------------------

    fun setStageActive(activityStarted: Boolean, activityResumed: Boolean) {
        val wasActive = started && resumed
        started = activityStarted
        resumed = activityResumed
        val nowActive = started && resumed
        if (nowActive) {
            val interactive = powerManager?.isInteractive != false
            if (interactive) {
                if (!wasActive) lastFrameNs = 0L
                lastDrawNs = 0L
                scheduleFrame()
                invalidate()
            } else {
                cancelFrame()
            }
        } else {
            cancelFrame()
        }
    }

    fun setPlaying(playing: Boolean) {
        val wasPlaying = timeline.playing
        timeline.setPlaying(playing)
        if (playing && !wasPlaying) {
            lastFrameNs = 0L
            lastDrawNs = 0L
        }
        if (!playing) {
            beatTarget = 0f
            focalBeatTarget = 0f
        }
        requestFrameIfNeeded()
        invalidate()
    }

    fun isPlaying(): Boolean = timeline.playing

    fun setSpeed(value: Double) {
        timeline.setSpeed(value)
    }

    fun speed(): Double = timeline.speed

    fun setActiveK(value: Int) {
        val clamped = VisualSettings.clampActiveK(value)
        if (clamped == activeK) return
        activeK = clamped
        ensureTipCapacity()
        timeline.clearTrace()
        trace.clear()
        resetPen()
        updateActiveCount()
        requestFrameIfNeeded()
        invalidate()
    }

    fun setLayers(circles: Boolean, arms: Boolean, glyphBridges: Boolean) {
        showCircles = circles
        showArms = arms
        showGlyphBridges = glyphBridges
        invalidate()
    }

    fun setBeatGlow(enabled: Boolean) {
        if (beatGlow == enabled) return
        beatGlow = enabled
        if (!enabled) {
            // Let the existing levels decay smoothly to zero (design factor 7).
            beatTarget = 0f
            focalBeatTarget = 0f
        }
        requestFrameIfNeeded()
        invalidate()
    }

    /** Host #93 can hold 60 fps during animations/transitions. */
    fun setTransitionActive(active: Boolean) {
        if (transitionActive == active) return
        transitionActive = active
        if (timeline.playing || beatLevel > 0f || focalBeatLevel > 0f ||
            gestureActive || scrollGestureActive || transitionActive
        ) {
            scheduleFrame()
        } else {
            cancelFrame()
        }
    }

    fun setReduceMotion(enabled: Boolean) {
        if (reduceMotion == enabled) return
        reduceMotion = enabled
        focalGradient = null
        rebuildGradients()
        invalidate()
    }

    /**
     * Install the current character. [charIndex] comes from the caller's
     * resolution; the caller resets cadence/trace before requesting if needed.
     */
    fun setCharacter(ch: FourierCharacter?) {
        val safe = ch?.takeIf { it.isWellFormed() }
        character = safe
        awaitingCharacter = safe == null
        if (safe != null) {
            penMin = safe.penMin
            penMax = safe.penMax
        }
        clearTraceState()
        ensureTipCapacity()
        updateActiveCount()
        invalidate()
    }

    /** Install a new chorus (song switch / first load): reset cadence and trace. */
    fun setChorus(charCount: Int, charIndex: Int) {
        character = null
        awaitingCharacter = true
        timeline.setCharacterCount(charCount)
        timeline.seekCharacter(charIndex)
        clearTraceState()
        beatTarget = 0f
        beatLevel = 0f
        focalBeatTarget = 0f
        focalBeatLevel = 0f
        ensureTipCapacity()
        updateActiveCount()
        invalidate()
    }

    fun seekCharacter(index: Int) {
        awaitingCharacter = true
        timeline.seekCharacter(index)
        clearTraceState()
        ensureTipCapacity()
        updateActiveCount()
        invalidate()
    }

    fun restart() {
        awaitingCharacter = true
        timeline.restart()
        clearTraceState()
        beatTarget = 0f
        beatLevel = 0f
        focalBeatTarget = 0f
        focalBeatLevel = 0f
        ensureTipCapacity()
        updateActiveCount()
        invalidate()
    }

    fun clearTrace() {
        timeline.clearTrace()
        clearTraceState()
        invalidate()
    }

    fun resetView() {
        zoom = 1f
        panX = 0f
        panY = 0f
        gridDirty = true
        invalidate()
    }

    fun onAudibleBeat(arrivalCount: Int) {
        if (!beatGlow || !timeline.playing) return
        val accent = arrivalCount % 4 == 0
        beatTarget = max(beatTarget, if (accent) 1f else 0.65f)
        focalBeatTarget = max(focalBeatTarget, if (accent) 1f else 0.78f)
        requestFrameIfNeeded()
    }

    /** Remix jump hook: timeline cadence is intentionally independent. */
    fun onJump() = timeline.onJump()

    fun beatMeterLevel(): Float = (0.07f + beatLevel * 0.93f).coerceIn(0.07f, 1f)
    fun fps(): Int = if (fps <= 0f) 0 else fps.toInt().coerceIn(1, 240)
    fun tracePointCount(): Int = trace.size
    fun currentTheta(): Double = timeline.theta
    fun currentCharacterIndex(): Int = timeline.charIndex
    fun currentCharacterCount(): Int = timeline.charCount

    private fun clearTraceState() {
        trace.clear()
        resetPen()
    }

    private fun resetPen() {
        penUx = 0.0
        penUy = -1.0
        penW = penMin * 1.2
    }

    private fun ensureTipCapacity() {
        val needed = activeK.coerceAtLeast(1) + 1
        if (tipX.size < needed) {
            tipX = DoubleArray(needed)
            tipY = DoubleArray(needed)
            tipScreenX = FloatArray(needed)
            tipScreenY = FloatArray(needed)
        }
    }

    private fun updateActiveCount() {
        val ch = character
        activeCount = if (ch == null) 0 else minOf(activeK, ch.coefficientCount)
    }

    // ---------------------------------------------------------------------
    // Frame loop
    // ---------------------------------------------------------------------

    private val frameCallback = Choreographer.FrameCallback { frameTimeNanos -> onFrame(frameTimeNanos) }

    private fun scheduleFrame() {
        if (framePosted || closed) return
        if (!(started && resumed)) return
        framePosted = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun cancelFrame() {
        if (!framePosted) return
        framePosted = false
        choreographer.removeFrameCallback(frameCallback)
    }

    private fun requestFrameIfNeeded() {
        if (powerManager?.isInteractive == false) {
            cancelFrame()
            return
        }
        if (gestureActive || scrollGestureActive || transitionActive || timeline.playing ||
            beatLevel > 0f || focalBeatLevel > 0f
        ) {
            scheduleFrame()
        }
    }

    private fun onFrame(frameTimeNanos: Long) {
        framePosted = false
        if (!(started && resumed) || closed) return
        if (powerManager?.isInteractive == false) {
            cancelFrame()
            return
        }

        val firstFrame = lastFrameNs == 0L
        val rawDt = if (firstFrame) 0L else frameTimeNanos - lastFrameNs
        lastFrameNs = frameTimeNanos
        val dtSeconds = (rawDt / 1_000_000_000.0).coerceIn(0.0, 0.05)

        // Timeline/beat/telemetry advance on every vsync using real elapsed dt.
        val beforeChar = timeline.charIndex
        val beforeTraceVersion = timeline.traceVersion
        timeline.tick(dtSeconds)
        if (timeline.traceVersion != beforeTraceVersion) {
            clearTraceState()
            ensureTipCapacity()
            updateActiveCount()
        }
        if (timeline.charIndex != beforeChar) {
            awaitingCharacter = true
            onCharacterAdvance?.onCharacterAdvance(timeline.charIndex)
        }
        updateBeat(dtSeconds.toFloat())

        // Frame-rate governor: gate only the draw. 60 fps only during active
        // gestures/transitions (and never in Power Save); otherwise 30 fps.
        val powerSave = powerManager?.isPowerSaveMode == true
        val sixtyFps = (gestureActive || scrollGestureActive || transitionActive) && !powerSave
        val drawDue = sixtyFps || lastDrawNs == 0L || frameTimeNanos - lastDrawNs >= 33_000_000L
        if (drawDue) {
            val drawDt = if (lastDrawNs == 0L) dtSeconds else ((frameTimeNanos - lastDrawNs) / 1_000_000_000.0)
            if (drawDt > 0.0001) {
                val instantFps = (1.0 / drawDt).toFloat()
                fps = if (fps <= 0f) instantFps else fps * 0.92f + instantFps * 0.08f
            }
            lastDrawNs = frameTimeNanos
            invalidate()
            onDrawTick?.onDrawTick(frameTimeNanos)

            if (frameTimeNanos - lastTelemetryNs >= 100_000_000L || lastTelemetryNs == 0L) {
                lastTelemetryNs = frameTimeNanos
                onTelemetry?.onTelemetry(
                    timeline.theta,
                    activeK,
                    if (fps <= 0f) 0 else fps.toInt().coerceIn(1, 240),
                    trace.size,
                    (FourierMath.TAU / FourierTimeline.LOOP_SECONDS) * timeline.speed,
                )
            }
        }

        val stillActive = timeline.playing || beatLevel > 0f || focalBeatLevel > 0f ||
            gestureActive || scrollGestureActive || transitionActive
        if (stillActive) scheduleFrame() else cancelFrame()
    }

    private fun updateBeat(dt: Float): Float {
        var target = 0f
        var focalTarget = 0f
        if (beatGlow) {
            if (timeline.playing) {
                target = beatTarget
                beatTarget *= exp((-dt * 7.0).toDouble()).toFloat()
                if (beatTarget < 0.001f) beatTarget = 0f
                focalTarget = focalBeatTarget
                focalBeatTarget *= exp((-dt * 5.5).toDouble()).toFloat()
                if (focalBeatTarget < 0.001f) focalBeatTarget = 0f
            } else {
                beatTarget = 0f
                focalBeatTarget = 0f
            }
        } else {
            focalBeatTarget = 0f
        }
        val smoothing = 1.0 - exp((-dt * 7.0).toDouble())
        beatLevel += (target - beatLevel) * smoothing.toFloat()
        if (beatLevel < 0.0005f) beatLevel = 0f
        val focalSmoothing = 1.0 - exp((-dt * 8.5).toDouble())
        focalBeatLevel += (focalTarget - focalBeatLevel) * focalSmoothing.toFloat()
        if (focalBeatLevel < 0.0005f) focalBeatLevel = 0f
        return beatLevel
    }

    private var lastDrawNs = 0L

    // ---------------------------------------------------------------------
    // Geometry / sizing
    // ---------------------------------------------------------------------

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        viewWidth = w
        viewHeight = h
        gridDirty = true
        inkGradient = null
        beatGradient = null
        focalGradient = null
        rebuildGradients()
        rebuildGrid()
    }

    private fun rebuildGradients() {
        if (viewWidth <= 0 || viewHeight <= 0) return
        inkGradient = LinearGradient(
            0f,
            0f,
            0f,
            viewHeight.toFloat(),
            intArrayOf(
                Color.argb(250, 255, 245, 222),
                Color.argb(250, 242, 251, 255),
                Color.argb(245, 222, 244, 255),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        val maxGlow = max(viewWidth, viewHeight) * 0.68f
        beatGradient = RadialGradient(
            viewWidth / 2f,
            viewHeight / 2f,
            maxGlow,
            intArrayOf(
                Color.argb(255, 69, 230, 255),
                Color.argb(91, 69, 230, 255),
                Color.argb(0, 69, 230, 255),
            ),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP,
        )
        val focalBaseRadius = (if (reduceMotion) 10f else 14f) * density
        val focalPulseRadius = (if (reduceMotion) 13f else 26f) * density
        val focalMaxRadius = focalBaseRadius + focalPulseRadius
        focalGradient = RadialGradient(
            0f,
            0f,
            focalMaxRadius,
            intArrayOf(
                Color.argb(250, 255, 246, 216),
                Color.argb(194, 255, 184, 77),
                Color.argb(31, 255, 184, 77),
                Color.argb(0, 255, 184, 77),
            ),
            floatArrayOf(0f, 0.18f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        ribbonInkPaint.shader = inkGradient
    }

    private fun rebuildGrid() {
        if (viewWidth <= 0 || viewHeight <= 0) return
        centerX = viewWidth / 2f + panX
        centerY = viewHeight / 2f + panY
        scale = (min(viewWidth, viewHeight).toDouble() * FourierCharacter.BASE_SCALE_FRACTION * zoom).toFloat()
        gridMinor = (38f * zoom * density).coerceIn(16f * density, 96f * density)
        gridMajor = gridMinor * 4f
        gridMinorXCount = fillGridLines(gridMinorXs, viewWidth.toFloat(), centerX, gridMinor)
        gridMinorYCount = fillGridLines(gridMinorYs, viewHeight.toFloat(), centerY, gridMinor)
        gridMajorXCount = fillGridLines(gridMajorXs, viewWidth.toFloat(), centerX, gridMajor)
        gridMajorYCount = fillGridLines(gridMajorYs, viewHeight.toFloat(), centerY, gridMajor)
        gridDirty = false
    }

    /** Fill a preallocated grid line buffer in place; never allocates. */
    private fun fillGridLines(out: FloatArray, extent: Float, origin: Float, spacing: Float): Int {
        if (spacing <= 0f) return 0
        val start = ((origin % spacing) + spacing) % spacing
        var n = 0
        var v = start
        while (v < extent && n < out.size) {
            out[n] = v
            n += 1
            v += spacing
        }
        return n
    }

    private fun ensureGrid() {
        if (gridDirty || (gridMinorXCount == 0 && viewWidth > 0)) rebuildGrid()
    }

    // ---------------------------------------------------------------------
    // Drawing
    // ---------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val w = viewWidth.toFloat()
        val h = viewHeight.toFloat()
        if (w <= 0f || h <= 0f) return
        ensureGrid()
        if (inkGradient == null || beatGradient == null || focalGradient == null) {
            rebuildGradients()
        }
        centerX = w / 2f + panX
        centerY = h / 2f + panY
        scale = (min(w, h).toDouble() * FourierCharacter.BASE_SCALE_FRACTION * zoom).toFloat()

        canvas.drawRect(0f, 0f, w, h, backgroundPaint)
        drawGrid(canvas, w, h)

        val beat = beatLevel
        if (beat > 0.01f) {
            glowPaint.shader = beatGradient
            glowPaint.alpha = ((0.045f * beat) * 255f + 0.5f).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, w, h, glowPaint)
            glowPaint.shader = null
            glowPaint.alpha = 255
        }

        val ch = character
        val count = if (ch == null) 0 else activeCount
        if (count > 0) {
            calculateTipChain(ch!!, count)
        }

        if (showGlyphBridges) drawJumpBridges(canvas)
        if (showCircles && count > 0) {
            drawCircles(canvas, count)
        }
        if (showArms && count > 0) drawArms(canvas, count)

        if (timeline.playing && !awaitingCharacter && count > 0 && ch != null && ch.pathSize > 0) {
            val pathIndex = min(ch.pathSize - 1, floor((timeline.theta / FourierMath.TAU) * ch.pathSize).toInt())
            if (pathIndex >= 0) addTracePoint(tipX[count], tipY[count], ch, pathIndex)
        }

        drawTrace(canvas, beat)
        if (count > 0) {
            drawFocalPoint(canvas, tipScreenX[count], tipScreenY[count])
        }
    }

    private fun drawGrid(canvas: Canvas, w: Float, h: Float) {
        gridPath.rewind()

        gridPaint.color = Color.argb(18, 96, 166, 190)
        for (i in 0 until gridMinorXCount) {
            val x = gridMinorXs[i]
            gridPath.moveTo(x, 0f)
            gridPath.lineTo(x, h)
        }
        for (i in 0 until gridMinorYCount) {
            val y = gridMinorYs[i]
            gridPath.moveTo(0f, y)
            gridPath.lineTo(w, y)
        }
        canvas.drawPath(gridPath, gridPaint)

        gridPath.rewind()
        gridPaint.color = Color.argb(33, 96, 166, 190)
        for (i in 0 until gridMajorXCount) {
            val x = gridMajorXs[i]
            gridPath.moveTo(x, 0f)
            gridPath.lineTo(x, h)
        }
        for (i in 0 until gridMajorYCount) {
            val y = gridMajorYs[i]
            gridPath.moveTo(0f, y)
            gridPath.lineTo(w, y)
        }
        canvas.drawPath(gridPath, gridPaint)

        gridPath.rewind()
        gridPaint.color = Color.argb(64, 96, 166, 190)
        gridPath.moveTo(centerX, 0f)
        gridPath.lineTo(centerX, h)
        gridPath.moveTo(0f, centerY)
        gridPath.lineTo(w, centerY)
        canvas.drawPath(gridPath, gridPaint)

        gridPath.rewind()
        gridPaint.color = Color.argb(97, 255, 184, 77)
        val tick = 6f * density
        gridPath.moveTo(centerX - tick, centerY)
        gridPath.lineTo(centerX + tick, centerY)
        gridPath.moveTo(centerX, centerY - tick)
        gridPath.lineTo(centerX, centerY + tick)
        canvas.drawPath(gridPath, gridPaint)
    }

    private fun calculateTipChain(ch: FourierCharacter, count: Int) {
        tipX[0] = 0.0
        tipY[0] = 0.0
        tipScreenX[0] = centerX
        tipScreenY[0] = centerY
        for (i in 0 until count) {
            val angle = timeline.theta * ch.coefficientK[i]
            val cosine = cos(angle)
            val sine = sin(angle)
            val dx = ch.coefficientReal[i] * cosine - ch.coefficientImaginary[i] * sine
            val dy = ch.coefficientReal[i] * sine + ch.coefficientImaginary[i] * cosine
            tipX[i + 1] = tipX[i] + dx
            tipY[i + 1] = tipY[i] + dy
            tipScreenX[i + 1] = centerX + tipX[i + 1].toFloat() * scale
            tipScreenY[i + 1] = centerY - tipY[i + 1].toFloat() * scale
        }
    }

    /**
     * Rebuild epicycle circle geometry each frame: circle centers are the
     * rotating tip chain, so they change with theta. Both Paths are preallocated
     * and rewound, keeping per-frame rendering allocation-free.
     */
    private fun drawCircles(canvas: Canvas, count: Int) {
        val ch = character ?: return
        circlePath.rewind()
        circleHighlightPath.rewind()
        val highlight = min(count, 6)
        for (i in 0 until count) {
            val radius = ch.coefficientRadius[i].toFloat() * scale
            if (radius < 0.5f) continue
            circlePath.addCircle(tipScreenX[i], tipScreenY[i], radius, Path.Direction.CW)
            if (i < highlight) {
                circleHighlightPath.addCircle(tipScreenX[i], tipScreenY[i], radius, Path.Direction.CW)
            }
        }
        canvas.drawPath(circlePath, circlePaint)
        canvas.drawPath(circleHighlightPath, circleHighlightPaint)
    }

    private fun drawArms(canvas: Canvas, count: Int) {
        armPath.rewind()
        armPath.moveTo(centerX, centerY)
        for (i in 1..count) {
            armPath.lineTo(tipScreenX[i], tipScreenY[i])
        }
        canvas.drawPath(armPath, armPaint)

        lastArmPath.rewind()
        lastArmPath.moveTo(tipScreenX[count - 1], tipScreenY[count - 1])
        lastArmPath.lineTo(tipScreenX[count], tipScreenY[count])
        canvas.drawPath(lastArmPath, lastArmPaint)
    }

    private fun drawJumpBridges(canvas: Canvas) {
        val ch = character ?: return
        val size = ch.pathSize
        if (size < 2) return
        bridgePath.rewind()
        var i = 0
        var hasLine = false
        while (i < size) {
            if (i >= ch.jumpMap.size || ch.jumpMap[i] == 0.toByte()) {
                i += 1
                continue
            }
            var end = i
            while (end + 1 < size && end + 1 < ch.jumpMap.size && ch.jumpMap[end + 1] != 0.toByte()) end += 1
            val beforeIndex = (i - 1 + size) % size
            val afterIndex = (end + 1) % size
            val beforeX = ch.pathX[beforeIndex]
            val beforeY = ch.pathY[beforeIndex]
            val afterX = ch.pathX[afterIndex]
            val afterY = ch.pathY[afterIndex]
            if (hypot(beforeX - afterX, beforeY - afterY) >= 0.002) {
                bridgePath.moveTo(
                    centerX + beforeX.toFloat() * scale,
                    centerY - beforeY.toFloat() * scale,
                )
                bridgePath.lineTo(
                    centerX + afterX.toFloat() * scale,
                    centerY - afterY.toFloat() * scale,
                )
                hasLine = true
            }
            i = end + 1
        }
        if (hasLine) canvas.drawPath(bridgePath, bridgePaint)
    }

    private fun addTracePoint(x: Double, y: Double, ch: FourierCharacter, pathIndex: Int) {
        if (trace.size == 0) {
            resetPen()
            trace.append(x.toFloat(), y.toFloat(), penW.toFloat(), false)
            return
        }
        val lastIndex = trace.size - 1
        val lastX = trace.xAt(lastIndex).toDouble()
        val lastY = trace.yAt(lastIndex).toDouble()
        val dx = x - lastX
        val dy = y - lastY
        val distance = hypot(dx, dy)
        if (distance < 0.00001) return
        val nearJump = pathIndex < ch.jumpMap.size && ch.jumpMap[pathIndex] == 1.toByte()
        val jump = nearJump || distance > 0.12
        val width: Double
        if (!jump) {
            penUx = penUx * 0.72 + (dx / distance) * 0.28
            penUy = penUy * 0.72 + (dy / distance) * 0.28
            val norm = hypot(penUx, penUy).let { if (it == 0.0) 1.0 else it }
            val uy = penUy / norm
            val thick = max(0.0, -uy)
            val flat = kotlin.math.sqrt(max(0.0, 1.0 - uy * uy))
            val target = penMin + (penMax - penMin) * (0.82 * thick.pow(0.85) + FourierCharacter.PEN_HORIZONTAL * flat * flat)
            penW = penW * 0.72 + target * 0.28
            width = penW
        } else {
            width = penMin * 1.1
            penW = width
            penUx = 0.0
            penUy = -1.0
        }
        trace.append(x.toFloat(), y.toFloat(), width.toFloat(), jump)
    }

    private fun drawTrace(canvas: Canvas, beat: Float) {
        if (trace.size < 2) return
        val totalPoints = trace.size
        ribbonPath.rewind()
        val taper = max(4f * density, scale * 0.05f)

        var i = 0
        while (i < totalPoints) {
            // Collect one run: points up to (excluding) the next jump point.
            runSize = 0
            while (i < totalPoints && (runSize == 0 || !trace.jumpAt(i))) {
                val px = centerX + trace.xAt(i) * scale
                val py = centerY - trace.yAt(i) * scale
                val pw = trace.wAt(i) * scale
                runLeftX[runSize] = px
                runLeftY[runSize] = py
                runRightX[runSize] = pw
                runSize += 1
                i += 1
            }
            appendRibbonRun(runSize, taper)
        }

        // Glow pass (lighter composite approximated with translucent fill; no blur allocation).
        ribbonGlowPaint.shader = null
        ribbonGlowPaint.color = Color.argb(
            ((0.14f + beat * 0.20f) * 255f + 0.5f).toInt().coerceIn(0, 255),
            69,
            230,
            255,
        )
        canvas.drawPath(ribbonPath, ribbonGlowPaint)
        ribbonInkPaint.shader = inkGradient
        canvas.drawPath(ribbonPath, ribbonInkPaint)
    }

    /**
     * One run is stored temporarily in runLeftX/runLeftY (screen x/y),
     * runRightX (scaled pen width). Computes distances, tangents and tapered
     * half-widths using preallocated edge scratch arrays, then appends the
     * closed ribbon to [ribbonPath].
     */
    private fun appendRibbonRun(n: Int, taper: Float) {
        if (n < 2) return
        runDistance[0] = 0f
        for (i in 1 until n) {
            val dx = runLeftX[i] - runLeftX[i - 1]
            val dy = runLeftY[i] - runLeftY[i - 1]
            runDistance[i] = runDistance[i - 1] + hypot(dx, dy)
        }
        val total = runDistance[n - 1]
        if (total < taper * 0.35f) return

        for (i in 0 until n) {
            widthScratch[i] = runRightX[i]
        }
        for (i in 0 until n) {
            val prev = if (i > 0) i - 1 else 0
            val next = if (i + 1 < n) i + 1 else n - 1
            var tx = runLeftX[next] - runLeftX[prev]
            var ty = runLeftY[next] - runLeftY[prev]
            val length = hypot(tx, ty).let { if (it == 0f) 1f else it }
            tx /= length
            ty /= length
            val edge = min(runDistance[i], total - runDistance[i])
            val ramp = (edge / taper).coerceIn(0f, 1f).pow(0.65f)
            val half = max(0.55f * density, widthScratch[i] * 0.5f * ramp)
            val px = runLeftX[i]
            val py = runLeftY[i]
            edgeLeftX[i] = px - ty * half
            edgeLeftY[i] = py + tx * half
            edgeRightX[i] = px + ty * half
            edgeRightY[i] = py - tx * half
        }
        ribbonPath.moveTo(edgeLeftX[0], edgeLeftY[0])
        for (i in 1 until n) ribbonPath.lineTo(edgeLeftX[i], edgeLeftY[i])
        for (i in n - 1 downTo 0) ribbonPath.lineTo(edgeRightX[i], edgeRightY[i])
        ribbonPath.close()
    }

    private var widthScratch = FloatArray(FourierCharacter.MAX_POINTS)
    private var edgeLeftX = FloatArray(FourierCharacter.MAX_POINTS)
    private var edgeLeftY = FloatArray(FourierCharacter.MAX_POINTS)
    private var edgeRightX = FloatArray(FourierCharacter.MAX_POINTS)
    private var edgeRightY = FloatArray(FourierCharacter.MAX_POINTS)


    private fun drawFocalPoint(canvas: Canvas, x: Float, y: Float) {
        val focalBaseRadius = (if (reduceMotion) 10f else 14f) * density
        val focalPulseRadius = (if (reduceMotion) 13f else 26f) * density
        val maxRadius = focalBaseRadius + focalPulseRadius
        val focal = focalBeatLevel
        val radius = focalBaseRadius + focal * focalPulseRadius
        canvas.save()
        // Focal gradient is built at the origin with max radius, then scaled.
        val s = if (maxRadius > 0f) radius / maxRadius else 1f
        canvas.translate(x, y)
        canvas.scale(s, s)
        focalGlowPaint.shader = focalGradient
        canvas.drawCircle(0f, 0f, maxRadius, focalGlowPaint)
        canvas.restore()
        val corePulse = if (reduceMotion) 0.6f else 1.4f
        canvas.drawCircle(x, y, (2.2f + focal * corePulse) * density, focalCorePaint)
    }

    // ---------------------------------------------------------------------
    // Gestures
    // ---------------------------------------------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        ensureGrid()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                panStartX = event.x
                panStartY = event.y
                panStartPanX = panX
                panStartPanY = panY
                pinching = false
                gestureActive = true
                lastDrawNs = 0L
                scheduleFrame()
                invalidate()
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    pointerId1 = event.getPointerId(0)
                    pointerId2 = event.getPointerId(1)
                    val i1 = event.findPointerIndex(pointerId1)
                    val i2 = event.findPointerIndex(pointerId2)
                    if (i1 >= 0 && i2 >= 0) {
                        val dx = event.getX(i2) - event.getX(i1)
                        val dy = event.getY(i2) - event.getY(i1)
                        pinchStartDistance = hypot(dx, dy).coerceAtLeast(1f)
                        pinchStartZoom = zoom
                        val midX = (event.getX(i1) + event.getX(i2)) / 2f
                        val midY = (event.getY(i1) + event.getY(i2)) / 2f
                        val base = min(viewWidth, viewHeight) * FourierCharacter.BASE_SCALE_FRACTION
                        val curScale = base * zoom
                        val cX = viewWidth / 2f + panX
                        val cY = viewHeight / 2f + panY
                        pinchStartWorldX = ((midX - cX) / curScale).toFloat()
                        pinchStartWorldY = ((cY - midY) / curScale).toFloat()
                        pinching = true
                        gestureActive = true
                        lastDrawNs = 0L
                        scheduleFrame()
                    }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount >= 2 && pinching) {
                    val i1 = event.findPointerIndex(event.getPointerId(0))
                    val i2 = event.findPointerIndex(event.getPointerId(1))
                    if (i1 >= 0 && i2 >= 0) {
                        val dx = event.getX(i2) - event.getX(i1)
                        val dy = event.getY(i2) - event.getY(i1)
                        val dist = hypot(dx, dy)
                        zoom = (pinchStartZoom * (dist / pinchStartDistance)).toFloat()
                            .coerceIn(FourierCharacter.ZOOM_MIN.toFloat(), FourierCharacter.ZOOM_MAX.toFloat())
                        val midX = (event.getX(i1) + event.getX(i2)) / 2f
                        val midY = (event.getY(i1) + event.getY(i2)) / 2f
                        val base = min(viewWidth, viewHeight) * FourierCharacter.BASE_SCALE_FRACTION
                        val scaleNow = base * zoom
                        panX = (midX.toDouble() - pinchStartWorldX.toDouble() * scaleNow - viewWidth / 2f).toFloat()
                        panY = (midY.toDouble() + pinchStartWorldY.toDouble() * scaleNow - viewHeight / 2f).toFloat()
                        gridDirty = true
                        invalidate()
                    }
                } else if (event.pointerCount == 1) {
                    val index = event.findPointerIndex(activePointerId)
                    if (index >= 0) {
                        panX = panStartPanX + (event.getX(index) - panStartX)
                        panY = panStartPanY + (event.getY(index) - panStartY)
                        gridDirty = true
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.pointerCount <= 2) {
                    val remainingIndex = if (event.getActionIndex() == 0) 1 else 0
                    if (remainingIndex < event.pointerCount) {
                        activePointerId = event.getPointerId(remainingIndex)
                        panStartX = event.getX(remainingIndex)
                        panStartY = event.getY(remainingIndex)
                        panStartPanX = panX
                        panStartPanY = panY
                    }
                    pinching = false
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                pinching = false
                gestureActive = false
                lastDrawNs = 0L
                requestFrameIfNeeded()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val scrollY = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val scrollX = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
            val delta = if (abs(scrollY) > abs(scrollX)) scrollY else scrollX
            if (delta != 0f) {
                val factor = exp(-delta.toDouble() * 0.0014).toFloat()
                scrollGestureActive = true
                removeCallbacks(endScrollGesture)
                postDelayed(endScrollGesture, SCROLL_GESTURE_MS)
                lastDrawNs = 0L
                scheduleFrame()
                zoomAt(event.x, event.y, factor)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    private val endScrollGesture = Runnable {
        if (!scrollGestureActive) return@Runnable
        scrollGestureActive = false
        requestFrameIfNeeded()
        invalidate()
    }

    private fun zoomAt(screenX: Float, screenY: Float, factor: Float) {
        val base = min(viewWidth, viewHeight) * FourierCharacter.BASE_SCALE_FRACTION
        val curScale = base * zoom
        val cX = viewWidth / 2f + panX
        val cY = viewHeight / 2f + panY
        val worldX = (screenX - cX) / curScale
        val worldY = (cY - screenY) / curScale
        zoom = (zoom * factor).toFloat().coerceIn(FourierCharacter.ZOOM_MIN.toFloat(), FourierCharacter.ZOOM_MAX.toFloat())
        val scaleNow = base * zoom
        panX = (screenX.toDouble() - worldX.toDouble() * scaleNow - viewWidth / 2f).toFloat()
        panY = (screenY.toDouble() + worldY.toDouble() * scaleNow - viewHeight / 2f).toFloat()
        gridDirty = true
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelFrame()
        super.onDetachedFromWindow()
    }

    /** Mark the view dirty for post-layout repaint (e.g. visibility change). */
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) {
            lastDrawNs = 0L
            requestFrameIfNeeded()
        }
    }

    companion object {
        private const val SCROLL_GESTURE_MS = 160L
        private const val GRID_CAPACITY = 256
    }
}
