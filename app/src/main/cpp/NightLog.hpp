// Log lines of one burst: written to logcat (stderr on a desktop) and kept, so that a debug build
// can save them with the test data.
#pragma once

#include <cstdarg>
#include <cstdio>
#include <string>
#include <vector>

#ifdef __ANDROID__
#include <android/log.h>
#endif

namespace night {

struct Log {
    std::vector<std::string> lines;

    __attribute__((format(printf, 2, 3))) void add(const char* format, ...) {
        char text[400];
        va_list args;
        va_start(args, format);
        std::vsnprintf(text, sizeof(text), format, args);
        va_end(args);
#ifdef __ANDROID__
        __android_log_write(ANDROID_LOG_INFO, "VisionNDK", text);
#else
        if (echo) std::fprintf(stderr, "%s\n", text);
#endif
        lines.emplace_back(text);
    }

    bool echo = false;  // desktop only
};

}  // namespace night
