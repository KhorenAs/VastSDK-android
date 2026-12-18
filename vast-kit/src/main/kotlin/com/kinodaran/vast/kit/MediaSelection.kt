package com.kinodaran.vast.kit

import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastDataSaverMode
import com.kinodaran.vast.core.VastMacroExpander
import com.kinodaran.vast.core.VastMediaFileSelector
import com.kinodaran.vast.core.VastTrackingEngine

/** Plan each creative once. All alternatives share its immutable selection inputs and load deadline. */
internal class MediaSelection(
    private val configuration: VastConfiguration,
    private val environment: VastAdSession.Environment,
) {
    private val selector = VastMediaFileSelector()
    private val bandwidth = MediaBandwidth()
    private var resolutionStarted = 0.0
    private var playerSurface: VastMacroExpander.Size? = null

    fun notePlayerSurface(width: Int, height: Int) {
        playerSurface = if (width > 1 && height > 1) VastMacroExpander.Size(width, height) else null
    }

    fun noteBandwidth(bytes: Long, bitrateBps: Long) {
        if (configuration.mediaSelectionPolicy.automaticBandwidthDetection) {
            bandwidth.sample(bytes, bitrateBps, (environment.uptimeSeconds() * 1000).toLong())
        }
    }

    fun remainingLoadMs(slot: VastAdSlot): Long {
        val timeout = configuration.resolutionTimeoutSeconds
        if (timeout <= 0) return Long.MAX_VALUE
        // Preparation can fail while paused, before attemptMs gets a chance to shift the deadline on resume.
        val now = slot.pausedSince ?: environment.uptimeSeconds()
        if (slot.loadStarted == null) slot.loadStarted = now
        return ((timeout - (now - checkNotNull(slot.loadStarted))) * 1000).toLong().coerceAtLeast(0)
    }

    /** Keep time for the remaining URLs. A user pause or playback hold suspends this budget. */
    fun attemptMs(slot: VastAdSlot, playing: Boolean): Long? {
        val now = environment.uptimeSeconds()
        if (!playing) {
            if (slot.pausedSince == null) slot.pausedSince = now
            return null
        }
        slot.pausedSince?.let { start ->
            slot.loadStarted = slot.loadStarted?.plus(now - start)
            slot.attemptDeadline = slot.attemptDeadline?.plus(now - start)
            slot.pausedSince = null
        }
        val remaining = remainingLoadMs(slot)
        if (remaining == Long.MAX_VALUE) return null
        val wait = remaining / (slot.alternatives.size + 1)
        val deadline = slot.attemptDeadline ?: (now + wait / 1000.0).also { slot.attemptDeadline = it }
        return ((deadline - now) * 1000).toLong().coerceIn(1, remaining.coerceAtLeast(1))
    }

    fun begin() {
        resolutionStarted = environment.uptimeSeconds()
    }

    fun plan(index: Int, ad: VastAd, surfaceSize: VastMacroExpander.Size?): VastAdSlot {
        val policy = configuration.mediaSelectionPolicy
        val size = surfaceSize ?: playerSurface ?: environment.screenSize() ?: VastMacroExpander.Size(1280, 720)
        val caps = VastMediaFileSelector.Capabilities(width = size.width, height = size.height)
        val device = environment.mediaDevice
        val saving = policy.dataSaver == VastDataSaverMode.AUTO && device?.savingData() == true
        val measured = bandwidth.kbps((environment.uptimeSeconds() * 1000).toLong())
        val files = selector.rank(ad.linear.mediaFiles, caps, policy, measured, saving) { device?.decodable(it) != false }
        return VastAdSlot(index, ad, files.first(), VastTrackingEngine(ad)).apply {
            if (policy.enableFallback) alternatives.addAll(files.drop(1).take(policy.maximumFallbackAttempts))
            limits = policy.limits(caps.height > caps.width, saving)
            // Later pod members must not spend their preparation budget watching the previous ad.
            if (index == 0) loadStarted = resolutionStarted
        }
    }
}
