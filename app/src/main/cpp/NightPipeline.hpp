// The Night and Long exposure bursts from the first frame to the finished picture: aligning,
// merging, tone mapping, noise reduction, sharpening.
//
// No JNI/Android headers (like NightMerge.cpp), so tools/night-harness runs the same code on bursts
// recorded on a phone ("Save Night test data" in debug builds).
#pragma once

#include "NightAlign.hpp"
#include "NightDenoise.hpp"
#include "NightLog.hpp"
#include "NightMerge.hpp"
#include "YuvDecode.hpp"

#include <opencv2/core.hpp>
#include <opencv2/photo.hpp>

#include <cstdint>
#include <vector>

namespace night {

// Tone maps a sum of [frames] 8-bit frames (CV_16UC3): see NightPipeline.cpp. Releases [acc].
// [noise]: of the mean frame (RobustSum::noise), not valid when unknown. [reduced]: the sum is a
// reduced copy for the viewfinder, exposed like the photo but with less noise of its own.
// [bias]: times brighter than usual, the user's exposure correction.
void nightToneMap(cv::Mat& acc, int frames, double minGain, double maxGain, const NoiseCurve& noise, cv::Mat& rgbOut, Log& log,
                  bool reduced = false, double bias = 1.0);

// cv::warpAffine (INTER_CUBIC, WARP_INVERSE_MAP, BORDER_REFLECT) for CV_8UC3, faster; within one level of it.
void moveCubic(const cv::Mat& img, const cv::Matx23d& map, cv::Mat& out);

// Finishes a Long exposure burst: see NightPipeline.cpp. Releases [sum] and [peak].
void longExposureMerge(cv::Mat& sum, cv::Mat& peak, int frames, double gain, cv::Mat& rgbOut, Log& log);

// One frame's planes, as YUV_420_888 delivers them.
struct YuvFrame {
    const uint8_t* y;
    const uint8_t* u;
    const uint8_t* v;
    int yRowStride;
    int uvRowStride;
    int uvPixelStride;
    yuv::Range range;
};

// Aligned temporal merge of a burst. One thread at a time.
class NightStacker {
public:
    NightStacker(int w, int h, bool longExp, double zoom = 1.0) : width(w), height(h), longExposure(longExp), aligner(zoom) {}

    // False when the frame can't be used (Night counts frames the merge leaves out as received).
    bool add(const YuvFrame& frame);
    // The finished picture in sensor orientation; releases the sums. False without any frame.
    bool finish(double minGain, double maxGain, cv::Mat& rgbOut);
    // Night: the merge so far at [size]. False before the reference is picked.
    bool preview(const cv::Size& size, double minGain, double maxGain, cv::Mat& rgbOut) const;

    const int width;
    const int height;
    const bool longExposure;
    int frames = 0;
    double bias = 1.0;  // see nightToneMap
    // mutable: also what const helpers have to say about a frame.
    mutable Log log;
    // Night: where the merge's time goes.
    mutable StageTimes times;

    // Night (NightMerge.hpp): the first kReferenceCandidates frames wait in `pending` until the
    // sharpest of them is picked as the reference; then they and every later frame are
    // aligned to it, checked and merged with per-region weights into `robust`.
    void addNightFrame(cv::Mat&& rgb, const cv::Mat& small);
    void flushPending();
    RobustSum robust;

private:
    static constexpr int kAlignScale = 4;
    static constexpr int kPatch = 512;  // full-resolution patch for sub-pixel refinement
    static constexpr int kMaxPatches = 3;

    struct Patch {
        cv::Point2f center;  // full-resolution center in the reference frame
        cv::Mat ref;         // CV_32F full-resolution luma patch of the reference frame
    };
    struct Pending {
        cv::Mat rgb;
        cv::Mat small;  // 1/4-scale luma
        double sharpness = 0.0;
        double calm = 0.0;  // calmDetail
    };

    // Long exposure.
    void setReference(const cv::Mat& y, const cv::Mat& small);
    static double patchError(const cv::Mat& y, const Patch& p, const cv::Point2d& t);
    cv::Point2d refinePatch(const cv::Mat& y, const Patch& p, const cv::Point2d& coarse) const;
    cv::Point2d refineShift(const cv::Mat& y, const cv::Point2d& coarse) const;
    void accumulate(const cv::Mat& rgb);
    // Night.
    bool alignFrame(int index, const cv::Mat& small, Motion& motion) const;
    // [index]: of the frame in the burst, for the log.
    void mergeNightFrame(int index, const cv::Mat& rgb, const cv::Mat& small, double frameSharpness);

    cv::Mat refSmall;      // downscaled luma of the reference frame
    std::vector<Patch> patches;
    cv::Mat hann;          // window for phase correlation
    cv::Mat linearSum;     // Long exposure: CV_32FC3 running sum in linear light
    cv::Mat peak;          // Long exposure: CV_8UC3 per-pixel maximum (light trails)
    cv::Ptr<cv::AlignMTB> mtb = cv::createAlignMTB(5, 4, true);
    std::vector<Pending> pending;
    bool referenceSet = false;
    double referenceSharpness = 0.0;
    Aligner aligner;
    int leftOut = 0;
};

}  // namespace night
