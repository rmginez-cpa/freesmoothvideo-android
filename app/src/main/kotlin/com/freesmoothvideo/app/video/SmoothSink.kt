@file:OptIn(UnstableApi::class)

package com.freesmoothvideo.app.video

import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.util.Size
import androidx.media3.common.util.TimestampIterator
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.video.VideoSink
import com.freesmoothvideo.core.FrameLedger
import com.freesmoothvideo.core.FrameRateMeter
import com.freesmoothvideo.core.PictureSize
import com.freesmoothvideo.core.SteadyClock
import com.freesmoothvideo.core.TimingLog
import java.util.concurrent.Executor

/**
 * Takes the decoder's pictures from the player and hands them to [VideoStage], which shows them.
 *
 * The only class that knows Media3's sink rules. All calls come from the player's own thread, and
 * several can come before [initialize].
 */
class SmoothSink(context: Context, private val router: SmoothRouter, private val joinTimeMs: Long) : VideoSink {
    internal val ledger = FrameLedger()
    private val clock = SteadyClock()
    private val meter = FrameRateMeter()
    private val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)

    /** How playback went, for the timing report. */
    val log = TimingLog(clock)
    private val refreshRate = RefreshRateRequest(display, log)

    @Volatile private var failure: Exception? = null

    // A paused player sleeps for up to a second, and the picture stays hidden until it hears of it.
    internal val stage = VideoStage(display, ledger, clock, log, { listener.onFrameAvailableForRendering() }) { failure = it }

    /** Whether to compute pictures between those of the video. Can be changed at any time. */
    var smoothing by stage::wanted

    /** Called just before the player hears of the first picture. */
    var beforeFirstPicture = {}

    @Volatile private var listener: VideoSink.Listener = VideoSink.Listener.NO_OP
    private var listenerExecutor = Executor { it.run() }
    private var input: Surface? = null
    private var output: Surface? = null
    private var enabled = false
    private var format = Format.Builder().build()
    private var size = PictureSize(0, 0)
    private var speed = 1f
    private var droppedReported = 0
    private var skipped = 0
    private var joinUntilMs = C.TIME_UNSET
    private var joinCatchesUp = false
    private var stoppedMs = 0L
    private var startReason = "start"

    /** The size of the picture on screen. */
    val shownSize: PictureSize? get() = ledger.current?.size

    // Called by SmoothRenderer

    fun enable() {
        enabled = true
    }

    /** The decoder's pictures have this size from now on. It can change in the middle of a video. */
    fun resize(size: PictureSize) {
        this.size = size
    }

    /** The renderer was switched off. It may come back soon, so the window stays. */
    fun disable() {
        enabled = false
        joinUntilMs = C.TIME_UNSET
        clock.stop(System.nanoTime())
        clock.jump()
        refreshRate.clear()
        startReason = "start"
        ledger.clear()
        meter.reset()
    }

    /** Another renderer may want the surface now, so let go of it. */
    fun idle() {
        useOutput(null)
        stage.closeWindow(freeMemory = true)
    }

    // Called by Media3

    override fun initialize(sourceFormat: Format): Boolean {
        format = sourceFormat
        try {
            input = stage.start()
        } catch (e: Exception) {
            throw VideoSink.VideoSinkException(e, sourceFormat)
        }
        return true
    }

    override fun isInitialized() = input != null
    override fun getInputSurface(): Surface = checkNotNull(input)

    override fun setListener(listener: VideoSink.Listener, executor: Executor) {
        this.listener = listener
        listenerExecutor = executor
    }

    override fun setOutputSurfaceInfo(outputSurface: Surface, outputResolution: Size) {
        // The player tells both renderers about the surface, but only one may use it.
        if (!enabled) return
        useOutput(outputSurface)
        stage.openWindow(outputSurface)
    }

    override fun clearOutputSurfaceInfo() {
        useOutput(null)
        stage.closeWindow(freeMemory = false)
    }

    private fun useOutput(surface: Surface?) {
        output = surface
        refreshRate.moveTo(surface)
    }

    override fun onInputStreamChanged(inputType: Int, format: Format, startPositionUs: Long, firstFrameReleaseInstruction: Int, videoEffects: List<Effect>) {
        this.format = format
        meter.reset()
        router.measured(null)
        when (firstFrameReleaseInstruction) {
            VideoSink.RELEASE_FIRST_FRAME_IMMEDIATELY -> ledger.firstPicture(FrameLedger.First.AT_ONCE)
            VideoSink.RELEASE_FIRST_FRAME_WHEN_STARTED -> ledger.firstPicture(FrameLedger.First.WHEN_STARTED)
            // This one follows the video before it by its time, like any other picture.
            VideoSink.RELEASE_FIRST_FRAME_WHEN_PREVIOUS_STREAM_PROCESSED -> Unit
        }
        if (joining && joinCatchesUp) ledger.firstPicture(FrameLedger.First.WHEN_DUE)
    }

    override fun allowReleaseFirstFrameBeforeStarted() {
        ledger.allowFirstBeforeStart()
        stage.nudge()
    }

    override fun handleInputFrame(bufferPresentationTimeUs: Long, videoFrameHandler: VideoSink.VideoFrameHandler): Boolean {
        if (failure != null) return false
        val now = System.nanoTime()
        // Some decoders start with an empty size.
        if (size.width == 0 || isTooLate(bufferPresentationTimeUs, now)) {
            videoFrameHandler.skip()
            ledger.skipped(bufferPresentationTimeUs)
            skipped++
            count(bufferPresentationTimeUs)
            return true
        }
        val frame = ledger.accept(bufferPresentationTimeUs, size, now) ?: return false
        videoFrameHandler.render(frame.stampNs)
        count(bufferPresentationTimeUs)
        return true
    }

    /** Skipping lets a decoder that fell behind catch up, but something must still move on screen. */
    private fun isTooLate(ptsUs: Long, nowNs: Long): Boolean {
        // An unknown time compares as false, so nothing is late then.
        if (!clock.moving || !(ptsUs < clock.mediaUsAt(nowNs) - LATE_US * speed)) return false
        return if (ledger.hasShown) nowNs - stage.lastPickNs < STILL_NS else joining && joinCatchesUp
    }

    private fun count(ptsUs: Long) {
        val before = meter.rate
        meter.add(ptsUs)
        if (meter.rate != before) router.measured(meter.rate)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        failure?.let { throw VideoSink.VideoSinkException(it, format) }
        val now = System.nanoTime()
        val ageNs = SystemClock.elapsedRealtimeNanos() - elapsedRealtimeUs * 1000
        // Media3 cuts its time down to whole milliseconds, so on average it is half of one later.
        val at = now - ageNs + 500_000
        clock.report(positionUs.toDouble(), at)
        if (clock.started) log.position(positionUs.toDouble(), at)
        stage.frameRate = frameRate
        router.smoothing(stage.smoothing)
        askForRefreshRate()
        ledger.hasRoom(now) // Also gives up on pictures that never came.
        stage.nudge()

        if (stage.takeFirstDrawn()) {
            beforeFirstPicture()
            listenerExecutor.execute { listener.onFirstFrameRendered() }
        }
        // The renderer counts the skipped ones itself.
        val dropped = ledger.dropped + ledger.lost - skipped
        repeat(dropped - droppedReported) { listenerExecutor.execute { listener.onFrameDropped() } }
        droppedReported = dropped
    }

    override fun isReady(otherwiseReady: Boolean): Boolean {
        if (otherwiseReady && (ledger.hasShown || (output == null && ledger.hasReady))) {
            joinUntilMs = C.TIME_UNSET
            return true
        }
        return joining
    }

    private val joining: Boolean
        get() {
            if (joinUntilMs == C.TIME_UNSET) return false
            if (SystemClock.elapsedRealtime() < joinUntilMs) return true
            endJoin()
            return false
        }

    /** The player is running already and must not wait for this renderer. */
    override fun join(renderNextFrameImmediately: Boolean) {
        joinCatchesUp = !renderNextFrameImmediately
        joinUntilMs = SystemClock.elapsedRealtime() + joinTimeMs
        if (joinCatchesUp && !ledger.hasShown) ledger.firstPicture(FrameLedger.First.WHEN_DUE)
    }

    private fun endJoin() {
        joinUntilMs = C.TIME_UNSET
        // Whatever comes next is better than nothing.
        if (!ledger.hasShown) ledger.firstPicture(FrameLedger.First.AT_ONCE)
    }

    private val frameRate get() = (meter.rate ?: format.frameRate.takeIf { it > 0 })?.toDouble()

    /** Only here, because Media3's other renderer clears the request on every new surface first. */
    private fun askForRefreshRate() {
        if (clock.started) {
            refreshRate.update(frameRate ?: return, speed.toDouble())
        } else if (SystemClock.elapsedRealtime() - stoppedMs > PAUSE_MS) {
            refreshRate.clear()
        }
    }

    override fun startRendering() {
        clock.start()
        log.start(startReason, speed.toDouble(), System.nanoTime())
        startReason = "resume"
        stage.nudge()
    }

    override fun stopRendering() {
        clock.stop(System.nanoTime())
        stoppedMs = SystemClock.elapsedRealtime()
        // Nobody calls us any more after the end.
        if (ledger.isEnded) refreshRate.clear()
        endJoin()
        stage.nudge()
    }

    override fun setPlaybackSpeed(speed: Float) {
        this.speed = speed
        val now = System.nanoTime()
        clock.announceSpeed(speed.toDouble(), now)
        if (clock.started) log.start("speed $speed", speed.toDouble(), now)
    }

    override fun flush(resetPosition: Boolean) {
        ledger.flush(resetPosition)
        meter.jump()
        if (resetPosition) {
            joinUntilMs = C.TIME_UNSET
            clock.jump()
            if (clock.started) log.start("seek", speed.toDouble(), System.nanoTime())
            // Usually the player stops first and starts again after the seek.
            else if (startReason != "start") startReason = "seek"
        }
    }

    // Can come more than once, and even before the first picture.
    override fun signalEndOfCurrentInputStream() = ledger.end()
    override fun signalEndOfInput() = ledger.end()
    override fun isEnded(): Boolean {
        val ended = ledger.isEnded
        // After a seek to the end the player may neither start nor stop us again.
        if (ended && !clock.started) refreshRate.clear()
        return ended
    }


    override fun redraw() = stage.redraw()
    override fun release() = stage.release()

    // Not needed here

    override fun setVideoFrameMetadataListener(videoFrameMetadataListener: VideoFrameMetadataListener) = Unit
    override fun setVideoEffects(videoEffects: List<Effect>) = Unit
    override fun setBufferTimestampAdjustmentUs(bufferTimestampAdjustmentUs: Long) = Unit
    override fun setChangeFrameRateStrategy(changeFrameRateStrategy: Int) = Unit
    override fun handleInputBitmap(inputBitmap: Bitmap, bufferTimestampIterator: TimestampIterator): Boolean =
        throw UnsupportedOperationException()

    private companion object {
        const val LATE_US = 50_000

        /** Longer than a seek or a short wait for data, so that those do not make the screen switch. */
        const val PAUSE_MS = 2000L

        /** The longest a picture may stand still while late ones are skipped. */
        const val STILL_NS = 100_000_000L
    }
}
