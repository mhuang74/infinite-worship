package org.infiniteworship.android.model

/**
 * One analyzed beat (web `Beat` / Analysis `segments` entry). Times are
 * seconds on the worker's trimmed analysis timeline.
 */
data class Beat(
    val id: Int,
    val start: Double,
    val duration: Double,
    val cluster: Int,
    val segment: Int,
    val jumpCandidates: List<Int>,
    val quartile: Int,
)
