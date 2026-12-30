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
