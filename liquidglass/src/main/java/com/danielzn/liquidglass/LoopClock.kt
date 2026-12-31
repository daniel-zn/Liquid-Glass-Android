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

/**
 * Which decoded pictures are shown, for a decoder that starts late, falls behind or goes silent. Wall times are
 * in ms, lateness is how far the clock is past a picture's time (negative: early).
 */
internal class FramePacer(startMs: Long) {
    private var shownAt = 0L
    private var jumpedAt = 0L
    private var outputAt = startMs

    /** A picture came out of the decoder. */
    fun onOutput(nowMs: Long) { outputAt = nowMs }

    /** No picture for [STALL_MS] (seen on a TV: started, fed, silent). True once, then after as long again. */
    fun stalled(nowMs: Long): Boolean {
        if (nowMs - outputAt <= STALL_MS) return false
        outputAt = nowMs
        return true
    }

    /**
     * Jump ahead to the clock instead of decoding through the backlog: behind by more than 300 ms (a slow
     * start, a busy device), at most once a second.
     */
    fun jump(lateMs: Long, nowMs: Long): Boolean {
        if (lateMs <= 300 || nowMs - jumpedAt <= 1000) return false
        jumpedAt = nowMs
        return true
    }

    /** Pictures more than 100 ms late are dropped, but one is shown every 250 ms, so the glass never stands still. */
    fun show(lateMs: Long, nowMs: Long): Boolean {
        if (lateMs < -50 || (lateMs > 100 && nowMs - shownAt <= 250)) return false
        shownAt = nowMs
        return true
    }

    companion object {
        const val STALL_MS = 2500L
    }
}
