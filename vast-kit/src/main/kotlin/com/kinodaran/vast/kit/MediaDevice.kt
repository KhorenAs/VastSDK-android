package com.kinodaran.vast.kit

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.ConnectivityManager
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastMediaLimits

/** Missing device information is unknown. Never treat it as proof no decoder is installed. */
internal interface MediaDevice {
    fun savingData(): Boolean
    fun decodable(file: VastAd.MediaFile): Boolean
}

@OptIn(UnstableApi::class)
internal class AndroidMediaDevice(private val application: Context) : MediaDevice {
    override fun savingData(): Boolean {
        val connectivity = application.getSystemService(ConnectivityManager::class.java) ?: return false
        return try {
            connectivity.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        } catch (_: SecurityException) {
            false
        }
    }

    override fun decodable(file: VastAd.MediaFile): Boolean {
        val codec = file.codec?.split(',')?.mapNotNull(::videoMime)?.firstOrNull() ?: return true
        val decoders = availableDecoders.takeIf { it.isNotEmpty() } ?: return true
        return decoders.any { it.supportedTypes.any { type -> type.equals(codec, ignoreCase = true) } }
    }

    private fun videoMime(codec: String): String? {
        val clean = codec.trim().lowercase()
        return when (clean) {
            "h264", "h.264", "avc" -> MimeTypes.VIDEO_H264
            "h265", "h.265", "hevc" -> MimeTypes.VIDEO_H265
            "av1" -> MimeTypes.VIDEO_AV1
            else -> MimeTypes.getMediaMimeType(clean)?.takeIf { MimeTypes.isVideo(it) }
        }
    }

    private companion object {
        val availableDecoders by lazy {
            runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filterNot(MediaCodecInfo::isEncoder) }
                .getOrDefault(emptyList())
        }
    }
}

/** A transfer observed by this player, never a synthetic estimate or an active speed test. */
internal class MediaBandwidth {
    private var sampledAt: Long = 0
    private var rate: Int? = null

    fun sample(bytes: Long, bitrateBps: Long, nowMs: Long) {
        if (bytes <= 0 || bitrateBps <= 0) return
        rate = (bitrateBps / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        sampledAt = nowMs
    }

    fun kbps(nowMs: Long): Int? = rate?.takeIf { nowMs - sampledAt in 0..MAX_AGE_MS }

    private companion object {
        const val MAX_AGE_MS = 30_000L
    }
}

/** Scope track constraints to adaptive ads. Preserve stricter settings and later host changes. */
@OptIn(UnstableApi::class)
internal class AdTrackLimits {
    private var original: TrackSelectionParameters? = null
    private var applied: TrackSelectionParameters? = null

    fun apply(player: Player, slot: VastAdSlot) {
        restore(player)
        if (!slot.mediaFile.mimeType.startsWith("application/", ignoreCase = true)) return
        val limits = slot.limits ?: return
        if (limits.bitrate == null && limits.resolution == null) return
        if (!player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) return
        val prior = player.trackSelectionParameters
        val updated = constrained(prior, limits)
        if (prior == updated) return
        original = prior
        applied = updated
        player.trackSelectionParameters = updated
    }

    fun restore(player: Player?) {
        val prior = original ?: return
        val limits = applied ?: return
        original = null
        applied = null
        if (player == null || !player.isCommandAvailable(Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS)) return

        // The host can change audio, captions or a single video limit while the ad plays.
        // Undo each cap only if it still has the value we set.
        val current = player.trackSelectionParameters
        val restored = current.buildUpon()
            .setMaxVideoBitrate(restoreLimit(current.maxVideoBitrate, limits.maxVideoBitrate, prior.maxVideoBitrate))
            .setMaxVideoSize(
                restoreLimit(current.maxVideoWidth, limits.maxVideoWidth, prior.maxVideoWidth),
                restoreLimit(current.maxVideoHeight, limits.maxVideoHeight, prior.maxVideoHeight),
            )
            .build()
        if (restored != current) player.trackSelectionParameters = restored
    }

    private fun restoreLimit(current: Int, applied: Int, original: Int): Int = if (current == applied) original else current

    private fun constrained(prior: TrackSelectionParameters, limits: VastMediaLimits): TrackSelectionParameters {
        val builder = prior.buildUpon()
        limits.bitrate?.let { kbps ->
            val bps = minOf(kbps.toLong() * 1000, prior.maxVideoBitrate.toLong()).toInt()
            builder.setMaxVideoBitrate(bps)
        }
        limits.resolution?.let { size ->
            builder.setMaxVideoSize(minOf(size.width, prior.maxVideoWidth), minOf(size.height, prior.maxVideoHeight))
        }
        return builder.build()
    }
}
