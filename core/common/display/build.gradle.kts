/*
 * Copyright (C) 2024 Kevin Buzeau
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

import com.buzbuz.gradle.convention.extensions.fDroid
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.buzbuz.androidLibrary)
    alias(libs.plugins.buzbuz.androidUnitTest)
    alias(libs.plugins.buzbuz.flavour)
    alias(libs.plugins.buzbuz.hilt)
}

val supportedAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
val isReleaseBuild = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
val macrionAbiProperty = providers.gradleProperty("macrionAbi").orNull?.trim()
    ?: providers.gradleProperty("macrionDebugAbi").orNull?.trim()
val targetAbiFilter = when {
    macrionAbiProperty == null -> if (isReleaseBuild) emptyList() else listOf("arm64-v8a")
    macrionAbiProperty.equals("all", ignoreCase = true) -> emptyList()
    macrionAbiProperty.equals("both", ignoreCase = true) -> listOf("arm64-v8a", "x86_64")
    macrionAbiProperty in supportedAbis -> listOf(macrionAbiProperty)
    else -> throw GradleException(
        "Unsupported macrionAbi '$macrionAbiProperty'. " +
            "Use one of ${supportedAbis.joinToString()}, 'both' for ARM64 and x86_64, or 'all'.",
    )
}

android {
    namespace = "io.github.vibhor1102.macrion.core.capture"

    defaultConfig {
        if (targetAbiFilter.isNotEmpty()) {
            ndk {
                abiFilters.addAll(targetAbiFilter)
            }
        }

        externalNativeBuild {
            cmake {
                if (targetAbiFilter.isNotEmpty()) {
                    abiFilters.addAll(targetAbiFilter)
                }
                if (System.getenv("USE_CCACHE") == "true") {
                    arguments.addAll(
                        listOf(
                            "-DCMAKE_C_COMPILER_LAUNCHER=ccache",
                            "-DCMAKE_CXX_COMPILER_LAUNCHER=ccache",
                        )
                    )
                }
            }
        }
    }

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    arguments.add("-DCMAKE_BUILD_TYPE=Debug")
                }
            }
        }

        release {
            ndk {
                debugSymbolLevel = "NONE"
            }
            externalNativeBuild {
                cmake {
                    arguments.addAll(
                        listOf(
                            "-DCMAKE_BUILD_TYPE=Release",
                            "-DCMAKE_C_FLAGS=-ffile-prefix-map=${project.rootDir.absolutePath}=.",
                            "-DCMAKE_CXX_FLAGS=-ffile-prefix-map=${project.rootDir.absolutePath}=.",
                            "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                        )
                    )
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = File("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    productFlavors {
        fDroid {
            externalNativeBuild.cmake.arguments.add("-DWITH_BUILD_ID=OFF")
        }
    }
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)

    implementation(libs.androidx.annotation)
    implementation(libs.androidx.core.ktx)

    implementation(project(":core:common:base"))
    implementation(project(":core:common:bitmaps"))

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}