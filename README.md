# VastSDK for Android

A native VAST 4.3 linear-video ad SDK for Android phones, tablets and TVs. No
Google IMA, no VPAID, no WebView.

It is the Android counterpart of [VastSDK-apple](https://github.com/KhorenAs/VastSDK-apple)
and behaves the same way: the two share the specification, the test fixtures
and every behavioural decision, and every VASTCoreTests suite of the Apple SDK is
ported here against the same files. Where Android needs something Apple
platforms do not — or the reverse — this README says so.

4.3 is what it implements; 2.0, 3.0 and every 4.x **parse through the same
version-tolerant path**, because real ad servers still send them. An element the
SDK does not know is skipped rather than rejected; the only document it refuses
outright is a pre-3.0 one, which gets VAST error 102.

## Modules

```
vast-core     pure Kotlin/JVM: parser, wrapper chains, macros, tracking — no android.*
vast-kit      session, Media3 ad insertion, beacon delivery, lifecycle — no UI
vast-compose  the ad surface, in Compose
demo          phone and TV app with the Apple demos' scenarios
```

### Installing

`vast-compose` includes `vast-kit` and `vast-core`. Version 0.3.0 adds
[media selection and fallback](#media-selection). When upgrading from 0.1.x,
also read the [measurement and migration guide](MEASUREMENT.md).
The release workflow targets GitHub Packages and JitPack. Maven Central
availability depends on the separate publication step.

**Maven Central** — nothing to add but the dependency, once the first release is
there ([PUBLISHING.md](PUBLISHING.md)):

```kotlin
implementation("com.kinodaran.vast:vast-compose:0.3.0")
```

**GitHub Packages** — the same coordinates. GitHub asks for a token with
`read:packages` even for a public package:

```kotlin
// settings.gradle.kts, in dependencyResolutionManagement.repositories
maven("https://maven.pkg.github.com/KhorenAs/VastSDK-android") {
    credentials {
        username = providers.gradleProperty("gpr.user").get()
        password = providers.gradleProperty("gpr.token").get()
    }
}
```

**JitPack** — no token, JitPack's names:

```kotlin
// settings.gradle.kts, in dependencyResolutionManagement.repositories
maven("https://jitpack.io")

// build.gradle.kts
implementation("com.github.KhorenAs.VastSDK-android:vast-compose:v0.3.0")
```

Requirements: Android 7.0 (API 24) · Media3 1.11 · Jetpack Compose · Kotlin 2.4.
The SDK brings no Google Play services and no HTTP client of its own.

## Playing a break

The break goes into the host's own Media3 player, the way `media3-exoplayer-ima`
puts an IMA break there: `VastAdsLoader` is a Media3 `AdsLoader`, and the content
`MediaItem` names the ad tag.

```kotlin
val session = VastAdSession(context)

val player = ExoPlayer.Builder(context)
    .setMediaSourceFactory(DefaultMediaSourceFactory(context).withVastAds(session))
    .build()
session.adsLoader.setPlayer(player)

player.setMediaItem(
    MediaItem.Builder()
        .setUri(contentUri)
        .setAdsConfiguration(MediaItem.AdsConfiguration.Builder(adTagUri).build())
        .build(),
)
player.prepare()
player.play()
```

The tag is a pre-roll. It is resolved when the content is prepared — Wrapper
chain and all — and the content waits for it, no longer than
`resolutionTimeoutSeconds`. Media3 then plays the pod in front of the content and
returns to it; the session reports impression, quartiles, progress, skip, click
and errors, with the §6 macros expanded.

A response already in hand goes in as a `data:` URI:

```kotlin
.setAdsConfiguration(MediaItem.AdsConfiguration.Builder(VastAdsLoader.adTagUriForResponse(xml)).build())
```

**Keep one session and one player for the life of the screen** — across
configuration changes too, in a `ViewModel` or an activity that handles its own.
Rebuilt on rotation, they restart the break and send its impression twice.

### Breaks on demand

```kotlin
session.insertBreak(adTagUri)
```

Plays a break during the content: right away when the content is playing, after
the break on screen when one is. Several asked for at once play in order;
`pendingBreakCount` says how many are waiting. The content stops where it was and
resumes from there. Content the player cannot seek in — a live stream without a
window — holds an inserted break until the viewer next seeks, which is Media3's
rule.

## Media selection

Existing host calls continue to work without configuration. The default policy
tries a supported DASH manifest, then HLS, then a progressive MP4. It can use
other supported video containers if needed. The following example sets the
optional limits for one session.

```kotlin
import com.kinodaran.vast.core.VastDataSaverMode
import com.kinodaran.vast.core.VastMediaResolution
import com.kinodaran.vast.core.VastMediaSelectionPolicy
import com.kinodaran.vast.kit.VastAdSession
import com.kinodaran.vast.kit.VastConfiguration

val policy = VastMediaSelectionPolicy(
    preferAdaptiveStreaming = true,
    automaticBandwidthDetection = true,
    maximumBitrate = 3000, // kbps, default null
    maximumResolution = VastMediaResolution(1920, 1080), // pixels, default null
    enableFallback = true,
    maximumFallbackAttempts = 2,
    dataSaver = VastDataSaverMode.AUTO,
)
val session = VastAdSession(context, VastConfiguration(mediaSelectionPolicy = policy))
```

For an inline player, call `session.noteSurfaceSize(widthPx, heightPx, density)`
with its actual laid-out bounds before `prepare()` and on resize. Compose also
updates the session when its surface is laid out. Selection uses the reported
pixels, then a known player surface, then display metrics or a final 1280×720
fallback. Density converts skip-control bounds to dp. Media selection uses pixels.

- Setting `preferAdaptiveStreaming = false` puts MP4 first. Each format gets
  one initial choice before repeated formats. The selector ranks by pixel
  fit and aspect ratio, prefers HTTPS for similar renditions and preserves
  response order for ties. The device filters declared video codecs when it
  can identify them and enumerate decoders. Missing metadata stays eligible.
- Automatic detection uses 80% of a recent passive Media3 transfer estimate
  from this player. It expires after 30 seconds and never sends speed probes.
  Without a sample, pixel fit and configured limits still apply.
- `AUTO` uses Android Data Saver when available. `ON` always prefers up to
  1,500 kbps and 854×480 pixels, or 480×854 in portrait. `OFF` disables this
  preference. A single playable file may exceed a soft preference.
- Explicit maxima exclude progressive files with a known size or declared
  bitrate above them. Adaptive manifest metadata can describe many variants,
  so track limits are applied through Media3 during the ad. Selection depends
  on the available tracks and player support. Stricter host limits remain in
  effect. At the end of the break, the SDK restores each limit it applied and
  preserves any track preferences the host changed during the ad.
- The default allows two additional distinct URLs within the same creative.
  The first attempt shares `resolutionTimeoutSeconds` (10 seconds by default)
  with wrapper resolution and remaining candidates. Zero disables that budget.
  An alternative keeps the same pod position, tracking engine and measurement
  session. No file switch occurs after a rendered frame or an impression.
  User pauses and playback holds suspend the startup budget. The normal stall
  watchdog still applies during playback.
- A prepare error can advance within the existing ad group. A fatal pre-frame
  decoder or network error, or a stalled first segment, can require preparing
  the ads source again. The SDK only does this for a single-item ExoPlayer,
  while the same player, source and content are still attached or recoverable.
  This protects a host playlist from being replaced. A host handling
  `onPlayerError` should allow the loader's queued recovery to run before
  tearing down the player, and check for a remaining player error.

## The ad UI

```kotlin
Box {
    ContentFrame(player)          // media3-ui-compose
    VastAdSurface(session)
}
```

The surface draws the badge, the countdown, the skip control and the click
layer. Two of those are requirements, not decoration: a skippable ad must be
offered a skip control (§2.3), and the ad must be clickable (§3.10.1). Every
element is still replaceable:

```kotlin
VastAdSurface(
    session,
    skipButton = { timeUntilSkip -> MySkip(timeUntilSkip) },
    adBadge = { position -> MyBadge(position) },
    countdown = { remaining -> MyCountdown(remaining) },
    onClickThrough = { url -> openInCustomTab(url) },
)
```

A replaced skip control is still wrapped in a focusable, clickable button and
measured, so one that draws nothing is reported through
`onSkipControlUnavailable` rather than silently leaving a skippable ad
unskippable. The surface raises its own `zIndex`, so a sibling declared after it
cannot bury the control by accident. Strings ship in English and Armenian.

Who draws the skip control is `skipPresentation`: `SDK` (the default), `HOST` —
the host reads `canSkip` and `timeUntilSkip` and calls `skip()` — or `UNSUPPORTED`,
which refuses a skippable ad with error 200 rather than playing it without one.
A response carrying the `uiSettings` UI-hidden key hands the whole UI to the host,
but only when the host has set `isHiddenUi`: a vendor key cannot take the §2.3
promise away from a host that never agreed to keep it.

## What the session holds the line on

- **No seeking, no speed-up.** Media3 refuses seeks while an ad plays. The
  session plays the creative at 1× and gives the content its own speed back.
- **Nothing unwatched.** Leaving the app holds the ad and coming back resumes it
  — not reported as a pause, because nobody paused. Media3 keeps decoding in the
  background; an ad behind the home screen would otherwise earn quartiles.
- **The system's media controls.** Give the host's `MediaSession` the session's
  wrapper, and the notification, the lock screen, a headset and a TV remote
  cannot skip to the next item or change speed during the break, and name the ad
  while it plays:

  ```kotlin
  MediaSession.Builder(context, session.forMediaSession(player)).build()
  ```

- **Picture in Picture.** `pictureInPicture` is `ALLOWED` (the default),
  `PAUSES_AD` or `SUSPENDED`. Report the window with
  `session.observePictureInPicture(activity)`, and gate the host's own way in —
  its button and `setAutoEnterEnabled` — on `permitsPictureInPicture`. Android's
  window shows the whole activity but takes no touches, so the surface keeps the
  badge and countdown there and drops the skip control and click layer. Not
  every device has the window — most televisions do not — so offer it only where
  `PackageManager.FEATURE_PICTURE_IN_PICTURE` is present.

## Television

On a leanback device the surface does not draw a click layer — a transparent
layer under a D-pad can never take focus — and the session says so through
`onClickThroughUnavailable` if the host left `clickPresentation` on `SURFACE`. Use
`HOST` with a focusable control of your own, or `DISABLED` to opt out knowingly.
The skip control takes focus when it unlocks and draws a ring that reads from
across a room; a remote's play and pause reach the ad through the media session.

## Knowing what was reported

```kotlin
session.listener = object : VastAdSessionListener {
    override fun onReported(kind: VastBeacon.Kind, ad: VastAd?) { /* … */ }
}
```

Called once per distinct kind, in the order the beacons went out, whether or not
the network accepted them. A response with three `<Impression>` URLs is three
beacons and one impression. The state is also published as flows — `state`,
`currentAd`, `adPosition`, `remainingTime`, `canSkip`, `timeUntilSkip`.

## Measurement

Set `session.measurement` before loading the ad tag. Implement
[`VastMeasurementV1`](MEASUREMENT.md) for the playback timeline, real video
view and controls, per-ad verification reports and viewability results.
Playback events arrive even when the VAST response contains no tracking URLs.
The demo's [MockMeasurementAdapter](demo/src/main/kotlin/com/kinodaran/vast/demo/MockMeasurementAdapter.kt)
logs them alongside the actual beacon dispatches.

The SDK parses `<AdVerifications>` and ships no OM SDK or vendor scripts.
Without a ready adapter, a shown ad reports `verificationNotExecuted` with
reason 2. Without a host visibility result it reports `ViewUndetermined` at
the end. Set `session.measurementReportingEnabled = false` to suppress both.
See the [integration guide](MEASUREMENT.md) for lifecycle, macros and migration.

## Delivery and privacy

Verification and viewability outcomes get a single delivery attempt. For other
beacons, `HttpURLConnection` retries a 5xx, skips retries for a 4xx, and what
fails is kept in an app-private retry queue and sent again on a later flush,
across launches. Retries are rationed: one batch of at most 50, at most every 30
seconds per process, and a beacon that fails five of them is let go. An ad blocker
or a DNS filter turns every tracker it knows into one that never answers;
unrationed, that backlog went out again with every new beacon. A host with its
own HTTP stack supplies a `VastBeaconTransport`.
The SDK collects nothing of its own; [PRIVACY.md](PRIVACY.md) has what leaves the
device, what is stored, and what to put in the Data safety form.

## Building

```bash
./gradlew build      # every module: unit tests, lint, detekt, vast-core's API check
./gradlew :vast-core:test
./gradlew :vast-core:updateKotlinAbi   # after a deliberate public API change
./gradlew publishToMavenLocal
```

detekt's settings are in [config/detekt/detekt.yml](config/detekt/detekt.yml), which
lists only what differs from detekt's defaults, each with its reason. A rule that
does not fit one place is suppressed there, with the reason beside it, rather than
switched off for every file.

The build runs on JDK 25, the one [gradle/gradle-daemon-jvm.properties](gradle/gradle-daemon-jvm.properties)
names — Android Studio's bundled JDK, and CI's. Gradle downloads it on a machine
without it. From a terminal, Android Studio's will do:

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
```

The `vast-kit` tests run whole breaks in a real ExoPlayer under Robolectric.
[GO-LIVE.md](GO-LIVE.md) lists what is still open before this serves real ads.

## Known issues

**Media3 1.11.1 holds a released ExoPlayer for its stuck-playing timeout** — 10
seconds on a device, 30 on an emulator — and with it everything the player
references, the session among them. `StuckPlayerDetector.release()` clears its
messages before removing its listener, and removing a listener delivers the
events still pending, which posts a fresh timeout. It lets go on its own. A
LeakCanary run that watches a released session sooner than that reports it as
retained, so the demo's debug build waits the timeout out first.

## License

MIT — see [LICENSE](LICENSE).
