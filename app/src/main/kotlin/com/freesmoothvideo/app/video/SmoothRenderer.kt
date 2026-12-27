@file:OptIn(UnstableApi::class)

package com.freesmoothvideo.app.video

import android.content.Context
import android.media.MediaFormat
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.freesmoothvideo.core.PictureSize

/** Puts the smoothing renderer in front of the normal one, which takes whatever it refuses. */
class SmoothRenderersFactory(private val context: Context, private val router: SmoothRouter) : DefaultRenderersFactory(context) {
    /** The sink of the player that was built last. For the timing report and tests. */
    internal var sink: SmoothSink? = null
        private set

    override fun buildVideoRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        eventHandler: Handler, eventListener: VideoRendererEventListener, allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
    ) {
        val sink = SmoothSink(context, router, allowedVideoJoiningTimeMs).also { this.sink = it }
        val builder = MediaCodecVideoRenderer.Builder(context)
            .setMediaCodecSelector(mediaCodecSelector)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
            .setVideoSink(sink)
        out += SmoothRenderer(builder, sink, router, VideoRendererEventListener.EventDispatcher(eventHandler, eventListener))
        super.buildVideoRenderers(
            context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, allowedVideoJoiningTimeMs, out,
        )
    }
}

/** Decodes like the normal renderer, but shows the video through [SmoothSink]. */
class SmoothRenderer internal constructor(
    builder: Builder,
    private val sink: SmoothSink,
    private val router: SmoothRouter,
    private val events: VideoRendererEventListener.EventDispatcher,
) : MediaCodecVideoRenderer(builder) {
    private var reportedSize: PictureSize? = null

    init {
        // The screen must know the shape before it reveals the picture.
        sink.beforeFirstPicture = ::reportSize
    }

    override fun getName() = NAME

    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int =
        if (MimeTypes.isVideo(format.sampleMimeType) && router.check(format) != null) {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        } else {
            super.supportsFormat(mediaCodecSelector, format)
        }

    override fun onEnabled(joining: Boolean, mayRenderStartOfStream: Boolean) {
        sink.enable()
        super.onEnabled(joining, mayRenderStartOfStream)
        router.active(true)
    }

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        val transfer = mediaFormat?.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0)
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG) {
            router.rejectHdr(streamFormats.toList() + format)
            // Makes the player choose again, and then it finds the normal renderer.
            onRendererCapabilitiesChanged()
        }
        super.onOutputFormatChanged(format, mediaFormat)
        // Media3 only tells the sink at the start of a video, but the size can change later too.
        mediaFormat?.let(::decodedSize)?.let { (width, height) ->
            val sideways = format.rotationDegrees == 90 || format.rotationDegrees == 270
            val aspect = format.pixelWidthHeightRatio
            sink.resize(if (sideways) PictureSize(height, width, 1 / aspect) else PictureSize(width, height, aspect))
        }
    }

    /** Without the padding some decoders add, or null while the decoder does not know yet. */
    private fun decodedSize(format: MediaFormat): Pair<Int, Int>? {
        val crop = listOf("crop-left", "crop-top", "crop-right", "crop-bottom")
        val (width, height) = if (crop.all(format::containsKey)) {
            val (left, top, right, bottom) = crop.map(format::getInteger)
            right - left + 1 to bottom - top + 1
        } else {
            format.getInteger(MediaFormat.KEY_WIDTH, 0) to format.getInteger(MediaFormat.KEY_HEIGHT, 0)
        }
        return if (width > 0 && height > 0) width to height else null
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        super.render(positionUs, elapsedRealtimeUs)
        reportSize()
    }

    /** Media3 leaves this to the sink's owner. Without it the picture gets the wrong shape. */
    private fun reportSize() {
        val size = sink.shownSize ?: return
        if (size != reportedSize) {
            reportedSize = size
            events.videoSizeChanged(VideoSize(size.width, size.height, size.pixelAspect))
        }
    }

    // Media3 does not tell a sink from outside that its renderer was switched off.
    override fun onDisabled() {
        try {
            super.onDisabled()
        } finally {
            reportedSize = null
            router.active(false)
            sink.disable()
        }
    }

    override fun onReset() {
        try {
            super.onReset()
        } finally {
            sink.idle()
        }
    }

    override fun onRelease() {
        try {
            super.onRelease()
        } finally {
            sink.release()
        }
    }

    companion object {
        const val NAME = "SmoothRenderer"
    }
}
