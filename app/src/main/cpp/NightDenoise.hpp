// Noise reduction for very dark Night photos: see NightDenoise.cpp.
//
// No JNI/Android headers (like NightMerge.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

#include <cstdint>
#include <vector>

namespace night {

// Standard deviation of the noise in a CV_16UC1 luma image, at full size (finest pyramid band), in
// the calm parts of the picture.
double lumaNoise(const cv::Mat& luma);

// The noise of a merged burst, measured between its frames: standard deviation per band of the
// denoiser's pyramid and per brightness, in 8-bit levels. The picture itself can't give that away:
// where nearly all of it is black there is nothing left to measure, and frames cropped from a
// smaller sensor image (digital zoom) have none in the finest band and all of it in the coarse ones.
struct NoiseCurve {
    static constexpr int kBands = 6;
    static constexpr int kSeenBands = 5;  // that count for visible() and total()
    static constexpr int kLevels = 256;
    bool valid = false;
    int typical = 0;  // brightness of most of the picture
    float sigma[kBands][kLevels] = {};

    // What the eye sees of it at that brightness: the strongest band, in terms of the finest one.
    double visible(int level) const;
    // How much its coarse bands ask to be cleaned there, 0..1 (blotches on a plain wall).
    double blotches(int level) const;
    // All bands together: the standard deviation of a pixel.
    double total(int level) const;
};

// Collects the noise of a merge from tiles of it.
class NoiseMeter {
public:
    NoiseMeter();
    // [noise]: what the frames disagree on, scaled to the noise of their mean; [mean]: the merge
    // (both CV_32F, 8-bit levels, the same size). Negative [mean]: nothing known there.
    void add(cv::Mat noise, cv::Mat mean);
    void add(const NoiseMeter& other);
    NoiseCurve curve() const;

private:
    static constexpr int kSteps = 640;  // of 1/16 level
    static constexpr int kLevelBins = 13;
    std::vector<uint32_t> counts_;
};

// How much noise reduction a photo with that lumaNoise (in 8-bit levels) gets, 0..1. Fine texture
// alone measures up to about 1.5, and a clean photo must stay as it is.
double denoiseStrength(double noise);

// How many stops of gain the camera itself put into the frames, beyond ISO 800 (clean). [maxGain] is
// what the capture plan leaves for the merge: NightExposure.MAX_MERGED_SENSITIVITY / the frames'
// ISO (0 stops when there is no plan and it is unlimited).
double captureStops(double maxGain);

// Removes noise from [luma] (CV_16UC1, display-encoded) in place. [strength] 0..1 scales the
// thresholds (0 = nothing).
void denoiseLuma(cv::Mat& luma, double strength);

// The same with the noise known per brightness of [luma]. Each brightness gets as much as its own
// noise asks for.
void denoiseLuma(cv::Mat& luma, const NoiseCurve& noise);

// Takes the color out of a 1/4-scale chroma channel (CV_16UC1) where [luma] (denoised, the same
// size) does not rise above its own [noise]: black has no color, only blotches.
void fadeDarkChroma(cv::Mat& small, const cv::Mat& luma, const NoiseCurve& noise);

// Smooths the color blotches of a dark photo in a 1/4-scale chroma channel (CV_16UC1) in place,
// but keeps what stands out from them: lamps, signs. [strength] as for denoiseLuma.
void denoiseSmallChroma(cv::Mat& small, double strength);

}  // namespace night
