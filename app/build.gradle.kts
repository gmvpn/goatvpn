plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.goatvpn.app"
    compileSdk = 35

    defaultConfig {
        ndk { abiFilters += listOf("arm64-v8a") }
        applicationId = "com.goatvpn.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        buildConfig = true
        compose = true
        aidl = true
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
    // Pinned Hiddify Core runtime; CI stages the AAR built from hiddify-core commit f36157bd.
    implementation(files("libs/hiddify-core.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Xray and sing-box native runtimes must remain in separate Android processes.
    implementation(project(":gm-engine"))
    // CI stages the patched sing-box v1.14.9 AAR here before Gradle runs.
    // Keep the Maven artifact as a developer fallback when building without the native-source step.
    if (file("libs/libbox.aar").isFile) {
        implementation(files("libs/libbox.aar"))
    } else {
        implementation("com.github.singbox-android:libbox:1.14.9")
    }
    implementation("androidx.compose.material:material-icons-extended")
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.security:security-crypto:1.0.0")
    implementation("androidx.room:room-runtime:2.8.3")
    implementation("androidx.room:room-ktx:2.8.3")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    ksp("androidx.room:room-compiler:2.8.3")
    testImplementation("junit:junit:4.13.2")
    // Android's org.json stubs throw "Method ... not mocked" in local JVM tests.
    // Use the real JSON implementation for policy regression tests.
    testImplementation("org.json:json:20240303")
}
