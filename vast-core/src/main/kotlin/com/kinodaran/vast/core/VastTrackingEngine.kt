package com.kinodaran.vast.core

import kotlin.math.max
import kotlin.math.min

/**
 * Decides which beacons a playback session owes, from a stream of ticks.
 *
 * Pure and deterministic: no IO, no player, no wall-clock reads of its own. Feed
 * it a tick sequence and it returns the beacons — which is exactly how the seek
 * and asset-swap rules are tested.
 *
 * Not thread-safe; a session drives one engine from one thread.
 */
public class VastTrackingEngine(
    private val ad: VastAd,
    /** Pins the duration; the player's reported figure is then ignored. */
    duration: Double? = null,
    /**
     * Whether something is going to execute the ad's verification resources.
     *
     * The engine cannot know this — running verification code means an Open
     * Measurement integration, which lives above this layer — so it is stated by
     * whoever built the engine. When nothing will run them, the vendors are owed
     * `verificationNotExecuted` rather than silence.
     */
    private val measurementWillRun: Boolean = false,
) {

    /**
     * Starts from `<Duration>` and is replaced by the player's own figure as soon
     * as one is available: the declared value is advisory, and quartiles computed
     * against the wrong length land in the wrong places.
     */
    public var duration: Double = duration ?: ad.linear.duration
        private set

    /**
     * How far into the creative the viewer has actually got, in seconds.
     *
     * A high-water mark over *covered* timeline, which is the distinction §3.14.1
     * is really drawing with "played continuously": buffering does not skip any
     * of the creative, whereas seeking does.
     *
     * - A stall leaves the playhead where it was; when it resumes, the next
     *   position is still contiguous, so coverage continues.
     * - A forward seek lands beyond what wall-clock time could account for, so it
     *   never extends coverage — and cannot afterwards, because the mark only
     *   moves within reach of where it already was.
     */
    public var watched: Double = 0.0
        private set

    public var isFinished: Boolean = false
        private set

    /** Contiguous coverage and a real end, independent of tracking URLs. */
    public var completed: Boolean = false
        private set

    private var observer: ((VastBeacon.Kind) -> Unit)? = null
    private var seenFrame = false
    private var skippedAhead = false

    /**
     * Bind before playback for explicit first-frame and end signals. The caller owns verification
     * and viewability outcomes. Logical events are emitted before looking up any URL.
     */
    public fun bindPlayer(onEvent: (VastBeacon.Kind) -> Unit) {
        check(observer == null && !firedImpression && !isFinished)
        observer = onEvent
    }

    /** A decoded frame reached the ad surface. A paused first frame is not a start. */
    public fun firstFrameRendered(): List<VastBeacon> {
        if (isFinished || seenFrame) return emptyList()
        seenFrame = true
        return impressionIfNeeded()
    }

    /** Explicit player discontinuity, including seeks shorter than the sampling tolerance. */
    public fun noteForwardSeek() {
        skippedAhead = true
    }

    private val fired = mutableSetOf<VastTrackingEvent>()
    private val firedProgress = mutableSetOf<Int>()
    private var firedImpression = false
    private var previous: VastTick? = null

    /** True when the caller pinned the duration, in which case reported values are ignored. */
    private val durationIsPinned = duration != null

    // MARK: - Input

    public fun advance(tick: VastTick): List<VastBeacon> {
        if (isFinished) return emptyList()

        // The host replaced the player item mid-ad. Nothing after this point can
        // be attributed to our creative, so stop and report.
        if (!tick.itemIsOurs) return fail(VastError.MEDIA_FILE_DISPLAY_PROBLEM)

        val beacons = mutableListOf<VastBeacon>()
        try {
            val reported = tick.duration
            if (!durationIsPinned && reported != null && reported > 0) {
                duration = reported
            }

            if (observer != null && !seenFrame) return emptyList()
            if (tick.rate == 1f && !skippedAhead) {
                beacons += impressionIfNeeded()
                beacons += fire(VastTrackingEvent.START)
                advanceWatched(tick)
            }

            beacons += quartileBeacons()
            beacons += progressBeacons()

            // Bound players report the actual end. Standalone clocks must reach full duration.
            val reachedEnd = duration > 0 && watched >= duration
            if (observer == null && reachedEnd && !skippedAhead) {
                beacons += finish()
            }
        } finally {
            previous = tick
        }
        return beacons
    }

    /**
     * The creative is ready and playback is about to begin (§3.14.1 `loaded`).
     *
     * Not host-reportable, and not derivable from a tick either — readiness is
     * something only whoever loaded the media knows.
     */
    public fun creativeDidLoad(): List<VastBeacon> {
        if (isFinished) return emptyList()
        return fire(VastTrackingEvent.LOADED)
    }

    /**
     * The player reported that the item played to its end.
     *
     * This is the authoritative end of the creative. Accumulated watch time cannot
     * be used on its own: every buffering stall is excluded from it by design, so
     * on a stuttering connection the threshold is never reached and the ad would
     * hang on its last frame forever.
     *
     * `complete` still requires the creative to have actually been watched
     * through — reaching the end by seeking is not completion (§3.14.1).
     */
    public fun playbackDidReachEnd(): List<VastBeacon> {
        if (isFinished) return emptyList()
        val beacons = progressBeacons().toMutableList()
        // The 200 ms clock can miss the final 10% of a two-second ad. Accept that last
        // sample only after a real end, with continuous coverage through all quartiles.
        val covered = duration > 0 && watched >= duration * QUARTILES.last().first && duration - watched <= SELF_COMPLETION_MARGIN
        if (covered && !skippedAhead && firedImpression) {
            beacons += finish()
        } else {
            beacons += fail(VastError.MEDIA_FILE_DISPLAY_PROBLEM)
        }
        return beacons
    }

    /** A stall never establishes the end of the creative. */
    public fun playbackDidStall(): List<VastBeacon> = fail(VastError.MEDIA_FILE_TIMEOUT)

    public fun userDidSkip(): List<VastBeacon> {
        if (isFinished) return emptyList()
        isFinished = true
        // A skipped ad may still owe progress beacons that its watched time
        // already earned (§3.14.1), so those are emitted before `skip`.
        return progressBeacons() + fire(VastTrackingEvent.SKIP) + viewabilityUndetermined()
    }

    /**
     * Reports a player-operation event the engine cannot observe from ticks —
     * mute, pause, fullscreen and friends (§3.14.1 "Player Operation Metrics").
     *
     * Quartile and lifecycle events are derived from playback instead and are not
     * accepted here, so a host cannot fabricate a billable impression.
     */
    public fun report(event: VastTrackingEvent): List<VastBeacon> {
        if (isFinished || !event.isHostReportable) return emptyList()
        return fire(event)
    }

    public fun fail(error: VastError): List<VastBeacon> {
        if (isFinished) return emptyList()
        isFinished = true
        observer?.invoke(VastBeacon.Kind.Error(error))
        return ad.errors.map { VastBeacon(VastBeacon.Kind.Error(error), it, ad.id) } + viewabilityUndetermined()
    }

    /** `<CustomClick>` — an interaction the host saw and the engine cannot. */
    public fun reportCustomClick(): List<VastBeacon> {
        if (isFinished) return emptyList()
        return ad.linear.customClicks.map { VastBeacon(VastBeacon.Kind.CustomClick, it, ad.id) }
    }

    // MARK: - Rules

    /**
     * Extends coverage to this tick's position when the position is within reach
     * of the mark — that is, when elapsed wall-clock time at the current rate
     * could plausibly have carried the playhead there.
     *
     * A rewind lands below the mark and leaves it untouched. A forward seek lands
     * above what elapsed time allows and is refused, permanently: the mark can
     * only ever advance from where it already is, so no later tick can smuggle
     * the skipped span back in.
     */
    private fun advanceWatched(tick: VastTick) {
        val previous = previous
        if (previous == null) {
            watched = max(watched, min(tick.adTime, SEEK_TOLERANCE))
            return
        }
        val elapsed = max(0.0, tick.wallClock - previous.wallClock) * tick.rate.toDouble()
        // A jump from 97% to the end in a few milliseconds must not look like a final clock sample.
        val tolerance = if (duration - tick.adTime <= SELF_COMPLETION_MARGIN) SELF_COMPLETION_MARGIN else SEEK_TOLERANCE
        val reachable = watched + elapsed + tolerance
        if (tick.adTime > reachable) {
            skippedAhead = true
            return
        }
        watched = max(watched, tick.adTime)
    }

    private fun impressionIfNeeded(): List<VastBeacon> {
        val beacons = mutableListOf<VastBeacon>()
        if (!firedImpression) {
            firedImpression = true
            observer?.invoke(VastBeacon.Kind.Impression)
            beacons += ad.impressions.map { VastBeacon(VastBeacon.Kind.Impression, it, ad.id) }
            // Reported with the impression, not later: the vendor is deciding right
            // now whether this session counts as measured.
            if (observer == null) beacons += verificationsNotExecuted()
            beacons += fire(VastTrackingEvent.CREATIVE_VIEW)
        }
        return beacons
    }

    /**
     * One beacon per tracker of every vendor whose code will not run.
     *
     * Reason 3 (`RESOURCE_LOAD_ERROR`) never originates here — only whoever tried
     * to load a resource can report that, and by definition nothing tried.
     */
    private fun verificationsNotExecuted(): List<VastBeacon> {
        if (measurementWillRun) return emptyList()
        return ad.adVerifications.flatMap { verification ->
            val reason = if (verification.omidResource == null) {
                VastVerification.NotExecutedReason.RESOURCE_NOT_SUPPORTED
            } else {
                VastVerification.NotExecutedReason.NOT_EXECUTED
            }
            verification.notExecutedTrackers.distinct().map { VastBeacon(VastBeacon.Kind.VerificationNotExecuted(reason), it, ad.id) }
        }
    }

    /**
     * The only viewability outcome this player can honestly claim.
     *
     * §3.6 offers three, and a player with no viewability measurement can report
     * exactly one of them. Sending nothing at all is the tempting option and the
     * wrong one: an unmeasured impression left silent is counted as measured by
     * whoever asked.
     */
    private fun viewabilityUndetermined(): List<VastBeacon> {
        if (observer != null || measurementWillRun || !firedImpression) return emptyList()
        val asked = ad.viewableImpression ?: return emptyList()
        return asked.viewUndetermined.distinct().map { VastBeacon(VastBeacon.Kind.ViewUndetermined, it, ad.id) }
    }

    private fun quartileBeacons(): List<VastBeacon> {
        if (duration <= 0) return emptyList()
        val progress = watched / duration
        val beacons = mutableListOf<VastBeacon>()
        for ((fraction, event) in QUARTILES) if (progress >= fraction) beacons += fire(event)
        return beacons
    }

    private fun progressBeacons(): List<VastBeacon> {
        val beacons = mutableListOf<VastBeacon>()
        if (!firedImpression) return emptyList()
        val notified = mutableSetOf<Double>()
        ad.linear.progressEvents.forEachIndexed { index, event ->
            val offset = event.offset.seconds(duration)
            if (watched < offset || index in firedProgress) return@forEachIndexed
            firedProgress += index
            if (notified.add(offset)) observer?.invoke(VastBeacon.Kind.Progress(offset))
            beacons += VastBeacon(VastBeacon.Kind.Progress(offset), event.url, ad.id)
        }
        return beacons
    }

    private fun finish(): List<VastBeacon> {
        isFinished = true
        completed = true
        return fire(VastTrackingEvent.COMPLETE) + viewabilityUndetermined()
    }

    /** Emits an event's URIs at most once when the event is once-only. */
    private fun fire(event: VastTrackingEvent): List<VastBeacon> {
        if (event.isOnce && !fired.add(event)) return emptyList()
        observer?.invoke(VastBeacon.Kind.Tracking(event))
        return event.equivalents
            .flatMap { ad.linear.trackingEvents[it].orEmpty() }
            .map { VastBeacon(VastBeacon.Kind.Tracking(event), it, ad.id) }
    }

    public companion object {
        /** Where each quartile falls, as a fraction of the creative, in the order they fire. */
        private val QUARTILES = listOf(
            0.25 to VastTrackingEvent.FIRST_QUARTILE,
            0.50 to VastTrackingEvent.MIDPOINT,
            0.75 to VastTrackingEvent.THIRD_QUARTILE,
        )

        /**
         * A jump larger than this, relative to what elapsed wall-clock allows, is
         * treated as a seek rather than playback.
         */
        public const val SEEK_TOLERANCE: Double = 0.75

        /** Legacy ratio retained for source compatibility. Player completion requires an end callback. */
        public const val COMPLETION_THRESHOLD: Double = 0.97

        /** Maximum unsampled tail accepted only on a natural end callback. */
        public const val SELF_COMPLETION_MARGIN: Double = 0.25
    }
}
