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

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Prefer the Probe-specific libbox build exporting DownloadTest. The
    // Maven dependency is a bootstrap fallback before CI commits the custom AAR.
    val probeNativeLibbox = file("libs/libbox-probe-native.aar")
    if (probeNativeLibbox.exists()) {
        implementation(files(probeNativeLibbox))
    } else {
        implementation("com.github.singbox-android:libbox:1.14.9")
    }
    implementation("org.yaml:snakeyaml:2.4")
    implementation(project(":gm-engine"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
