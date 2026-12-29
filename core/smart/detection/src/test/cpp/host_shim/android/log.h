/* SPDX-License-Identifier: GPL-3.0-or-later */
#ifndef MACRION_HOST_SHIM_ANDROID_LOG_H
#define MACRION_HOST_SHIM_ANDROID_LOG_H

#include <cstdarg>
#include <cstdio>

#define ANDROID_LOG_VERBOSE 2
#define ANDROID_LOG_DEBUG   3
#define ANDROID_LOG_INFO    4
#define ANDROID_LOG_WARN    5
#define ANDROID_LOG_ERROR   6

static inline int __android_log_vprint(int prio, const char* tag, const char* fmt, va_list ap) {
    if (prio < ANDROID_LOG_ERROR) return 0;
    std::fprintf(stderr, "[%s] ", tag ? tag : "macrion");
    int r = std::vfprintf(stderr, fmt, ap);
    std::fprintf(stderr, "\n");
    return r;
}

#endif // MACRION_HOST_SHIM_ANDROID_LOG_H
