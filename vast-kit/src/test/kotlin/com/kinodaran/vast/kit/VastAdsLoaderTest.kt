package com.kinodaran.vast.kit

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.Surface
import androidx.media3.common.Format
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.AdViewProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ads.AdsMediaSource
import androidx.media3.test.utils.FakeClock
import androidx.media3.test.utils.FakeVideoRenderer
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastBeacon
import com.kinodaran.vast.core.VastError
import com.kinodaran.vast.core.VastMediaResolution
import com.kinodaran.vast.core.VastMediaSelectionPolicy
import com.kinodaran.vast.core.VastException
import com.kinodaran.vast.core.VastMacroExpander
import com.kinodaran.vast.core.VastResourceLoader
import com.kinodaran.vast.core.VastTrackingEvent
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A whole break, end to end, in a real ExoPlayer: the response is resolved, the
 * creative is inserted by Media3 in front of the content, plays, and the content
 * follows. Only the media is fake — a timeline and samples instead of a file.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VastAdsLoaderTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val clock = FakeClock(true)
    private lateinit var player: ExoPlayer
    private val texture = SurfaceTexture(0)
    private val output = Surface(texture)
    private val reported = mutableListOf<String>()
    private val events = mutableListOf<String>()

    private val recorder = object : VastAdSessionListener {
        override fun onReported(kind: VastBeacon.Kind, ad: VastAd?) {
            reported += label(kind)
        }

        override fun onAdStarted(ad: VastAd, position: VastAdPosition) {
            events += "started ${ad.id} ${position.index}/${position.total}"
        }

        override fun onAdFinished(ad: VastAd, outcome: VastAdOutcome) {
            events += "finished ${ad.id} $outcome"
        }

        override fun onAdFailed(error: VastError, ad: VastAd?) {
            events += "failed ${ad?.id} ${error.code}"
        }

        override fun onAllAdsFinished() {
            events += "all finished"
        }

        override fun onSkipControlUnavailable(ad: VastAd, reason: String) {
            unavailable += reason
        }

        override fun onAdProgress(ad: VastAd, timeSeconds: Double, durationSeconds: Double) {
            progress += "%.2f@%.2f".format(Locale.ROOT, timeSeconds, clock.elapsedRealtime() / 1000.0)
        }
    }
    private val progress = mutableListOf<String>()
    private val unavailable = mutableListOf<String>()

    @Before
    fun setUp() {
        player = TestExoPlayerBuilder(context).setClock(clock).build()
        player.setVideoSurface(output)
    }

    @After
    fun tearDown() {
        player.release()
        output.release()
        texture.release()
    }

    // MARK: - Playing through

    @Test
    fun dashIsSelectedAndUsesMedia3DashSourceForAnExtensionlessUrl() {
        val dashUrl = "https://cdn.test/asset?format=dash"
        val dash = """<MediaFile delivery="streaming" type="Application/Dash+XML" width="1280" height="720">$dashUrl</MediaFile>"""
        val xml = inLine("adaptive").replace("<MediaFiles>", "<MediaFiles>$dash")
        val session = session(mapOf(TAG to xml))
        var selected: MediaItem? = null
        start(session, onAdMediaItem = { selected = it })
        runUntil { selected != null }
        val item = checkNotNull(selected)
        assertEquals(dashUrl, item.localConfiguration?.uri.toString())
        assertEquals(MimeTypes.APPLICATION_MPD, item.localConfiguration?.mimeType)
        assertTrue(DefaultMediaSourceFactory(context).createMediaSource(item) is DashMediaSource)
    }


    @Test
    fun brokenDashAndHlsFallBackToMp4WithoutASecondCreativeOrBeacon() {
        val dash = "https://cdn.test/asset.mpd"
        val hls = "https://cdn.test/asset.m3u8"
        val xml = inLine("adaptive").replace("<MediaFiles>", """<MediaFiles>
            <MediaFile delivery="streaming" type="application/dash+xml">$dash</MediaFile>
            <MediaFile delivery="streaming" type="application/x-mpegurl">$hls</MediaFile>""")
        val session = session(mapOf(TAG to xml))
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        start(session, broken = setOf(dash, hls)) { attempts += it.localConfiguration?.uri.toString() }
        // The two injected preparation errors are non-fatal Media3 events.
        TestPlayerRunHelper.run(player).ignoringNonFatalErrors().untilState(Player.STATE_ENDED)
        assertEquals(listOf(dash, hls, "https://cdn.test/adaptive.mp4"), attempts.toList())
        assertEquals(listOf("started adaptive 1/1", "finished adaptive Completed", "all finished"), events)
        assertEquals(listOf("loaded", "impression", "creativeView", "start", "firstQuartile", "midpoint", "thirdQuartile", "complete"), reported)
    }

    @Test
    fun aDecoderFailureBeforeRenderingCanUseAnotherFileWithoutRestartingTheCreative() {
        renderFailure(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
    }

    @Test
    fun firstSegmentNetworkTimeoutCanUseAnotherFile() {
        renderFailure(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
    }

    @Test
    fun aPreparedButStalledFirstSegmentYieldsToTheNextFile() {
        renderFailure(null)
    }

    private fun renderFailure(error: Int?) {
        player.release()
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        var failOnce = true
        player = TestExoPlayerBuilder(context).setClock(clock).setRenderersFactory { handler, video, _, _, _ ->
            arrayOf(object : FakeVideoRenderer(clock.createHandler(handler.looper, null), video) {
                override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                    if (error == null && attempts.size < 2) return
                    if (error != null && failOnce) {
                        failOnce = false
                        throw createRendererException(IllegalStateException("unsupported stream"), null, error)
                    }
                    super.render(positionUs, elapsedRealtimeUs)
                }
            })
        }.build()
        player.setVideoSurface(output)
        val xml = inLine("movie").replace("<MediaFiles>", """<MediaFiles>
            <MediaFile type="application/dash+xml">https://cdn.test/broken.mpd</MediaFile>""")
        val session = session(mapOf(TAG to xml))
        start(session) { attempts += it.localConfiguration?.uri.toString() }
        runUntil {
            player.playbackState == Player.STATE_ENDED || session.state.value is VastAdState.Finished
        }
        assertEquals(listOf("https://cdn.test/broken.mpd", "https://cdn.test/movie.mp4"), attempts.toList())
        assertEquals(listOf("started movie 1/1", "finished movie Completed", "all finished"), events)
        assertEquals(1, reported.count { it == "impression" })
        assertEquals(null, player.playerError)
    }

    @Test
    fun brokenMp4FallsBackOnlyBeforeTheFirstFrame() {
        val first = "https://cdn.test/first.mp4"
        val xml = inLine("movie").replace("<MediaFiles>", """<MediaFiles>
            <MediaFile delivery="progressive" type="video/mp4" width="1280" height="720">$first</MediaFile>""")
        val session = session(mapOf(TAG to xml))
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        start(session, broken = setOf(first)) { attempts += it.localConfiguration?.uri.toString() }
        TestPlayerRunHelper.run(player).ignoringNonFatalErrors().untilState(Player.STATE_ENDED)
        assertEquals(listOf(first, "https://cdn.test/movie.mp4"), attempts.toList())
        assertEquals(listOf("started movie 1/1", "finished movie Completed", "all finished"), events)
        assertEquals(1, reported.count { it == "impression" })
    }

    @Test
    fun replacingMediaDoesNotReorderOrRenumberThePod() {
        val dash = "https://cdn.test/missing.mpd"
        val first = ad("first", sequence = 1).replace("<MediaFiles>", """<MediaFiles>
            <MediaFile type="application/dash+xml">$dash</MediaFile>""")
        val xml = """<VAST version="4.3">$first${ad("second", sequence = 2)}</VAST>"""
        val session = session(mapOf(TAG to xml))
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        start(session, broken = setOf(dash)) { attempts += it.localConfiguration?.uri.toString() }
        TestPlayerRunHelper.run(player).ignoringNonFatalErrors().untilState(Player.STATE_ENDED)
        assertEquals(listOf(dash, "https://cdn.test/first.mp4", "https://cdn.test/second.mp4"), attempts.toList())
        assertEquals(listOf("started first 1/2", "started second 2/2"), events.filter { it.startsWith("started") })
        assertEquals(2, reported.count { it == "impression" })
        assertEquals(2, reported.count { it == "complete" })
    }

    @Test
    fun exhaustedFallbackReportsOneErrorAndNoImpression() {
        val dash = "https://cdn.test/broken.mpd"
        val hls = "https://cdn.test/broken.m3u8"
        val xml = inLine("failed").replace("<MediaFiles>", """<MediaFiles>
            <MediaFile type="application/dash+xml">$dash</MediaFile>
            <MediaFile type="application/x-mpegurl">$hls</MediaFile>""")
        val policy = VastMediaSelectionPolicy(maximumFallbackAttempts = 1)
        val session = session(mapOf(TAG to xml), VastConfiguration(mediaSelectionPolicy = policy))
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        start(session, broken = setOf(dash, hls)) { attempts += it.localConfiguration?.uri.toString() }
        TestPlayerRunHelper.run(player).ignoringNonFatalErrors().untilState(Player.STATE_ENDED)
        assertEquals(listOf(dash, hls), attempts.toList())
        assertEquals(listOf("error 405"), reported)
        assertEquals(1, events.count { it == "failed failed 405" })
    }

    @Test
    fun adaptiveConstraintsPreserveHostLimitsAndRestoreOnExit() {
        val prior = player.trackSelectionParameters.buildUpon().setMaxVideoBitrate(900_000).build()
        player.trackSelectionParameters = prior
        val policy = VastMediaSelectionPolicy(maximumBitrate = 1500, maximumResolution = VastMediaResolution(854, 480))
        val session = session(mapOf(TAG to inLine("adaptive", mimeType = "application/dash+xml")),
            VastConfiguration(mediaSelectionPolicy = policy))
        start(session)
        runUntil { session.currentSlot != null }
        assertEquals(900_000, player.trackSelectionParameters.maxVideoBitrate)
        assertEquals(854, player.trackSelectionParameters.maxVideoWidth)
        assertEquals(480, player.trackSelectionParameters.maxVideoHeight)
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)
        assertEquals(prior, player.trackSelectionParameters)
    }

    @Test
    fun changingAudioDuringAnAdaptiveAdDoesNotCapTheFollowingContent() {
        val prior = player.trackSelectionParameters
        startConstrainedAd()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredAudioLanguage("hy").build()
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)
        assertEquals(prior.buildUpon().setPreferredAudioLanguage("hy").build(), player.trackSelectionParameters)
    }

    @Test
    fun restoreOnlyVideoLimitsTheHostLeftUnchanged() {
        val prior = player.trackSelectionParameters.buildUpon().setMaxVideoSize(1920, 1080).setMaxVideoBitrate(4_000_000).build()
        player.trackSelectionParameters = prior
        startConstrainedAd()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(640, 480)
            .setMaxVideoBitrate(800_000)
            .build()
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)
        val expected = prior.buildUpon().setMaxVideoSize(640, 1080).setMaxVideoBitrate(800_000).build()
        assertEquals(expected, player.trackSelectionParameters)
    }

    private fun startConstrainedAd() {
        val policy = VastMediaSelectionPolicy(maximumBitrate = 1500, maximumResolution = VastMediaResolution(854, 480))
        val session = session(mapOf(TAG to inLine("adaptive", mimeType = "application/dash+xml")),
            VastConfiguration(mediaSelectionPolicy = policy))
        start(session)
        runUntil { session.currentSlot != null }
        assertEquals(1_500_000, player.trackSelectionParameters.maxVideoBitrate)
        assertEquals(854, player.trackSelectionParameters.maxVideoWidth)
        assertEquals(480, player.trackSelectionParameters.maxVideoHeight)
    }

    @Test
    fun preparationFromAnotherSourceCannotSettleTheCurrentSlot() {
        val session = session(mapOf(TAG to inLine("active")))
        start(session)
        runUntil { session.currentSlot != null }
        val active = checkNotNull(session.currentSlot)
        val detached = AdsMediaSource(
            FakeMediaSource(FakeTimeline()), DataSpec(Uri.parse(TAG)), "ads-1",
            FakeMediaSourceFactory(), session.adsLoader, AdViewProvider { FrameLayout(context) },
        )
        active.prepared = false
        active.loadedReported = false
        session.adsLoader.handlePrepareComplete(detached, 0, 0)
        session.adsLoader.handlePrepareError(detached, 0, 0, java.io.IOException("stale"))
        assertFalse(active.prepared)
        assertFalse(active.finished)
        assertTrue(session.currentSlot === active)
        session.release()
    }

    @Test
    fun aSingleAdPlaysToTheEndAndTheContentFollows() {
        val session = session(mapOf(TAG to inLine("a1", duration = "00:00:10")))
        play(session)

        assertEquals(
            listOf("loaded", "impression", "creativeView", "start", "firstQuartile", "midpoint", "thirdQuartile", "complete"),
            reported,
        )
        assertEquals(listOf("started a1 1/1", "finished a1 Completed", "all finished"), events)
        assertEquals(VastAdState.Finished(VastAdOutcome.Completed), session.state.value)
        assertEquals(Player.STATE_ENDED, player.playbackState, "the content played after the break")
    }

    @Test
    fun aPodPlaysInSequenceOrder() {
        val pod = """<VAST version="4.3">${ad("p2", sequence = 2)}${ad("p1", sequence = 1)}</VAST>"""
        val session = session(mapOf(TAG to pod))
        play(session)

        assertEquals(
            listOf("started p1 1/2", "finished p1 Completed", "started p2 2/2", "finished p2 Completed", "all finished"),
            events, "$reported",
        )
    }

    // MARK: - No ad

    /** The content must not wait on a response that produced nothing, and the server hears 303 on its own URI. */
    @Test
    fun aNoFillResponsePlaysTheContentAndReportsTheError() {
        val session = session(mapOf(TAG to """<VAST version="4.3"><Error><![CDATA[https://ads.test/no-ad]]></Error></VAST>"""))
        play(session)

        assertEquals(listOf("error 303"), reported)
        assertEquals(listOf("failed null 303"), events)
        assertEquals(VastAdState.Finished(VastAdOutcome.Failed(VastError.NO_VAST_RESPONSE_AFTER_WRAPPERS)), session.state.value)
        assertEquals(Player.STATE_ENDED, player.playbackState)
    }

    @Test
    fun anUnreachableTagPlaysTheContent() {
        val session = session(emptyMap())
        play(session)

        assertEquals(VastAdState.Finished(VastAdOutcome.Failed(VastError.WRAPPER_TIMEOUT)), session.state.value)
        assertEquals(Player.STATE_ENDED, player.playbackState)
    }

    /** A creative this player cannot decode is a 403 before anything plays, and the content still follows. */
    @Test
    fun anAdWithNothingPlayableIsReportedAndSkipped() {
        val session = session(mapOf(TAG to inLine("flash", mimeType = "video/x-flv")))
        play(session)

        assertEquals(listOf("error 403"), reported)
        assertEquals(VastAdState.Finished(VastAdOutcome.Failed(VastError.NO_SUPPORTED_MEDIA_FILE)), session.state.value)
        assertEquals(listOf("failed flash 403", "all finished"), events)
        assertEquals(Player.STATE_ENDED, player.playbackState)
    }

    // MARK: - Skipping

    @Test
    fun skippingEndsTheAdAndReturnsToTheContent() {
        val session = session(mapOf(TAG to inLine("s1", duration = "00:00:10", skipOffset = "00:00:02")))
        start(session)
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_READY)
        runUntil { session.canSkip.value }

        session.skip()
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertTrue("skip" in reported)
        assertTrue("complete" !in reported, "a skipped ad did not complete")
        assertEquals(listOf("started s1 1/1", "finished s1 Skipped", "all finished"), events)
        assertEquals(VastAdState.Finished(VastAdOutcome.Skipped), session.state.value)
    }

    /** §2.3: a skip the ad has not earned yet is refused out loud, never ignored. */
    @Test
    fun skippingTooEarlyIsRefused() {
        val session = session(mapOf(TAG to inLine("s1", duration = "00:00:10", skipOffset = "00:00:05")))
        start(session)
        runUntil { session.currentAd.value != null }

        val refusal = runCatching { session.skip() }.exceptionOrNull()
        assertTrue(refusal is VastSkipException.NotYetAvailable, "got $refusal")
    }

    /** A host that cannot draw a skip control is told to expect 200, not handed a breach of §2.3. */
    @Test
    fun aSkippableAdIsRefusedWhenNoOneCanDrawTheControl() {
        val session = session(
            mapOf(TAG to inLine("s1", skipOffset = "00:00:02")),
            VastConfiguration(skipPresentation = VastSkipPresentation.UNSUPPORTED),
        )
        play(session)

        assertEquals(listOf("error 200"), reported)
        assertEquals(Player.STATE_ENDED, player.playbackState)
    }

    // MARK: - Pausing

    @Test
    fun aPauseAndResumeAreReported() {
        val session = session(mapOf(TAG to inLine("a1", duration = "00:00:10")))
        start(session)
        runUntil { session.state.value == VastAdState.Playing && "start" in reported }

        session.pause()
        runUntil { session.state.value == VastAdState.Paused }
        session.resume()
        runUntil { session.state.value == VastAdState.Playing }
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertEquals(1, reported.count { it == "pause" })
        assertEquals(1, reported.count { it == "resume" })
        assertTrue(reported.indexOf("pause") < reported.indexOf("resume"))
    }

    // MARK: - Leaving the app

    /**
     * An ad nobody can see must not earn quartiles. Leaving the app holds it —
     * not reported as a pause, because nobody paused — and coming back resumes it.
     */
    @Test
    fun anAdIsHeldWhileTheAppIsOffScreenAndResumedOnReturn() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val session = session(mapOf(TAG to inLine("a1")), appLifecycle = owner.registry)
        start(session)
        runUntil { session.state.value == VastAdState.Playing && "start" in reported }

        owner.registry.currentState = Lifecycle.State.CREATED
        runUntil { !player.playWhenReady }
        assertEquals(VastAdState.Playing, session.state.value, "a system hold is not a pause the host should draw")

        owner.registry.currentState = Lifecycle.State.RESUMED
        runUntil { player.playWhenReady }
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertTrue("pause" !in reported && "resume" !in reported, reported.toString())
        assertTrue("complete" in reported)
    }

    // MARK: - Breaks on demand

    /**
     * Asked for during the content, a break plays right away, and the content
     * resumes where it stopped.
     *
     * The player is held still while the break goes in: Media3's fake clock runs
     * the playhead ahead freely between the request and the playback thread
     * picking up the new timeline, which on a device is a matter of milliseconds.
     */
    @Test
    fun aBreakInsertedDuringTheContentPlaysNowAndTheContentResumes() {
        val session = session(mapOf(TAG to inLine("a1")))
        start(session)
        runUntil { "finished a1 Completed" in events && !player.isPlayingAd && player.isPlaying }
        runUntil { player.contentPosition > 2_000 }
        player.pause()
        val askedAt = player.contentPosition

        session.insertBreak(VastAdsLoader.adTagUriForResponse(inLine("m1")))
        TestPlayerRunHelper.runUntilPendingCommandsAreFullyHandled(player)
        player.play()
        runUntil { "started m1 1/1" in events }
        val interruptedAt = player.contentPosition
        runUntil { "finished m1 Completed" in events && !player.isPlayingAd }
        val resumedAt = player.contentPosition
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertTrue(interruptedAt - askedAt in 0..1_500, "asked at $askedAt ms, interrupted at $interruptedAt ms")
        assertTrue(resumedAt - interruptedAt in 0..1_500, "interrupted at $interruptedAt ms, resumed at $resumedAt ms")
        assertEquals(listOf("started a1 1/1", "finished a1 Completed", "all finished", "started m1 1/1", "finished m1 Completed", "all finished"), events)
        assertEquals(2, reported.count { it == "impression" })
    }

    /** Asked for while an ad plays, a break waits its turn rather than cutting in. */
    @Test
    fun aBreakInsertedDuringAnAdWaitsForItToEnd() {
        val session = session(mapOf(TAG to inLine("a1")))
        start(session)
        runUntil { session.state.value == VastAdState.Playing }

        session.insertBreak(VastAdsLoader.adTagUriForResponse(inLine("m1")))
        session.insertBreak(VastAdsLoader.adTagUriForResponse(inLine("m2")))
        assertEquals(2, session.pendingBreakCount.value)
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertEquals(
            listOf(
                "started a1 1/1", "finished a1 Completed", "all finished",
                "started m1 1/1", "finished m1 Completed", "all finished",
                "started m2 1/1", "finished m2 Completed", "all finished",
            ),
            events,
        )
        assertEquals(0, session.pendingBreakCount.value)
    }

    /** A break asked for that comes back empty costs the content nothing, and the next one still plays. */
    @Test
    fun anEmptyInsertedBreakIsReportedAndTheNextOneStillPlays() {
        val session = session(mapOf(TAG to inLine("a1")))
        start(session)
        runUntil { session.state.value == VastAdState.Playing }

        session.insertBreak(VastAdsLoader.adTagUriForResponse("""<VAST version="4.3"><Error><![CDATA[https://ads.test/no-ad]]></Error></VAST>"""))
        session.insertBreak(VastAdsLoader.adTagUriForResponse(inLine("m2")))
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertTrue("failed null 303" in events, events.toString())
        assertTrue("finished m2 Completed" in events, events.toString())
        assertEquals(Player.STATE_ENDED, player.playbackState)
    }

    // MARK: - Picture in Picture

    /** `PAUSES_AD`: nothing plays unwatched, and the pause is a real one, reported. */
    @Test
    fun underPausesAdTheWindowPausesTheAdAndReportsIt() {
        val session = session(mapOf(TAG to inLine("a1")), VastConfiguration(pictureInPicture = VastPictureInPicturePolicy.PAUSES_AD))
        start(session)
        runUntil { session.state.value == VastAdState.Playing && "start" in reported }

        session.notePictureInPicture(true)
        runUntil { session.state.value == VastAdState.Paused }
        session.notePictureInPicture(false)
        runUntil { session.state.value == VastAdState.Playing }
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertEquals(1, reported.count { it == "pause" })
        assertEquals(1, reported.count { it == "resume" })
        assertTrue("complete" in reported)
    }

    /** `SUSPENDED`: the ad does not play in the window, the host is told not to open one, and nothing is reported as a pause. */
    @Test
    fun underSuspendedTheAdIsHeldInTheWindowAndTheHostIsToldNotToOpenIt() {
        val session = session(mapOf(TAG to inLine("a1")), VastConfiguration(pictureInPicture = VastPictureInPicturePolicy.SUSPENDED))
        assertTrue(session.permitsPictureInPicture.value, "before the break the window is the host's")
        start(session)
        runUntil { session.state.value == VastAdState.Playing && "start" in reported }
        assertFalse(session.permitsPictureInPicture.value)

        session.notePictureInPicture(true)
        runUntil { !player.playWhenReady }
        assertEquals(VastAdState.Playing, session.state.value)
        session.notePictureInPicture(false)
        runUntil { player.playWhenReady }
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)

        assertTrue("pause" !in reported && "resume" !in reported, reported.toString())
        assertTrue(session.permitsPictureInPicture.value, "the window was not given back after the break")
    }

    /** `ALLOWED`: the ad plays in the window, and the cost is said out loud when the skip control comes due. */
    @Test
    fun underAllowedASkipDueInTheWindowIsReported() {
        val session = session(mapOf(TAG to inLine("s1", skipOffset = "00:00:02")))
        start(session)
        runUntil { session.state.value == VastAdState.Playing }
        session.notePictureInPicture(true)
        runUntil { session.canSkip.value }

        assertTrue(unavailable.any { "Picture in Picture" in it }, unavailable.toString())
        assertTrue(player.playWhenReady, "ALLOWED let the ad play on")
    }

    // MARK: - System media controls

    /**
     * The notification and the lock screen drive the same player. During the
     * break they cannot skip to the next item or change speed — the controls are
     * gone, and the calls are refused — and they name the ad; afterwards the
     * host's own answers come back.
     */
    @Test
    fun theSystemControlsCannotLeaveTheAdAndNameIt() {
        val session = session(mapOf(TAG to inLine("a1")))
        val controls = session.forMediaSession(player)
        val heard = mutableListOf<String>()
        controls.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                heard += "title ${mediaMetadata.title}"
            }

            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                heard += "next ${availableCommands.contains(Player.COMMAND_SEEK_TO_NEXT)}"
            }

            // Every other callback has to come through too: a MediaSession that never
            // hears the player start shows "buffering" for ever, and its play/pause
            // key does nothing.
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                heard += "playing $isPlaying"
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                heard += "state $playbackState"
            }
        })
        start(session)
        runUntil { session.state.value == VastAdState.Playing && player.isPlayingAd }

        assertFalse(controls.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(controls.availableCommands.contains(Player.COMMAND_SET_SPEED_AND_PITCH))
        assertEquals("Advertisement", controls.mediaMetadata.title.toString())
        controls.setPlaybackSpeed(2f)
        controls.seekToNext()
        assertEquals(1f, player.playbackParameters.speed)
        assertTrue(player.isPlayingAd, "a controller's next skipped the ad")

        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)
        assertTrue(controls.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH), "the host's speed control was not given back")
        assertTrue(controls.mediaMetadata.title?.toString() != "Advertisement")
        assertTrue("title Advertisement" in heard, heard.toString())
        assertTrue("next false" in heard, heard.toString())
        assertTrue("playing true" in heard, "the player's own callbacks did not come through: $heard")
        assertTrue("state ${Player.STATE_ENDED}" in heard, heard.toString())
    }

    // MARK: - Speed

    /** An ad at 2× is watched in half the time with every quartile still firing; it plays at 1× and the content gets its speed back. */
    @Test
    fun theAdPlaysAtNormalSpeedAndTheContentKeepsItsOwn() {
        val session = session(mapOf(TAG to inLine("a1")))
        player.setPlaybackSpeed(2f)
        start(session)
        runUntil { session.state.value == VastAdState.Playing }

        assertEquals(1f, player.playbackParameters.speed, "the ad played at the content's speed")
        player.setPlaybackSpeed(1.5f)
        runUntil { player.playbackParameters.speed == 1f }

        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)
        assertEquals(2f, player.playbackParameters.speed, "the content lost the speed the viewer chose")
    }

    // MARK: - Measurement

    /** Measurement hears the beacons' own sequence, opened before the impression and closed exactly once. */
    @Test
    fun measurementFollowsTheBeaconsInOrder() {
        val recorded = mutableListOf<String>()
        val session = session(mapOf(TAG to inLine("a1")))
        session.measurement = object : VastMeasurement {
            override fun begin(context: VastMeasurementContext) {
                recorded += "begin ${context.ad.id}"
            }

            override fun record(event: VastMeasurementEvent) {
                recorded += event.toString()
            }

            override fun finish() {
                recorded += "finish"
            }
        }
        play(session)

        assertEquals("begin a1", recorded.first())
        assertEquals("Impression", recorded[1])
        assertTrue(recorded[2].startsWith("Start("), recorded.toString())
        assertEquals(listOf("Quartile(event=FIRST_QUARTILE)", "Quartile(event=MIDPOINT)", "Quartile(event=THIRD_QUARTILE)", "Quartile(event=COMPLETE)", "finish"), recorded.drop(3), progress.toString())
        assertTrue("verificationNotExecuted" !in reported, "a configured measurement owns that report")
    }

    // MARK: - Clicks

    @Test
    fun aClickFiresItsTrackersAndHandsBackTheDestination() {
        val session = session(mapOf(TAG to inLine("a1", clickThrough = "https://advertiser.test/landing")))
        start(session)
        runUntil { session.currentAd.value != null }

        assertEquals("https://advertiser.test/landing", session.click())
        assertTrue("clickTracking" in reported)
    }

    // MARK: - Data tags

    /** A response already in hand goes in as a `data:` tag and is played the same way. */
    @Test
    fun aResponseHandedOverAsADataUriPlays() {
        val session = session(emptyMap())
        play(session, VastAdsLoader.adTagUriForResponse(inLine("inline-data")))

        assertTrue(events.first().startsWith("started inline-data"))
        assertEquals(VastAdState.Finished(VastAdOutcome.Completed), session.state.value)
    }

    // MARK: - Harness

    private fun session(
        documents: Map<String, String>,
        configuration: VastConfiguration = VastConfiguration(),
        appLifecycle: Lifecycle? = null,
    ): VastAdSession {
        val loader = object : VastResourceLoader {
            override suspend fun loadVast(url: String, timeoutSeconds: Double): String =
                documents[url] ?: throw VastException(VastError.WRAPPER_TIMEOUT)
        }
        val transport = object : VastBeaconTransport {
            override suspend fun fire(beacons: List<VastBeacon>) = Unit
        }
        val environment = VastAdSession.Environment(
            transport = transport,
            loader = loader,
            appBundle = "com.kinodaran.test",
            screenSize = { VastMacroExpander.Size(1280, 720) },
            uptimeSeconds = { clock.elapsedRealtime() / 1000.0 },
            appLifecycle = appLifecycle,
        )
        return VastAdSession(configuration, environment, Dispatchers.Main.immediate).also { it.listener = recorder }
    }

    private fun start(
        session: VastAdSession,
        tag: Uri = Uri.parse(TAG),
        broken: Set<String> = emptySet(),
        onAdMediaItem: (MediaItem) -> Unit = {},
    ) {
        session.adsLoader.setPlayer(player)
        val content = FakeMediaSource(FakeTimeline(FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(30_000_000).build()))
        val fake = FakeMediaSourceFactory(FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(10_000_000))
        val adSource = object : MediaSource.Factory by fake {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                onAdMediaItem(mediaItem)
                if (mediaItem.localConfiguration?.uri.toString() in broken) {
                    return object : FakeMediaSource(null, Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build()) {
                        override fun maybeThrowSourceInfoRefreshError() {
                            throw java.io.IOException("missing media")
                        }
                    }
                }
                // A timeline alone cannot produce a first-frame callback. Supply actual fake video samples.
                val window = FakeTimeline.TimelineWindowDefinition.Builder().setMediaItem(mediaItem)
                    .setWindowPositionInFirstPeriodUs(0).setDurationUs(10_000_000)
                return FakeMediaSource(FakeTimeline(window.build()), Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264).build())
            }
        }
        val source = AdsMediaSource(content, DataSpec(tag), "ads-1", adSource, session.adsLoader, AdViewProvider { FrameLayout(context) })
        player.setMediaSource(source)
        player.prepare()
        player.play()
    }

    private fun play(session: VastAdSession, tag: Uri = Uri.parse(TAG)) {
        start(session, tag)
        TestPlayerRunHelper.runUntilPlaybackState(player, Player.STATE_ENDED)
    }

    private fun runUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "condition never held; state=${player.playbackState} error=${player.playerError} reported=$reported events=$events" }
            org.robolectric.shadows.ShadowLooper.runMainLooperOneTask()
        }
    }

    private fun label(kind: VastBeacon.Kind): String = when (kind) {
        VastBeacon.Kind.Impression -> "impression"
        is VastBeacon.Kind.Tracking -> kind.event.vastName
        is VastBeacon.Kind.Progress -> "progress"
        VastBeacon.Kind.ClickTracking -> "clickTracking"
        is VastBeacon.Kind.Error -> "error ${kind.error.code}"
        is VastBeacon.Kind.VerificationNotExecuted -> "verificationNotExecuted"
        VastBeacon.Kind.ViewUndetermined -> "viewUndetermined"
        VastBeacon.Kind.Viewable -> "viewable"
        VastBeacon.Kind.NotViewable -> "notViewable"
        VastBeacon.Kind.CustomClick -> "customClick"
    }

    private companion object {
        const val TAG = "https://ads.test/tag.xml"

        fun ad(
            id: String,
            sequence: Int? = null,
            duration: String = "00:00:10",
            skipOffset: String? = null,
            mimeType: String = "video/mp4",
            clickThrough: String? = null,
        ): String {
            val seq = sequence?.let { """ sequence="$it"""" }.orEmpty()
            val skip = skipOffset?.let { """ skipoffset="$it"""" }.orEmpty()
            val click = clickThrough?.let {
                "<VideoClicks><ClickThrough><![CDATA[$it]]></ClickThrough><ClickTracking><![CDATA[https://ads.test/$id/click]]></ClickTracking></VideoClicks>"
            }.orEmpty()
            val events = listOf("loaded", "creativeView", "start", "firstQuartile", "midpoint", "thirdQuartile", "complete", "skip", "pause", "resume")
                .joinToString("") { """<Tracking event="$it"><![CDATA[https://ads.test/$id/$it]]></Tracking>""" }
            return """
                <Ad id="$id"$seq><InLine>
                  <AdSystem>test</AdSystem>
                  <Error><![CDATA[https://ads.test/$id/error?code=[ERRORCODE]]]></Error>
                  <Impression><![CDATA[https://ads.test/$id/impression]]></Impression>
                  <Creatives><Creative><Linear$skip>
                    <Duration>$duration</Duration>
                    <TrackingEvents>$events</TrackingEvents>
                    $click
                    <MediaFiles><MediaFile delivery="progressive" type="$mimeType" width="1280" height="720"><![CDATA[https://cdn.test/$id.mp4]]></MediaFile></MediaFiles>
                  </Linear></Creative></Creatives>
                </InLine></Ad>
            """.trimIndent()
        }

        fun inLine(
            id: String,
            duration: String = "00:00:10",
            skipOffset: String? = null,
            mimeType: String = "video/mp4",
            clickThrough: String? = null,
        ) = """<VAST version="4.3">${ad(id, null, duration, skipOffset, mimeType, clickThrough)}</VAST>"""
    }
}
