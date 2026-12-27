package com.freesmoothvideo.core

/** @param pixelAspect width of a pixel divided by its height. */
data class PictureSize(val width: Int, val height: Int, val pixelAspect: Float = 1f)

/**
 * Keeps track of every decoded picture between the decoder and the screen.
 *
 * A picture is in flight while the decoder hands it over, then ready in a slot of the ring, then
 * shown. The player's thread adds pictures and asks questions; the GL thread moves them along.
 * No method blocks.
 */
class FrameLedger(slots: Int = 6, private val maxInFlight: Int = 2) {
    class Frame internal constructor(
        val ptsUs: Long,
        /** Travels with the picture through the decoder's surface and identifies it there. */
        val stampNs: Long,
        val size: PictureSize,
        override val timeUs: Double,
        override val intervalUs: Double,
        internal val flush: Int,
        internal val acceptedNs: Long,
    ) : TimedFrame {
        /** Where the picture is stored, once it has arrived. */
        var slot = -1
            internal set

        internal var shown = false
    }

    /** When the first picture after a start or a seek may be shown. */
    enum class First { AT_ONCE, WHEN_STARTED, WHEN_DUE }

    private val free = ArrayDeque((0 until slots).toList())
    private val inFlight = ArrayDeque<Frame>()

    // Stored pictures since the last seek, oldest first. The one on screen stays in here as long as it is needed.
    private val ready = ArrayDeque<Frame>()
    private var onScreen: Frame? = null
    private var flush = 0
    private var stamps = 0L
    private var ended = false
    private var anyShown = false
    private var stampsWork = false
    private var first = First.WHEN_STARTED
    private val grid = EvenGrid(most = 1600.0)
    private var lastUs = Double.NEGATIVE_INFINITY

    /** Pictures that were never shown because their time had passed. */
    var dropped = 0
        @Synchronized get
        private set

    /** Pictures the decoder promised but that never came. */
    var lost = 0
        @Synchronized get
        private set

    /** Pictures that were shown. */
    var shown = 0
        @Synchronized get
        private set

    /** The picture on screen. It stays until a newer one replaces it, even after a seek. */
    val current: Frame? @Synchronized get() = onScreen

    /** Whether a picture was shown since the last seek. */
    val hasShown: Boolean @Synchronized get() = anyShown

    val hasReady: Boolean @Synchronized get() = ready.isNotEmpty() && ready.last() !== onScreen

    /** Whether everything that came before [end] has been shown. */
    val isEnded: Boolean @Synchronized get() = ended && (ready.isEmpty() || ready.last() === onScreen) && inFlight.none { it.flush == flush }

    /** Whether [accept] would take a picture now. */
    @Synchronized
    fun hasRoom(nowNs: Long): Boolean {
        // A picture that never arrives must not stop playback for good.
        // One from before a seek may have gone down with its decoder, so do not wait long for it.
        while (inFlight.isNotEmpty() && nowNs - inFlight.first().acceptedNs > if (inFlight.first().flush == flush) LOST_AFTER_NS else OLD_LOST_AFTER_NS) {
            inFlight.removeFirst()
            lost++
        }
        return inFlight.size < maxInFlight && inFlight.size < free.size
    }

    /** Registers a picture that is about to leave the decoder. Null means: try again later. */
    @Synchronized
    fun accept(ptsUs: Long, size: PictureSize, nowNs: Long): Frame? {
        if (!hasRoom(nowNs)) return null
        ended = false
        // The last three digits make the stamp of each picture unique, even when a seek replays it.
        val timeUs = evenOut(ptsUs)
        val frame = Frame(ptsUs, ptsUs * 1000 + stamps++ % 1000, size, timeUs, if (grid.even && grid.onGrid) grid.step else 0.0, flush, nowNs)
        inFlight.addLast(frame)
        return frame
    }

