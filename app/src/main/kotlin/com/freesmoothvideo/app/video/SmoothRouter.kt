@file:OptIn(UnstableApi::class)

package com.freesmoothvideo.app.video

import android.app.ActivityManager
import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.freesmoothvideo.core.NotSmoothed
import com.freesmoothvideo.core.Routing
import com.freesmoothvideo.core.VideoFacts
import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Knows which videos may take the smoothing path in one player, and whether it is in use.
 * Safe to use from any thread.
 */
class SmoothRouter(context: Context) {
    data class State(
        /** Whether the video goes through the smoothing path right now. */
        val active: Boolean = false,
        /** Frames per second counted from the video itself, once known. */
        val measuredRate: Float? = null,
        /** Whether pictures are being computed between those of the video. */
        val smoothing: Boolean = false,
    )

    private val current = MutableStateFlow(State())
    val state: StateFlow<State> = current

    private val oldGpu = context.getSystemService(ActivityManager::class.java).deviceConfigurationInfo.reqGlEsVersion < 0x30001
    private val hiddenHdr: MutableSet<Format> = Collections.synchronizedSet(HashSet())

    /** Set after an error in the smoothing path. Everything then plays the normal way. */
    @Volatile var failed = false

    fun check(format: Format): NotSmoothed? = when {
        failed -> NotSmoothed.ENGINE_FAILED
        oldGpu -> NotSmoothed.OLD_GPU
        format in hiddenHdr -> NotSmoothed.HDR
        else -> Routing.check(facts(format))
    }

    /** The decoder found HDR that the file did not mention. */
    internal fun rejectHdr(formats: Collection<Format>) {
        hiddenHdr += formats
    }

    internal fun active(active: Boolean) = current.update { State(active) }
    internal fun smoothing(smoothing: Boolean) = current.update { it.copy(smoothing = smoothing) }
    internal fun measured(rate: Float?) = current.update { it.copy(measuredRate = rate) }

    private fun facts(format: Format) = VideoFacts(
        width = format.width.known(),
        height = format.height.known(),
        frameRate = format.frameRate.takeIf { it > 0 },
        hdr = ColorInfo.isTransferHdr(format.colorInfo) || format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION,
        bitDepth = format.colorInfo?.lumaBitdepth?.known(),
        codecs = format.codecs,
        protected = format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE,
    )

    private fun Int.known() = takeIf { it != Format.NO_VALUE }
}
