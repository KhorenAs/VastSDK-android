package com.kinodaran.vast.core

import kotlin.math.max

/**
 * Picks the `<MediaFile>` best suited to the current device.
 *
 * Selection is a ranking rather than a filter wherever the spec allows it: an ad
 * with only one media file should still play even if its resolution or bitrate
 * is a poor fit, because a no-fill costs the advertiser a delivery while a
 * slightly-too-large file costs a little bandwidth.
 */
public class VastMediaFileSelector {

    public data class Capabilities(
        /** The ad surface's size in pixels — not the screen's: an inline player wants an inline rendition. */
        val width: Int,
        val height: Int,
        /**
         * Container types the player can decode. Files outside this set are
         * rejected outright — playing them would produce error 403 anyway.
         */
        val supportedMimeTypes: Set<String> = MEDIA3_DEFAULTS,
        /** Soft ceiling in kbps. Higher-bitrate files rank lower but stay eligible. */
        val preferredBitrate: Int? = null,
        /** `false` where the player has no streaming pipeline. */
        val supportsStreaming: Boolean = true,
    ) {
        public companion object {
            /**
             * What Media3 plays with the progressive, HLS and DASH source modules.
             *
             * QuickTime is left out although the Apple SDK lists it: Media3's MP4
             * extractor reads some `.mov` files and not others, and a creative that
             * is chosen and then fails costs a 405 where refusing it would have let
             * an `.mp4` alternative play.
             */
            public val MEDIA3_DEFAULTS: Set<String> = setOf(
                "video/mp4", "video/x-m4v", "video/3gpp", "video/webm",
                "application/x-mpegurl", "application/vnd.apple.mpegurl", "application/dash+xml",
            )
        }
    }

    /** @throws VastException with [VastError.NO_SUPPORTED_MEDIA_FILE] (403) when nothing is playable. */
    public fun select(files: List<VastAd.MediaFile>, capabilities: Capabilities): VastAd.MediaFile =
        rank(files, capabilities).first()

    /**
     * Ordered distinct alternatives for one creative. Give each transport one chance before
     * repeating it, so a list of near-identical manifests cannot hide the progressive fallback.
     * [measuredKbps] must come from actual transfers. No bandwidth probe is required.
     */
    public fun rank(
        files: List<VastAd.MediaFile>,
        capabilities: Capabilities,
        policy: VastMediaSelectionPolicy = VastMediaSelectionPolicy(),
        measuredKbps: Int? = null,
        systemDataSaver: Boolean = false,
        decodable: (VastAd.MediaFile) -> Boolean = { true },
    ): List<VastAd.MediaFile> {
        val limits = policy.limits(capabilities.height > capabilities.width, systemDataSaver)
        val available = measuredKbps?.takeIf { it > 0 && policy.automaticBandwidthDetection }
            ?.let { max(1, (it * BANDWIDTH_HEADROOM).toInt()) }
        val ceiling = listOfNotNull(capabilities.preferredBitrate, limits.bitrate, available).minOrNull()
        val target = capabilities.copy(
            width = minOf(capabilities.width, limits.resolution?.width ?: Int.MAX_VALUE),
            height = minOf(capabilities.height, limits.resolution?.height ?: Int.MAX_VALUE),
            preferredBitrate = ceiling,
        )
        val ordered = files.map(::normalize).filter { playable(it, capabilities, policy) && decodable(it) }
            .sortedWith(compareBy({ priority(it, policy) }, { cost(it, target) }))
            .distinctBy { it.url }
        if (ordered.isEmpty()) throw VastException(VastError.NO_SUPPORTED_MEDIA_FILE)
        val firstChoices = ordered.distinctBy { priority(it, policy) }
        return (firstChoices + ordered).distinctBy { it.url }
    }

    /** Some ad servers put the codec list in the type parameter rather than in the codec attribute. */
    private fun normalize(file: VastAd.MediaFile): VastAd.MediaFile {
        val type = file.mimeType.substringBefore(';').trim().lowercase()
        if (type == file.mimeType) return file
        val codec = file.codec?.takeIf { it.isNotBlank() } ?: file.mimeType.split(';').drop(1)
            .firstOrNull { it.substringBefore('=').trim().equals("codecs", ignoreCase = true) }
            ?.substringAfter('=', "")?.trim()?.trim('"', '\'')?.takeIf { it.isNotEmpty() }
        return file.copy(mimeType = type, codec = codec)
    }

    private fun priority(file: VastAd.MediaFile, policy: VastMediaSelectionPolicy): Int {
        val adaptive = policy.preferAdaptiveStreaming
        return when (file.mimeType.lowercase()) {
            "application/dash+xml" -> if (adaptive) 0 else 1
            "application/x-mpegurl", "application/vnd.apple.mpegurl" -> if (adaptive) 1 else 2
            "video/mp4", "video/x-m4v" -> if (adaptive) 2 else 0
            else -> OTHER_VIDEO
        }
    }

    private fun playable(file: VastAd.MediaFile, capabilities: Capabilities, policy: VastMediaSelectionPolicy): Boolean {
        val mime = file.mimeType.lowercase()
        if (file.url.isBlank() || mime !in capabilities.supportedMimeTypes) return false
        val manifest = mime in MANIFEST_TYPES
        if (!capabilities.supportsStreaming && (manifest || file.delivery == VastAd.Delivery.STREAMING)) return false
        return manifest || withinLimits(file, policy)
    }

    private fun withinLimits(file: VastAd.MediaFile, policy: VastMediaSelectionPolicy): Boolean {
        val limit = policy.maximumResolution
        if (limit != null && ((file.width ?: 0) > limit.width || (file.height ?: 0) > limit.height)) return false
        val maxRate = policy.maximumBitrate ?: return true
        return listOfNotNull(file.bitrate, file.minBitrate, file.maxBitrate).none { it > maxRate }
    }

    private fun cost(file: VastAd.MediaFile, capabilities: Capabilities): Double {
        val width = file.width?.takeIf { it > 0 }
        val height = file.height?.takeIf { it > 0 }
        var score = if (width != null && height != null) {
            val w = width.toDouble() / max(capabilities.width, 1)
            val h = height.toDouble() / max(capabilities.height, 1)
            val fit = max(w, h)
            val quality = if (fit >= 1) fit - 1 else (1 - fit) * 2
            // Two videos with the same long edge can leave very different areas unfilled.
            quality + (1 - minOf(w, h) / fit)
        } else {
            UNDECLARED_SIZE_COST
        }
        if (!file.url.startsWith("https:", ignoreCase = true)) score += CLEARTEXT_COST
        val ceiling = capabilities.preferredBitrate
        val bitrate = effectiveBitrate(file)
        if (ceiling != null && bitrate != null) score += max(0.0, bitrate.toDouble() / max(ceiling, 1) - 1) * 2
        return score
    }

    private fun effectiveBitrate(file: VastAd.MediaFile): Int? {
        file.bitrate?.takeIf { it > 0 }?.let { return it }
        val minimum = file.minBitrate?.takeIf { it > 0 }
        val maximum = file.maxBitrate?.takeIf { it > 0 }
        if (minimum == null || maximum == null) return minimum ?: maximum
        return ((minimum.toLong() + maximum) / 2).toInt()
    }
}

private val MANIFEST_TYPES = setOf("application/dash+xml", "application/x-mpegurl", "application/vnd.apple.mpegurl")
private const val OTHER_VIDEO = 3
private const val BANDWIDTH_HEADROOM = 0.8
private const val UNDECLARED_SIZE_COST = 0.5
private const val CLEARTEXT_COST = 0.25
