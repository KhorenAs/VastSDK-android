package com.kinodaran.vast.kit

import android.view.View

/** Surface replacement is scoped to a registration, including during a PiP transition. */
internal class MeasurementBindings(private val changed: (VastMeasurementSurface) -> Unit) {
    private var binding: Any? = null
    private var base = VastMeasurementSurface(null)
    private var pip = false
    val surface: VastMeasurementSurface
        get() = if (pip) VastMeasurementSurface(base.videoView, emptyList(), VastPlayerState.PICTURE_IN_PICTURE) else base

    fun bind(view: View?, controls: List<VastObstruction>): AutoCloseable {
        val key = Any()
        binding = key
        base = base.copy(videoView = view, obstructions = controls.filter { it.view !== view }.distinctBy { it.view })
        changed(surface)
        return AutoCloseable { if (binding === key) clear() }
    }

    fun setState(state: VastPlayerState) {
        base = base.copy(playerState = state)
        changed(surface)
    }

    fun setPictureInPicture(active: Boolean) {
        pip = active
        changed(surface)
    }

    fun clear() {
        binding = null
        base = VastMeasurementSurface(null, playerState = base.playerState)
        changed(surface)
    }
}
