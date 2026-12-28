package org.infiniteworship.android.policy

/**
 * Hot Loop detection over a rolling window of audible playback (web
 * `hotLoop.ts`).
 *
 * Audible slices are (source beat index, audible seconds) pairs recorded only
 * once audio has actually played. A window is hot when its audible time
 * reaches the configured window and at least half of that time lies inside a
 * contiguous source-beat span narrower than 25% of the Song's beats.
 */
const val DEFAULT_HOT_LOOP_WINDOW_SECONDS: Double = 180.0
const val HOT_LOOP_HALF_SPAN_FRACTION: Double = 0.25
const val HOT_LOOP_REFRESH_INTERVAL_SECONDS: Double = 1.0
private const val HALF_SHARE = 0.5
private const val EPSILON = 1e-9

/** One audible (source beat index, seconds) slice. */
data class AudibleSlice(
    val beatIndex: Int,
    var seconds: Double,
)

fun isHotLoopWindow(
    slices: List<AudibleSlice>,
    beatCount: Int,
    windowSeconds: Double,
): Boolean {
    if (beatCount <= 0) return false
    if (!windowSeconds.isFinite() || windowSeconds <= 0.0) return false

    val occupancy = DoubleArray(beatCount)
    var total = 0.0
    for (slice in slices) {
        if (!slice.seconds.isFinite() || slice.seconds <= 0.0) continue
        if (slice.beatIndex < 0 || slice.beatIndex >= beatCount) continue
        occupancy[slice.beatIndex] += slice.seconds
        total += slice.seconds
    }
    if (total + EPSILON < windowSeconds) return false

    val target = total * HALF_SHARE
    var bestWidth = beatCount + 1
    var bestStart = beatCount
    var left = 0
    var sum = 0.0
    for (right in 0 until beatCount) {
        sum += occupancy[right]
        while (left <= right && sum - occupancy[left] >= target) {
            sum -= occupancy[left]
            left++
        }
        if (sum >= target) {
            val width = right - left + 1
            if (width < bestWidth || (width == bestWidth && left < bestStart)) {
                bestWidth = width
                bestStart = left
            }
        }
    }
    if (bestWidth > beatCount) return false
    return bestWidth.toDouble() / beatCount < HOT_LOOP_HALF_SPAN_FRACTION
}

/**
 * Pure cadence wrapper for web `AudioEngine.recordAudibleTime`: audible slices
 * accumulate until at least one second has played, then the tracker refresh
 * runs and the accumulator resets. Keeps [HotLoopTracker.record] itself
 * non-refreshing so the `hotLoop.ts` port stays exact.
 */
class HotLoopAudibleRecorder(
    val tracker: HotLoopTracker,
) {
    private var unrefreshedAudibleSeconds = 0.0

    val isHot: Boolean get() = tracker.isHot

    fun setWindowSeconds(windowSeconds: Double) {
        tracker.setWindowSeconds(windowSeconds)
    }

    fun record(beatIndex: Int, seconds: Double) {
        if (beatIndex < 0 || beatIndex >= tracker.beatCount || !seconds.isFinite() || seconds <= 0.0) return
        tracker.record(beatIndex, seconds)
        unrefreshedAudibleSeconds += seconds
        if (unrefreshedAudibleSeconds >= HOT_LOOP_REFRESH_INTERVAL_SECONDS) {
            tracker.refresh()
            unrefreshedAudibleSeconds = 0.0
        }
    }

    fun refresh() {
        tracker.refresh()
        unrefreshedAudibleSeconds = 0.0
    }

    fun reset() {
        unrefreshedAudibleSeconds = 0.0
        tracker.reset()
    }
}

class HotLoopTracker(
    val beatCount: Int,
    windowSeconds: Double,
) {
    private var windowSeconds: Double = windowSeconds
    private var slices = ArrayList<AudibleSlice>()
    private var head = 0
    private var totalSeconds = 0.0

    var isHot: Boolean = false
        private set

    fun setWindowSeconds(windowSeconds: Double) {
        if (!windowSeconds.isFinite() || windowSeconds <= 0.0) return
        this.windowSeconds = windowSeconds
        trimToWindow()
        refresh()
    }

    fun record(beatIndex: Int, seconds: Double) {
        if (beatIndex < 0 || beatIndex >= beatCount) return
        if (!seconds.isFinite() || seconds <= 0.0) return
        slices.add(AudibleSlice(beatIndex, seconds))
        totalSeconds += seconds
        trimToWindow()
    }

    fun refresh() {
        if (head >= slices.size) {
            isHot = false
            return
        }
        isHot = isHotLoopWindow(
            slices.subList(head, slices.size),
            beatCount,
            windowSeconds,
        )
    }

    fun reset() {
        slices = ArrayList()
        head = 0
        totalSeconds = 0.0
        isHot = false
    }

    private fun trimToWindow() {
        val window = windowSeconds
        while (head < slices.size && totalSeconds > window + EPSILON) {
            val oldest = slices[head]
            val excess = totalSeconds - window
            if (oldest.seconds <= excess + EPSILON) {
                totalSeconds -= oldest.seconds
                head++
            } else {
                oldest.seconds -= excess
                totalSeconds -= excess
                break
            }
        }
        if (head > 64 && head * 2 >= slices.size) {
            slices = ArrayList(slices.subList(head, slices.size))
            head = 0
        }
    }
}
