package com.freesmoothvideo.core

/** Why a video is not sent through the smoothing path. */
enum class NotSmoothed { ALREADY_SMOOTH, HDR, TEN_BIT, PROTECTED, TOO_LARGE, OLD_GPU, ENGINE_FAILED }

/** What the file says about its video. Files often leave some of it out. */
data class VideoFacts(
    val width: Int?,
    val height: Int?,
    val frameRate: Float?,
    val hdr: Boolean,
    val bitDepth: Int?,
    val codecs: String?,
    val protected: Boolean,
)

/** Decides which videos the smoothing path can take. The normal path plays all others. */
object Routing {
    /** A total, not a shape, so upright videos qualify too. 1088 is 1080 rounded up by the codec. */
    const val MAX_PIXELS = 1920 * 1088

    /** Above this rate a video already looks smooth. A little over 48, because counted rates are never exact. */
    const val MAX_FRAME_RATE = 48.5f

    /** With fewer new pictures than this for each frame, computing them brings nothing. */
    private const val LEAST_GAIN = 1.22

    fun check(video: VideoFacts): NotSmoothed? = when {
        video.protected -> NotSmoothed.PROTECTED
        video.hdr -> NotSmoothed.HDR
        (video.bitDepth ?: bitDepth(video.codecs) ?: 8) > 8 -> NotSmoothed.TEN_BIT
        video.width != null && video.height != null && video.width.toLong() * video.height > MAX_PIXELS -> NotSmoothed.TOO_LARGE
        video.frameRate != null && video.frameRate > MAX_FRAME_RATE -> NotSmoothed.ALREADY_SMOOTH
        else -> null
    }

    /**
     * Whether to compute pictures between the frames.
     *
     * @param frameRate of the video at normal speed, or null while it is not known
     * @param outputRate how many pictures per second the screen can show
     */
    fun smooths(frameRate: Double?, speed: Double, outputRate: Double): Boolean =
        frameRate != null && frameRate <= MAX_FRAME_RATE && outputRate > LEAST_GAIN * frameRate * speed

    /** Reads the bit depth from a codec string such as "hvc1.2.4.L120" or "av01.0.08M.10". */
    fun bitDepth(codecs: String?): Int? {
        val parts = codecs?.trim()?.split('.') ?: return null
        return when (parts[0]) {
            // The profile, after an optional letter for the profile space. 1 and 3 are 8-bit.
            "hvc1", "hev1" -> when (parts.getOrNull(1)?.trimStart('A', 'B', 'C')?.toIntOrNull()) {
                1, 3 -> 8
                2 -> 10
                else -> null
            }
            "avc1", "avc3" -> when (parts.getOrNull(1)?.take(2)?.toIntOrNull(16)) {
                66, 77, 88, 100 -> 8
                110, 122, 244 -> 10
                else -> null
            }
            "vp09", "av01" -> parts.getOrNull(3)?.toIntOrNull()
            else -> null
        }
    }
}
