package com.danielzn.liquidglass

/**
 * Which of two pictures is shown and which one may be written: one writer (any thread) and the main
 * thread, which publishes. The writer never gets the picture that is shown, nor one that is still on
 * its way to be: while a picture waits to be published there is nothing to write to, so a main thread
 * that is late costs pictures and never tears one.
 */
internal class DoubleBuffer {

    /** The picture to draw, -1 before the first one (written on the main thread only). */
    @Volatile var front = -1; private set
    @Volatile private var back = -1

    /** A picture is being written, or waits to be published. */
    val busy: Boolean get() = back >= 0

    /** The picture to write now, or -1 while [busy]. */
    fun begin(): Int {
        if (busy) return -1
        val next = if (front == 0) 1 else 0
        back = next
        return next
    }

    /** The written picture is shown from now on (main thread). */
    fun publish() {
        if (!busy) return
        front = back
        back = -1
    }

    /** The picture wasn't written: the shown one stays. */
    fun cancel() {
        back = -1
    }

    /** Back to no picture at all; the caller has given up both pictures. */
    fun reset() {
        front = -1
        back = -1
    }
}
