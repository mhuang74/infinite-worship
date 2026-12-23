/**
 * Hot Loop detection over a rolling window of audible playback.
 *
 * Audible slices are (source beat index, audible seconds) pairs recorded only
 * once audio has actually played. A window is hot when its audible time
 * reaches the configured window and at least half of that time lies inside a
 * contiguous source-beat span narrower than 25% of the Song's beats.
 */
export const DEFAULT_HOT_LOOP_WINDOW_SECONDS = 180;
export const HOT_LOOP_HALF_SPAN_FRACTION = 0.25;
const HALF_SHARE = 0.5;
const EPSILON = 1e-9;
export function isHotLoopWindow(slices, beatCount, windowSeconds) {
    if (!Number.isFinite(beatCount) || beatCount <= 0)
        return false;
    if (!Number.isFinite(windowSeconds) || windowSeconds <= 0)
        return false;
    const occupancy = new Float64Array(beatCount);
    let total = 0;
    for (const slice of slices) {
        if (!Number.isFinite(slice.seconds) || slice.seconds <= 0)
            continue;
        if (!Number.isInteger(slice.beatIndex))
            continue;
        if (slice.beatIndex < 0 || slice.beatIndex >= beatCount)
            continue;
        occupancy[slice.beatIndex] += slice.seconds;
        total += slice.seconds;
    }
    if (total + EPSILON < windowSeconds)
        return false;
    const target = total * HALF_SHARE;
    let bestWidth = beatCount + 1;
    let bestStart = beatCount;
    let left = 0;
    let sum = 0;
    for (let right = 0; right < beatCount; right++) {
        sum += occupancy[right];
        while (left <= right && sum - occupancy[left] >= target) {
            sum -= occupancy[left];
            left++;
        }
        if (sum >= target) {
            const width = right - left + 1;
            if (width < bestWidth || (width === bestWidth && left < bestStart)) {
                bestWidth = width;
                bestStart = left;
            }
        }
    }
    if (bestWidth > beatCount)
        return false;
    return bestWidth / beatCount < HOT_LOOP_HALF_SPAN_FRACTION;
}
export class HotLoopTracker {
    constructor(beatCount, windowSeconds) {
        this.slices = [];
        this.head = 0;
        this.totalSeconds = 0;
        this.hot = false;
        this.beatCount = beatCount;
        this.windowSeconds = windowSeconds;
    }
    get isHot() {
        return this.hot;
    }
    setWindowSeconds(windowSeconds) {
        if (!Number.isFinite(windowSeconds) || windowSeconds <= 0)
            return;
        this.windowSeconds = windowSeconds;
        this.trimToWindow();
        this.refresh();
    }
    record(beatIndex, seconds) {
        if (!Number.isFinite(beatIndex) || !Number.isInteger(beatIndex))
            return;
        if (beatIndex < 0 || beatIndex >= this.beatCount)
            return;
        if (!Number.isFinite(seconds) || seconds <= 0)
            return;
        this.slices.push({ beatIndex, seconds });
        this.totalSeconds += seconds;
        this.trimToWindow();
    }
    refresh() {
        if (this.head >= this.slices.length) {
            this.hot = false;
            return;
        }
        this.hot = isHotLoopWindow(this.slices.slice(this.head), this.beatCount, this.windowSeconds);
    }
    reset() {
        this.slices = [];
        this.head = 0;
        this.totalSeconds = 0;
        this.hot = false;
    }
    trimToWindow() {
        const window = this.windowSeconds;
        while (this.head < this.slices.length && this.totalSeconds > window + EPSILON) {
            const oldest = this.slices[this.head];
            const excess = this.totalSeconds - window;
            if (oldest.seconds <= excess + EPSILON) {
                this.totalSeconds -= oldest.seconds;
                this.head++;
            }
            else {
                oldest.seconds -= excess;
                this.totalSeconds -= excess;
                break;
            }
        }
        if (this.head > 64 && this.head * 2 >= this.slices.length) {
            this.slices = this.slices.slice(this.head);
            this.head = 0;
        }
    }
}
