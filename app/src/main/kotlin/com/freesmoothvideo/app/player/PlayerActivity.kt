@file:OptIn(UnstableApi::class)

package com.freesmoothvideo.app.player

import android.animation.ValueAnimator
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.SurfaceView
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import com.freesmoothvideo.app.BuildConfig
import com.freesmoothvideo.app.PhoneHealth
import com.freesmoothvideo.app.R
import com.freesmoothvideo.app.describePhone
import com.freesmoothvideo.app.fillDarkScreen
import com.freesmoothvideo.app.shareReport
import com.freesmoothvideo.app.video.SmoothRenderer
import com.freesmoothvideo.app.video.SmoothRenderersFactory
import com.freesmoothvideo.app.video.SmoothRouter
import com.freesmoothvideo.core.NotSmoothed
import com.freesmoothvideo.core.Routing
import com.freesmoothvideo.core.SmoothingRule
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Plays one video, from the home screen or from another app's "Open with". */
class PlayerActivity : ComponentActivity(), Player.Listener {
    internal var player: ExoPlayer? = null
        private set
    internal lateinit var renderers: SmoothRenderersFactory
        private set
    internal lateinit var router: SmoothRouter
        private set
    internal lateinit var playerView: PlayerView
        private set
    private lateinit var header: View
    private lateinit var status: TextView
    private lateinit var switch: TextView
    private var updates: Job? = null
    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var heatAtStart = "unknown"

