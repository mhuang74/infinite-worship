package org.infiniteworship.android.audio

/**
 * Tracks AudioTrack's unsigned 32-bit playback head position across the wrap
 * at 2^32 frames (pure Kotlin for JVM tests).
 */
class PlaybackHeadTracker {
    private var lastRaw: Long = 0L
    private var wrapOffset: Long = 0L

    fun reset() {
        lastRaw = 0L
        wrapOffset = 0L
    }

    fun update(rawHeadPosition: Long): Long {
        val raw = rawHeadPosition and UINT32_MASK
        if (raw < lastRaw && lastRaw - raw > UINT32_HALF) {
            wrapOffset += UINT32_RANGE
        }
        lastRaw = raw
        return wrapOffset + raw
    }

    private companion object {
        const val UINT32_MASK = 0xFFFF_FFFFL
        const val UINT32_HALF = 0x8000_0000L
        const val UINT32_RANGE = 0x1_0000_0000L
    }
}
