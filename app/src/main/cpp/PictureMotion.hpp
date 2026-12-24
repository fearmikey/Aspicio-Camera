// How far the whole picture moved between two small gray frames, precisely enough to compare with the
// gyroscope (GyroDelay.kt). Free of JNI/Android headers: tools/pan-harness builds it on the desktop.
#pragma once

#include <opencv2/core.hpp>

#include <vector>

namespace motion {

struct Shift {
    /** Movement of the picture's center, pixels right and down. */
    float dx = 0, dy = 0;
    /** Turn, radians, clockwise on screen, and growth (0 = none). */
    float turn = 0, growth = 0;
    /** Blocks with detail in both directions, and how many of them move with the rest. */
    int blocks = 0, together = 0;
    /** What those deviate from the common movement, pixels rms. */
    float spread = 0;
};

/** Longest side of the frames compared. */
constexpr int kSmallSide = 320;

/** Gray copy of an RGBA frame with its long side at most kSmallSide, averaged down (no aliasing). */
void shrink(const cv::Mat& rgba, cv::Mat& small);

/** Follows one frame to the next; keeps the last frame's pyramid, so each frame is prepared once. */
class Tracker {
public:
    /** False: no usable movement (first frame, other size, too few blocks). Then only blocks is set. */
    bool next(const cv::Mat& small, Shift& out);
    void reset() { previous_.clear(); }

private:
    std::vector<cv::Mat> previous_;
};

}  // namespace motion
