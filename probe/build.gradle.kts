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
    implementation("com.github.singbox-android:libbox:1.14.9")
    implementation("org.yaml:snakeyaml:2.4")
    // Reuse the repository-pinned libXray runtime as the auxiliary Probe engine.
    implementation(files("../app/libs/libXray.aar"))
    implementation(project(":gm-engine"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