    /** Finds the picture that has just arrived and gives it a slot. Null means: throw it away. */
    @Synchronized
    fun arrived(stampNs: Long): Frame? {
        var at = inFlight.indexOfFirst { it.stampNs == stampNs }
        if (at >= 0) {
            stampsWork = true
        } else {
            // Either it was given up on before, or this driver changes stamps. Pictures keep their
            // order, so in that case it is the oldest one.
            if (stampsWork || inFlight.isEmpty()) return null
            at = 0
        }
        val frame = inFlight[at]
        lost += at
        repeat(at + 1) { inFlight.removeFirst() }
        if (frame.flush != flush) return null
        frame.slot = free.removeFirst()
        return frame
    }

    /** Call when the picture has been copied into its slot. */
    @Synchronized
    fun stored(frame: Frame) {
        if (frame.flush == flush) ready.addLast(frame) else free.addLast(frame.slot)
    }

    /**
     * The picture that is due at [mediaUs] without any pacing, or null if that has not changed.
     * For the first picture after a seek, and while the screen has no refreshes.
     */
    @Synchronized
    fun pick(mediaUs: Double, started: Boolean): Frame? {
        val showFirst = !anyShown && when (first) {
            First.AT_ONCE -> true
            First.WHEN_STARTED -> started
            First.WHEN_DUE -> false
        }
        // The one before the picture on screen may still be kept. It must not come back.
        val newer = ready.drop(ready.indexOfFirst { it === onScreen } + 1)
        val next = newer.lastOrNull { it.timeUs <= mediaUs } ?: if (showFirst) newer.firstOrNull() else null
        return next?.takeIf { show(it) }
    }

    /** The pictures to choose from, oldest first, starting with the one on screen. */
    @Synchronized
    fun choice(): List<Frame> = if (anyShown) ready.toList() else emptyList()

    /**
     * Puts [frame] on screen and lets go of everything older, apart from [keep] and what follows it.
     * @return false if there is nothing to draw: it is on screen already, or a seek came in between
     */
    @Synchronized
    fun show(frame: Frame, keep: Frame = frame): Boolean {
        if (ready.none { it === frame }) return false
        val before = onScreen
        while (ready.first() !== frame && ready.first() !== keep) {
            val old = ready.removeFirst()
            if (old !== before) {
                free.addLast(old.slot)
                if (!old.shown) dropped++
            }
        }
        if (frame === before) return false
        if (before != null && ready.none { it === before }) free.addLast(before.slot)
        onScreen = frame
        frame.shown = true
        anyShown = true
        shown++
        return true
    }

    /** Counts a picture that was too late to even leave the decoder. */
    @Synchronized
    fun skipped(ptsUs: Long) {
        evenOut(ptsUs)
        ended = false
        dropped++
    }

    @Synchronized
    fun firstPicture(rule: First) {
        first = rule
    }

    /** Allows the first picture to appear while the player is still paused. */
    @Synchronized
    fun allowFirstBeforeStart() {
        if (first == First.WHEN_STARTED) first = First.AT_ONCE
    }

    /** No more pictures are coming, for now. */
    @Synchronized
    fun end() {
        ended = true
    }

    /**
     * Forgets all waiting pictures.
     * @param newPosition true for a seek: the next picture then counts as the first one.
     */
    @Synchronized
    fun flush(newPosition: Boolean) {
        flush++
        ended = false
        ready.forEach { if (it !== onScreen) free.addLast(it.slot) }
        ready.clear()
        grid.jump()
        lastUs = Double.NEGATIVE_INFINITY
        if (newPosition) {
            if (anyShown || first == First.WHEN_DUE) first = First.AT_ONCE
            anyShown = false
        }
    }

    /** Also forgets the picture on screen, because its slot is going away. */
    @Synchronized
    fun clear() {
        flush(newPosition = true)
        onScreen?.let { free.addLast(it.slot) }
        onScreen = null
    }

    /** The time of a picture on the even grid of the video, if there is one. */
    private fun evenOut(ptsUs: Long): Double {
        grid.add(ptsUs.toDouble())
        var time = if (grid.even && grid.onGrid) grid.at else ptsUs.toDouble()
        // Times must rise, unless the video really goes back.
        if (time <= lastUs && time > lastUs - 1e6) time = lastUs + 1
        lastUs = time
        return time
    }

    private companion object {
        const val LOST_AFTER_NS = 2_000_000_000L
        const val OLD_LOST_AFTER_NS = 200_000_000L
    }
}
