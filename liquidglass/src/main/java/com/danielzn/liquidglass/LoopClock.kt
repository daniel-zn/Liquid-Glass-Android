package com.danielzn.liquidglass

import kotlin.math.abs

/** Positions (ms) in a clip that plays in a loop of [durationMs]; 0 = the length isn't known, no loop. */
internal object LoopClock {

    /** [position] within the clip. */
    fun wrap(position: Long, durationMs: Long): Long =
        if (durationMs > 0) Math.floorMod(position, durationMs) else position

    /** How far [a] is after [b] (negative: before), the short way round the loop. */
    fun offset(a: Long, b: Long, durationMs: Long): Long {
        if (durationMs <= 0) return a - b
        val d = Math.floorMod(a - b, durationMs)
        return if (d > durationMs / 2) d - durationMs else d
    }

    /** Whether the clock at [mine] has to be set to [position]: they are more than [toleranceMs] apart. */
    fun drifted(mine: Long, position: Long, durationMs: Long, toleranceMs: Long = 200): Boolean =
        abs(offset(mine, position, durationMs)) > toleranceMs
}
