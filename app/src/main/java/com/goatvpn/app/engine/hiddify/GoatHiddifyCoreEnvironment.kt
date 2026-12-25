package com.goatvpn.app.engine.hiddify

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mirrors Hiddify Next Android's process-wide Go runtime initialization.
 *
 * Hiddify applies these properties in BoxService.initialize() before the first
 * call into its gomobile Core. Keep this before SetRuntimeOptions, Setup,
 * ParseConfig, or Start in every process that embeds libhiddifycore.
 */
internal object GoatHiddifyCoreEnvironment {
    private const val TAG = "GoatHiddifyEnvironment"
    private val initialized = AtomicBoolean(false)

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return

        // Exact process properties used by Hiddify Next Android.
        System.setProperty("GODEBUG", "efence=1,stacktraceback=2")
        System.setProperty("GOGC", "off")

        Log.i(
            TAG,
            "Hiddify Go runtime environment initialized " +
                "GODEBUG=efence=1,stacktraceback=2 GOGC=off"
        )
    }
}
