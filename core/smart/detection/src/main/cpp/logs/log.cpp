/*
 * Copyright (C) 2025 Kevin Buzeau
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

#include "log.h"
#include <cstdarg>
#ifndef __ANDROID__
#include <cstdio>
#endif

void logMessage(int priority, const char* tag, const char* fmt, ...) {
    va_list args;
    va_start(args, fmt);
#ifdef __ANDROID__
    __android_log_vprint(priority, tag, fmt, args);
#else
    if (priority >= ANDROID_LOG_WARN) {
        std::fprintf(stderr, "[%s] ", tag ? tag : "macrion");
        std::vfprintf(stderr, fmt, args);
        std::fputc('\n', stderr);
    }
#endif
    va_end(args);
}