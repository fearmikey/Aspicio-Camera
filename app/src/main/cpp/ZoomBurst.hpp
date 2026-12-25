// Zoom burst: multi-frame super-resolution for photos taken far past a lens (Zoom Enhance).
//
// Past a lens the camera crops the sensor and stretches the crop, so one frame holds only
// about 1/digitalZoom of its width in real detail, plus noise, demosaicing loss and aliasing. A
// handheld burst samples the scene at slightly different sub-pixel offsets in every frame
// (hand tremor), so frames aligned to sub-pixel precision and averaged on a finer grid hold
// more real detail than one, with a fraction of the noise (the idea behind Pixel's Super Res
// Zoom). A sharp early frame is the reference and much blurrier ones are left out. Tiles across
// the frame vote on each frame's motion (shift, roll, rolling-shutter shear), so a subject that
// moves on its own can't pull the background out of place. Every region is then weighted by how
// well it matches the reference, against a tolerance that comes from the reference itself, so
// what doesn't line up keeps the reference's content: at worst the result is that single frame.
//
// addFrame() only keeps a copy of each frame (the camera's stream is about the merge grid's
// size, at most ~2 MP), so the camera is free as soon as the burst is in; finish() aligns
// and merges them, off the camera thread.
//
// No JNI/Android headers (like NightMerge.cpp): tools/zoom-burst-harness builds this file.
#pragma once

#include "NightMerge.hpp"

#include <opencv2/core.hpp>

#include <vector>

namespace zoomsr {

/** The merge grid holds up to this many times the real detail of one frame (per side). */
constexpr double kGridScale = 2.0;
/** Sharpness is measured at 1/kCoarseScale of the grid. */
constexpr int kCoarseScale = 4;
/** The whole-frame shift is measured on at most this many pixels. */
constexpr double kAlignPixels = 300000.0;
/** A frame shifted by more than this share of the grid's width (height) is left out. */
constexpr double kMaxShiftShare = 0.15;
/** Most frames merged (night::RobustSum's 16-bit sums hold 16). */
constexpr int kMaxFrames = 16;
/** A frame with less than this share of the reference's sharpness is left out. */
constexpr double kMinSharpness = 0.6;
/** A frame after the first night::kReferenceCandidates must be this much sharper to be the reference. */
constexpr double kLateReferenceGain = 1.5;
/** Tiles that vote on a frame's motion, and their side at the reduced and the full scale. */
constexpr int kTilesX = 10;
constexpr int kTilesY = 8;
constexpr int kCoarseTile = 96;
constexpr int kFineTile = 128;
/** A tile flatter than this (standard deviation, 8-bit levels) or with a weaker peak doesn't vote. */
constexpr double kMinTileContrast = 2.0;
constexpr double kMinTileResponse = 0.05;
/** Tiles agree on a motion within this many pixels (reduced scale, full scale). */
constexpr double kCoarseTolerance = 1.5;
constexpr double kFineTolerance = 1.0;
/** At least this many tiles and this share of the voting ones must agree, or the frame is left out. */
constexpr size_t kMinTiles = 6;
constexpr double kMinTileShare = 0.3;
/** Largest roll, scale or shear between two frames of a burst (0.03 = 1.7 degrees). */
constexpr double kMaxDeform = 0.03;
/** Side of the regions compared with the reference, in half-scale pixels. */
constexpr int kRegion = 9;
/** The flattest share of the regions shows the noise. */
constexpr double kFlatShare = 0.1;
/** Noise is never taken for more than this (8-bit levels): a picture full of leaves has no flat region. */
constexpr double kMaxNoise = 2.0;
/** Difference allowed to a region: x the noise, plus x the region's own texture. */
constexpr double kNoiseTolerance = 2.0;
constexpr double kTextureTolerance = 0.5;
/** A frame that matches less of the reference than this is left out. */
constexpr double kMinMatched = 0.3;
/** A merge below this share of its reference's sharpness is dropped for the reference. */
constexpr double kMinMergedSharpness = 0.9;
/** matchTone's knots are at least this many levels apart. */
constexpr double kToneKnotGap = 8.0;
/** A channel from this level on is blown out. */
constexpr int kClipLevel = 250;
/** Unsharp mask after the merge: the average of interpolated frames is a little soft. */
constexpr double kSharpenSigma = 1.0;
constexpr double kSharpenAmount = 0.6;

struct Stats {
    int received = 0;
    int merged = 0;
    int leftOut = 0;
    double matched = 0;    // mean share of the picture the merged frames matched, 0..1
    double prepareMs = 0;  // copies, resize to the grid, luma
    double alignMs = 0;    // motion from tiles, region weights
    double mergeMs = 0;    // warps and sums
    double finishMs = 0;   // mean and sharpening
};

class BurstMerger {
public:
    // [grid]: the merge size (the caller's plan: real detail x kGridScale, within a pixel cap).
    // [crop] >= 1: the frames are first center-cropped by this factor (zoom past what the
    // camera's own zoom reaches; 1 = the whole frame). [sharpen]: the unsharp mask's amount
    // after the merge (the desktop harness tunes it).
    BurstMerger(cv::Size grid, double crop = 1.0, double sharpen = kSharpenAmount);

