# Measuring a linear ad on Android

The public SDK handles VAST, Media3 playback and URL dispatch. A host supplies
its measurement implementation and decides when it may run. No OM SDK,
verification JavaScript or account configuration ships in this library.

The [demo adapter](demo/src/main/kotlin/com/kinodaran/vast/demo/MockMeasurementAdapter.kt)
shows the callbacks in the player log. It never advertises OMID, executes a
script or claims viewability. The demo uses a Compose renderer without a
view handle. A production host should expose its dedicated video view as below.

## Configure the session before the first tag request

Use one adapter per active session. Configure it on the main thread before
preparing the player, including for a URL that leads to wrappers.

```kotlin
val session = VastAdSession(context, VastConfiguration()).apply {
    measurementReportingEnabled = allowsMeasurement
    measurement = adapter  // a VastMeasurementV1
}
```

- Implement the original `begin`, `record(VastMeasurementEvent)` and `finish`
  plus `record(VastMediaEvent)` and `surfaceChanged` for V1.
- Leave `capabilities` null until your integration can run OMID. When ready,
  expose `VastOmidCapabilities(partnerName, partnerVersion, supportedVendors)`.
  The getter should be fast and current. A nonempty set restricts selection
  to those keys. An empty set allows any eligible resource and advertises
  no vendor list. Use null when execution is unavailable.
- Set `measurementReportingEnabled = false` if policy prohibits measurement.
  This prevents new measurement sessions and result URLs, clears the current
  reporter and finishes an open adapter. Enabling it again takes effect for
  the next creative. Ordinary VAST tracking continues. Previously dispatched
  requests cannot be withdrawn.
- Call `session.release()` when disposing the player. The session finishes each
  started adapter once, including skip, failure, cancellation and release.
  Keep callbacks short and clean up the adapter's own jobs and view references
  in `finish()`. Exceptions in the adapter disable its event processing for
  that creative while playback continues.

## Bind the view and controls

Use the actual video `SurfaceView`, `TextureView` or a dedicated video-sized
Android view. Register only eligible controls, each with its own view.

```kotlin
val controls = listOf(VastObstruction(skipButton, VastObstructionPurpose.CLOSE_AD))
val binding = session.bindMeasurementSurface(videoView, controls)
val pictureInPicture = session.observePictureInPicture(activity)
session.notePlayerState(VastPlayerState.FULLSCREEN) // when the state changes

// When these views and the activity observer are disposed
binding.close()
pictureInPicture.close()
```

The adapter gets the initial `context.surface` and each subsequent replacement
via `surfaceChanged`. Replace the binding when controls change or the renderer
moves. Closing an older binding leaves the new one in place. PiP removes
controls during the transition and restores the latest binding on exit.

In Compose, pass a real view from the host renderer, for example the view
provided by an `AndroidView` factory. Change the list when controls change.

```kotlin
Box {
    // The host renders video here.
    VastAdSurface(session)
    VastMeasurementBinding(session, videoView, controls)
}
```

The binding follows the composition and closes on disposal. A screen-wide
Compose root or transparent overlay would measure the wrong area. Compose
nodes without their own Android view cannot be registered individually.
Use a null view when unavailable and report unknown visibility if measurement
has gaps. An impression, a view reference or a fullscreen transition alone
does not prove visibility.

## Follow the creative

`begin(context)` starts one creative, including each member of a pod. The
context contains the ad, a unique `token`, a scoped `reporter`, and the selected
verifiers. Keep the reporter captured at begin for asynchronous work. Return
to the main thread and call that original object even if two ads share IDs
or vendor keys. Stale, duplicate and unsupported reports return `false`.

| Signal | Meaning |
| --- | --- |
| `Loaded` | Media readiness, deferred until the creative is active |
| `Impression`, `Start` | First rendered ad frame, followed by normal playback |
| `Quartile` | 25%, 50%, 75%, then `COMPLETE` only on a natural end with contiguous playback |
| `Pause`, `Resume` | Player pause and resume, separate from `BufferStart` and `BufferFinish` |
| `VolumeChange`, `PlayerStateChange` | Player volume in 0–1 and changes including PiP |
| `Clicked` | Click-through with a destination. Custom clicks remain separate |
| `Skipped`, `Failed` | Skip or playback error before finish |

The adapter receives one event whether VAST supplies zero, one or many
tracking URLs. `onReported` remains a beacon observer. A 97% tick alone,
a seek to the end or a stall cannot produce a completion. A real end can
account for an unsampled tail of up to 250 ms after the final quartile.

## Return verification and viewability results

Use `context.selected` for eligible HTTPS OMID JavaScript. Each entry includes
the original verification, resource and index in `context.verifications`.
Keep parameters opaque. Report only observed outcomes for that entry.

```kotlin
val reporter = context.reporter
val index = selection.index

// On confirmed execution
reporter.executed(index)

// Alternatively, on a known resource load failure
reporter.notExecuted(index, VastVerification.NotExecutedReason.RESOURCE_LOAD_ERROR)
```

The first report settles the entry. The SDK holds early failures until
impression and discards them if the ad never renders. The default transport
makes one attempt per distinct verification URL for that entry and per
distinct result URL. Custom transports should preserve this behavior.

| VAST `[REASON]` | Meaning |
| --- | --- |
| 1 | Publisher explicitly rejected the resource, reported as `RESOURCE_REJECTED` |
| 2 | No ready adapter, unsupported vendor or no usable resource. Handled automatically |
| 3 | The adapter tried to load the selected resource and observed a failure or timeout |

For viewability, the first result after impression wins. Use the same reporter
or capture `session.measurementReporter` for a host visibility observer.
Call `reporter.viewability(VastViewability.VIEWABLE)` once the host confirms
its threshold. Use `NOT_VIEWABLE` only when a completed observation supports
it. Send that decision before the creative finishes. A missing result defaults
to `UNDETERMINED`. Positive URLs dispatch immediately, negative or unknown
URLs at close. No impression means no viewability result.

## Request values and migration

The initial tag, wrappers and tracking URLs use the current capabilities.
`[OMIDPARTNER]` carries the encoded partner name/version pair, `[APIFRAMEWORKS]`
is 7 for a ready OMID adapter and `[VERIFICATIONVENDORS]` lists separately
encoded supported keys joined by commas. Unknown values become `-1`.
`[REASON]` is populated only for verification failures. Custom macros cannot
override these four fields.

Existing `VastMeasurement` observers keep their original event type and
lifecycle. The legacy `omidPartner` property alone no longer advertises
readiness. Migrate execution adapters to V1 and report failures through the
scoped reporter. Add `Viewable` and `NotViewable` to exhaustive switches on
`VastBeacon.Kind`, and `RESOURCE_REJECTED` for `NotExecutedReason`. Use the
enum's `code` for wire values. Legacy `NOT_EXECUTED` maps to unsupported (2).

See the [VAST 4.3 specification](https://iabtechlab.com/wp-content/uploads/2022/09/VAST_4.3.pdf)
for verification and tracking semantics. Run `./gradlew build` to exercise
the scripted timeline, Media3 regressions and local delivery tests.
