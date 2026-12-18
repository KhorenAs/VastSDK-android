package com.kinodaran.vast.kit

import android.content.Context
import android.net.Uri
import android.view.View
import androidx.core.app.OnPictureInPictureModeChangedProvider
import androidx.core.app.PictureInPictureModeChangedInfo
import androidx.core.util.Consumer
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.Player
import com.kinodaran.vast.core.VastAd
import com.kinodaran.vast.core.VastBeacon
import com.kinodaran.vast.core.VastError
import com.kinodaran.vast.core.VastException
import com.kinodaran.vast.core.VastMacroExpander
import com.kinodaran.vast.core.VastMediaLimits
import com.kinodaran.vast.core.VastPodScheduler
import com.kinodaran.vast.core.VastResourceLoader
import com.kinodaran.vast.core.VastTagResolver
import com.kinodaran.vast.core.VastTick
import com.kinodaran.vast.core.VastTrackingEngine
import com.kinodaran.vast.core.VastTrackingEvent
import com.kinodaran.vast.core.VastVerification
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.math.max

/**
 * Plays one VAST break inside a Media3 player and reports tracking.
 *
 * The break is inserted by [adsLoader], a Media3 `AdsLoader`: the host hands it
 * to its `DefaultMediaSourceFactory` and gives the content `MediaItem` an
 * `AdsConfiguration` whose tag is the ad server's URL. Media3 then plays the
 * creatives in the host's own player and timeline — the content buffer, its
 * position and `isPlayingAd` are all Media3's — and this session decides what
 * is reported and when.
 *
 * The session owns no UI. It publishes state as flows for the ad surface, and
 * forwards the same transitions to [listener]. Main thread only, as Media3's
 * own player is.
 *
 * Keep one session, and the player it is attached to, for the life of the
 * screen — across configuration changes too, in a `ViewModel` or an activity
 * that handles its own. Rebuilt on rotation, they restart the break, and the ad
 * server is sent the same impression twice.
 */
