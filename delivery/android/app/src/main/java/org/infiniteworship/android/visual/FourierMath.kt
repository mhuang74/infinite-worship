package org.infiniteworship.android.visual

/** A point on a glyph path; [jump] flags pen-lift bridge samples. */
data class DoublePoint(
    val x: Double,
    val y: Double,
    val jump: Boolean = false,
)

/** A polyline prepared for arc-length sampling. */
data class PolylineInfo(
    val points: List<DoublePoint>,
    val cumulative: DoubleArray,
    val length: Double,
)

/** One signed Fourier coefficient of a normalized path. */
data class FourierCoefficient(
    val k: Int,
    val real: Double,
    val imaginary: Double,
    val radius: Double,
    val phase: Double,
)

enum class FourierStyle { OUTLINE, CALLIGRAPHY }

/**
 * Primitive-only representation of a character ready for the epicycle
 * renderer (v3 §4). Never retains bitmaps, masks, or boxed point objects.
 */
class FourierCharacter(
    val pathX: DoubleArray,
    val pathY: DoubleArray,
    val jumpMap: ByteArray,
    val coefficientK: IntArray,
    val coefficientReal: DoubleArray,
    val coefficientImaginary: DoubleArray,
    val coefficientRadius: DoubleArray,
    val coefficientPhase: DoubleArray,
    val style: FourierStyle,
) {
    val pathSize: Int get() = pathX.size
    val coefficientCount: Int get() = coefficientK.size
    val penMin: Double get() = if (style == FourierStyle.OUTLINE) CJK_PEN_MIN else PEN_MIN
    val penMax: Double get() = if (style == FourierStyle.OUTLINE) CJK_PEN_MAX else PEN_MAX

    /**
     * Primitive integrity check used before delivery/rendering: malformed
     * builder output is treated as an unavailable glyph (`AWAITING PATH`)
     * instead of reaching the stage or spectrum with invalid geometry.
     */
    fun isWellFormed(): Boolean {
        val pathCount = pathX.size
        if (pathCount == 0 || pathY.size != pathCount || jumpMap.size != pathCount) return false
        val coeffCount = coefficientK.size
        if (coeffCount == 0 ||
            coefficientReal.size != coeffCount ||
            coefficientImaginary.size != coeffCount ||
            coefficientRadius.size != coeffCount ||
            coefficientPhase.size != coeffCount
        ) {
            return false
        }
        for (i in 0 until pathCount) {
            if (!pathX[i].isFinite() || !pathY[i].isFinite()) return false
        }
        for (i in 0 until coeffCount) {
            if (!coefficientReal[i].isFinite() ||
                !coefficientImaginary[i].isFinite() ||
                !coefficientRadius[i].isFinite() ||
                !coefficientPhase[i].isFinite() ||
                coefficientRadius[i] < 0.0
            ) {
                return false
            }
        }
        return true
    }

    companion object {
        const val N = 1024
        const val DEFAULT_K = 360
        const val K_MIN = 1
        const val K_MAX = 512
        const val CJK_PEN_MIN = 0.011
        const val CJK_PEN_MAX = 0.026
        const val PEN_MIN = 0.0085
        const val PEN_MAX = 0.044
        const val PEN_HORIZONTAL = 0.25
        const val BASE_SCALE_FRACTION = 0.36
        const val ZOOM_MIN = 0.35
        const val ZOOM_MAX = 8.0
        const val LOOP_SECONDS = 10.0
        const val HOLD_SECONDS = 1.15
        const val MAX_POINTS = 20000
        const val CJK_RASTER = 384

        fun from(
            path: List<DoublePoint>,
            jumpMap: ByteArray,
            coefficients: List<FourierCoefficient>,
            style: FourierStyle,
        ): FourierCharacter = FourierCharacter(
            pathX = DoubleArray(path.size) { path[it].x },
            pathY = DoubleArray(path.size) { path[it].y },
            jumpMap = jumpMap.copyOf(),
            coefficientK = IntArray(coefficients.size) { coefficients[it].k },
            coefficientReal = DoubleArray(coefficients.size) { coefficients[it].real },
            coefficientImaginary = DoubleArray(coefficients.size) { coefficients[it].imaginary },
            coefficientRadius = DoubleArray(coefficients.size) { coefficients[it].radius },
            coefficientPhase = DoubleArray(coefficients.size) { coefficients[it].phase },
            style = style,
        )
    }
}