    // What survives a trip to another app
    private var positionMs = C.TIME_UNSET
    private var playWhenReady = true
    private var tracks: TrackSelectionParameters? = null
    private var speed = PlaybackParameters.DEFAULT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fillDarkScreen()
        setContentView(R.layout.player)
        playerView = findViewById(R.id.player)
        header = findViewById(R.id.header)
        status = findViewById(R.id.status)
        switch = findViewById(R.id.smoothing)
        switch.setOnClickListener {
            settings.edit { putBoolean(SMOOTHING, !smoothing) }
            renderers.sink?.smoothing = smoothing
            showStatus()
        }
        savedInstanceState?.let {
            positionMs = it.getLong(POSITION, C.TIME_UNSET)
            playWhenReady = false
        }
        val video = intent.data
        if (video == null || video.scheme !in setOf(ContentResolver.SCHEME_CONTENT, ContentResolver.SCHEME_FILE)) {
            finish()
            return
        }
        lifecycleScope.launch { findViewById<TextView>(R.id.title).text = withContext(Dispatchers.IO) { nameOf(video) } }
        findViewById<View>(R.id.timing).setOnClickListener {
            timingReport()?.let { shareReport(getString(R.string.player_timing_subject), it) }
        }
        showControlsWithBars()
        playerView.setErrorMessageProvider { error -> android.util.Pair(0, getString(describe(error))) }
    }

    override fun onStart() {
        super.onStart()
        // With animations off in the phone's settings, Media3's animated controls get stuck.
        playerView.setControllerAnimationEnabled(ValueAnimator.areAnimatorsEnabled())
        if (!isFinishing) open(intent.data ?: return)
    }

    override fun onStop() {
        super.onStop()
        close()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(POSITION, player?.currentPosition ?: positionMs)
    }

    /** What the user chose. It holds for every video. */
    private val smoothing get() = settings.getBoolean(SMOOTHING, true)

    private fun open(video: Uri) {
        router = SmoothRouter(this)
        renderers = SmoothRenderersFactory(applicationContext, router)
        renderers.setEnableDecoderFallback(true).setMediaCodecSelector(decoders)
        val selector = DefaultTrackSelector(this)
        selector.parameters = selector.buildUponParameters()
            // Without this the player ignores it when the smoothing path gives a video back.
            .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
            .build()
        val player = ExoPlayer.Builder(this, renderers)
            .setTrackSelector(selector)
            .setAudioAttributes(AudioAttributes.DEFAULT.buildUpon().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NONE)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        this.player = player
        renderers.sink!!.smoothing = smoothing
        tracks?.let { player.trackSelectionParameters = it }
        player.addListener(this)
        playerView.player = player
        player.playbackParameters = speed
        // Always read as a plain file. Media3 would take some file names for streams and crash.
        val source = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(this)).createMediaSource(MediaItem.fromUri(video))
        player.setMediaSource(source, positionMs)
        player.playWhenReady = playWhenReady
        player.prepare()
        updates = lifecycleScope.launch {
            launch { noteHeat(player) }
            router.state.collect {
                showStatus()
                fitSurface()
            }
        }
    }

    /** For the timing report: once at the start, then after every minute of playback. */
    private suspend fun noteHeat(player: Player) {
        val health = PhoneHealth(applicationContext)
        suspend fun heat() = withContext(Dispatchers.Default) { health.heat() }
        heatAtStart = heat()
        while (true) {
            repeat(60) {
                do delay(1000) while (!player.isPlaying)
            }
            renderers.sink?.log?.minute(heat())
        }
    }

    private fun close() {
        val player = player ?: return
        updates?.cancel()
        positionMs = player.currentPosition
        // Coming back shows the same picture, but does not start making noise by itself.
        playWhenReady = false
        tracks = player.trackSelectionParameters
        speed = player.playbackParameters
        playerView.player = null
        playerView.keepScreenOn = false
        player.release()
        this.player = null
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        fitSurface()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        playerView.keepScreenOn = isPlaying
    }

    override fun onTracksChanged(tracks: Tracks) = showStatus()

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = showStatus()

    override fun onVideoSizeChanged(videoSize: VideoSize) = fitSurface()

    override fun onPlayerError(error: PlaybackException) {
        // Whatever went wrong in our own path, the normal one deserves a try before giving up.
        if (!router.failed && error is ExoPlaybackException && error.rendererName == SmoothRenderer.NAME) {
            router.failed = true
            player?.prepare()
        }
    }

    /**
     * On the smoothing path the picture is drawn in the video's own size, so that a large screen
     * does not cost more. The screen hardware scales it.
     */
    private fun fitSurface() {
        val holder = (playerView.videoSurfaceView as? SurfaceView)?.holder ?: return
        val video = player?.videoSize ?: return
        if (!router.state.value.active) {
            holder.setSizeFromLayout()
        } else if (video != VideoSize.UNKNOWN) {
            val screen = resources.displayMetrics.run { maxOf(widthPixels, heightPixels) }
            val scale = minOf(1f, screen.toFloat() / maxOf(video.width, video.height))
            holder.setFixedSize((video.width * scale).toInt().coerceAtLeast(1), (video.height * scale).toInt().coerceAtLeast(1))
        }
    }

    /** What the phone made of the video so far. In plain English, because it is meant for the developer. */
    internal fun timingReport(): String? {
        val player = player ?: return null
        val sink = renderers.sink ?: return null
        val format = videoFormat(player.currentTracks) ?: return null
        fun Float?.rate() = if (this != null && this > 0) "%.2f".format(Locale.US, this) else "unknown"
        val rate = "fps ${format.frameRate.rate()} in the file, ${router.state.value.measuredRate.rate()} measured"
        return listOf(
            getString(R.string.player_timing_subject) + " " + BuildConfig.VERSION_NAME,
            *describePhone().toTypedArray(),
            "Video ${format.width}x${format.height}, $rate, speed ${player.playbackParameters.speed}",
            "Sound ${player.audioFormat?.run { "$sampleMimeType $sampleRate Hz" } ?: "none"}",
            "Smoothing ${if (smoothing) "on" else "off"}, heat at the start: $heatAtStart",
            sink.ledger.run { "Pictures: $shown shown, $dropped left out, $lost lost" },
            *sink.log.lines().toTypedArray(),
        ).joinToString("\n")
    }

    private fun videoFormat(tracks: Tracks) = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        .firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }

    private fun showStatus() {
        findViewById<View>(R.id.timing).isVisible = router.state.value.active
        switch.setText(if (smoothing) R.string.player_switch_on else R.string.player_switch_off)
        val tracks = player?.currentTracks ?: return
        val format = videoFormat(tracks)
        switch.isVisible = router.state.value.active && format != null && whyNot(format) == null
        status.text = when {
            format != null -> describe(format)
            tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO, true) -> getString(R.string.player_no_decoder)
            else -> ""
        }
    }

    private fun rate(format: Format) = router.state.value.measuredRate ?: format.frameRate.takeIf { it > 0 }

    private fun whyNot(format: Format): NotSmoothed? =
        router.check(format) ?: NotSmoothed.ALREADY_SMOOTH.takeIf { rate(format).let { it != null && it > Routing.MAX_FRAME_RATE } }

    private fun describe(format: Format): String {
        val rate = rate(format)
        return when (whyNot(format)) {
            null -> when {
                rate == null -> getString(R.string.player_smooth)
                !smoothing -> getString(R.string.player_smoothing_off, RATE.format(rate))
                !SmoothingRule.helps(rate.toDouble(), player?.playbackParameters?.speed?.toDouble() ?: 1.0, 60.0) -> getString(R.string.player_fast_enough)
                router.state.value.smoothing -> getString(R.string.player_smoothed, RATE.format(rate))
                else -> getString(R.string.player_smooth_rate, RATE.format(rate))
            }
            NotSmoothed.ALREADY_SMOOTH -> getString(R.string.player_already_smooth)
            NotSmoothed.HDR -> getString(R.string.player_hdr)
            NotSmoothed.TEN_BIT -> getString(R.string.player_ten_bit)
            NotSmoothed.PROTECTED -> getString(R.string.player_protected)
            NotSmoothed.TOO_LARGE -> getString(R.string.player_too_large)
            NotSmoothed.OLD_GPU -> getString(R.string.player_old_gpu)
            NotSmoothed.ENGINE_FAILED -> getString(R.string.player_engine_failed)
        }
    }

    private fun describe(error: PlaybackException) = when (error.errorCode) {
        // The other app no longer shares it. Media3 has no code of its own for that.
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED if generateSequence<Throwable>(error) { it.cause }.any { it is SecurityException } ->
            R.string.player_error_read
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> R.string.player_error_busy
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> R.string.player_error_read
        in 2000..2999 -> R.string.player_error_damaged
        in 3000..4999 -> R.string.player_error_format
        else -> R.string.player_error
    }

    /** The title and the system bars come and go with the player's own controls. */
    private fun showControlsWithBars() {
        val bars = WindowCompat.getInsetsController(window, playerView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            header.isVisible = visibility == View.VISIBLE
            val type = WindowInsetsCompat.Type.systemBars()
            if (visibility == View.VISIBLE) bars.show(type) else bars.hide(type)
        })
        val controls = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_controller)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { _, insets ->
            val safe = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            header.updatePadding(safe.left, safe.top, safe.right, 0)
            controls.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
    }

    private fun nameOf(video: Uri): String {
        if (video.scheme == ContentResolver.SCHEME_CONTENT) {
            // The other app answers this, so anything can go wrong.
            val name = runCatching {
                contentResolver.query(video, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull()
            if (name != null) return name
        }
        return video.lastPathSegment.orEmpty()
    }

    companion object {
        /** Which decoders to try first. Tests can change it. */
        internal var decoders = MediaCodecSelector.DEFAULT

        private const val POSITION = "position"
        private const val SMOOTHING = "smoothing"
        private val RATE = NumberFormat.getInstance().apply { maximumFractionDigits = 0 }

        fun intent(context: Context, video: Uri): Intent = Intent(context, PlayerActivity::class.java)
            .setData(video)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
