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
}

dependencies {
    // Reuse the exact same libXray AAR as GoatVPN; do not package a second core.
    implementation(files("../app/libs/libXray.aar"))
    // Optional at local development time; CI downloads and verifies the pinned AAR.
    val pinnedLibbox = file("libs/libbox.aar")
    if (pinnedLibbox.exists()) implementation(files(pinnedLibbox))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
