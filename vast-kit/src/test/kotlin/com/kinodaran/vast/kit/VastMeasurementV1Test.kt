package com.kinodaran.vast.kit

import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastBeacon
import com.kinodaran.vast.core.VastError
import com.kinodaran.vast.core.VastResourceLoader
import com.kinodaran.vast.core.VastTick
import com.kinodaran.vast.core.VastTrackingEngine
import com.kinodaran.vast.core.VastTrackingEvent
import com.kinodaran.vast.core.VastVerification
import com.kinodaran.vast.core.VastVerification.NotExecutedReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class VastMeasurementV1Test {
    private val file = VastAd.MediaFile(url = "https://cdn.test/ad.mp4", mimeType = "video/mp4")
    private val results = LinkedBlockingQueue<VastBeacon>()
    private val requests = mutableListOf<String>()
    private val clock = object : VastClock {
        val ticks = MutableSharedFlow<VastTick>(extraBufferCapacity = 100)
        var starts = 0
        override fun ticks() = ticks.also { starts++ }
        override fun stop() = Unit
    }
    private val adapter = MockMeasurementAdapter()
    private val transport = object : VastBeaconTransport {
        override suspend fun fire(beacons: List<VastBeacon>) {
            results.addAll(beacons)
        }
    }
    private val loader = object : VastResourceLoader {
        override suspend fun loadVast(url: String, timeoutSeconds: Double): String {
            requests += url
            if (requests.size == 1) {
                return """<VAST version="4.3"><Ad><Wrapper><VASTAdTagURI><![CDATA[https://next.test/?a=[APIFRAMEWORKS]&v=[VERIFICATIONVENDORS]]]></VASTAdTagURI></Wrapper></Ad></VAST>"""
            }
            return """<VAST version="4.3"/>"""
        }
    }
    private val session = VastAdSession(
        VastConfiguration(),
        VastAdSession.Environment(transport, loader, null, { null }, { 0.0 }),
        UnconfinedTestDispatcher(),
    ).also { it.measurement = adapter }

    private fun creative(
        copies: Int = 0,
        verifications: List<VastVerification> = emptyList(),
        impression: List<String> = emptyList(),
        viewability: VastAd.ViewableImpression? = null,
    ): VastAdSlot {
        val events = VastTrackingEvent.entries.associateWith { event -> List(copies) { "https://ads.test/$event/$it" } }
        val ad = VastAd("same", linear = VastAd.Linear(
            duration = 20.0, mediaFiles = listOf(file), trackingEvents = events,
            skipOffset = VastAd.SkipOffset.Time(1.0), clickThrough = "https://ads.test/cta",
        ), adVerifications = verifications, impressions = impression, viewableImpression = viewability)
        return VastAdSlot(0, ad, file, VastTrackingEngine(ad))
    }

    private fun begin(slot: VastAdSlot, frame: Boolean = true) {
        session.slotPrepared(slot)
        session.slotStarted(slot, 1, clock)
        if (frame) session.firstFrame(slot)
    }

    private fun tick(position: Double, wall: Double = position) {
        check(clock.ticks.tryEmit(VastTick(position, 20.0, 1f, wall)))
    }

    private fun next(): String = assertNotNull(results.poll(2, TimeUnit.SECONDS)).url

    @Test
    fun mediaRetryKeepsOneMeasurementAndCannotRestartAfterAFrame() {
        val slot = creative()
        slot.alternatives.add(file.copy(url = "https://cdn.test/backup.mp4"))
        slot.alternatives.add(file.copy(url = "https://cdn.test/last.mp4"))
        begin(slot, frame = false)
        assertTrue(slot.retry(1, remainingMs = 1000))
        begin(slot)
        assertEquals(2, clock.starts, "a custom clock must resample the new physical media period")
        assertTrue(!slot.retry(2, remainingMs = 900))
        for (second in 0..20) tick(second.toDouble())
        session.slotLeft(slot, naturally = true)
        assertEquals(1, adapter.events.count { it == "begin" })
        assertEquals(1, adapter.events.count { it == VastMediaEvent.Loaded })
        assertEquals(1, adapter.events.count { it == VastMeasurementEvent.Impression })
        assertEquals(1, adapter.events.count { it == "finish" })
    }

    @Test
    fun semanticEventsAreIndependentOfUrlsAndFollowTheFirstFrame() {
        for (copies in listOf(0, 3)) {
            adapter.events.clear()
            val slot = creative(copies)
            begin(slot, frame = false)
            tick(0.0)
            assertEquals(listOf<Any>("begin", VastMediaEvent.Loaded), adapter.events)
            repeat(2) { session.firstFrame(slot) }
            for (second in 0..20) {
                tick(second.toDouble())
                if (second in listOf(5, 10, 15)) assertEquals(second / 5, adapter.events.filterIsInstance<VastMeasurementEvent.Quartile>().size)
            }
            session.slotLeft(slot, naturally = true)
            assertEquals(listOf(
                "begin", VastMediaEvent.Loaded, VastMeasurementEvent.Impression, VastMeasurementEvent.Start(20.0, false),
                VastMeasurementEvent.Quartile(VastTrackingEvent.FIRST_QUARTILE), VastMeasurementEvent.Quartile(VastTrackingEvent.MIDPOINT),
                VastMeasurementEvent.Quartile(VastTrackingEvent.THIRD_QUARTILE), VastMeasurementEvent.Quartile(VastTrackingEvent.COMPLETE), "finish",
            ), adapter.events)
            if (copies == 0) assertTrue(results.isEmpty())
        }
        val emitted = List(21) { next() }
        assertEquals(3, emitted.count { "/FIRST_QUARTILE/" in it })
        assertEquals(3, emitted.count { "/COMPLETE/" in it })
    }

    @Test
    fun skipAtNinetySevenPercentIsNotComplete() {
        val slot = creative()
        begin(slot)
        for (second in 0..19) tick(second.toDouble())
        tick(19.4)
        session.skip()
        session.release()
        assertEquals(listOf<Any>(VastMeasurementEvent.Skipped, "finish"), adapter.events.takeLast(2))
        assertFalse(adapter.events.contains(VastMeasurementEvent.Quartile(VastTrackingEvent.COMPLETE)))
    }

    @Test
    fun anActualSeekAndAStaleFrameCannotProduceCompletion() {
        val slot = creative()
        begin(slot)
        tick(0.0)
        tick(20.0, wall = 0.2)
        session.slotLeft(slot, naturally = true)
        assertTrue(slot.outcome is VastAdOutcome.Failed)
        val next = creative()
        begin(next, frame = false)
        session.firstFrame(slot)
        session.slotFailed(next, VastError.MEDIA_FILE_NOT_FOUND)
        assertEquals(1, adapter.events.count { it == VastMeasurementEvent.Impression })
        assertEquals(2, adapter.events.count { it == "finish" })
        assertEquals(VastMeasurementEvent.Failed(VastError.MEDIA_FILE_NOT_FOUND), adapter.events[adapter.events.lastIndex - 1])
    }

    private fun verification(vendor: String, api: String = "omid") = VastVerification(
        vendor, listOf(VastVerification.Resource(VastVerification.Resource.Kind.JAVA_SCRIPT, "https://verify.test/$vendor", api)),
        "opaque", List(2) { "https://verify.test/$vendor?r=[REASON]" },
    )

    @Test
    fun verifiedResourceAndDuplicateOrLateErrorsStayScopedToTheirOwnAd() {
        adapter.ready = true
        val ads = listOf(verification("a"), verification("b"))
        val first = creative(verifications = ads)
        begin(first)
        val reporter = adapter.context.reporter
        assertEquals(listOf(0, 1), adapter.context.selected.map { it.index })
        assertTrue(reporter.executed(0))
        assertFalse(reporter.notExecuted(0, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertTrue(reporter.notExecuted(1, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertFalse(reporter.notExecuted(1, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertEquals("https://verify.test/b?r=3", next())
        session.slotLeft(first, naturally = false)
        begin(creative(verifications = ads))
        assertNotEquals(reporter.token, adapter.context.token)
        assertFalse(reporter.notExecuted(1, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertFalse(reporter.viewability(VastViewability.VIEWABLE))
        assertTrue(results.isEmpty())
    }

    @Test
    fun explicitPublisherRejectionAndUnsupportedLanguageHaveDifferentCodes() {
        adapter.ready = true
        val slot = creative(verifications = listOf(verification("a"), verification("b", "other")))
        begin(slot, frame = false)
        assertEquals(listOf(0), adapter.context.selected.map { it.index })
        assertTrue(adapter.context.reporter.notExecuted(0, NotExecutedReason.RESOURCE_REJECTED))
        assertFalse(adapter.context.reporter.notExecuted(1, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertFalse(adapter.context.reporter.executed(1))
        assertTrue(results.isEmpty())
        session.firstFrame(slot)
        assertEquals(setOf("https://verify.test/a?r=1", "https://verify.test/b?r=2"), setOf(next(), next()))
    }

    @Test
    fun canceledBeforeFirstFrameDropsFailuresReportedFromBegin() {
        adapter.ready = true
        adapter.reportAtBegin = true
        val slot = creative(verifications = listOf(verification("a")))
        begin(slot, frame = false)
        val reporter = adapter.context.reporter
        assertTrue(results.isEmpty())
        session.slotLeft(slot, false)
        assertNull(reporter.target)
        assertTrue(results.isEmpty())
        begin(creative(verifications = listOf(verification("a"))))
        assertEquals("https://verify.test/a?r=3", next())
        assertFalse(reporter.executed(0))
        assertTrue(results.isEmpty())
    }

    @Test
    fun readyAdapterWithoutVendorListCanExecuteAnyValidOmidResource() {
        adapter.ready = true
        adapter.vendors = emptySet()
        val slot = creative(
            verifications = listOf(verification("other")),
            impression = listOf("https://track.test/?v=[VERIFICATIONVENDORS]&a=[APIFRAMEWORKS]"),
        )
        begin(slot)
        assertEquals(listOf(0), adapter.context.selected.map { it.index })
        assertTrue(adapter.context.reporter.executed(0))
        assertEquals("https://track.test/?v=-1&a=7", next())
        session.slotLeft(slot, false)
        adapter.vendors = setOf("a")
        begin(creative(verifications = slot.ad.adVerifications))
        assertTrue(adapter.context.selected.isEmpty())
        assertFalse(adapter.context.reporter.notExecuted(0, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertEquals("https://verify.test/other?r=2", next())
    }

    @Test
    fun reportingCanBeWithdrawnWithoutDisablingOrdinaryPlayback() {
        adapter.ready = true
        val slot = creative(verifications = listOf(verification("a")), viewability = VastAd.ViewableImpression(viewUndetermined = listOf("unknown")))
        begin(slot)
        val reporter = adapter.context.reporter
        session.measurementReportingEnabled = false
        assertNull(session.measurementReporter)
        assertFalse(reporter.notExecuted(0, NotExecutedReason.RESOURCE_LOAD_ERROR))
        assertFalse(reporter.viewability(VastViewability.VIEWABLE))
        session.slotLeft(slot, false)
        begin(creative(verifications = slot.ad.adVerifications, impression = listOf("https://ads.test/[APIFRAMEWORKS]")))
        session.release()
        assertEquals("https://ads.test/-1", next())
        assertEquals(1, adapter.events.count { it == "finish" })
        assertEquals(1, adapter.events.count { it == "begin" })
        assertTrue(results.isEmpty())
    }

    @Test
    fun requestMacrosPreserveSignedValuesAndHostOnlyTokens() {
        adapter.ready = true
        val signed = "https://[::1]/?sig=Ab%2fc%2B%3D&v=%5bCUSTOM%5d&x=[IFA]&x=%5BGDPRCONSENT%5D"
        val markers = "&a=%5bOMIDPARTNER%5D&b=%5BVERIFICATIONVENDORS%5d&c=[APIFRAMEWORKS]&r=%5BREASON%5D"
        session.resolve(VastAdTag.Url(signed + markers), true) {}
        assertEquals(signed + "&a=demo%2F1.0&b=a,b&c=7&r=-1", requests.first())
    }

    @Test
    fun initialWrapperAndImpressionMacrosReflectActualReadiness() {
        adapter.ready = true
        session.resolve(VastAdTag.Url("https://first.test/?p=[OMIDPARTNER]&a=[APIFRAMEWORKS]"), true) {}
        assertEquals(listOf("https://first.test/?p=demo%2F1.0&a=7", "https://next.test/?a=7&v=a,b"), requests)
        val url = "https://track.test/[OMIDPARTNER]?a=[APIFRAMEWORKS]&v=[VERIFICATIONVENDORS]&r=[REASON]"
        val slot = creative(impression = listOf(url))
        begin(slot)
        assertEquals("https://track.test/demo%2F1.0?a=7&v=a,b&r=-1", next())
        session.slotLeft(slot, false)
        adapter.ready = false
        begin(creative(impression = listOf(url)))
        assertEquals("https://track.test/-1?a=-1&v=-1&r=-1", next())
    }

    @Test
    fun onlyTheHostCanReportViewabilityAndOnlyAfterAnImpression() {
        val asked = VastAd.ViewableImpression(viewable = listOf("yes", "yes"), notViewable = listOf("no"), viewUndetermined = listOf("unknown"))
        for ((result, expected) in listOf(VastViewability.VIEWABLE to "yes", VastViewability.NOT_VIEWABLE to "no", null to "unknown")) {
            val slot = creative(viewability = asked)
            begin(slot, frame = false)
            val reporter = assertNotNull(session.measurementReporter)
            assertFalse(reporter.viewability(VastViewability.VIEWABLE))
            session.firstFrame(slot)
            if (result != null) {
                assertTrue(reporter.viewability(result))
                assertFalse(reporter.viewability(VastViewability.VIEWABLE))
                assertFalse(reporter.viewability(VastViewability.UNDETERMINED))
            }
            if (result == VastViewability.VIEWABLE) {
                assertEquals(expected, next())
                assertFalse(reporter.viewability(VastViewability.NOT_VIEWABLE))
            } else {
                assertTrue(results.isEmpty())
            }
            session.slotLeft(slot, false)
            if (result != VastViewability.VIEWABLE) assertEquals(expected, next())
            assertTrue(results.isEmpty())
        }
    }

    @Test
    fun changesFollowTheActualPlayerAndReleaseDetachesOnce() {
        val first = View(ApplicationProvider.getApplicationContext())
        val second = View(first.context)
        val overlay = VastObstruction(View(first.context), VastObstructionPurpose.VIDEO_CONTROLS)
        val previous = session.bindMeasurementSurface(first)
        val slot = creative()
        begin(slot)
        assertSame(first, adapter.context.adView)
        val current = session.bindMeasurementSurface(second, listOf(overlay))
        previous.close()
        assertSame(second, adapter.surfaces.last().videoView)
        session.notePictureInPicture(true)
        assertTrue(adapter.surfaces.last().obstructions.isEmpty())
        session.notePictureInPicture(false)
        assertEquals(listOf(overlay), adapter.surfaces.last().obstructions)
        current.close()
        assertNull(adapter.surfaces.last().videoView)
        repeat(2) { session.release() }
        assertEquals(1, adapter.events.count { it == "finish" })
        assertTrue(adapter.events.contains(VastMediaEvent.PlayerStateChange(VastPlayerState.PICTURE_IN_PICTURE)))
        assertNull(session.measurementReporter)
    }

    @Test
    fun bufferingIsNotAPauseAndOnlyClickThroughReportsAClick() {
        val slot = creative()
        begin(slot)
        tick(0.0)
        val owner = assertNotNull(slot.measurement)
        repeat(2) { owner.buffering(true) }
        owner.buffering(false)
        owner.changeVolume(-1f)
        owner.changeVolume(1.5f)
        session.notePlayback(false)
        session.notePlayback(true)
        session.reportCustomClick()
        session.click()
        assertEquals(listOf(
            VastMediaEvent.BufferStart, VastMediaEvent.BufferFinish,
            VastMediaEvent.VolumeChange(0f), VastMediaEvent.VolumeChange(1f),
            VastMeasurementEvent.Pause, VastMeasurementEvent.Resume, VastMeasurementEvent.Clicked,
        ), adapter.events.drop(4))
    }

    @Test
    fun adapterFailureCannotStopPlaybackOrMakeOmidClaims() {
        adapter.ready = true
        adapter.fail = true
        val slot = creative(verifications = listOf(verification("a")), impression = listOf("https://ads.test/?a=[APIFRAMEWORKS]"))
        begin(slot, frame = false)
        val reporter = adapter.context.reporter
        assertFalse(reporter.notExecuted(0, NotExecutedReason.RESOURCE_LOAD_ERROR))
        session.firstFrame(slot)
        assertFalse(reporter.viewability(VastViewability.VIEWABLE))
        for (second in 0..20) tick(second.toDouble())
        session.slotLeft(slot, true)
        assertEquals(VastAdOutcome.Completed, slot.outcome)
        assertEquals(setOf("https://verify.test/a?r=2", "https://ads.test/?a=-1"), setOf(next(), next()))
        assertEquals(listOf<Any>("begin", "finish"), adapter.events)
    }

    private class MockMeasurementAdapter : VastMeasurementV1 {
        var ready = false
        var vendors = setOf("a", "b")
        var reportAtBegin = false
        var fail = false
        val events = mutableListOf<Any>()
        val surfaces = mutableListOf<VastMeasurementSurface>()
        lateinit var context: VastMeasurementContext
        override val capabilities: VastOmidCapabilities? get() = if (ready) VastOmidCapabilities("demo", "1.0", vendors) else null
        override fun begin(context: VastMeasurementContext) {
            this.context = context
            events += "begin"
            if (reportAtBegin) check(context.reporter.notExecuted(0, NotExecutedReason.RESOURCE_LOAD_ERROR))
            check(!fail)
        }
        override fun record(event: VastMeasurementEvent) { events += event }
        override fun record(event: VastMediaEvent) { events += event }
        override fun surfaceChanged(surface: VastMeasurementSurface) { surfaces += surface }
        override fun finish() { events += "finish"; check(!fail) }
    }
}
