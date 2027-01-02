// Page Scan's multi-shot mode, built only on OpenCV core/imgproc/features2d/calib3d so it can be
// tested on a desktop host as well as in the app (tools/scan-harness, vision_jni.cpp). The first
// photo shows the whole page and is the map; close-ups are each matched to it with one homography,
// plus local corrections that follow folds and curls, and merged into a larger copy of it.
#pragma once

#include <opencv2/core.hpp>

#include <array>
#include <vector>

namespace scan {

// Why a close-up can't be used; values match ShotVerdict.nativeCode in Kotlin.
enum Verdict {
    MATCHED = 0,
    NO_MATCH = 1,  // not this page, too little text, or an implausible match
    BLURRED = 2,   // on the page, but less sharp than the map
    TOO_FAR = 3,   // on the page, but not closer than the map
};

// The map divided into cells, for the coverage shown on screen and for leaving parts out.
constexpr int GRID_COLS = 48, GRID_ROWS = 64;
enum Cell : unsigned char { UNCOVERED = 0, COVERED = 1, EXCLUDED = 2 };

struct ShotMatch {
    int verdict = NO_MATCH;
    cv::Matx33d toMap = cv::Matx33d::eye();  // close-up pixels -> map pixels
    double magnification = 0;                // close-up pixels per map pixel
    double agreement = 0;                    // share of the compared places that look the same
    double residual = 0;                     // median distance left between them, map pixels
    // What is left over cell by cell, because paper is never quite flat: the map's point p is
    // found in the close-up where [toMap] would put p + offset. Map pixels; large across a fold.
    std::array<cv::Point2f, GRID_COLS * GRID_ROWS> offsets{};
    // Row by row. EXCLUDED: the close-up differs from the map there (a finger, a curled part).
    std::array<unsigned char, GRID_COLS * GRID_ROWS> cells{};
};

// Finds where the close-up [shot] lies on [map] (both RGBA, upright or not).
ShotMatch matchShot(const cv::Mat& map, const cv::Mat& shot);

// Merges close-ups into [canvas] (RGBA, allocated by the caller: the map's shape, any size), one
// at a time, so only one has to be in memory. Where no close-up is better, the map stays.
class Mosaic {
public:
    // Draws the enlarged map. The same two images go into every call; none are kept.
    Mosaic(const cv::Mat& map, cv::Mat& canvas);
    void add(const cv::Mat& map, cv::Mat& canvas, const cv::Mat& shot, const ShotMatch& match);
    // Which shot each part of the canvas came from (0 = the map, 1 = the first added), every
    // 8th pixel. For the tests.
    const cv::Mat& sources() const { return sources_; }

private:
    cv::Mat best_;  // how good the pixels in the canvas are, on a coarse grid
    cv::Mat sources_;
    int added_ = 0;
};

}  // namespace scan