/**
 * Pure-Kotlin port of the OpenDesign Fourier path pipeline (index.html
 * ~2180–2755). Every accumulation is Double; callers convert to Float only
 * when building Canvas paths.
 */
object FourierMath {

    val TAU: Double = Math.PI * 2.0

    private const val BRIDGE_POINTS = 6

    private data class Segment(
        val ax: Double,
        val ay: Double,
        val bx: Double,
        val by: Double,
    )

    private data class Adjacent(
        val index: Int,
        val toward: String,
    )

    private fun keyOf(x: Double, y: Double): String =
        "${Math.round(x * 2.0)},${Math.round(y * 2.0)}"

    /** Exact 16-case marching-squares contour trace over an ink mask. */
    fun traceMaskContours(mask: BooleanArray, width: Int, height: Int): List<List<DoublePoint>> {
        val segments = ArrayList<Segment>()
        fun at(x: Int, y: Int): Boolean =
            if (x < 0 || y < 0 || x >= width || y >= height) false else mask[y * width + x]

        fun add(ax: Double, ay: Double, bx: Double, by: Double) {
            segments.add(Segment(ax, ay, bx, by))
        }

        for (y in 0 until height - 1) {
            for (x in 0 until width - 1) {
                val tl = if (at(x, y)) 1 else 0
                val tr = if (at(x + 1, y)) 1 else 0
                val br = if (at(x + 1, y + 1)) 1 else 0
                val bl = if (at(x, y + 1)) 1 else 0
                val code = tl or (tr shl 1) or (br shl 2) or (bl shl 3)
                if (code == 0 || code == 15) continue
                val topX = x + 0.5
                val topY = y.toDouble()
                val rightX = (x + 1).toDouble()
                val rightY = y + 0.5
                val bottomX = x + 0.5
                val bottomY = (y + 1).toDouble()
                val leftX = x.toDouble()
                val leftY = y + 0.5
                when (code) {
                    1 -> add(leftX, leftY, topX, topY)
                    2 -> add(topX, topY, rightX, rightY)
                    3 -> add(leftX, leftY, rightX, rightY)
                    4 -> add(rightX, rightY, bottomX, bottomY)
                    5 -> {
                        add(leftX, leftY, topX, topY)
                        add(rightX, rightY, bottomX, bottomY)
                    }
                    6 -> add(topX, topY, bottomX, bottomY)
                    7 -> add(leftX, leftY, bottomX, bottomY)
                    8 -> add(bottomX, bottomY, leftX, leftY)
                    9 -> add(topX, topY, bottomX, bottomY)
                    10 -> {
                        add(topX, topY, rightX, rightY)
                        add(bottomX, bottomY, leftX, leftY)
                    }
                    11 -> add(rightX, rightY, bottomX, bottomY)
                    12 -> add(leftX, leftY, rightX, rightY)
                    13 -> add(topX, topY, rightX, rightY)
                    14 -> add(leftX, leftY, topX, topY)
                    else -> Unit
                }
            }
        }

        val adjacency = LinkedHashMap<String, MutableList<Adjacent>>()
        segments.forEachIndexed { index, segment ->
            val k1 = keyOf(segment.ax, segment.ay)
            val k2 = keyOf(segment.bx, segment.by)
            adjacency.getOrPut(k1) { ArrayList() }.add(Adjacent(index, k2))
            adjacency.getOrPut(k2) { ArrayList() }.add(Adjacent(index, k1))
        }

        val used = BooleanArray(segments.size)
        val loops = ArrayList<List<DoublePoint>>()
        for (start in segments.indices) {
            if (used[start]) continue
            used[start] = true
            val startSegment = segments[start]
            val points = ArrayList<DoublePoint>()
            points.add(DoublePoint(startSegment.ax, startSegment.ay))
            points.add(DoublePoint(startSegment.bx, startSegment.by))
            val startKey = keyOf(startSegment.ax, startSegment.ay)
            var currentKey = keyOf(startSegment.bx, startSegment.by)
            var guard = 0
            while (guard < segments.size * 2) {
                guard += 1
                val options = adjacency[currentKey] ?: emptyList()
                var next: Adjacent? = null
                for (option in options) {
                    if (!used[option.index]) {
                        next = option
                        break
                    }
                }
                if (next == null) break
                used[next.index] = true
                val segment = segments[next.index]
                val exitIsFirst = keyOf(segment.ax, segment.ay) == next.toward
                val px = if (exitIsFirst) segment.ax else segment.bx
                val py = if (exitIsFirst) segment.ay else segment.by
                points.add(DoublePoint(px, py))
                currentKey = keyOf(px, py)
                if (currentKey == startKey) break
            }
            if (points.size >= 8) loops.add(points)
        }
        return loops
    }

