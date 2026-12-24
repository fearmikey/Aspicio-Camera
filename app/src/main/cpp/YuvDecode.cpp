// A camera's YUV_420_888 stream has the data space JFIF unless the app asks for another one: BT.601
// with all values from 0 to 255 (StreamConfigurationMap.imageFormatToDataspace, PublicFormat.cpp and
// the CTS test ImageReaderTest.testImageReaderBuilderSetImageFormat in AOSP). OpenCV's
// COLOR_YUV2RGB_NV21/NV12/I420 expect video range instead (Y 16..235): on camera frames they turn
// everything up to 16 into black, everything from 235 into white and stretch the rest by 1.16. In a
// dark frame most of the picture sits below 16, so it was gone before the merge could brighten it.

#include "YuvDecode.hpp"

#include <algorithm>

namespace yuv {
namespace {

// 16.16 fixed point.
struct Matrix {
    int black;  // Y code of black
    int luma;
    int rv, gu, gv, bu;
};

constexpr Matrix kFullMatrix{0, 65536, 91881, 22554, 46802, 116130};       // 1.402, 0.344136, 0.714136, 1.772
constexpr Matrix kLimitedMatrix{16, 76309, 104597, 25675, 53279, 132201};  // x 255/219 and 255/224

inline uint8_t clip(int v) { return static_cast<uint8_t>(std::clamp(v >> 16, 0, 255)); }

}  // namespace

bool toRgb(const uint8_t* y, const uint8_t* u, const uint8_t* v, int width, int height, int yRowStride,
           int uvRowStride, int uvPixelStride, Range range, cv::Mat& rgbOut) {
    if (uvPixelStride != 1 && uvPixelStride != 2) return false;
    const Matrix m = range == Range::kLimited ? kLimitedMatrix : kFullMatrix;
    rgbOut.create(height, width, CV_8UC3);
    const int lastChromaRow = std::max(height / 2 - 1, 0);
    const int lastChromaColumn = std::max(width / 2 - 1, 0);
    cv::parallel_for_(cv::Range(0, height), [&](const cv::Range& rows) {
        for (int r = rows.start; r < rows.end; ++r) {
            const uint8_t* yr = y + static_cast<size_t>(r) * yRowStride;
            const size_t chromaRow = static_cast<size_t>(std::min(r / 2, lastChromaRow)) * uvRowStride;
            const uint8_t* ur = u + chromaRow;
            const uint8_t* vr = v + chromaRow;
            uint8_t* out = rgbOut.ptr<uint8_t>(r);
            for (int c = 0; c < width; c += 2) {
                const int i = std::min(c / 2, lastChromaColumn) * uvPixelStride;
                const int cb = ur[i] - 128, cr = vr[i] - 128;
                constexpr int kHalf = 1 << 15;
                const int red = m.rv * cr + kHalf;
                const int green = kHalf - m.gu * cb - m.gv * cr;
                const int blue = m.bu * cb + kHalf;
                for (int k = c; k < std::min(c + 2, width); ++k, out += 3) {
                    const int luma = (yr[k] - m.black) * m.luma;
                    out[0] = clip(luma + red);
                    out[1] = clip(luma + green);
                    out[2] = clip(luma + blue);
                }
            }
        }
    });
    return true;
}

}  // namespace yuv
