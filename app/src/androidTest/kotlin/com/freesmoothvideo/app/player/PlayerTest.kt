@file:OptIn(UnstableApi::class)

package com.freesmoothvideo.app.player

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.freesmoothvideo.app.R
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real player through everything that can upset its video path. Says nothing about
 * smoothness or speed. The videos come from tools/make-test-videos.sh.
 */
class PlayerTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var scenario: ActivityScenario<PlayerActivity>

    @After
    fun close() {
        shell("settings put global animator_duration_scale 1")
        PlayerActivity.decoders = MediaCodecSelector.DEFAULT
        if (::scenario.isInitialized) scenario.close()
    }

    // Playing and looking

    @Test
    fun showsTheRightPicture() {
        open("30fps.mp4")
        waitForPictures(5)
        assertTrue(on { router.state.value.active })
        assertEquals(640 to 360, on { player().videoSize.run { width to height } })
        assertTrue(on { status() }.startsWith(context.getString(R.string.player_smooth)))
        pauseAt(1500)
        val picture = picture()
        assertCorners(picture, Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        assertTrue("Grey is ${picture.at(0.5f, 0.1f).toHex()}", distance(picture.at(0.5f, 0.1f), Color.rgb(128, 128, 128)) <= 4)
    }

    @Test
    fun looksLikeNormalPlayback() {
        for (video in listOf("30fps.mp4", "turned.mp4")) {
            open(video)
            pauseAt(1500)
            assertTrue(on { router.state.value.active })
            val smooth = picture()
            useNormalPath()
            pauseAt(1500)
            assertFalse(on { router.state.value.active })
            val normal = picture()
            assertEquals(normal.width to normal.height, smooth.width to smooth.height)
            for (y in 1..9) for (x in 1..15) {
                val a = smooth.at(x / 16f, y / 10f)
                val b = normal.at(x / 16f, y / 10f)
                // Generous, because the emulator's own way of showing video gets colours a bit wrong.
                assertTrue("$video at $x, $y: ${a.toHex()} is not ${b.toHex()}", distance(a, b) <= EMULATOR_COLOURS)
            }
            scenario.close()
        }
    }

    @Test
    fun turnsAnUprightVideo() {
        open("turned.mp4")
        pauseAt(1000)
        assertTrue(on { router.state.value.active })
        assertEquals(360 to 640, on { player().videoSize.run { width to height } })
        val view = on { playerView.videoSurfaceView!!.run { width.toFloat() / height } }
        assertEquals(360f / 640, view, 0.02f)
    }

    @Test
    fun controlsComeAndGo() {
        for (scale in listOf("1", "0")) {
            shell("settings put global animator_duration_scale $scale")
            open("30fps.mp4")
            on { player().repeatMode = Player.REPEAT_MODE_ONE } // The controls stay when a video ends.
            waitForPictures(3)
            waitFor("the controls to go") { !playerView.isControllerFullyVisible && !findViewById<View>(R.id.header).isShown }
            on { playerView.performClick() }
            waitFor("the controls to come") { playerView.isControllerFullyVisible && findViewById<View>(R.id.header).isShown }
            val button = on { playerView.findViewById<View>(androidx.media3.ui.R.id.exo_center_controls).run { isShown to alpha } }
            assertEquals("animation scale $scale", true to 1f, button)
            waitFor("the controls to go again") { !playerView.isControllerFullyVisible }
            scenario.close()
        }
    }

    // Moving around

    @Test
    fun survivesManySeeks() {
        open("30fps.mp4")
        waitForPictures(3)
        // Faster than the decoder can follow, so that seeks overlap.
        repeat(15) { i ->
            on { player().seekTo((i * 3700L) % 11_000) }
            Thread.sleep(150)
        }
        waitForPictures(3)
        for (target in listOf(9_000L, 400, 5_033, 5_066, 0)) {
            pauseAt(target)
            // The white box moves 200 pixels a second, so it tells which picture this is.
            val picture = picture()
            val expected = (target / 1000f * 200) % 640
            val found = (0 until 640 step 2).firstOrNull { distance(picture.at(it / 640f, 0.5f), Color.WHITE) < 40 }
            // Allows for two pictures, about 13 pixels.
            assertTrue("At $target ms the box is at $found, not $expected", found != null && abs(found - expected) <= 14)
        }
    }

    @Test
    fun pausesAndChangesSpeed() {
        open("30fps.mp4")
        waitForPictures(3)
        on { player().pause() }
        Thread.sleep(500)
        val before = on { shown() to player().currentPosition }
        Thread.sleep(1500)
        assertEquals("nothing moves while paused", before, on { shown() to player().currentPosition })
        for (speed in listOf(2f, 0.5f)) {
            on {
                player().seekTo(500)
                player().setPlaybackSpeed(speed)
                player().play()
            }
            waitForPictures(5)
            val start = on { System.nanoTime() to player().currentPosition }
            Thread.sleep(3000)
            val end = on { System.nanoTime() to player().currentPosition }
            val found = (end.second - start.second) * 1e6 / (end.first - start.first)
            assertEquals(speed.toDouble(), found, 0.3 * speed)
        }
        waitForPictures(5)
    }

    @Test
    fun reachesTheEndAndStartsAgain() {
        open("small.mp4")
        waitFor("the end") { player().playbackState == Player.STATE_ENDED }
        assertTrue(on { renderers.sink!!.ledger.isEnded })
        on { player().seekTo(0) }
        waitForPictures(3)
        // A seek to the very end shows the last picture and ends again.
        on { player().seekTo(player().duration) }
        waitFor("the end again") { player().playbackState == Player.STATE_ENDED }
    }

    // Losing and getting things back

    @Test
    fun videoTrackOffAndOn() {
        open("30fps.mp4")
        waitForPictures(3)
        on { video(enabled = false) }
        waitFor("the video to go") { !router.state.value.active }
        val position = on { player().currentPosition }
        waitFor("the sound to go on") { player().currentPosition > position + 300 }
        on { video(enabled = true) }
        waitFor("the video to return") { router.state.value.active }
        waitForPictures(3)
    }

    @Test
    fun losesItsSurface() {
        open("30fps.mp4")
        waitForPictures(3)
        repeat(3) {
            on { playerView.videoSurfaceView!!.visibility = View.GONE }
            val position = on { player().currentPosition }
            waitFor("the sound to go on") { player().currentPosition > position + 300 }
            on { playerView.videoSurfaceView!!.visibility = View.VISIBLE }
            waitForPictures(3)
        }
        // The same while paused: the picture must come back without playing.
        pauseAt(1500)
        on { playerView.videoSurfaceView!!.visibility = View.GONE }
        Thread.sleep(500)
        on { playerView.videoSurfaceView!!.visibility = View.VISIBLE }
        Thread.sleep(1500)
        assertCorners(picture(), Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
    }

    @Test
    fun rotates() {
        open("30fps.mp4")
        waitForPictures(3)
        val player = on { player() }
        for (way in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)) {
            on { requestedOrientation = way }
            val wanted = if (way == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
            waitFor("the screen to turn") { resources.configuration.orientation == wanted }
            waitForPictures(5)
            assertSame("rotating must not restart the video", player, on { player() })
        }
        pauseAt(1500)
        on { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        Thread.sleep(2000)
        assertCorners(picture(), Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
    }

    @Test
    fun comesBackFromAnotherApp() {
        open("30fps.mp4")
        waitForPictures(3)
        on { player().setPlaybackSpeed(1.5f) }
        assertTrue(on { playerView.keepScreenOn })
        pauseAt(5000)
        on { player().play() }
        waitForPictures(1)
        val old = on { player() }
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor("the player") { player().playbackState == Player.STATE_READY && shown() > 0 }
        assertNotSame(old, on { player() })
        assertTrue(on { player().currentPosition } in 5000L..11_000)
        assertFalse("must not start by itself", on { player().playWhenReady })
        assertFalse("must not keep the screen on", on { playerView.keepScreenOn })
        assertEquals(1.5f, on { player().playbackParameters.speed })
        on { player().play() }
        waitForPictures(3)
    }

    // Choosing the path

    @Test
    fun switchesBetweenPaths() {
        open("small.mp4")
        waitForPictures(3)
        on {
            player().setMediaItems(listOf("small.mp4", "60fps.mkv", "small.mp4", "hdr.mkv", "small.mp4").map { MediaItem.fromUri(file(it)) })
            player().prepare()
            player().play()
        }
        // The first change happens by itself, the others by skipping.
        waitFor("the second video") { player().currentMediaItemIndex == 1 && player().videoSize.width == 640 }
        waitForPictures(3)
        on { player().seekToNextMediaItem() }
        waitFor("the third video") { player().currentMediaItemIndex == 2 && player().videoSize.width == 480 }
        waitForPictures(3)
        on { player().seekToNextMediaItem() }
        waitFor("normal playback") { player().currentMediaItemIndex == 3 && !router.state.value.active }
        on { player().seekToNextMediaItem() }
        waitFor("the smoothing path") { player().currentMediaItemIndex == 4 && router.state.value.active }
        waitForPictures(3)
    }

    @Test
    fun followsASizeChangeInsideAVideo() {
        // The emulator's own decoder does not tell anyone about the change.
        PlayerActivity.decoders = MediaCodecSelector.PREFER_SOFTWARE
        open("changes-size.ts")
        waitFor("the first size") { player().videoSize.run { width == 480 && height == 270 } }
        waitFor("the second size") { player().videoSize.run { width == 360 && height == 360 } }
        assertTrue(on { router.state.value.active })
        val view = on { playerView.videoSurfaceView!!.run { width.toFloat() / height } }
        assertEquals(1f, view, 0.02f)
        waitFor("the end") { player().playbackState == Player.STATE_ENDED }
        assertCorners(picture(), Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
    }

    @Test
    fun hdrTakesTheNormalPath() {
        open("hdr.mkv")
        waitFor("the tracks") { player().currentTracks.containsType(C.TRACK_TYPE_VIDEO) }
        val readable = on { player().currentTracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true) }
        val text = context.getString(if (readable) R.string.player_hdr else R.string.player_no_decoder)
        waitFor("the reason") { status() == text }
        assertFalse(on { router.state.value.active })
        waitFor("the end") { player().playbackState == Player.STATE_ENDED }
    }

    @Test
    fun hdrThatTheFileHidesIsFound() {
        open("hidden-hdr.mkv")
        waitFor("the reason") { status() == context.getString(R.string.player_hdr) }
        waitFor("normal playback") { !router.state.value.active && player().isPlaying }
        waitFor("the end") { player().playbackState == Player.STATE_ENDED }
    }

    @Test
    fun countsTheFrameRateTheFileLeavesOut() {
        open("60fps.mkv")
        waitFor("the frame rate") { router.state.value.measuredRate != null }
        assertEquals(60f, on { router.state.value.measuredRate!! }, 1.5f)
        waitFor("the status") { status() == context.getString(R.string.player_already_smooth) }
    }

    // Trouble

    @Test
    fun aLostGraphicsContextFallsBackToNormalPlayback() = checkFallback(loseContext = true)

    @Test
    fun aFailureWhileDrawingFallsBackToNormalPlayback() = checkFallback(loseContext = false)

    private fun checkFallback(loseContext: Boolean) {
        open("30fps.mp4")
        waitForPictures(3)
        on { player().seekTo(4000) }
        waitForPictures(3)
        on { renderers.sink!!.stage.breakForTest(loseContext) }
        waitFor("the fallback") { router.failed && player().playbackState == Player.STATE_READY }
        assertTrue(on { player().currentPosition } >= 4000)
        assertEquals(context.getString(R.string.player_engine_failed), on { status() })
        val position = on { player().currentPosition }
        waitFor("playback to go on") { player().currentPosition > position + 300 }
        pauseAt(1500)
        assertCorners(picture(), Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, EMULATOR_COLOURS)
    }

    @Test
    fun badFilesGiveAMessage() {
        // The last one only looks like a stream. Media3 must not try to treat it as one.
        for ((name, message) in listOf(
            "broken.mp4" to R.string.player_error_damaged, "missing.mp4" to R.string.player_error_read, "stream.m3u8" to R.string.player_error_format,
        )) {
            val file = File(context.cacheDir, name)
            when (name) {
                "missing.mp4" -> file.delete()
                "broken.mp4" -> file(name)
                else -> file.writeText("#EXTM3U")
            }
            scenario = ActivityScenario.launch(PlayerActivity.intent(context, Uri.fromFile(file)))
            waitFor("the message for $name", mayFail = true) {
                findViewById<TextView>(androidx.media3.ui.R.id.exo_error_message).run { isShown && text.toString() == getString(message) }
            }
            scenario.close()
        }
    }

    /** As a file manager would. The video comes from [VideoProvider], in the test's own app. */
    @Test
    fun opensAVideoFromAnotherApp() {
        for (type in listOf("video/mp4", "application/x-matroska")) {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("content://${instrumentation.context.packageName}.videos/small.mp4"), type)
                .setPackage(context.packageName)
            val found = context.packageManager.resolveActivity(intent, 0)?.activityInfo?.name
            assertEquals(PlayerActivity::class.java.name, found)
            scenario = ActivityScenario.launch(intent.setClassName(context, found!!))
            waitForPictures(3)
            waitFor("the title") { findViewById<TextView>(R.id.title).text == "A small video" }
            scenario.close()
        }
    }

    // Helpers

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun file(name: String): Uri {
        val copy = File(context.cacheDir, name)
        instrumentation.context.assets.open(name).use { from -> copy.outputStream().use(from::copyTo) }
        return Uri.fromFile(copy)
    }

    private fun open(video: String, mayFail: Boolean = false) {
        scenario = ActivityScenario.launch(PlayerActivity.intent(context, file(video)))
        if (!mayFail) waitFor("the player to start") { player().playbackState != Player.STATE_IDLE }
    }

    /** Runs on the main thread, inside the activity. */
    private fun <T> on(action: PlayerActivity.() -> T): T {
        var result: Result<T>? = null
        scenario.onActivity { result = runCatching { it.action() } }
        return result!!.getOrThrow()
    }

    private fun PlayerActivity.player(): ExoPlayer = player!!
    private fun PlayerActivity.shown() = renderers.sink!!.ledger.shown
    private fun PlayerActivity.status() = findViewById<TextView>(R.id.status).text.toString()

    private fun PlayerActivity.video(enabled: Boolean) {
        player().trackSelectionParameters = player().trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled).build()
    }

    private fun useNormalPath() = on {
        router.failed = true
        player().stop()
        player().prepare()
    }

    private fun waitFor(what: String, mayFail: Boolean = false, condition: PlayerActivity.() -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        while (!on(condition)) {
            if (System.nanoTime() > end) {
                val state = on { "state ${player?.playbackState}, position ${player?.currentPosition}, shown ${renderers.sink?.ledger?.shown}, error ${player?.playerError}" }
                throw AssertionError("Waited too long for $what: $state")
            }
            if (!mayFail) on { player?.playerError.takeIf { router.failed } }?.let { throw AssertionError("Playback failed", it) }
            Thread.sleep(50)
        }
    }

    private fun waitForPictures(count: Int) {
        val before = on { shown() }
        waitFor("$count pictures") { shown() >= before + count }
    }

    private fun pauseAt(positionMs: Long) {
        on {
            player().pause()
            player().seekTo(positionMs)
        }
        waitFor("the picture at $positionMs") {
            player().playbackState == Player.STATE_READY && (!router.state.value.active || renderers.sink!!.ledger.hasShown)
        }
        // Until the screen has it.
        Thread.sleep(1000)
    }

    private fun picture(): Bitmap {
        val view = on { playerView.videoSurfaceView as SurfaceView }
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var result = -1
        PixelCopy.request(view, bitmap, { result = it; done.countDown() }, Handler(Looper.getMainLooper()))
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(PixelCopy.SUCCESS, result)
        return bitmap
    }

    private fun Bitmap.at(x: Float, y: Float) = getPixel((x * width).toInt().coerceIn(0, width - 1), (y * height).toInt().coerceIn(0, height - 1))
    private fun Int.toHex() = Integer.toHexString(this)

    private fun distance(a: Int, b: Int) = maxOf(
        abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)),
    )

    /** Not strict, because the emulator converts HD colours with the formula for SD video. */
    private fun assertCorners(picture: Bitmap, topLeft: Int, topRight: Int, bottomLeft: Int, bottomRight: Int, tolerance: Int = 30) {
        val found = listOf(picture.at(0.1f, 0.1f), picture.at(0.9f, 0.1f), picture.at(0.1f, 0.9f), picture.at(0.9f, 0.9f))
        val wanted = listOf(topLeft, topRight, bottomLeft, bottomRight)
        assertTrue("Corners are ${found.map { it.toHex() }}", found.zip(wanted).all { (a, b) -> distance(a, b) <= tolerance })
    }

    private companion object {
        const val TIMEOUT_S = 60L
        const val EMULATOR_COLOURS = 45
    }
}
