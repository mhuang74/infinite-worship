package org.infiniteworship.android.model

/**
 * One timed lyric line (web `LyricLine`). [time] is seconds on the original
 * recording's timeline; [text] == "" is a Gap Placeholder and renders blank.
 */
data class LyricLine(
    val time: Double,
    val text: String,
)
