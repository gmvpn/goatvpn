package com.gmvpn.probe

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Mirrors Hiddify Next Android's process-wide Go runtime initialization. */
internal object HiddifyProbeCoreEnvironment {
    private const val TAG = "HiddifyProbeEnvironment"
    private val initialized = AtomicBoolean(false)

    fun initialize() {
        if (!initialized.compareAndSet(false, true)) return
        System.setProperty("GODEBUG", "efence=1,stacktraceback=2")
        System.setProperty("GOGC", "off")
        Log.i(TAG, "Hiddify Go runtime environment initialized")
    }
}
