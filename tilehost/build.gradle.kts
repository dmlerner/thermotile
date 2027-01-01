// Shared library: TileHostActivity shows one of the including app's own TileServices full-screen, like the tile.
// Included by each tile app from its settings.gradle.kts (see ../docs/plan.md "Adding the host to a tile app").
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// This folder is compiled by several builds (each tile app and metatile). Keep each build's output with that build.
layout.buildDirectory.set(rootProject.layout.buildDirectory.dir("tilehost"))

android {
    namespace = "com.tilehost"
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
}

dependencies {
    // Same versions as every tile app (thermotile, lightstile, cartile, chargedebug, wristvolume, magic-todo wear).
    implementation("androidx.core:core:1.13.1")
    implementation("androidx.wear.protolayout:protolayout:1.3.0")
    implementation("androidx.wear.tiles:tiles:1.5.0")
    implementation("androidx.wear.tiles:tiles-renderer:1.5.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.8.1")
}
