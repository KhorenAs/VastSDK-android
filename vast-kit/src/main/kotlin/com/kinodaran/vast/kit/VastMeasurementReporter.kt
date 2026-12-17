package com.kinodaran.vast.kit

import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastBeacon
import com.kinodaran.vast.core.VastTrackingEvent
import com.kinodaran.vast.core.VastVerification.NotExecutedReason
import java.util.UUID

/**
 * Results for one creative. Call on the main thread. Capture this object in async callbacks,
 * never look up the next ad's reporter. It drops its reference to the session on finish.
 */
public class VastMeasurementReporter internal constructor() {
    public val token: String = UUID.randomUUID().toString()
    internal var target: AdMeasurement? = null

    /** index is from context.verifications. Duplicate and stale reports return false. */
    public fun notExecuted(index: Int, reason: NotExecutedReason): Boolean = target?.failure(index, reason) == true

    /** Confirmed executions cannot later be failed. */
    public fun executed(index: Int): Boolean = target?.success(index) == true

    /** Only VIEWABLE is immediate. Other outcomes are settled after the ad. */
    public fun viewability(result: VastViewability): Boolean = target?.viewability(result) == true
}

/** Isolate integration failures from playback without logging a partner's parameters or exception message. */
@Suppress("TooGenericExceptionCaught")
private inline fun <T> adapterCall(call: () -> T): T? = try {
    call()
} catch (_: Exception) {
    VastLog.warning("Measurement callback failed")
    null
}

internal fun VastMeasurement?.readyCapabilities(): VastOmidCapabilities? = adapterCall {
    (this as? VastMeasurementV1)?.capabilities?.takeIf { capabilities ->
        capabilities.partnerName.isNotBlank() && capabilities.partnerVersion.isNotBlank() &&
            capabilities.supportedVendors.none { it.isBlank() || ',' in it }
    }
}

