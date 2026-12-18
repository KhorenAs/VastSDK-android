package com.kinodaran.vast.kit

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import com.kinodaran.vast.core.VastMacroExpander
import com.kinodaran.vast.kit.VastAdSession.Environment

internal fun androidEnvironment(context: Context, configuration: VastConfiguration): Environment {
    val application = context.applicationContext
    val transport = configuration.transport ?: VastHttpTransport(VastBeaconQueue.shared(application))
    return Environment(
        transport = transport,
        loader = configuration.loader ?: VastHttpLoader(),
        appBundle = application.packageName,
        mediaDevice = AndroidMediaDevice(application),
        screenSize = {
            val metrics = application.resources.displayMetrics
            VastMacroExpander.Size(metrics.widthPixels, metrics.heightPixels)
        },
        uptimeSeconds = { android.os.SystemClock.elapsedRealtime() / 1000.0 },
        isTelevision = application.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK),
        appLifecycle = ProcessLifecycleOwner.get().lifecycle,
        nowPlayingTitle = application.getString(R.string.vast_nowplaying_title),
    )
}
