plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val goatGitCommit = providers.environmentVariable("GITHUB_SHA").orElse("unknown").get()
val hiddifyCoreCommit = providers.environmentVariable("HIDDIFY_CORE_COMMIT").orElse("c7bc366c").get()

android {
    namespace = "com.goatvpn.app"
    compileSdk = 35

    defaultConfig {
        ndk { abiFilters += listOf("arm64-v8a") }
        applicationId = "com.goatvpn.app"
        minSdk = 24
        targetSdk = 35
        versionCode = providers.gradleProperty("goatvpnVersionCode").orElse("1").get().toInt()
        versionName = providers.gradleProperty("goatvpnVersionName").orElse("1.0").get()
        buildConfigField("String", "GIT_COMMIT", "\"$goatGitCommit\"")
        buildConfigField("String", "HIDDIFY_CORE_COMMIT", "\"$hiddifyCoreCommit\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("ANDROID_KEYSTORE_PATH") ?: "missing-release-key.jks")
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: ""
            keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: ""
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: ""
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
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
    // Shared protocol parsers, routing policy and physical DNS resolver used by GoatVPN and Probe.
    implementation(project(":gm-engine"))
    // Pinned Hiddify Core runtime; CI stages the AAR built from hiddify-core commit ee3bb22b.
    implementation(files("libs/hiddify-core.aar"))
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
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
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    // Android's org.json stubs throw "Method ... not mocked" in local JVM tests.
    // Use the real JSON implementation for policy regression tests.
    testImplementation("org.json:json:20240303")
}
