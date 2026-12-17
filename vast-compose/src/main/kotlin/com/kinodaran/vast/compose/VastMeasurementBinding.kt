package com.kinodaran.vast.compose

import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.kinodaran.vast.kit.VastAdSession
import com.kinodaran.vast.kit.VastObstruction

/**
 * Pass the actual SurfaceView, TextureView or the player-sized AndroidView that hosts video.
 * Never use LocalView.current for a screen-wide Compose root. Supply a new controls list
 * when visible control views change. The binding is removed when this leaves composition.
 */
@Composable
public fun VastMeasurementBinding(
    session: VastAdSession,
    videoView: View?,
    controls: List<VastObstruction> = emptyList(),
) {
    DisposableEffect(session, videoView, controls) {
        val binding = session.bindMeasurementSurface(videoView, controls)
        onDispose { binding.close() }
    }
}