/** One instance for each active creative, never for an entire pod. */
internal class AdMeasurement(
    private val ad: VastAd,
    private var adapter: VastMeasurement?,
    private val send: (List<VastBeacon>) -> Unit,
) {
    val reporter = VastMeasurementReporter().also { it.target = this }
    private val extended: VastMeasurementV1? get() = adapter as? VastMeasurementV1
    private val selected = mutableSetOf<Int>()
    private val settled = mutableSetOf<Int>()
    private var shown = false
    private var finishing = false
    private var broken = false
    private var buffer = false
    private var volume: Float? = null
    private var pending: VastViewability? = null
    private var sentViewability = false
    private var surface = VastMeasurementSurface(null)
    private val pendingFailures = mutableMapOf<Int, NotExecutedReason>()

    val capabilities: VastOmidCapabilities? get() = if (broken) null else adapter.readyCapabilities()

    fun begin(initial: VastMeasurementSurface) {
        surface = initial
        val ready = capabilities
        val resources = ad.adVerifications.mapIndexedNotNull { index, verification ->
            val resource = verification.omidResource ?: return@mapIndexedNotNull null
            if (!ready.supports(verification.vendor)) return@mapIndexedNotNull null
            selected += index
            VastVerificationSelection(index, verification, resource)
        }
        val context = VastMeasurementContext(ad, initial.videoView, initial, reporter, resources)
        call { begin(context) }
    }

    private fun VastOmidCapabilities?.supports(vendor: String?) =
        this != null && (supportedVendors.isEmpty() || vendor in supportedVendors)

    fun changeSurface(next: VastMeasurementSurface) {
        if (surface == next) return
        val stateChanged = surface.playerState != next.playerState
        surface = next
        call { extended?.surfaceChanged(next) }
        if (stateChanged) media(VastMediaEvent.PlayerStateChange(next.playerState))
    }

    fun buffering(active: Boolean) {
        if (buffer == active) return
        buffer = active
        media(if (active) VastMediaEvent.BufferStart else VastMediaEvent.BufferFinish)
    }

    fun changeVolume(value: Float) {
        if (!value.isFinite()) return
        val level = value.coerceIn(0f, 1f)
        if (level == volume) return
        volume = level
        media(VastMediaEvent.VolumeChange(level))
    }

    fun event(kind: VastBeacon.Kind, duration: Double, muted: Boolean) {
        when (kind) {
            VastBeacon.Kind.Impression -> {
                shown = true
                record(VastMeasurementEvent.Impression)
                pendingFailures.forEach(::sendFailure)
                pendingFailures.clear()
                reportUnsupported()
            }
            is VastBeacon.Kind.Progress -> record(VastMeasurementEvent.Progress(kind.offset))
            VastBeacon.Kind.ClickTracking -> record(VastMeasurementEvent.Clicked)
            is VastBeacon.Kind.Error -> record(VastMeasurementEvent.Failed(kind.error))
            is VastBeacon.Kind.Tracking -> tracking(kind.event, duration, muted)
            else -> Unit
        }
    }

    private fun tracking(event: VastTrackingEvent, duration: Double, muted: Boolean) {
        when (event) {
            VastTrackingEvent.LOADED -> media(VastMediaEvent.Loaded)
            VastTrackingEvent.START -> record(VastMeasurementEvent.Start(duration, muted))
            VastTrackingEvent.FIRST_QUARTILE, VastTrackingEvent.MIDPOINT,
            VastTrackingEvent.THIRD_QUARTILE, VastTrackingEvent.COMPLETE -> record(VastMeasurementEvent.Quartile(event))
            VastTrackingEvent.PAUSE -> record(VastMeasurementEvent.Pause)
            VastTrackingEvent.RESUME -> record(VastMeasurementEvent.Resume)
            VastTrackingEvent.SKIP -> record(VastMeasurementEvent.Skipped)
            else -> Unit
        }
    }

    private fun record(event: VastMeasurementEvent) = call { record(event) }

    private fun media(event: VastMediaEvent) = call { extended?.record(event) }

    private fun call(action: VastMeasurement.() -> Unit) {
        val current = adapter ?: return
        if (!broken && !finishing && adapterCall { current.action() } == null) {
            broken = true
            reporter.target = null
        }
    }

    private fun reportUnsupported() {
        val ready = capabilities
        ad.adVerifications.forEachIndexed { index, verification ->
            if ((index !in selected || !ready.supports(verification.vendor)) && settled.add(index)) {
                sendFailure(index, NotExecutedReason.RESOURCE_NOT_SUPPORTED)
            }
        }
    }

    fun success(index: Int): Boolean = !broken && !finishing && index in selected && settled.add(index)

    fun failure(index: Int, reason: NotExecutedReason): Boolean {
        if (!success(index)) return false
        if (shown) sendFailure(index, reason) else pendingFailures[index] = reason
        return true
    }

    private fun sendFailure(index: Int, reason: NotExecutedReason) {
        send(ad.adVerifications[index].notExecutedTrackers.distinct().map {
            VastBeacon(VastBeacon.Kind.VerificationNotExecuted(reason), it, ad.id)
        })
    }

    fun viewability(result: VastViewability): Boolean {
        if (finishing || broken) return false
        if (!shown || pending != null) return false
        pending = result
        if (result == VastViewability.VIEWABLE) publishOutcome()
        return true
    }

    private fun publishOutcome() {
        if (!shown || sentViewability) return
        sentViewability = true
        val asked = ad.viewableImpression ?: return
        val (kind, urls) = when (pending ?: VastViewability.UNDETERMINED) {
            VastViewability.VIEWABLE -> VastBeacon.Kind.Viewable to asked.viewable
            VastViewability.NOT_VIEWABLE -> VastBeacon.Kind.NotViewable to asked.notViewable
            VastViewability.UNDETERMINED -> VastBeacon.Kind.ViewUndetermined to asked.viewUndetermined
        }
        send(urls.distinct().map { VastBeacon(kind, it, ad.id) })
    }

    fun finish() {
        if (finishing) return
        finishing = true
        reporter.target = null
        pendingFailures.clear()
        adapterCall { adapter?.finish() }
        publishOutcome()
        adapter = null
        surface = VastMeasurementSurface(null)
    }
}