    // Keeps a copy of one frame (CV_8UC3 RGB, any size; all frames of a burst have one size).
    // False when the frame can't be used (wrong type, too small) or kMaxFrames are in.
    bool addFrame(const cv::Mat& rgb);

    // Aligns and merges the frames: the merged image at the grid size (CV_8UC3), sharpened.
    // False when no frame arrived. Releases the frames and sums.
    bool finish(cv::Mat& out);

    const Stats& stats() const { return stats_; }
    cv::Size grid() const { return grid_; }

private:
    struct Frame {
        cv::Mat rgb;    // CV_8UC3 at the grid size
        cv::Mat luma;   // CV_32F at the grid size
        cv::Mat align;  // CV_32F at scaledSize_ (reduced: coarse motion)
        cv::Mat cmp;    // CV_8UC1 at 1/2 (region weights)
    };

    Frame prepare(const cv::Mat& src) const;
    void setReference(const Frame& ref);
    void mergeFrame(const Frame& f);
    double frameSharpness(const cv::Mat& src) const;
    // [motion]: the reference's pixels -> the frame's. False when too little agrees on one.
    bool align(const Frame& f, cv::Matx23d& motion) const;
    // Per-region weights (0..night::kWeightOne) of a half-scale luma aligned to the
    // reference; returns the share that matched.
    double weights(const cv::Mat& aligned, cv::Mat& out) const;

    cv::Size grid_;
    double crop_;
    double sharpen_;
    std::vector<cv::Mat> frames_;  // the burst as it arrived (cropped), until finish()
    Frame ref_;
    double alignScale_ = 1.0;
    cv::Size scaledSize_;  // the grid at alignScale_
    cv::Size alignSize_;   // its middle, of DFT-friendly size
    cv::Mat hannAlign_;
    int coarseTile_ = 0;
    int fineTile_ = 0;
    cv::Mat hannCoarse_;
    cv::Mat hannFine_;
    cv::Mat tolerance_;  // CV_32F at 1/2: the difference to the reference allowed per region
    night::RobustSum robust_;
    Stats stats_;
};

// Gives [rgb] (CV_8UC3, the merge) the brightness and color of [photo] (CV_8UC4, the still
// taken with the burst: same scene, same framing). The burst has a manual exposure and the
// still the camera's own, and cameras develop the two differently. One smooth, rising curve per
// channel through matching percentiles, so no detail is added or lost. Returns the share
// (0..1, the worst channel) of the picture that is blown out in the merge but not in the photo:
// a curve can't bring that back.
double matchTone(cv::Mat& rgb, const cv::Mat& photo);

}  // namespace zoomsr
