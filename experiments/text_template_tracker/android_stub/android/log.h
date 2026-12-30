/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_HOST_ANDROID_LOG_STUB_H
#define MACRION_HOST_ANDROID_LOG_STUB_H

#define ANDROID_LOG_VERBOSE 2
#define ANDROID_LOG_DEBUG 3
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define ANDROID_LOG_ERROR 6

inline void logMessage(int, const char*, const char*, ...) {}

#endif // MACRION_HOST_ANDROID_LOG_STUB_H
