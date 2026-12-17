package com.kinodaran.vast.kit

import android.view.View
import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastError
import com.kinodaran.vast.core.VastTrackingEvent
import com.kinodaran.vast.core.VastVerification

/**
 * Where third-party measurement plugs in.
 *
 * The SDK parses `<AdVerifications>` and never executes it: running a vendor's
 * code means the IAB Open Measurement SDK, which is licensed separately, ships
 * as its own binary, and brings a WebView with it. None of that belongs in this
 * library — so this interface is the seam, and an implementation lives outside.
 *
 * Implement [VastMeasurementV1] to declare readiness, receive surface changes
 * and listen for buffering, volume and player state changes. The basic interface
 * remains usable by observers that do not provide verification.
 *
 * Called on the main thread.
 */
public interface VastMeasurement {

    /** One ad is about to be shown. Called before the impression. */
    public fun begin(context: VastMeasurementContext)

    /** Playback reached something a measurement vendor cares about. */
    public fun record(event: VastMeasurementEvent)

    /** The ad is over, by any route. Called exactly once per [begin]. */
    public fun finish()

    /** Legacy metadata. Only [VastMeasurementV1.capabilities] advertises execution. */
    public val omidPartner: String? get() = null
}

/** What an implementation needs to open a measurement session. */
public class VastMeasurementContext @JvmOverloads constructor(
    public val ad: VastAd,
    /** The view the creative is shown in, when the SDK knows it. */
    public val adView: View?,
    public val surface: VastMeasurementSurface = VastMeasurementSurface(adView),
    public val reporter: VastMeasurementReporter = VastMeasurementReporter(),
    public val selected: List<VastVerificationSelection> = emptyList(),
) {
    /** Unique even when a vendor repeats the same ad ID in one pod. */
    public val token: String get() = reporter.token
    public val verifications: List<VastVerification> get() = ad.adVerifications
}

/**
 * Modelled as one sealed type rather than a method per event so that the
 * *sequence* can be asserted in a test. Measurement integrations fail on order
 * far more often than on any single call.
 */
public sealed interface VastMeasurementEvent {
    public data object Impression : VastMeasurementEvent

    public data class Start(val duration: Double, val isMuted: Boolean) : VastMeasurementEvent

    /** `FIRST_QUARTILE`, `MIDPOINT`, `THIRD_QUARTILE` or `COMPLETE`. */
    public data class Quartile(val event: VastTrackingEvent) : VastMeasurementEvent

    public data class Progress(val offset: Double) : VastMeasurementEvent

    public data object Pause : VastMeasurementEvent

    public data object Resume : VastMeasurementEvent

    public data object Skipped : VastMeasurementEvent

    public data object Clicked : VastMeasurementEvent

    public data class Failed(val error: VastError) : VastMeasurementEvent
}

/** Optional extension. The original [VastMeasurementEvent] remains exhaustive for existing observers. */
public interface VastMeasurementV1 : VastMeasurement {
    /** Non-null only when the adapter can actually run OMID. Checked before each request and at playback. */
    public val capabilities: VastOmidCapabilities? get() = null

    public fun record(event: VastMediaEvent)
    public fun surfaceChanged(surface: VastMeasurementSurface) {}
}

/**
 * The supported vendor set comes from the host. An empty set leaves selection unrestricted
 * and sends no vendor list. Return null capabilities when the adapter cannot execute OMID.
 */
public class VastOmidCapabilities(
    public val partnerName: String,
    public val partnerVersion: String,
    public val supportedVendors: Set<String>,
) {
    internal val partner: String get() = "$partnerName/$partnerVersion"
}

public class VastVerificationSelection internal constructor(
    /** Position in this creative's flattened verification list, not the vendor name. */
    public val index: Int,
    public val verification: VastVerification,
    public val resource: VastVerification.Resource,
)

public enum class VastPlayerState { NORMAL, FULLSCREEN, EXPANDED, MINIMIZED, PICTURE_IN_PICTURE }

public sealed interface VastMediaEvent {
    public data object Loaded : VastMediaEvent
    public data object BufferStart : VastMediaEvent
    public data object BufferFinish : VastMediaEvent
    public data class VolumeChange(val volume: Float) : VastMediaEvent
    public data class PlayerStateChange(val state: VastPlayerState) : VastMediaEvent
}

public enum class VastViewability { VIEWABLE, NOT_VIEWABLE, UNDETERMINED }

public enum class VastObstructionPurpose { VIDEO_CONTROLS, CLOSE_AD, NOT_VISIBLE, OTHER }

/** Register real control views individually. Never designate the window or whole overlay as friendly. */
public data class VastObstruction(
    val view: View,
    val purpose: VastObstructionPurpose,
    val reason: String? = null,
)

public data class VastMeasurementSurface(
    val videoView: View?,
    val obstructions: List<VastObstruction> = emptyList(),
    val playerState: VastPlayerState = VastPlayerState.NORMAL,
)
