/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.buzbuz.androidLibrary)
    alias(libs.plugins.buzbuz.androidUnitTest)
    alias(libs.plugins.buzbuz.androidLocalTest)
    alias(libs.plugins.buzbuz.flavour)
    alias(libs.plugins.buzbuz.hilt)
    alias(libs.plugins.chaquopy)
}

// Keep Python 3.11 so all four ABIs (including 32-bit armeabi-v7a and x86) remain supported.
// Native ABI filters live in this library module because AGP rejects them alongside app APK splits.
val supportedAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
val isReleaseBuild = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
val macrionAbiProperty = providers.gradleProperty("macrionAbi").orNull?.trim()
    ?: providers.gradleProperty("macrionDebugAbi").orNull?.trim()
val pythonAbis = when {
    macrionAbiProperty == null -> if (isReleaseBuild) supportedAbis else listOf("arm64-v8a")
    macrionAbiProperty.equals("all", ignoreCase = true) -> supportedAbis
    macrionAbiProperty.equals("both", ignoreCase = true) -> listOf("arm64-v8a", "x86_64")
    macrionAbiProperty in supportedAbis -> listOf(macrionAbiProperty)
    else -> throw GradleException(
        "Unsupported macrionAbi '$macrionAbiProperty'. " +
            "Use one of ${supportedAbis.joinToString()}, 'both' for ARM64 and x86_64, or 'all'.",
    )
}

android {
    namespace = "io.github.vibhor1102.macrion.core.advanced.runtime"
    defaultConfig.ndk.abiFilters += pythonAbis

    buildFeatures {
        buildConfig = true
    }
}

chaquopy {
    defaultConfig {
        version = "3.11"
        pyc {
            src = false
            pip = false
            stdlib = false
        }
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    implementation(libs.kotlinx.coroutines.core)

    implementation(project(":core:common:actions"))
    implementation(project(":core:common:base"))
    implementation(project(":core:common:display"))
    implementation(project(":core:smart:detection"))
    implementation(project(":core:smart:detection-models"))
    implementation(project(":core:smart:domain"))
}
