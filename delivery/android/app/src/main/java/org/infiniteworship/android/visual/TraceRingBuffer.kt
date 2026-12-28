package org.infiniteworship.android.visual

/**
 * Primitive-only ring buffer for traced path points (v3 §5, cap MAX_POINTS).
 * Stores world-space x/y, pen width, and jump flag in parallel arrays; no
 * point objects and no allocation on append.
 */
class TraceRingBuffer(val capacity: Int = FourierCharacter.MAX_POINTS) {

    private val xs = FloatArray(capacity)
    private val ys = FloatArray(capacity)
    private val ws = FloatArray(capacity)
    private val jumps = ByteArray(capacity)
    private var start = 0
    var size: Int = 0
        private set

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    fun clear() {
        start = 0
        size = 0
    }

    /** Append a point, overwriting the oldest point once at [capacity]. */
    fun append(x: Float, y: Float, w: Float, jump: Boolean) {
        val index: Int
        if (size < capacity) {
            index = (start + size) % capacity
            size += 1
        } else {
            index = start
            start = (start + 1) % capacity
        }
        xs[index] = x
        ys[index] = y
        ws[index] = w
        jumps[index] = if (jump) 1 else 0
    }

    private fun physical(index: Int): Int = (start + index) % capacity

    fun xAt(index: Int): Float = xs[physical(index)]
    fun yAt(index: Int): Float = ys[physical(index)]
    fun wAt(index: Int): Float = ws[physical(index)]
    fun jumpAt(index: Int): Boolean = jumps[physical(index)] != 0.toByte()
}
