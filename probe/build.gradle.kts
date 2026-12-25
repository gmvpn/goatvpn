import java.io.File
import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gmvpn.probe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gmvpn.probe"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.all {
            it.testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showStandardStreams = true
            }
        }
    }
}

// The Probe's native speed RPC is added to a pinned sing-box v1.14.9 build.
// Key the release URL by the exact Go patch bytes so an Android build can never
// accidentally consume an older native API while a new patch is being built.
val probeNativePatchFiles = listOf(
    rootProject.file("tools/libbox-probe-native/probe_speedtest.go"),
    rootProject.file("tools/libbox-native/dns_group.go"),
    rootProject.file("tools/libbox-native/dns_group_test.go"),
    rootProject.file("tools/libbox-native/apply.py")
)
probeNativePatchFiles.firstOrNull { !it.isFile }?.let {
    throw GradleException("Missing Probe native libbox source patch: ${it.absolutePath}")
}
val probeNativePatchDigest = MessageDigest.getInstance("SHA-256")
probeNativePatchFiles.forEach { probeNativePatchDigest.update(it.readBytes()) }
val probeNativePatchSha = probeNativePatchDigest.digest()
    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
val probeNativeReleaseTag = "probe-libbox-native-1.14.9-$probeNativePatchSha"
val probeNativeReleaseBase =
    "https://github.com/gmvpn/goatvpn/releases/download/$probeNativeReleaseTag"
val probeNativeLibboxAar = file("libs/libbox-probe-native.aar")
val probeNativeLibboxShaFile = file("libs/libbox-probe-native.aar.sha256")

fun probeNativeFileSha256(target: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    target.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

val downloadProbeNativeLibbox by tasks.registering {
    outputs.file(probeNativeLibboxAar)
    outputs.file(probeNativeLibboxShaFile)
    outputs.upToDateWhen { false }
    doLast {
        fun downloadWithRetry(url: String, destination: File) {
            var lastError: Exception? = null
            destination.parentFile.mkdirs()
            for (attempt in 1..60) {
                try {
                    destination.delete()
                    val connection = URL(url).openConnection()
                    connection.setConnectTimeout(30_000)
                    connection.setReadTimeout(600_000)
                    connection.getInputStream().use { input ->
                        destination.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (destination.length() <= 0L) {
                        throw GradleException("Downloaded file is empty: $url")
                    }
                    return
                } catch (error: Exception) {
                    lastError = error
                    destination.delete()
                    if (attempt < 60) {
                        logger.lifecycle(
                            "Waiting for Probe native libbox release asset ($attempt/60): ${error.message}"
                        )
                        Thread.sleep(15_000L)
                    }
                }
            }
            throw GradleException(
                "Could not download Probe native libbox asset from $url after 60 attempts",
                lastError
            )
        }

        // The Android Build workflow may start before the native build finishes.
        // Retry the small checksum asset until the exact patch-hash release exists.
        downloadWithRetry(
            "$probeNativeReleaseBase/libbox.aar.sha256",
            probeNativeLibboxShaFile
        )
        val expectedSha = probeNativeLibboxShaFile.readText().trim().lowercase()
        if (!expectedSha.matches(Regex("[0-9a-f]{64}"))) {
            throw GradleException("Invalid Probe native libbox SHA-256 manifest")
        }
        val currentSha = if (probeNativeLibboxAar.isFile) {
            probeNativeFileSha256(probeNativeLibboxAar)
        } else {
            ""
        }
        if (currentSha != expectedSha) {
            downloadWithRetry("$probeNativeReleaseBase/libbox.aar", probeNativeLibboxAar)
        }
        val actualSha = probeNativeFileSha256(probeNativeLibboxAar)
        if (actualSha != expectedSha) {
            probeNativeLibboxAar.delete()
            throw GradleException(
                "Probe native libbox SHA-256 mismatch: expected=$expectedSha actual=$actualSha"
            )
        }
        logger.lifecycle(
            "Verified Probe native libbox v1.14.9 release=$probeNativeReleaseTag sha256=$actualSha"
        )
    }
}

tasks.configureEach {
    if (name.startsWith("preBuild")) {
        dependsOn(downloadProbeNativeLibbox)
    }
}

dependencies {
    // Same pinned Hiddify Core AAR as GoatVPN; Probe runs it in its own app process.
    implementation(files(rootProject.file("app/libs/hiddify-core.aar")))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // This AAR exports CommandServer.downloadTest(), backed by direct Outbound.DialContext.
    implementation(files(probeNativeLibboxAar))
    implementation("org.yaml:snakeyaml:2.4")
    implementation(project(":gm-engine"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
