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
#include <android/bitmap.h>
#include <jni.h>
#include <cstdint>

#include "frame_copy_kernel.hpp"
#include "tile_version_grid.hpp"

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_NativeFrameCopy_copyRgbaToBitmap(
        JNIEnv* env,
        jclass /* clazz */,
        jobject srcBuffer,
        jint srcOffset,
        jint rowStride,
        jint pixelStride,
        jobject bitmap
) {
    if (srcBuffer == nullptr || bitmap == nullptr) return JNI_FALSE;

    const auto* srcAddress = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuffer));
    const jlong srcCapacity = env->GetDirectBufferCapacity(srcBuffer);
    if (srcAddress == nullptr || srcCapacity <= 0) return JNI_FALSE;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return JNI_FALSE;
    }
    if (!macrion::display::validateRgbaCopyBounds(
            static_cast<int>(info.width),
            static_cast<int>(info.height),
            static_cast<int64_t>(srcCapacity),
            static_cast<int64_t>(srcOffset),
            static_cast<int>(rowStride),
            static_cast<int>(pixelStride),
            static_cast<int>(info.stride))) {
        return JNI_FALSE;
    }

    void* dstPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &dstPixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
            dstPixels == nullptr) {
        return JNI_FALSE;
    }

    macrion::display::copyRgbaRowsToRgba(
            srcAddress + srcOffset,
            static_cast<int>(info.width),
            static_cast<int>(info.height),
            static_cast<int>(rowStride),
            static_cast<int>(pixelStride),
            static_cast<uint8_t*>(dstPixels),
            static_cast<int>(info.stride));

    const int unlockResult = AndroidBitmap_unlockPixels(env, bitmap);
    return unlockResult == ANDROID_BITMAP_RESULT_SUCCESS ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_NativeFrameCopy_createTileGrid(
        JNIEnv* /* env */,
        jclass /* clazz */
) {
    return reinterpret_cast<jlong>(new macrion::display::exp::TileVersionGrid());
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_NativeFrameCopy_destroyTileGrid(
        JNIEnv* /* env */,
        jclass /* clazz */,
        jlong handle
) {
    delete reinterpret_cast<macrion::display::exp::TileVersionGrid*>(handle);
}

/**
 * Copies src RGBA bytes into bitmap while updating the 64x64 TileVersionGrid.
 * Returns >= 0 (number of dirty tiles) on success, or -1 if caller should fall back.
 * Populates outRowMaxVersion / outTileVersion ONLY when dirtyTiles > 0.
 */
extern "C" JNIEXPORT jint JNICALL
Java_io_github_vibhor1102_macrion_core_display_recorder_NativeFrameCopy_copyRgbaToBitmapWithGrid(
        JNIEnv* env,
        jclass /* clazz */,
        jlong handle,
        jobject srcBuffer,
        jint srcOffset,
        jint rowStride,
        jint pixelStride,
        jobject bitmap,
        jlong frameGen,
        jboolean resetGrid,
        jlongArray outRowMaxVersion,
        jlongArray outTileVersion
) {
    if (handle == 0 || srcBuffer == nullptr || bitmap == nullptr ||
            outRowMaxVersion == nullptr || outTileVersion == nullptr) {
        return -1;
    }

    auto* grid = reinterpret_cast<macrion::display::exp::TileVersionGrid*>(handle);
    const auto* srcAddress = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuffer));
    const jlong srcCapacity = env->GetDirectBufferCapacity(srcBuffer);
    if (srcAddress == nullptr || srcCapacity <= 0) return -1;

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return -1;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return -1;
    }
    const int width = static_cast<int>(info.width);
    const int height = static_cast<int>(info.height);
    if (!macrion::display::exp::TileVersionGrid::canTrack(width, height, static_cast<int>(pixelStride))) {
        return -1;
    }
    if (!macrion::display::validateRgbaCopyBounds(
            width,
            height,
            static_cast<int64_t>(srcCapacity),
            static_cast<int64_t>(srcOffset),
            static_cast<int>(rowStride),
            static_cast<int>(pixelStride),
            static_cast<int>(info.stride))) {
        return -1;
    }

    const bool needReset = resetGrid == JNI_TRUE || grid->width != width || grid->height != height;
    if (needReset && !grid->reset(width, height)) {
        return -1;
    }

    const jsize rowArrLen = env->GetArrayLength(outRowMaxVersion);
    const jsize tileArrLen = env->GetArrayLength(outTileVersion);
    if (rowArrLen < static_cast<jsize>(grid->gridH) ||
            tileArrLen < static_cast<jsize>(grid->gridW * grid->gridH)) {
        return -1;
    }

    void* dstPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &dstPixels) != ANDROID_BITMAP_RESULT_SUCCESS ||
            dstPixels == nullptr) {
        return -1;
    }

    const uint64_t gen = static_cast<uint64_t>(frameGen);
    const int dirtyTiles = needReset
            ? grid->copyAllAndMarkDirty(
                    srcAddress + srcOffset,
                    static_cast<int>(rowStride),
                    static_cast<uint8_t*>(dstPixels),
                    static_cast<int>(info.stride),
                    gen)
            : grid->copyAndUpdateRowMajor(
                    srcAddress + srcOffset,
                    static_cast<int>(rowStride),
                    static_cast<uint8_t*>(dstPixels),
                    static_cast<int>(info.stride),
                    gen);

    const int unlockResult = AndroidBitmap_unlockPixels(env, bitmap);
    if (unlockResult != ANDROID_BITMAP_RESULT_SUCCESS || dirtyTiles < 0) {
        return -1;
    }

    if (dirtyTiles > 0) {
        static_assert(sizeof(jlong) == sizeof(uint64_t), "jlong must be 64-bit");
        env->SetLongArrayRegion(
                outRowMaxVersion,
                0,
                static_cast<jsize>(grid->gridH),
                reinterpret_cast<const jlong*>(grid->rowMaxVersion.data()));
        env->SetLongArrayRegion(
                outTileVersion,
                0,
                static_cast<jsize>(grid->gridW * grid->gridH),
                reinterpret_cast<const jlong*>(grid->tileVersion.data()));
    }
    return static_cast<jint>(dirtyTiles);
}
