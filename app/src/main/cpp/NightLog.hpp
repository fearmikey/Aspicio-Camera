// Log lines of one burst: written to logcat (stderr on a desktop) and kept, so that a debug build
// can save them with the test data.
#pragma once

#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <string>
#include <utility>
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

// Wall time per step of the merge, summed over the burst.
class StageTimes {
public:
    // Starts the clock; the time up to the next [done] goes to that step.
    void start() { last_ = std::chrono::steady_clock::now(); }
    void done(const char* step) {
        const auto now = std::chrono::steady_clock::now();
        const double ms = std::chrono::duration<double, std::milli>(now - last_).count();
        last_ = now;
        for (auto& [name, total] : steps_) {
            if (name == step) {
                total += ms;
                return;
            }
        }
        steps_.emplace_back(step, ms);
    }
    std::string text() const {
        std::string out;
        for (const auto& [name, total] : steps_) {
            char one[60];
            std::snprintf(one, sizeof(one), "%s%s %.0f", out.empty() ? "" : ", ", name.c_str(), total);
            out += one;
        }
        return out;
    }

private:
    std::chrono::steady_clock::time_point last_ = std::chrono::steady_clock::now();
    std::vector<std::pair<std::string, double>> steps_;
};

}  // namespace night