@Suppress("TooManyFunctions") // The SDK's facade: its API is its functions.
public class VastAdSession internal constructor(
    public val configuration: VastConfiguration,
    private val environment: Environment,
    dispatcher: CoroutineDispatcher,
) {

    public constructor(context: Context, configuration: VastConfiguration = VastConfiguration()) :
        this(configuration, Environment.of(context, configuration), Dispatchers.Main.immediate)

    /** What the session reads from the device, kept apart so a JVM test can supply it. */
    internal class Environment(
        val transport: VastBeaconTransport,
        val loader: VastResourceLoader,
        val appBundle: String?,
        /** Pixels of the screen, for media selection before a surface has been measured. */
        val screenSize: () -> VastMacroExpander.Size?,
        /** Monotonic seconds, for the stall watchdog. */
        val uptimeSeconds: () -> Double,
        /** A leanback device, where a transparent click layer can never take focus. */
        val isTelevision: Boolean = false,
        /** Whether the app is on screen. `null` in a test that does not care. */
        val appLifecycle: Lifecycle? = null,
        /** The media controls' name for an ad with no `<AdTitle>`, in the device's language. */
        val nowPlayingTitle: String = "Advertisement",
        val mediaDevice: MediaDevice? = null,
    ) {
        fun isAppVisible(): Boolean = appLifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) ?: true

        companion object {
            fun of(context: Context, configuration: VastConfiguration): Environment {
                return androidEnvironment(context, configuration)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // MARK: - Published state

    private val mutableState = MutableStateFlow<VastAdState>(VastAdState.Idle)
    public val state: StateFlow<VastAdState> = mutableState.asStateFlow()

    private val mutableCurrentAd = MutableStateFlow<VastAd?>(null)
    public val currentAd: StateFlow<VastAd?> = mutableCurrentAd.asStateFlow()

    private val mutableAdPosition = MutableStateFlow(VastAdPosition.SINGLE)
    public val adPosition: StateFlow<VastAdPosition> = mutableAdPosition.asStateFlow()

    private val mutableRemainingTime = MutableStateFlow(0.0)
    public val remainingTime: StateFlow<Double> = mutableRemainingTime.asStateFlow()

    private val mutableCanSkip = MutableStateFlow(false)

    /** `true` once `skipoffset` has elapsed on a skippable ad. */
    public val canSkip: StateFlow<Boolean> = mutableCanSkip.asStateFlow()

    private val mutableTimeUntilSkip = MutableStateFlow<Double?>(null)

    /** Seconds until the skip control unlocks; `null` when the ad is not skippable or already is. */
    public val timeUntilSkip: StateFlow<Double?> = mutableTimeUntilSkip.asStateFlow()

    /**
     * Whether the host is willing to draw the whole ad UI itself when a response
     * asks it to.
     *
     * `false`, the default, means the SDK draws its own UI whatever the response
     * says. That is deliberate: `<Extensions>` is vendor territory, and a vendor
     * key must not be able to take the §2.3 skip promise away from a host that
     * never agreed to honour it. Set it to `true` and a response carrying the
     * `uiSettings` UI-hidden key gets no SDK UI at all — skip included — for that
     * creative; the host must then provide its controls.
     */
    public val isHiddenUi: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Whether the ad on screen right now must be drawn by the host: the host allowed it *and* this response asked for it. */
    public val suppressesAdUi: Boolean get() = suppressesAdUi(mutableCurrentAd.value)

    /** Hidden UI hands the current creative's controls to the host. Otherwise the configured policy stands. */
    public val effectiveSkipPresentation: VastSkipPresentation get() = skipPresentation(mutableCurrentAd.value)

    /**
     * Whether the host's own transport controls should be offered right now.
     *
     * `false` for the length of a break, because an ad the viewer can scrub is an
     * ad the viewer can get past: VAST defines no attribute that would permit
     * seeking inside a linear creative.
     */
    public val permitsPlaybackControls: Boolean get() = mutableState.value.isOutsideBreak

    public var listener: VastAdSessionListener? = null

    /**
     * Third-party measurement, if anything is going to execute the ad's
     * `<AdVerifications>`. Set it before the break starts.
     *
     * Leaving this `null` is not a gap: the SDK then reports
     * `verificationNotExecuted` to every vendor that asked, which is the honest
     * answer and the whole reason the field is optional.
     */
    public var measurement: VastMeasurement? = null

    /** Disable both verification and viewability URLs if external reporting is prohibited. */
    public var measurementReportingEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) activeSlot?.let { closeMeasurement(it) }
        }

    /** Capture per creative. Old reporters cannot affect subsequent ads. */
    public val measurementReporter: VastMeasurementReporter? get() = activeSlot?.measurement?.reporter
    private val bindings = MeasurementBindings { activeSlot?.measurement?.changeSurface(it) }

    /** Bind the actual video view. Closing an old binding cannot remove a newer surface. */
    public fun bindMeasurementSurface(view: View?, controls: List<VastObstruction> = emptyList()): AutoCloseable =
        bindings.bind(view, controls)

    public fun notePlayerState(state: VastPlayerState) {
        bindings.setState(state)
    }

    private fun capabilities(slot: VastAdSlot?): VastOmidCapabilities? = when {
        !measurementReportingEnabled -> null
        slot != null -> slot.measurement?.capabilities
        else -> measurement.readyCapabilities()
    }

    /** The Media3 `AdsLoader` that inserts this session's break into the host's player. */
    public val adsLoader: VastAdsLoader = VastAdsLoader(this)

    private val resolver = VastTagResolver(
        loader = object : VastResourceLoader {
            override suspend fun loadVast(url: String, timeoutSeconds: Double): String {
                val ready = capabilities(null)
                val context = VastMacroExpander.Context(
                    verificationVendors = ready?.supportedVendors?.toList().orEmpty(),
                    omidPartner = ready?.partner, executesOmid = ready != null,
                )
                // Only expand measurement markers on tag and wrapper requests.
                // Other query bytes may be signed or carry host-only values.
                val target = REQUEST_MEASUREMENT.replace(url) { match ->
                    macros.expand("[" + match.groupValues[1] + "]", context)
                }
                return environment.loader.loadVast(target, timeoutSeconds)
            }
        },
        maxDepth = configuration.maxWrapperDepth,
        timeoutSeconds = configuration.wrapperTimeoutSeconds,
    )
    private val macros = VastMacroExpander()
    internal val media = MediaSelection(configuration, environment)
    // MARK: - The break in progress

    private var scheduler: VastPodScheduler? = null
    private var breakPlayer: VastBreakPlayer? = null
    private var activeSlot: VastAdSlot? = null
    private var tickJob: Job? = null
    private var lastOutcome: VastAdOutcome = VastAdOutcome.Failed(VastError.UNDEFINED)

    /** The last tick seen, so a beacon can report where the playhead was. */
    private var lastTick: VastTick? = null

    /**
     * `[TRANSACTIONID]` — one value for one break, so an ad server can tie a
     * break's beacons together. Regenerated per break: two breaks on one screen
     * are two transactions.
     */
    private var transactionId: String? = null

    /** The ad surface's size in pixels, as the surface last reported it. */
    private var surfaceSize: VastMacroExpander.Size? = null

    private val compliance = VastCompliance(this)

    /**
     * Why the ad is being held, as distinct from a pause anyone chose — so it is
     * neither reported nor shown as one. Two can overlap: the app leaving the
     * screen while the ad is held for the Picture in Picture window, say.
     */
    private val holds = mutableSetOf<Hold>()

    /**
     * Whether the session paused the player for a hold, and so owes it a
     * restart. A fact about the player rather than the creative: Media3's
     * player is shared, so a pause outlives the creative it was put on. Anyone
     * else starting the player settles it — see [notePlayback].
     */
    private var heldPlayback = false

    private enum class Hold { OFF_SCREEN, PICTURE_IN_PICTURE }

    /**
     * An ad nobody can see must not go on playing. AVFoundation stops decoding
     * when an app leaves the foreground; Media3 does not, so a break left running
     * behind the home screen earned quartiles from a viewer who was not there.
     * The session holds the ad instead, the way the system does on Apple
     * platforms: not a §3.14.1 `pause`, because nobody paused, and resumed on its
     * own when the app comes back.
     */
    private val appVisibility = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) = noteAppVisible(false)

        override fun onStart(owner: LifecycleOwner) = noteAppVisible(true)
    }

    init {
        environment.appLifecycle?.let { lifecycle -> scope.launch { lifecycle.addObserver(appVisibility) } }
    }

    internal fun noteAppVisible(visible: Boolean) {
        if (visible) release(Hold.OFF_SCREEN) else hold(Hold.OFF_SCREEN)
    }

    private fun hold(reason: Hold) {
        val slot = activeSlot ?: return
        if (slot.finished) return
        holds += reason
        val player = breakPlayer ?: return
        if (heldPlayback || mutableState.value != VastAdState.Playing || !player.wantsPlayback) return
        heldPlayback = true
        player.pause()
    }

    private fun release(reason: Hold) {
        holds -= reason
        if (holds.isNotEmpty() || !heldPlayback) return
        heldPlayback = false
        breakPlayer?.play()
    }

    // MARK: - Picture in Picture

    private val mutableInPictureInPicture = MutableStateFlow(false)

    /**
     * Whether the activity is in the Picture in Picture window, as the host
     * reported it — through [observePictureInPicture] or [notePictureInPicture].
     * The SDK has no other way to know, and does not guess.
     */
    public val isInPictureInPicture: StateFlow<Boolean> = mutableInPictureInPicture.asStateFlow()

    /**
     * Whether the host's own way into Picture in Picture should be offered right
     * now — its button, and `setAutoEnterEnabled`. False while a break runs under
     * [VastPictureInPicturePolicy.SUSPENDED], true the rest of the time.
     */
    public val permitsPictureInPicture: StateFlow<Boolean> = mutableState
        .map { state -> configuration.pictureInPicture != VastPictureInPicturePolicy.SUSPENDED || state.isOutsideBreak }
        .stateIn(scope, SharingStarted.Eagerly, true)

    /**
     * Keeps [isInPictureInPicture] current from the activity's own callbacks — any
     * `ComponentActivity` provides them. Close the result when the screen goes.
     */
    public fun observePictureInPicture(activity: OnPictureInPictureModeChangedProvider): AutoCloseable {
        val listener = Consumer<PictureInPictureModeChangedInfo> { notePictureInPicture(it.isInPictureInPictureMode) }
        activity.addOnPictureInPictureModeChangedListener(listener)
        return AutoCloseable { activity.removeOnPictureInPictureModeChangedListener(listener) }
    }

    /** The activity entered or left Picture in Picture. For a host that tracks it itself. */
    public fun notePictureInPicture(isActive: Boolean) {
        if (mutableInPictureInPicture.value == isActive) return
        mutableInPictureInPicture.value = isActive
        bindings.setPictureInPicture(isActive)
        listener?.onPictureInPictureChanged(isActive)
        applyPictureInPicturePolicy()
    }

    /**
     * Outside a break there is no ad to protect and no policy to apply: the window
     * is the host's own. Asked again when a creative starts, because a window that
     * was already open raises no callback of its own.
     */
    private fun applyPictureInPicturePolicy() {
        val active = mutableInPictureInPicture.value
        when (configuration.pictureInPicture) {
            VastPictureInPicturePolicy.ALLOWED -> if (active) activeSlot?.let { compliance.reportPictureInPictureUnreachableUi(it.ad) }
            VastPictureInPicturePolicy.PAUSES_AD -> if (active) pause() else resume()
            VastPictureInPicturePolicy.SUSPENDED -> if (active) hold(Hold.PICTURE_IN_PICTURE) else release(Hold.PICTURE_IN_PICTURE)
        }
    }

    // MARK: - Host actions

    /**
     * Skips the ad on screen.
     *
     * @throws VastSkipException when no ad is playing, the ad is not skippable, or
     *   `skipoffset` has not elapsed yet. Never silently ignores the request —
     *   playing a skippable ad without honouring its skip control violates §2.3.
     */
    public fun skip() {
        val slot = activeSlot ?: throw VastSkipException.NoActiveAd()
        if (!slot.ad.isSkippable) throw VastSkipException.NotSkippable()
        if (!mutableCanSkip.value) throw VastSkipException.NotYetAvailable(mutableTimeUntilSkip.value ?: 0.0)

        slot.skipped = true
        send(slot.engine.userDidSkip(), slot)
        endSlot(slot)
        breakPlayer?.skip(slot)
    }

    /**
     * Records a click on the creative.
     *
     * Fires every `<ClickTracking>` URI and returns the `<ClickThrough>`
     * destination. Opening it is the host's decision: only the host knows whether
     * that means a browser, a Custom Tab, or nothing at all on a TV.
     */
    public fun click(): String? {
        val slot = activeSlot ?: return null
        val destination = slot.ad.linear.clickThrough ?: return null
        slot.measurement?.event(VastBeacon.Kind.ClickTracking, slot.engine.duration, false)
        send(slot.ad.linear.clickTracking.map { VastBeacon(VastBeacon.Kind.ClickTracking, it, slot.ad.id) }, slot)
        breakPlayer?.onAdClicked()
        return destination
    }

    /**
     * Reports an interaction that opens nothing — `<CustomClick>` (§3.10.3).
     * Separate from [click] on purpose: real tags carry both, and firing one for
     * the other misreports both.
     */
    public fun reportCustomClick() {
        val slot = activeSlot ?: return
        send(slot.engine.reportCustomClick(), slot)
    }

    /**
     * Reports an event the SDK cannot observe for itself — mute, fullscreen and
     * the rest of §3.14.1's player operation metrics.
     *
     * Quartiles, `start` and `complete` are derived from observed playback and are
     * refused here, so a host cannot fabricate a billable event.
     */
    public fun report(event: VastTrackingEvent) {
        val slot = activeSlot ?: return
        when (event) {
            VastTrackingEvent.PLAYER_EXPAND, VastTrackingEvent.EXPAND -> notePlayerState(VastPlayerState.EXPANDED)
            VastTrackingEvent.FULLSCREEN -> notePlayerState(VastPlayerState.FULLSCREEN)
            VastTrackingEvent.PLAYER_COLLAPSE, VastTrackingEvent.COLLAPSE,
            VastTrackingEvent.EXIT_FULLSCREEN -> notePlayerState(VastPlayerState.NORMAL)
            else -> Unit
        }
        send(slot.engine.report(event), slot)
    }

    /** Pauses the ad on screen. Reported as §3.14.1 `pause` when the player confirms it. */
    public fun pause() {
        if (mutableState.value == VastAdState.Playing) breakPlayer?.pause()
    }

    /** Resumes an ad paused by [pause] or by the viewer. Reported as `resume`. */
    public fun resume() {
        if (mutableState.value == VastAdState.Paused) breakPlayer?.play()
    }

    /** Reports a vendor's resource as having failed to load — only measurement can know this. */
    public fun reportVerificationNotExecuted(
        verification: VastVerification,
        reason: VastVerification.NotExecutedReason = VastVerification.NotExecutedReason.RESOURCE_LOAD_ERROR,
    ) {
        val slot = activeSlot ?: return
        val index = slot.ad.adVerifications.indexOfFirst { it === verification }
        slot.measurement?.failure(index, reason)
    }

    /**
     * The ad surface was laid out. Called by `VastAdSurface`; a host drawing its
     * own surface calls it too. The size in pixels ranks media files and answers
     * `[PLAYERSIZE]`; in dp it decides whether a skip control fits.
     */
    public fun noteSurfaceSize(widthPixels: Int, heightPixels: Int, density: Float) {
        surfaceSize = if (widthPixels > 1 && heightPixels > 1) VastMacroExpander.Size(widthPixels, heightPixels) else null
        compliance.noteSurface(widthPixels / density, heightPixels / density)
    }

    /** The SDK's skip control was laid out at this size; only then does its real size exist. */
    public fun noteSkipControlSize(widthPixels: Int, heightPixels: Int, density: Float) {
        compliance.noteSkipControl(widthPixels / density, heightPixels / density)
    }

    /**
     * The player to give the host's `MediaSession` instead of the player itself,
     * so the notification, the lock screen and a headset cannot skip or speed up
     * the creative, and say what is playing while it does:
     *
     * ```kotlin
     * val mediaSession = MediaSession.Builder(context, session.forMediaSession(player)).build()
     * ```
     *
     * What it shows and locks is [VastConfiguration.nowPlaying].
     */
    public fun forMediaSession(player: Player): Player =
        VastMediaSessionPlayer(player, this, configuration.nowPlaying, environment.nowPlayingTitle)

    internal fun launchOnMain(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    // MARK: - Breaks on demand

    private val mutablePendingBreaks = MutableStateFlow(0)

    /** Breaks asked for with [insertBreak] that are waiting for the one before them. */
    public val pendingBreakCount: StateFlow<Int> = mutablePendingBreaks.asStateFlow()

    /**
     * Plays a break during the content: right away when the content is what is
     * playing, and after the break on screen when it is not. Several asked for at
     * once play one after another, in the order they were asked for.
     *
     * The break goes into the content's own timeline at the playhead, so the
     * content stops where it was and resumes from there, and
     * every rule a pre-roll keeps — skip, tracking, the media controls, the
     * window — holds for it the same way.
     *
     * @param adTag an ad server URL, or a response in hand from
     *   [VastAdsLoader.adTagUriForResponse].
     */
    public fun insertBreak(adTag: Uri) {
        adsLoader.insertBreak(adTag)
    }

    internal fun notePendingBreaks(count: Int) {
        mutablePendingBreaks.value = count
    }

    /** Ends the session: the break in progress, the player listener, and every coroutine. */
    public fun release() {
        stopTicking()
        activeSlot?.let { closeMeasurement(it) }
        bindings.clear()
        environment.appLifecycle?.removeObserver(appVisibility)
        adsLoader.release()
        scope.cancel()
        breakPlayer = null
        activeSlot = null
        scheduler = null
        resetPublishedAd()
        mutableState.value = VastAdState.Idle
    }

    // MARK: - Resolution (called by the loader)

    /**
     * Resolves the break's tag, giving up after the resolution budget. Calls
     * [onResolved] with the planned slots — empty when nothing will play — on the
     * main thread.
     */
    internal fun resolve(tag: VastAdTag, blocking: Boolean, onResolved: (List<VastAdSlot>) -> Unit): Job = scope.launch {
        // A pre-roll holds the content until it resolves, so the session is loading.
        // A break asked for during the content is not: the content plays on while
        // its response comes back, and nothing should look as though it stopped.
        media.begin()
        if (blocking) mutableState.value = VastAdState.Loading
        transactionId = UUID.randomUUID().toString()
        val ads = try {
            withResolutionBudget {
                when (tag) {
                    is VastAdTag.Url -> resolver.resolveTag(tag.url)
                    is VastAdTag.Xml -> resolver.resolveXml(tag.xml, tag.baseUrl)
                }
            }.ads
        } catch (failure: VastTagResolver.Failure) {
            // The wrappers traversed are owed an error request, sent without
            // waiting: the content is waiting on this break.
            send(failure.beacons, null)
            failBreak(failure.error, blocking)
            onResolved(emptyList())
            return@launch
        } catch (_: TimeoutCancellationException) {
            // No beacons: only the chain knows which URIs are owed, and cutting it
            // off from outside is exactly the case where it cannot say.
            failBreak(VastError.WRAPPER_TIMEOUT, blocking)
            onResolved(emptyList())
            return@launch
        }
        if (ads.isEmpty()) {
            failBreak(VastError.NO_VAST_RESPONSE_AFTER_WRAPPERS, blocking)
            onResolved(emptyList())
            return@launch
        }
        val scheduler = VastPodScheduler(ads)
        this@VastAdSession.scheduler = scheduler
        val slots = mutableListOf<VastAdSlot>()
        while (true) {
            val ad = scheduler.next() ?: break
            plan(ad, slots.size)?.let { slots += it } ?: substitute(slots.size)?.let { slots += it }
        }
        if (slots.isEmpty()) {
            if (blocking) finishBreak()
            onResolved(emptyList())
            return@launch
        }
        mutableAdPosition.value = VastAdPosition(1, slots.size)
        onResolved(slots)
    }

    /**
     * The whole response, not one hop: `wrapperTimeoutSeconds` already bounds a
     * single fetch, and five of those in series is long past the point where a
     * viewer stops believing an ad is coming.
     */
    private suspend fun <T> withResolutionBudget(work: suspend () -> T): T {
        val budget = configuration.resolutionTimeoutSeconds
        if (budget <= 0) return work()
        return withTimeout((budget * 1000).toLong()) { work() }
    }

    /**
     * What one ad needs before it can be put in the timeline: a creative this
     * player can decode, and — when it is skippable — somebody to draw the skip.
     * `null` when it cannot play; its `<Error>` URIs have then been told why.
     */
    private fun plan(ad: VastAd, index: Int): VastAdSlot? {
        // §2.3: "nor should the media player play the Skippable Ad as a Linear Ad
        // (without skip controls)". A host that cannot offer the control is told
        // to expect a trafficking error, not handed a compliance breach.
        if (ad.isSkippable && skipPresentation(ad) == VastSkipPresentation.UNSUPPORTED) {
            failUnplayed(ad, VastError.TRAFFICKING)
            return null
        }
        return try {
            media.plan(index, ad, surfaceSize)
        } catch (_: VastException) {
            failUnplayed(ad, VastError.NO_SUPPORTED_MEDIA_FILE)
            null
        }
    }

    /** §3.3.1: a failed pod member is replaced by an unplayed stand-alone ad, if the response had one. */
    internal fun substitute(index: Int): VastAdSlot? {
        val scheduler = scheduler ?: return null
        while (true) {
            val spare = scheduler.substituteForFailure() ?: return null
            plan(spare, index)?.let { return it }
        }
    }

    private fun failUnplayed(ad: VastAd, error: VastError) {
        lastOutcome = VastAdOutcome.Failed(error)
        val engine = VastTrackingEngine(ad)
        send(engine.fail(error), null, ad)
        listener?.onAdFailed(error, ad)
    }

    /** The tag could not even be read, so there is nothing to resolve and nobody's `<Error>` to tell. */
    internal fun resolveFailedBeforeLoading(error: VastError) {
        failBreak(error, blocking = true)
        finishBreak()
    }

    /**
     * The response produced no ad. A pre-roll that fails finishes the session's
     * state; a break asked for during the content leaves the state as the content
     * has it — only the listener hears, because nothing on screen changed.
     */
    private fun failBreak(error: VastError, blocking: Boolean) {
        if (blocking) {
            lastOutcome = VastAdOutcome.Failed(error)
            mutableState.value = VastAdState.Finished(lastOutcome)
        }
        listener?.onAdFailed(error, null)
    }

    // MARK: - Playback events (called by the loader)

    internal fun attach(player: VastBreakPlayer?) {
        breakPlayer = player
    }

    /** Preloading is not a measurement session. Queue readiness until this slot is active. */
    internal fun slotPrepared(slot: VastAdSlot) {
        if (slot.finished || slot.loadedReported) return
        slot.prepared = true
        if (activeSlot !== slot) return
        slot.loadedReported = true
        send(slot.engine.creativeDidLoad(), slot)
    }

    internal fun firstFrame(slot: VastAdSlot) {
        if (slot !== activeSlot || slot.finished || slot.rendered) return
        slotPrepared(slot)
        slot.rendered = true
        send(slot.engine.firstFrameRendered(), slot)
    }

    private fun beginMeasurement(slot: VastAdSlot) {
        slot.engine.bindPlayer { kind ->
            slot.measurement?.event(kind, slot.engine.duration, lastTick?.isMuted ?: false)
        }
        if (measurementReportingEnabled) {
            val owner = AdMeasurement(slot.ad, measurement) { results ->
                if (measurementReportingEnabled && activeSlot === slot) send(results, slot)
            }
            slot.measurement = owner
            owner.begin(bindings.surface)
        }
        if (slot.prepared) slotPrepared(slot)
    }

    internal fun closeMeasurement(slot: VastAdSlot) {
        slot.measurement?.finish()
        slot.measurement = null
    }

    /** Media3 could not prepare the creative. */
    internal fun slotFailed(slot: VastAdSlot, error: VastError) {
        if (slot.finished) return
        if (activeSlot === slot) stopTicking()
        send(slot.engine.fail(error), slot)
        slot.finished = true
        val outcome = VastAdOutcome.Failed(error)
        slot.outcome = outcome
        lastOutcome = outcome
        listener?.onAdFailed(error, slot.ad)
        if (activeSlot === slot) {
            // A hold's reasons belong to the creative they were put on, however it
            // ended: the next one is held again if they still stand. The pause
            // itself stays owed — Media3's player is shared, so the next creative
            // or the content inherits it, and dropping the debt here would leave
            // that one paused for good when the viewer came back. Only the
            // creative on screen: Media3 prepares the next one while this one
            // plays, and that one can fail first.
            holds.clear()
            listener?.onAdFinished(slot.ad, outcome)
            closeMeasurement(slot)
            activeSlot = null
        }
    }

    /** The player is now showing this creative. */
    internal fun slotStarted(slot: VastAdSlot, total: Int, clock: VastClock) {
        if (slot.finished) return
        val resumed = slot.awaitingReplacement
        slot.awaitingReplacement = false
        if (activeSlot === slot) {
            // A host clock may bind to the physical period on collection. Restart only
            // that sampling job. The existing creative, engine and OM session stay live.
            if (resumed) {
                stopTicking()
                startTicking(slot, clock)
            }
            return
        }
        activeSlot?.let { closeMeasurement(it) }
        activeSlot = slot
        compliance.reset()
        mutableCurrentAd.value = slot.ad
        mutableAdPosition.value = VastAdPosition(slot.index + 1, total)
        mutableCanSkip.value = false
        mutableTimeUntilSkip.value = slot.ad.linear.resolvedSkipOffset()
        // Seeded from <Duration> so the overlay reads the creative's length while
        // it buffers, instead of showing 0s.
        mutableRemainingTime.value = slot.ad.linear.duration
        lastTick = null

        mutableState.value = VastAdState.Playing
        compliance.verifyClickPath(slot.ad)
        // Before the impression: a measurement session has to exist for the
        // impression it is being asked to attest to.
        beginMeasurement(slot)
        listener?.onAdStarted(slot.ad, mutableAdPosition.value)
        if (!environment.isAppVisible()) hold(Hold.OFF_SCREEN)
        if (mutableInPictureInPicture.value) applyPictureInPicturePolicy()

        startTicking(slot, clock)
    }

    private fun startTicking(slot: VastAdSlot, clock: VastClock) {
        val activeClock = configuration.clock ?: clock
        slot.clock = activeClock
        var lastAdvance = environment.uptimeSeconds()
        var lastPosition = -1.0
        tickJob = scope.launch {
            activeClock.ticks().collect { tick ->
                if (activeSlot !== slot || slot.finished || slot.awaitingReplacement) return@collect
                lastTick = tick
                send(slot.engine.advance(tick), slot)
                update(tick, slot.ad)

                val now = environment.uptimeSeconds()
                val player = breakPlayer
                if (tick.adTime > lastPosition + ADVANCE_EPSILON_SECONDS) {
                    lastPosition = tick.adTime
                    lastAdvance = now
                } else if (player == null || !player.wantsPlayback) {
                    // Paused, or held by the system: the playhead is meant to be
                    // still, so the clock for "stuck" does not run. Without this a
                    // viewer who paused for longer than the stall timeout had the ad
                    // written off as unplayable.
                    lastAdvance = now
                } else if (now - lastAdvance > STALL_TIMEOUT_SECONDS) {
                    stall(slot)
                    return@collect
                }

                if (slot.engine.isFinished) stopTicking()
            }
        }
    }

    /**
     * The player left this creative. `naturally` is the creative playing to its
     * end, which is the authoritative signal that it is over — watch time alone
     * cannot be trusted for this, because stalls are excluded from it by design.
     */
    internal fun slotLeft(slot: VastAdSlot, naturally: Boolean) {
        if (slot.finished) {
            if (activeSlot === slot) activeSlot = null
            return
        }
        stopTicking()
        // A creative left by anything but its own end — the host seeking out of it,
        // or replacing the media — is not ours to account for any more (405).
        val beacons = if (naturally) slot.engine.playbackDidReachEnd() else slot.engine.fail(VastError.MEDIA_FILE_DISPLAY_PROBLEM)
        send(beacons, slot)
        endSlot(slot)
    }

    /** Every slot is over and the content is back. */
    internal fun breakEnded() {
        stopTicking()
        activeSlot?.let { if (!it.finished) slotLeft(it, naturally = false) }
        finishBreak()
    }

    /**
     * The player started or stopped. A stop the session did not cause is still a
     * pause the ad server is owed (§3.14.1) — the viewer's own control, a
     * notification button, losing audio focus. Media3 does not resume after a
     * permanent loss of focus, so unlike AVFoundation's system pauses these are
     * real pauses, and reported as such.
     */
    internal fun notePlayback(wantsPlayback: Boolean) {
        // A start the session did not make — [release] settles its own debt
        // before it plays — is the viewer's or the host's: the player is no
        // longer paused on the session's account, so it owes no restart, and the
        // next hold has to pause it again. Left owed, a creative that failed
        // while held let the next break's ad play unheld behind the home screen.
        if (wantsPlayback) heldPlayback = false
        val slot = activeSlot ?: return
        if (slot.finished || heldPlayback) return
        if (wantsPlayback) {
            if (mutableState.value != VastAdState.Paused) return
            send(slot.engine.report(VastTrackingEvent.RESUME), slot)
            mutableState.value = VastAdState.Playing
            return
        }
        if (mutableState.value != VastAdState.Playing) return
        // Media3 reports an end-of-item stop separately. A user pause must
        // still be resumable while the final fraction of the creative plays.
        if (slot.engine.isFinished) return
        send(slot.engine.report(VastTrackingEvent.PAUSE), slot)
        mutableState.value = VastAdState.Paused
    }

    /** A stall is not an end-of-item callback, even in the last few frames. */
    private fun stall(slot: VastAdSlot) {
        stopTicking()
        send(slot.engine.playbackDidStall(), slot)
        slot.failure = VastError.MEDIA_FILE_TIMEOUT
        listener?.onAdFailed(VastError.MEDIA_FILE_TIMEOUT, slot.ad)
        endSlot(slot)
        breakPlayer?.abandon(slot)
    }

    private fun endSlot(slot: VastAdSlot) {
        if (slot.finished) return
        stopTicking()
        // A hold belongs to the creative it was put on: the next one starts clean
        // and is held again only if the reason still stands.
        holds.clear()
        heldPlayback = false
        slot.finished = true
        val outcome = outcomeFor(slot)
        slot.outcome = outcome
        lastOutcome = outcome
        // Exactly once per `begin`, whatever the outcome: a measurement session
        // left open counts against the vendor, not against us.
        closeMeasurement(slot)
        listener?.onAdFinished(slot.ad, outcome)
        if (activeSlot === slot) activeSlot = null
    }

    /**
     * A skip beats everything, then a failure the session decided; otherwise the
     * creative counts as completed only if the engine actually finished it.
     */
    private fun outcomeFor(slot: VastAdSlot): VastAdOutcome {
        if (slot.skipped) return VastAdOutcome.Skipped
        slot.failure?.let { return VastAdOutcome.Failed(it) }
        val engine = slot.engine
        if (!engine.isFinished) return VastAdOutcome.Failed(VastError.MEDIA_FILE_TIMEOUT)
        return if (engine.completed) {
            VastAdOutcome.Completed
        } else {
            VastAdOutcome.Failed(VastError.MEDIA_FILE_DISPLAY_PROBLEM)
        }
    }

    private fun finishBreak() {
        mutableState.value = VastAdState.Finished(lastOutcome)
        scheduler = null
        activeSlot = null
        resetPublishedAd()
        listener?.onAllAdsFinished()
    }

    private fun resetPublishedAd() {
        mutableCurrentAd.value = null
        mutableCanSkip.value = false
        mutableTimeUntilSkip.value = null
        mutableRemainingTime.value = 0.0
        lastTick = null
    }

    private fun stopTicking() {
        tickJob?.cancel()
        tickJob = null
        activeSlot?.clock?.stop()
    }

    /** Publishes the state the ad surface and the listener render from. */
    private fun update(tick: VastTick, ad: VastAd) {
        val duration = tick.duration ?: ad.linear.duration
        mutableRemainingTime.value = max(0.0, duration - tick.adTime)
        listener?.onAdProgress(ad, tick.adTime, duration)

        val unlockAt = ad.linear.resolvedSkipOffset()
        if (unlockAt == null) {
            mutableTimeUntilSkip.value = null
            return
        }
        val remainingUntilSkip = max(0.0, unlockAt - tick.adTime)
        mutableTimeUntilSkip.value = if (remainingUntilSkip > 0) remainingUntilSkip else null

        if (remainingUntilSkip <= 0 && !mutableCanSkip.value) {
            mutableCanSkip.value = true
            compliance.verifySkipSurface(ad)
            listener?.onSkipAvailable(ad)
        }
    }

    // MARK: - Policy

    internal fun suppressesAdUi(ad: VastAd?): Boolean = isHiddenUi.value && ad?.isUiHidden == true

    internal fun skipPresentation(ad: VastAd?): VastSkipPresentation {
        val drawnBySdk = configuration.skipPresentation == VastSkipPresentation.SDK
        return if (suppressesAdUi(ad) && drawnBySdk) VastSkipPresentation.HOST else configuration.skipPresentation
    }

    internal val isTelevision: Boolean get() = environment.isTelevision

    internal val currentSlot: VastAdSlot? get() = activeSlot

    // MARK: - Beacons

    /**
     * Hands beacons to the transport without waiting for them.
     *
     * Never awaited: a beacon is a request to somebody else's server, and
     * awaiting it would let one slow tracking host freeze the countdown and the
     * skip control. Macros are substituted here rather than where each beacon is
     * created, because the values they need belong to the session — and doing it
     * in one place is what stops a `[ERRORCODE]` going out as literal text.
     */
    private fun send(beacons: List<VastBeacon>, slot: VastAdSlot?, ad: VastAd? = slot?.ad) {
        if (beacons.isEmpty()) return
        notifyListener(beacons, ad)
        val expanded = beacons.map { expandMacros(it, slot) }
        val transport = environment.transport
        DELIVERY.launch { transport.fire(expanded) }
    }

    /** Beacon observers hear only actual URL dispatches. */
    private fun notifyListener(beacons: List<VastBeacon>, ad: VastAd?) {
        val listener = listener ?: return
        var last: VastBeacon.Kind? = null
        for (beacon in beacons) {
            // Three `<Impression>` URLs are three beacons and one impression.
            if (beacon.kind == last) continue
            last = beacon.kind
            listener.onReported(beacon.kind, ad)
        }
    }

    private fun expandMacros(beacon: VastBeacon, slot: VastAdSlot?): VastBeacon {
        val kind = beacon.kind
        val ready = capabilities(slot)
        val context = VastMacroExpander.Context(
            // Only an error beacon carries a code, and it is the code for *this*
            // failure. `[REASON]` works the same way.
            errorCode = (kind as? VastBeacon.Kind.Error)?.error,
            verificationNotExecutedReason = (kind as? VastBeacon.Kind.VerificationNotExecuted)?.reason,
            adPlayhead = lastTick?.adTime,
            assetUri = slot?.mediaFile?.url,
            playerSize = surfaceSize,
            isMuted = lastTick?.isMuted,
            appBundle = environment.appBundle,
            verificationVendors = ready?.supportedVendors?.toList().orEmpty(),
            omidPartner = ready?.partner,
            host = configuration.macroValues,
            mediaMimeType = slot?.mediaFile?.mimeType,
            transactionId = transactionId,
            executesOmid = ready != null,
        )
        return beacon.copy(url = macros.expandUrl(beacon.url, context))
    }

    internal companion object {
        /**
         * How long the playhead may sit still, while the player claims to be
         * playing, before the creative is written off as unplayable (402).
         */
        const val STALL_TIMEOUT_SECONDS: Double = 10.0

        /** Less than this between ticks is the playhead sitting still, not moving. */
        const val ADVANCE_EPSILON_SECONDS: Double = 0.01

        private val REQUEST_MEASUREMENT = Regex(
            """(?:\[|%5[bB])(OMIDPARTNER|VERIFICATIONVENDORS|APIFRAMEWORKS|REASON)(?:\]|%5[dD])""",
        )

        /**
         * Beacons outlive the session that sent them: a screen closing the moment
         * an ad completes must not take the `complete` request down with it.
         */
        @Suppress("InjectDispatcher") // Process-wide, and on I/O whatever the host runs on.
        private val DELIVERY = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    }
}

