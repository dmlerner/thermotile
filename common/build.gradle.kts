// Shared library for the watch apps: HaClient (Home Assistant REST client), PerfLog (on-watch perf log).
// Included by each app's settings.gradle.kts (see ../README.md, "Adding common to an app").
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// This folder is compiled by several builds (one per app). Keep each build's output with that build.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("common"))

android {
    namespace = "com.wearcommon"
    compileSdk = 35

    defaultConfig {
        minSdk = 30
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
