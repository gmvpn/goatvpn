package com.goatvpn.app.engine.hiddify

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.goatvpn.app.BuildConfig
import com.hiddify.core.SetupOptions
import java.io.File

/**
 * Builds the exact SetupOptions contract used by the pinned Hiddify Android host.
 *
 * Mode OLD (0) deliberately disables the optional gRPC server: GoatVPN talks
 * to the core through the in-process FFI and does not need a localhost RPC port.
 * The three directories mirror Hiddify Android's storage separation.
 */
internal object GoatHiddifySetupOptions {
    const val MODE_OLD = 0

    fun create(context: Context, storageNamespace: String? = null): SetupOptions {
        val appContext = context.applicationContext
        val baseRoot = appContext.filesDir
        val workingRoot = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val tempRoot = appContext.cacheDir
        val namespace = storageNamespace?.trim()?.takeIf { it.isNotEmpty() }
        val baseDir = namespace?.let { File(baseRoot, it) } ?: baseRoot
        val workingDir = namespace?.let { File(workingRoot, it) } ?: workingRoot
        val tempDir = namespace?.let { File(tempRoot, it) } ?: tempRoot

        listOf(baseDir, workingDir, tempDir).distinctBy { it.absolutePath }.forEach { directory ->
            check(directory.exists() || directory.mkdirs()) {
                "Unable to create Hiddify Core directory: ${directory.absolutePath}"
            }
            check(directory.isDirectory && directory.canWrite()) {
                "Hiddify Core directory is not writable: ${directory.absolutePath}"
            }
        }

        val activityManager =
            appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memoryInfo)
        val totalMemory = memoryInfo.totalMem.coerceAtLeast(0L)
        val lowMemory = activityManager?.isLowRamDevice == true ||
            (totalMemory in 1 until LOW_MEMORY_TOTAL_BYTES)

        val versionCode = runCatching {
            val packageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode.toString()
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toString()
            }
        }.getOrDefault(BuildConfig.VERSION_CODE.toString())

        val fixAndroidStack = BuildConfig.DEBUG ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.N_MR1) ||
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        return SetupOptions(
            basePath = baseDir.absolutePath,
            workingDir = workingDir.absolutePath,
            tempDir = tempDir.absolutePath,
            listen = "",
            secret = "",
            debug = BuildConfig.DEBUG,
            mode = MODE_OLD,
            fixAndroidStack = fixAndroidStack,
            memoryLimit = if (totalMemory > 0L) totalMemory / 4L else 0L,
            lowMemory = lowMemory,
            appVersion = versionCode,
            appMarketingVersion = BuildConfig.VERSION_NAME.orEmpty(),
        )
    }

    private const val LOW_MEMORY_TOTAL_BYTES = 2560L shl 20
}
