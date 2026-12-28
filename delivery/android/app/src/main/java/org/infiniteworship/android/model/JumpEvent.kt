package org.infiniteworship.android.model

/**
 * One remix jump: playback left [from] and landed on [to]. [count] is the
 * running count including this jump; 0 is the restart counter-reset event.
 */
data class JumpEvent(
    val count: Int,
    val from: Beat,
    val to: Beat,
)
