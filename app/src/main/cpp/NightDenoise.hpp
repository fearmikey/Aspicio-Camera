// Noise reduction for very dark Night photos: see NightDenoise.cpp.
//
// No JNI/Android headers (like NightMerge.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

namespace night {

// Standard deviation of the noise in a CV_16UC1 luma image, at full size (finest pyramid band), in
// the calm parts of the picture.
double lumaNoise(const cv::Mat& luma);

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

// Smooths the color blotches of a dark photo in a 1/4-scale chroma channel (CV_16UC1) in place,
// but keeps what stands out from them: lamps, signs. [strength] as for denoiseLuma.
void denoiseSmallChroma(cv::Mat& small, double strength);

}  // namespace night
