package org.infiniteworship.android.model

/**
 * One timed section of a Song's original recording (web `SongSection`), copied
 * from the SOW Recording at Import. Times are seconds on the ORIGINAL
 * recording's timeline, not the worker's trimmed analysis timeline. Labels are
 * displayed verbatim.
 */
data class SongSection(
    val label: String,
    val start: Double,
    val end: Double,
)
