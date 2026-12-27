package org.infiniteworship.android.audio

import org.infiniteworship.android.policy.estimateLeadingSilenceOffset

/**
 * Estimate the leading-silence offset delta between the worker's trimmed
 * analysis timeline and the original recording directly from a file-backed
 * [PcmSource] (channel 0), feeding #86's allocation-free
 * [estimateLeadingSilenceOffset] through a sequential 512-frame block cache.
 * Returns 0 for exact-zero / all-silence sources. Alignment-only: playback
 * timing never uses delta.
 */
fun estimateLeadingSilenceOffset(source: PcmSource): Double {
    val sampleRate = source.sampleRate
    if (sampleRate <= 0) return 0.0
    val lengthLong = source.frameCount.coerceIn(0L, Int.MAX_VALUE.toLong())
    val length = lengthLong.toInt()
    if (length < FRAME_LENGTH) return 0.0
    val block = ShortArray(BLOCK_FRAMES * 2)
    var cachedBlock = Long.MIN_VALUE
    return estimateLeadingSilenceOffset(length, sampleRate) { index ->
        val blockIndex = (index / BLOCK_FRAMES).toLong()
        if (blockIndex != cachedBlock) {
            source.readFrames(blockIndex * BLOCK_FRAMES, block, 0, BLOCK_FRAMES)
            cachedBlock = blockIndex
        }
        val sampleIndex = (index % BLOCK_FRAMES) * 2
        block[sampleIndex] / 32768.0f
    }
}

private const val FRAME_LENGTH = 1024
private const val BLOCK_FRAMES = 512
