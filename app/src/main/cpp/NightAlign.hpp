// Whole-frame alignment that still works when the frames are mostly noise: see NightAlign.cpp.
//
// No JNI/Android headers (like NightMerge.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

#include <vector>

namespace night {

/** Largest shift that is searched at 1x, as a share of the frame's longer side... */
constexpr double kMaxShiftShare = 0.05;
/** ...and zoomed in, where the same movement of the hand moves the picture further. */
constexpr double kMaxZoomedShiftShare = 0.12;
/** Largest turn that is searched, in degrees. */
constexpr double kMaxTurnDegrees = 2.0;

// How a frame has to move to lie on the reference: hand shake shifts and turns it, and the rolling
// shutter (rows read one after the other while the hand moves) skews it. A turn is what whole-frame
// shifts miss most: at 12 MP half a degree is 22 pixels in the corners.
struct Motion {
    cv::Point2d shift;  // pixels
    double turn = 0.0;  // radians
    cv::Point2d skew;   // shift of a row per pixel below the center

    // The same motion at [scale] times the size.
    Motion scaled(double scale) const { return {shift * scale, turn, skew}; }
    // Where each pixel of the aligned image comes from in the frame (for warpAffine with
    // WARP_INVERSE_MAP); [center] of the image.
    cv::Matx23d map(const cv::Point2d& center) const;
};

// The reference frame, prepared once per burst from its 1/4-scale luma (CV_8UC1).
class Aligner {
public:
    explicit Aligner(double zoom = 1.0);
    void setReference(const cv::Mat& small);
    // Motion (in pixels of [small], sub-pixel) that moves [small] onto the reference.
    Motion align(const cv::Mat& small) const;
    /** Largest shift that is searched, as a share of the frame's longer side. */
    double maxShiftShare() const { return maxShiftShare_; }

private:
    double maxShiftShare_;
    std::vector<cv::Mat> ref_;  // finest first
};

}  // namespace night