    /** Closed-loop smoothing with 0.25 / 0.5 / 0.25 weights. */
    fun smoothClosed(points: List<DoublePoint>, passes: Int = 2): List<DoublePoint> {
        if (passes <= 0) return points.toList()
        var pts = points
        for (pass in 0 until passes) {
            val closed = pts.size > 1 &&
                Math.hypot(pts[0].x - pts[pts.size - 1].x, pts[0].y - pts[pts.size - 1].y) < 1e-6
            val n = if (closed) pts.size - 1 else pts.size
            val out = ArrayList<DoublePoint>(if (closed) pts.size else n)
            for (i in 0 until n) {
                val a = pts[(i - 1 + n) % n]
                val b = pts[i]
                val c = pts[(i + 1) % n]
                out.add(
                    DoublePoint(
                        a.x * 0.25 + b.x * 0.5 + c.x * 0.25,
                        a.y * 0.25 + b.y * 0.5 + c.y * 0.25,
                    ),
                )
            }
            if (closed) out.add(out[0])
            pts = out
        }
        return pts
    }

    fun contourSpan(contour: List<DoublePoint>): Double {
        if (contour.isEmpty()) return 0.0
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (point in contour) {
            if (point.x < minX) minX = point.x
            if (point.x > maxX) maxX = point.x
            if (point.y < minY) minY = point.y
            if (point.y > maxY) maxY = point.y
        }
        return Math.hypot(maxX - minX, maxY - minY)
    }

    /** Largest span first, then nearest even-index start point; never reverses. */
    fun orderContours(contours: List<List<DoublePoint>>): List<List<DoublePoint>> {
        if (contours.size < 2) return contours.map { it.toList() }
        val remaining = contours.toMutableList()
        var startIndex = 0
        var bestSpan = -1.0
        for (i in remaining.indices) {
            val span = contourSpan(remaining[i])
            if (span > bestSpan) {
                bestSpan = span
                startIndex = i
            }
        }
        val ordered = ArrayList<List<DoublePoint>>()
        val first = remaining.removeAt(startIndex)
        ordered.add(first)
        var end = first.lastOrNull() ?: DoublePoint(0.0, 0.0)
        while (remaining.isNotEmpty()) {
            var bestIndex = 0
            var bestPoint = 0
            var bestDistance = Double.POSITIVE_INFINITY
            for (i in remaining.indices) {
                val contour = remaining[i]
                var j = 0
                while (j < contour.size - 1) {
                    val d = Math.hypot(contour[j].x - end.x, contour[j].y - end.y)
                    if (d < bestDistance) {
                        bestDistance = d
                        bestIndex = i
                        bestPoint = j
                    }
                    j += 2
                }
            }
            val next = remaining.removeAt(bestIndex)
            val rotated = next.drop(bestPoint) + next.take(bestPoint + 1)
            ordered.add(rotated)
            end = rotated.last()
        }
        return ordered
    }

    fun preparePolyline(points: List<DoublePoint>): PolylineInfo? {
        if (points.size < 2) return null
        val cumulative = DoubleArray(points.size)
        for (i in 1 until points.size) {
            cumulative[i] = cumulative[i - 1] +
                Math.hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
        }
        val length = cumulative[cumulative.size - 1]
        if (length <= 1e-6) return null
        return PolylineInfo(points, cumulative, length)
    }

