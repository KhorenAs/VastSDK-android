package com.kinodaran.vast.demo

import com.kinodaran.vast.kit.VastMeasurementContext
import com.kinodaran.vast.kit.VastMeasurementEvent
import com.kinodaran.vast.kit.VastMeasurementSurface
import com.kinodaran.vast.kit.VastMeasurementV1
import com.kinodaran.vast.kit.VastMediaEvent

/**
 * A local event observer. Keep the default null capabilities because the demo runs no OMID code.
 * Log only playback facts. The token, verification parameters and URLs stay out of the log.
 */
internal class MockMeasurementAdapter(private val display: (String) -> Unit) : VastMeasurementV1 {
    override fun begin(context: VastMeasurementContext) {
        display("begin (${context.selected.size} selected)")
        surfaceChanged(context.surface)
    }

    override fun record(event: VastMeasurementEvent) = display(event.toString())

    override fun record(event: VastMediaEvent) = display(event.toString())

    override fun surfaceChanged(surface: VastMeasurementSurface) {
        display("${surface.playerState} (view attached = ${surface.videoView != null}, controls = ${surface.obstructions.size})")
    }

    override fun finish() = display("finish")
}
