// Luma noise reduction for very dark Night photos: see NightDenoise.cpp.
//
// No JNI/Android headers (like NightMerge.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

namespace night {

// Standard deviation of the noise in a CV_16UC1 luma image, at full size (finest pyramid band).
double lumaNoise(const cv::Mat& luma);

// How much noise reduction a photo with that lumaNoise (in 8-bit levels) gets, 0..1. Fine texture
// alone measures up to about 2, and a clean photo must stay as it is.
double denoiseStrength(double noise);

// Removes noise from [luma] (CV_16UC1, display-encoded) in place. [strength] 0..1 scales the
// thresholds (0 = nothing).
void denoiseLuma(cv::Mat& luma, double strength);

}  // namespace night
