package com.goatvpn.app.engine

/**
 * Implemented by the Android service that owns socket protection.
 * Calls arrive from native Go runtime threads and must be thread-safe.
 */
fun interface NativeXrayProtectCallback {
    fun protectFd(fd: Long): Boolean
}

/**
 * JNI facade for the isolated libXray C-shared runtime.
 *
 * This API deliberately mirrors the Android-only libXray controls needed by
 * GoatVPN. The native library must be loaded only in an Xray-owned process,
 * never in the process hosting sing-box's independent Go runtime.
 */
object NativeXrayBridge {
    init {
        System.loadLibrary("Xray")
        System.loadLibrary("xray_jni")
    }

    @JvmStatic
    external fun invokeNative(requestJson: String): String

    @JvmStatic
    external fun registerProtectCallback(callback: NativeXrayProtectCallback)

    /** Returns an empty string on success, otherwise an error message. */
    @JvmStatic
    external fun setDnsNative(server: String): String

    @JvmStatic
    external fun resetDnsNative()

    @JvmStatic
    external fun clearProtectCallbackNative()

    fun setDns(server: String) {
        require(server.isNotBlank()) { "DNS endpoint must not be blank" }
        val error = setDnsNative(server)
        check(error.isEmpty()) { error }
    }

    fun resetDns() = resetDnsNative()

    fun clearProtectCallback() = clearProtectCallbackNative()
}
