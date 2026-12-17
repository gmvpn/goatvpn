package com.goatvpn.app.engine

/**
 * Thin JNI facade for the isolated libXray C-shared runtime.
 *
 * This deliberately exposes only libXray's versioned Invoke JSON API.
 * DNS and socket-protection callbacks are not implemented by this facade yet;
 * callers must not replace the existing LibXray AAR path until those contracts
 * have been migrated and verified.
 */
object NativeXrayBridge {
    init {
        System.loadLibrary("Xray")
        System.loadLibrary("xray_jni")
    }

    @JvmStatic
    external fun invokeNative(requestJson: String): String
}
