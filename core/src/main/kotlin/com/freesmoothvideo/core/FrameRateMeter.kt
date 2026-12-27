package com.freesmoothvideo.core

/** Works out the frame rate from frame times, for files that do not state it. */
class FrameRateMeter {
    private val gaps = LongArray(WINDOW)
    private var count = 0
    private var last = NONE

    /** Frames per second, or null until enough frames were seen. */
    @Volatile var rate: Float? = null
        private set

    fun add(ptsUs: Long) {
        val gap = ptsUs - last
        val first = last == NONE
        last = ptsUs
        if (first || gap <= 0) return
        gaps[count++ % WINDOW] = gap
        // The middle value ignores the odd missing frame.
        if (count >= WINDOW && count % WINDOW == 0) rate = 1e6f / gaps.sorted()[WINDOW / 2]
    }

    /** After a jump in the video. The rate itself stays valid. */
    fun jump() {
        last = NONE
    }

    fun reset() {
        jump()
        count = 0
        rate = null
    }

    private companion object {
        const val WINDOW = 12
        const val NONE = Long.MIN_VALUE
    }
}