    fun samplePolyline(info: PolylineInfo, distance: Double): DoublePoint {
        val target = distance.coerceIn(0.0, info.length)
        var low = 0
        var high = info.cumulative.size - 1
        while (low < high) {
            val mid = (low + high) ushr 1
            if (info.cumulative[mid] < target) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        val index = maxOf(1, low)
        val startDistance = info.cumulative[index - 1]
        val endDistance = info.cumulative[index]
        val segmentLength = endDistance - startDistance
        val t = if (segmentLength > 1e-9) (target - startDistance) / segmentLength else 0.0
        val start = info.points[index - 1]
        val end = if (index < info.points.size) info.points[index] else start
        return DoublePoint(
            start.x + (end.x - start.x) * t,
            start.y + (end.y - start.y) * t,
            jump = false,
        )
    }

    /**
     * Per-stroke length-proportional sampling with pen-lift bridges flagged
     * as jumps; always returns exactly [targetCount] points.
     */
    fun resampleStrokes(
        strokes: List<List<DoublePoint>>,
        targetCount: Int = FourierCharacter.N,
    ): List<DoublePoint> {
        if (targetCount <= 0) return emptyList()
        val infos = ArrayList<PolylineInfo>()
        for (stroke in strokes) {
            val info = preparePolyline(stroke)
            if (info != null) infos.add(info)
        }
        if (infos.isEmpty()) return emptyList()

        val count = infos.size
        val perStrokeBudget = targetCount / count
        val bridgeStride = maxOf(1, minOf(BRIDGE_POINTS, perStrokeBudget - 2))
        val minSamples = if (perStrokeBudget >= 4) 2 else 1
        val bridgeTotal = bridgeStride * count
        val strokeBudget = maxOf(minSamples * count, targetCount - bridgeTotal)
        val totalLength = infos.sumOf { it.length }
        val quotas = DoubleArray(count) { strokeBudget * infos[it].length / totalLength }
        val counts = IntArray(count) { maxOf(minSamples, Math.floor(quotas[it]).toInt()) }
        var used = counts.sum()
        var leftover = strokeBudget - used
        if (leftover > 0) {
            val fractional = (0 until count).sortedWith(
                compareByDescending<Int> { quotas[it] - Math.floor(quotas[it]) }.thenBy { it },
            )
            for (i in 0 until leftover) {
                counts[fractional[i % count]] += 1
            }
        } else if (leftover < 0) {
            var guard = 0
            while (leftover < 0 && guard < 10000) {
                guard += 1
                for (i in 0 until count) {
                    if (leftover < 0 && counts[i] > minSamples) {
                        counts[i] -= 1
                        leftover += 1
                    }
                }
            }
        }

        val points = ArrayList<DoublePoint>(targetCount + count * bridgeStride)
        for (i in 0 until count) {
            val info = infos[i]
            val samples = counts[i]
            for (j in 0 until samples) {
                val t = if (samples <= 1) 0.0 else j.toDouble() / (samples - 1)
                points.add(samplePolyline(info, t * info.length))
            }
            val next = infos[(i + 1) % count]
            val from = info.points.last()
            val to = next.points.first()
            for (k in 1..bridgeStride) {
                val t = k.toDouble() / (bridgeStride + 1.0)
                points.add(
                    DoublePoint(
                        from.x + (to.x - from.x) * t,
                        from.y + (to.y - from.y) * t,
                        jump = true,
                    ),
                )
            }
        }

        while (points.size > targetCount) {
            points.removeAt(points.size - 1)
        }
        while (points.size < targetCount) {
            val last = points.last()
            points.add(DoublePoint(last.x, last.y, jump = true))
        }
        return points
    }

    /** Center the bounding box and scale its larger span to exactly 2. */
    fun normalisePoints(points: List<DoublePoint>): List<DoublePoint> {
        if (points.isEmpty()) return emptyList()
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (point in points) {
            if (point.x < minX) minX = point.x
            if (point.x > maxX) maxX = point.x
            if (point.y < minY) minY = point.y
            if (point.y > maxY) maxY = point.y
        }
        val spanX = maxOf(0.001, maxX - minX)
        val spanY = maxOf(0.001, maxY - minY)
        val centerX = (minX + maxX) / 2.0
        val centerY = (minY + maxY) / 2.0
        val normalise = 2.0 / maxOf(spanX, spanY)
        return points.map {
            DoublePoint(
                (it.x - centerX) * normalise,
                (it.y - centerY) * normalise,
                it.jump,
            )
        }
    }

    /** Mark the previous, self, and next sample of every jump-flagged point. */
    fun buildJumpMap(points: List<DoublePoint>): ByteArray {
        val n = points.size
        if (n == 0) return ByteArray(0)
        val map = ByteArray(n)
        for (i in 0 until n) {
            if (points[i].jump) {
                map[(i - 1 + n) % n] = 1
                map[i] = 1
                map[(i + 1) % n] = 1
            }
        }
        return map
    }

    /**
     * Signed DFT for k = -n/2 .. n/2-1, sorted by descending radius with
     * stable ties (OpenDesign computeCoefficients).
     */
    fun computeCoefficients(points: List<DoublePoint>): List<FourierCoefficient> {
        val n = points.size
        if (n == 0) return emptyList()
        val cosTable = DoubleArray(n)
        val sinTable = DoubleArray(n)
        for (i in 0 until n) {
            val angle = (TAU * i) / n
            cosTable[i] = Math.cos(angle)
            sinTable[i] = Math.sin(angle)
        }

        val coefficients = ArrayList<FourierCoefficient>(n)
        var k = -(n / 2)
        val kEnd = n / 2
        while (k < kEnd) {
            var real = 0.0
            var imaginary = 0.0
            var tableIndex = 0
            for (i in 0 until n) {
                val cosine = cosTable[tableIndex]
                val sine = sinTable[tableIndex]
                val x = points[i].x
                val y = points[i].y
                real += x * cosine + y * sine
                imaginary += y * cosine - x * sine
                tableIndex += k
                if (tableIndex >= n) {
                    tableIndex -= n
                } else if (tableIndex < 0) {
                    tableIndex += n
                }
            }
            real /= n
            imaginary /= n
            coefficients.add(
                FourierCoefficient(
                    k = k,
                    real = real,
                    imaginary = imaginary,
                    radius = Math.hypot(real, imaginary),
                    phase = Math.atan2(imaginary, real),
                ),
            )
            k += 1
        }
        return coefficients.sortedWith(compareByDescending { it.radius })
    }

    fun evaluateTip(active: List<FourierCoefficient>, theta: Double): DoublePoint {
        var x = 0.0
        var y = 0.0
        for (coefficient in active) {
            val angle = coefficient.k * theta
            val cosine = Math.cos(angle)
            val sine = Math.sin(angle)
            x += coefficient.real * cosine - coefficient.imaginary * sine
            y += coefficient.real * sine + coefficient.imaginary * cosine
        }
        return DoublePoint(x, y)
    }

    fun evaluateTip(character: FourierCharacter, activeK: Int, theta: Double): DoublePoint {
        val count = activeK.coerceIn(0, character.coefficientCount)
        var x = 0.0
        var y = 0.0
        for (i in 0 until count) {
            val angle = character.coefficientK[i] * theta
            val cosine = Math.cos(angle)
            val sine = Math.sin(angle)
            x += character.coefficientReal[i] * cosine - character.coefficientImaginary[i] * sine
            y += character.coefficientReal[i] * sine + character.coefficientImaginary[i] * cosine
        }
        return DoublePoint(x, y)
    }

    /** Fill a preallocated tip chain (length >= clamped activeK + 1). */
    fun fillTipChain(
        character: FourierCharacter,
        activeK: Int,
        theta: Double,
        tipX: DoubleArray,
        tipY: DoubleArray,
    ) {
        val count = activeK.coerceIn(0, character.coefficientCount)
        tipX[0] = 0.0
        tipY[0] = 0.0
        for (i in 0 until count) {
            val angle = character.coefficientK[i] * theta
            val cosine = Math.cos(angle)
            val sine = Math.sin(angle)
            val dx = character.coefficientReal[i] * cosine - character.coefficientImaginary[i] * sine
            val dy = character.coefficientReal[i] * sine + character.coefficientImaginary[i] * cosine
            tipX[i + 1] = tipX[i] + dx
            tipY[i + 1] = tipY[i] + dy
        }
    }

    /**
     * Post-raster tail of OpenDesign's buildCjkCharacter (index.html ~2652):
     * trace mask contours, flip y, smooth closed loops, keep loops >= 8
     * points, order them, bridge/resample to N, and normalise. Returns null
     * when the mask yields no usable paths.
     */
    fun buildMaskPath(mask: BooleanArray, width: Int, height: Int): List<DoublePoint>? {
        val loops = traceMaskContours(mask, width, height)
        if (loops.isEmpty()) return null
        val strokes = ArrayList<List<DoublePoint>>()
        for (loop in loops) {
            val flipped = loop.map { DoublePoint(it.x, -it.y, it.jump) }
            val smoothed = smoothClosed(flipped, 2)
            if (smoothed.size >= 8) strokes.add(smoothed)
        }
        if (strokes.isEmpty()) return null
        val ordered = orderContours(strokes)
        val points = resampleStrokes(ordered, FourierCharacter.N)
        if (points.isEmpty()) return null
        return normalisePoints(points)
    }

    fun buildCharacter(path: List<DoublePoint>, style: FourierStyle): FourierCharacter {
        val coefficients = computeCoefficients(path)
        val jumpMap = buildJumpMap(path)
        return FourierCharacter.from(path, jumpMap, coefficients, style)
    }
}