/** The tag a break was asked to play, as the content's `AdsConfiguration` named it. */
internal sealed interface VastAdTag {
    data class Url(val url: String) : VastAdTag

    /** A response already in hand, handed over as a `data:` URI. */
    data class Xml(val xml: String, val baseUrl: String?) : VastAdTag
}

/** One ad given a place in the timeline. */
internal class VastAdSlot(
    val index: Int,
    val ad: VastAd,
    var mediaFile: VastAd.MediaFile,
    val engine: VastTrackingEngine,
) {
    // Media3 cannot replace an already attempted URL. The logical creative, engine and
    // measurement stay the same even when the next physical media period is added.
    val alternatives = ArrayDeque<VastAd.MediaFile>()
    var mediaIndex = index
    var limits: VastMediaLimits? = null
    var loadStarted: Double? = null
    var attemptDeadline: Double? = null
    var pausedSince: Double? = null
    var awaitingReplacement = false

    fun retry(nextIndex: Int, remainingMs: Long): Boolean {
        if (finished || rendered || pendingFrame) return false
        if (remainingMs <= 0 || engine.isFinished) return false
        mediaFile = alternatives.removeFirstOrNull() ?: return false
        mediaIndex = nextIndex
        attemptDeadline = null
        prepared = false
        awaitingReplacement = true
        return true
    }

    var measurement: AdMeasurement? = null
    var prepared = false
    var rendered = false
    var pendingFrame = false
    var loadedReported = false
    var skipped = false
    var finished = false
    var outcome: VastAdOutcome? = null

    /** Why the creative ended, when the session decided it rather than the engine — a stall. */
    var failure: VastError? = null
    var clock: VastClock? = null

    /** Where the slot's ad group sits in the content period, set when it is given one. */
    var groupTimeUs: Long = 0
}

/** What the session needs from whatever is actually playing the break. */
internal interface VastBreakPlayer {
    /** Whether the player is trying to play — false while paused by anyone. */
    val wantsPlayback: Boolean

    fun skip(slot: VastAdSlot)

    /** The creative stalled for good; move on without it. */
    fun abandon(slot: VastAdSlot)

    fun pause()

    fun play()

    fun onAdClicked()
}

/** `.loading` counts as inside: the break takes the controls a moment early, which is the safe direction. */
internal val VastAdState.isOutsideBreak: Boolean
    get() = when (this) {
        VastAdState.Loading, VastAdState.Playing, VastAdState.Paused -> false
        VastAdState.Idle, is VastAdState.Finished -> true
    }
