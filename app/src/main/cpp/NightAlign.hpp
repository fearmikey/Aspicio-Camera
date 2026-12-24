// Whole-frame alignment that still works when the frames are mostly noise: see NightAlign.cpp.
//
// No JNI/Android headers (like NightMerge.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

#include <vector>

namespace night {

/** Largest shift that is searched, as a share of the frame's longer side. */
constexpr double kMaxShiftShare = 0.05;

// The reference frame, prepared once per burst from its 1/4-scale luma (CV_8UC1).
class Aligner {
public:
    void setReference(const cv::Mat& small);
    // Shift (in pixels of [small], sub-pixel) that moves [small] onto the reference:
    // aligned(x) = small(x - shift).
    cv::Point2d align(const cv::Mat& small) const;

private:
    std::vector<cv::Mat> ref_;  // finest first
};

}  // namespace night
