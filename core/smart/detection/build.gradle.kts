@file:Suppress("UnstableApiUsage")

/*
* Copyright (C) 2024 Kevin Buzeau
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

import com.buzbuz.gradle.convention.extensions.fDroid
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.buzbuz.androidLibrary)
    alias(libs.plugins.buzbuz.androidLocalTest)
    alias(libs.plugins.buzbuz.flavour)
    alias(libs.plugins.buzbuz.sourceDownload)
}

val supportedAbis = listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
val supportedNativeProfiles = setOf("baseline", "fast")
val isReleaseBuild = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }
val macrionAbiProperty = providers.gradleProperty("macrionAbi").orNull?.trim()
    ?: providers.gradleProperty("macrionDebugAbi").orNull?.trim()
val macrionNativeProfile = providers.gradleProperty("macrionNativeProfile").orNull?.trim()?.lowercase() ?: "baseline"
if (macrionNativeProfile !in supportedNativeProfiles) {
    throw GradleException(
        "Unsupported macrionNativeProfile '$macrionNativeProfile'. Use one of: ${supportedNativeProfiles.joinToString()}.",
    )
}
val useFastNativeProfile = macrionNativeProfile == "fast"
val macrionNativeOpenMp = providers.gradleProperty("macrionNativeOpenMp")
    .map { it.toBooleanStrict() }
    .orElse(false)
    .get()
val macrionNativeVulkan = providers.gradleProperty("macrionNativeVulkan")
    .map { it.toBooleanStrict() }
    .orElse(false)
    .get()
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

sourceDownload {
    projects {
        register("openCv") {
            projectAccount = "opencv"
            projectName = "opencv"
            projectVersion = libs.versions.openCv.get()

            unzipPath = File("src/release/opencv")
            requiredForTask = "configureCMakeRelease"
        }

        register("ncnn") {
            projectAccount = "Tencent"
            projectName = "ncnn"
            projectVersion = libs.versions.ncnn.get()

            unzipPath = File("src/release/ncnn")
            requiredForTask = "configureCMakeRelease"
        }
    }
}

android {
    namespace = "io.github.vibhor1102.macrion.core.detection"

    androidResources {
        noCompress += listOf("bin", "param")
    }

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
                    arguments.addAll(
                        listOf("-DCMAKE_BUILD_TYPE=Debug")
                    )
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
                        buildList {
                            add("-DANDROID_SDK_ROOT=${project.androidComponents.sdkComponents.sdkDirectory}")
                            add("-DCMAKE_BUILD_TYPE=Release")
                            add("-DCMAKE_C_FLAGS=-ffile-prefix-map=${project.rootDir.absolutePath}=.")
                            add("-DCMAKE_CXX_FLAGS=-ffile-prefix-map=${project.rootDir.absolutePath}=.")
                            add("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
                            add("-DOPENCV_SKIP_STATUS_FINALIZATION=ON")
                            add("-DOPENCV_ENABLE_NONFREE=OFF")
                            add("-DBUILD_opencv_ittnotify=OFF")
                            add("-DBUILD_ITT=OFF")
                            add("-DWITH_CUDA=OFF")
                            add("-DWITH_OPENCL=OFF")
                            add("-DWITH_OPENCLAMDFFT=OFF")
                            add("-DWITH_OPENCLAMDBLAS=OFF")
                            add("-DWITH_VA_INTEL=OFF")
                            // Keep x86 SSE flags conservative across legacy ABIs; ARM64 NEON is mandatory
                            // in the Android ABI and activates once CV_DISABLE_OPTIMIZATION is removed.
                            add("-DENABLE_SSE=OFF")
                            add("-DENABLE_SSE2=OFF")
                            add("-DBUILD_TESTING=OFF")
                            add("-DBUILD_PERF_TESTS=OFF")
                            add("-DBUILD_TESTS=OFF")
                            add("-DBUILD_EXAMPLES=OFF")
                            add("-DBUILD_DOCS=OFF")
                            add("-DBUILD_opencv_apps=OFF")
                            add("-DWITH_1394=OFF")
                            add("-DWITH_ARITH_DEC=OFF")
                            add("-DWITH_ARITH_ENC=OFF")
                            add("-DWITH_CUBLAS=OFF")
                            add("-DWITH_CUFFT=OFF")
                            add("-DWITH_FFMPEG=OFF")
                            add("-DWITH_GDAL=OFF")
                            add("-DWITH_GSTREAMER=OFF")
                            add("-DWITH_GTK=OFF")
                            add("-DWITH_HALIDE=OFF")
                            add("-DWITH_JASPER=OFF")
                            add("-DWITH_NVCUVID=OFF")
                            add("-DWITH_OPENEXR=OFF")
                            add("-DWITH_PROTOBUF=OFF")
                            add("-DWITH_QUIRC=OFF")
                            add("-DWITH_V4L=OFF")
                            add("-DWITH_WEBP=OFF")
                            add("-DBUILD_LIST=core,imgproc")
                            add("-DBUILD_JAVA=OFF")
                            add("-DBUILD_ANDROID_EXAMPLES=OFF")
                            add("-DBUILD_ANDROID_PROJECTS=OFF")
                            add("-DBUILD_SHARED_LIBS=ON")

                            if (useFastNativeProfile) {
                                // Opt-in profile: keep runtime CPU dispatch on and omit CV_DISABLE_OPTIMIZATION
                                // so OpenCV uses baseline ABI SIMD (NEON on arm64-v8a) and safe runtime dispatch.
                                add("-DWITH_PTHREADS_PF=ON")
                            } else {
                                // Default shipping baseline preserved unchanged (origin: de3f6a969, 2022-01-30).
                                add("-DCV_DISABLE_OPTIMIZATION=ON")
                                add("-DWITH_PTHREADS_PF=OFF")
                            }

                            add("-DNCNN_SHARED_LIB=ON")
                            add("-DNCNN_BUILD_TOOLS=OFF")
                            add("-DNCNN_BUILD_EXAMPLES=OFF")
                            add("-DNCNN_BUILD_BENCHMARK=OFF")
                            add("-DNCNN_BUILD_TESTS=OFF")
                            add("-DNCNN_VULKAN=${if (macrionNativeVulkan) "ON" else "OFF"}")
                            add("-DNCNN_OPENMP=${if (macrionNativeOpenMp) "ON" else "OFF"}")
                            add("-DNCNN_RUNTIME_CPU=ON")
                            add("-DNCNN_DISABLE_RTTI=OFF")
                            add("-DNCNN_DISABLE_EXCEPTION=OFF")
                            // Keep x86 AVX/FMA disabled per 673056a91 ("Fix a possible crash in x86 architecture").
                            add("-DNCNN_AVX=OFF")
                            add("-DNCNN_AVX2=OFF")
                            add("-DNCNN_AVX512=OFF")
                            add("-DNCNN_FMA=OFF")

                            if (useFastNativeProfile) {
                                // Mirror the runtime-dispatched ARMv8.2/8.4/INT8/BF16 feature set already
                                // compiled into the repo's debug libncnn.so (guarded by NCNN_RUNTIME_CPU=ON).
                                add("-DNCNN_BF16=ON")
                                add("-DNCNN_FP16=ON")
                                add("-DNCNN_INT8=ON")
                            } else {
                                add("-DNCNN_BF16=OFF")
                                add("-DNCNN_FP16=OFF")
                                add("-DNCNN_INT8=OFF")
                            }
                        }
                    )
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = File("src/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    productFlavors {
        fDroid {
            externalNativeBuild.cmake.arguments.addAll(
                listOf("-DWITH_BUILD_ID=OFF")
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.annotation)
    implementation(project(":core:common:base"))
}
