// Camera YUV_420_888 frames to RGB: see YuvDecode.cpp.
//
// No JNI/Android headers (like NightMerge.cpp), so a desktop harness can build it.
#pragma once

#include <opencv2/core.hpp>

#include <cstdint>

namespace yuv {

// Which 8-bit code values carry the picture.
enum class Range {
    kFull,     // 0..255 for Y, Cb and Cr (JFIF): what Android cameras deliver
    kLimited,  // Y 16..235, Cb and Cr 16..240 (video)
};

// Converts a YUV_420_888 image (three plane pointers with strides, as android.media.Image gives
// them) to RGB with the BT.601 matrix. The chroma planes may be separate (pixel stride 1) or
// interleaved in either order (pixel stride 2). False for any other layout.
bool toRgb(const uint8_t* y, const uint8_t* u, const uint8_t* v, int width, int height, int yRowStride,
           int uvRowStride, int uvPixelStride, Range range, cv::Mat& rgbOut);

}  // namespace yuv
