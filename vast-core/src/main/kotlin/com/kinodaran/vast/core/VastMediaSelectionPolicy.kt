package com.kinodaran.vast.core

/** Pixel limits for a progressive rendition or a track in an adaptive stream. */
public data class VastMediaResolution(val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0) { "Resolution must be positive" }
    }
}

public enum class VastDataSaverMode { AUTO, ON, OFF }

/**
 * Per-session media preferences. Bitrates are in kbps. The two optional maxima exclude
 * known progressive files above them. Adaptive manifests are limited at track selection.
 * [maximumFallbackAttempts] counts additional URLs after the first choice.
 */
public data class VastMediaSelectionPolicy(
    val preferAdaptiveStreaming: Boolean = true,
    val automaticBandwidthDetection: Boolean = true,
    val maximumBitrate: Int? = null,
    val maximumResolution: VastMediaResolution? = null,
    val enableFallback: Boolean = true,
    val maximumFallbackAttempts: Int = 2,
    val dataSaver: VastDataSaverMode = VastDataSaverMode.AUTO,
) {
    init {
        require(maximumBitrate == null || maximumBitrate > 0) { "Bitrate must be positive" }
        require(maximumFallbackAttempts >= 0) { "Fallback count cannot be negative" }
    }

    /** The explicit limits plus the optional platform Data Saver preference at this orientation. */
    public fun limits(portrait: Boolean, systemDataSaver: Boolean): VastMediaLimits {
        val saving = dataSaver == VastDataSaverMode.ON || (dataSaver == VastDataSaverMode.AUTO && systemDataSaver)
        val saver = if (portrait) VastMediaResolution(SAVER_SHORT, SAVER_LONG) else VastMediaResolution(SAVER_LONG, SAVER_SHORT)
        return VastMediaLimits(
            bitrate = if (saving) minOf(maximumBitrate ?: Int.MAX_VALUE, SAVER_BITRATE) else maximumBitrate,
            resolution = if (saving) VastMediaResolution(
                minOf(maximumResolution?.width ?: Int.MAX_VALUE, saver.width),
                minOf(maximumResolution?.height ?: Int.MAX_VALUE, saver.height),
            ) else maximumResolution,
        )
    }
}

/** Effective upper preferences applied to the ad player's video tracks. */
public data class VastMediaLimits(val bitrate: Int?, val resolution: VastMediaResolution?)

private const val SAVER_LONG = 854
private const val SAVER_SHORT = 480
private const val SAVER_BITRATE = 1500
