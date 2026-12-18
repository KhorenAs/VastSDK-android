package com.kinodaran.vast.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VastQualityTest {
    private val selector = VastMediaFileSelector()
    private val caps = VastMediaFileSelector.Capabilities(1280, 720)
    private val mp4 = VastAd.MediaFile(url = "https://cdn.test/a.mp4", mimeType = "video/mp4", width = 1280, height = 720)
    private val dash = mp4.copy(url = "https://cdn.test/manifest", mimeType = "application/dash+xml")
    private val hls = mp4.copy(url = "https://cdn.test/playlist", mimeType = "application/vnd.apple.mpegurl")

    @Test
    fun defaultsPreferAdaptiveAndKeepAProgressiveFallbackInReach() {
        val policy = VastMediaSelectionPolicy()
        assertTrue(policy.preferAdaptiveStreaming && policy.automaticBandwidthDetection && policy.enableFallback)
        assertEquals(2, policy.maximumFallbackAttempts)
        val secondDash = dash.copy(url = "https://cdn.test/backup")
        val files = listOf(mp4, hls, dash, secondDash, dash)
        assertEquals(listOf(dash, hls, mp4, secondDash), selector.rank(files, caps))
        assertEquals(mp4, selector.rank(files, caps, policy.copy(preferAdaptiveStreaming = false)).first())
        assertEquals(listOf(mp4), selector.rank(files, caps.copy(supportsStreaming = false)))
    }

    @Test
    fun explicitCapsAreHardForKnownFilesAndApplyToAllBitrateFields() {
        val cap = VastMediaSelectionPolicy(maximumResolution = VastMediaResolution(1280, 720), maximumBitrate = 1500)
        val files = listOf(
            mp4.copy(bitrate = 3600, maxBitrate = 700),
            mp4.copy(minBitrate = 2500, maxBitrate = -1),
            mp4.copy(bitrate = 900, maxBitrate = 1600),
            mp4.copy(width = 1920),
            mp4.copy(height = 1080),
        )
        for (file in files) assertFailsWith<VastException> { selector.rank(listOf(file), caps, cap) }
        val adaptive = dash.copy(width = 3840, height = 2160, maxBitrate = 9000)
        assertEquals(listOf(adaptive, mp4), selector.rank(listOf(mp4, adaptive), caps, cap))
    }

    @Test
    fun softBandwidthEstimateUsesHeadroomAndCanBeDisabled() {
        val high = mp4.copy(bitrate = 1980)
        val low = mp4.copy(url = "https://cdn.test/low", minBitrate = 1000, maxBitrate = 1800)
        val files = listOf(high, low)
        assertEquals(high, selector.rank(files, caps).first())
        assertEquals(low, selector.rank(files, caps, measuredKbps = 2000).first())
        assertEquals(high, selector.rank(files, caps, measuredKbps = 4000).first())
        val policy = VastMediaSelectionPolicy(automaticBandwidthDetection = false)
        assertEquals(high, selector.rank(files, caps, policy, measuredKbps = 1500).first())
        assertEquals(high, selector.rank(listOf(high), caps, measuredKbps = 100).first())
    }

    @Test
    fun saverAppliesAutomaticPortraitOrForcedPreferencesAndRetainsSoloCreative() {
        val auto = VastMediaSelectionPolicy()
        val on = auto.copy(dataSaver = VastDataSaverMode.ON)
        val off = auto.copy(dataSaver = VastDataSaverMode.OFF)
        assertEquals(VastMediaLimits(1500, VastMediaResolution(480, 854)), auto.limits(true, true))
        assertEquals(VastMediaLimits(1500, VastMediaResolution(854, 480)), on.limits(false, false))
        assertEquals(VastMediaLimits(null, null), off.limits(false, true))
        val small = mp4.copy(url = "https://cdn.test/small", width = 854, height = 480, bitrate = 1000)
        assertEquals(small, selector.rank(listOf(mp4, small), caps, on).first())
        assertEquals(mp4, selector.rank(listOf(mp4), caps, on).first())
    }

    @Test
    fun malformedShapeLosesToProperFitAndCodecFromMimeCanBeRejected() {
        val wrong = mp4.copy(url = "https://cdn.test/cropped", height = 100)
        assertEquals(mp4, selector.select(listOf(wrong, mp4), caps))
        val param = mp4.copy(mimeType = "Video/MP4; codecs=\"av01.0.01M.08, mp4a.40.2\"")
        val chosen = selector.select(listOf(param), caps)
        assertEquals("video/mp4", chosen.mimeType)
        assertEquals("av01.0.01M.08, mp4a.40.2", chosen.codec)
        assertEquals(wrong, selector.rank(listOf(param, wrong), caps) { it.codec == null }.first())
        assertEquals("avc1", selector.select(listOf(param.copy(codec = "avc1")), caps).codec)
    }

    @Test
    fun invalidSettingsAreRejected() {
        assertFailsWith<IllegalArgumentException> { VastMediaSelectionPolicy(maximumBitrate = 0) }
        assertFailsWith<IllegalArgumentException> { VastMediaSelectionPolicy(maximumFallbackAttempts = -1) }
        assertFailsWith<IllegalArgumentException> { VastMediaResolution(-1, 720) }
    }
}
