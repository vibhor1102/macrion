/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
plugins {
    alias(libs.plugins.buzbuz.androidLibrary)
    alias(libs.plugins.chaquopy)
}

// Keep Python's native ABI filters in this library: AGP rejects them together
// with the app module's APK splits. Explicit local builds package one ABI.
val supportedAbis = listOf("arm64-v8a", "x86_64")
val requestedAbi = providers.gradleProperty("macrionAbi").orNull?.trim()
    ?: providers.gradleProperty("macrionDebugAbi").orNull?.trim()
val pythonAbis = when {
    requestedAbi == null || requestedAbi.equals("all", ignoreCase = true) -> supportedAbis
    requestedAbi in supportedAbis -> listOf(requestedAbi)
    else -> throw GradleException("Python runtime requires arm64-v8a or x86_64, received '$requestedAbi'")
}

android {
    namespace = "io.github.vibhor1102.macrion.core.advanced.runtime"
    defaultConfig.ndk.abiFilters += pythonAbis
}

chaquopy {
    defaultConfig {
        version = "3.14"
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    implementation(libs.kotlinx.coroutines.core)
}
