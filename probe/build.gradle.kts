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
        // Probe's pinned libbox runtime is currently packaged for the ARM64
        // Redmi Note 9S target. Xray/libXray remains on its existing ABI set.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Reuse the exact same libXray AAR as GoatVPN; do not package a second core.
    implementation(files("../app/libs/libXray.aar"))
    // libbox classes are loaded in an isolated DexClassLoader to avoid gomobile class collisions with libXray.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
