
pluginManagement {
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.google.devtools.ksp") {
                useModule(
                    "com.google.devtools.ksp:symbol-processing-gradle-plugin:${requested.version}"
                )
            }
            if (requested.id.id == "com.android.application") {
                useModule("com.android.tools.build:gradle:${requested.version}")
            }
        }
    }

    repositories {
        google()
        mavenCentral()
        // Keep the regional mirror as a last-resort fallback for local environments.
        maven {
            url = uri("https://maven.aliyun.com/repository/google")
        }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Keep the regional mirror after canonical repositories to avoid
        // transient mirror failures disabling normal dependency resolution.
        maven {
            url = uri("https://maven.aliyun.com/repository/google")
        }
    }
}

rootProject.name = "GoatVPN"
include(":app")
