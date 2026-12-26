// A camera's YUV_420_888 stream has the data space JFIF unless the app asks for another one: BT.601
// with all values from 0 to 255 (StreamConfigurationMap.imageFormatToDataspace, PublicFormat.cpp and
// the CTS test ImageReaderTest.testImageReaderBuilderSetImageFormat in AOSP). OpenCV's
// COLOR_YUV2RGB_NV21/NV12/I420 expect video range instead (Y 16..235): on camera frames they turn
// everything up to 16 into black, everything from 235 into white and stretch the rest by 1.16. In a
// dark frame most of the picture sits below 16, so it was gone before the merge could brighten it.

#include "YuvDecode.hpp"

#include <opencv2/core/hal/intrin.hpp>

#include <algorithm>
#include <vector>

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
        // What the chroma adds to each channel, per pixel pair, for one row of the picture.
        std::vector<int> add(static_cast<size_t>(3) * (width + 1));
        int* red = add.data();
        int* green = red + width + 1;
        int* blue = green + width + 1;
        int have = -1;
        for (int r = rows.start; r < rows.end; ++r) {
            const uint8_t* yr = y + static_cast<size_t>(r) * yRowStride;
            const int chromaRow = std::min(r / 2, lastChromaRow);
            if (chromaRow != have) {
                have = chromaRow;
                const uint8_t* ur = u + static_cast<size_t>(chromaRow) * uvRowStride;
                const uint8_t* vr = v + static_cast<size_t>(chromaRow) * uvRowStride;
                constexpr int kHalf = 1 << 15;
                const int offset = kHalf - m.black * m.luma;
                for (int c = 0; c < width; c += 2) {
                    const int i = std::min(c / 2, lastChromaColumn) * uvPixelStride;
                    const int cb = ur[i] - 128, cr = vr[i] - 128;
                    red[c] = red[c + 1] = offset + m.rv * cr;
                    green[c] = green[c + 1] = offset - m.gu * cb - m.gv * cr;
                    blue[c] = blue[c + 1] = offset + m.bu * cb;
                }
            }
            uint8_t* out = rgbOut.ptr<uint8_t>(r);
            int c = 0;
#if CV_SIMD128
            const cv::v_int32x4 scale = cv::v_setall_s32(m.luma);
            for (; c + 16 <= width; c += 16) {
                cv::v_uint16x8 low, high;
                cv::v_expand(cv::v_load(yr + c), low, high);
                cv::v_int32x4 luma[4];
                cv::v_expand(cv::v_reinterpret_as_s16(low), luma[0], luma[1]);
                cv::v_expand(cv::v_reinterpret_as_s16(high), luma[2], luma[3]);
                for (cv::v_int32x4& l : luma) l = cv::v_mul(l, scale);
                const auto channel = [&](const int* chroma) {
                    cv::v_int32x4 x[4];
                    for (int k = 0; k < 4; ++k) x[k] = cv::v_shr<16>(cv::v_add(luma[k], cv::v_load(chroma + c + 4 * k)));
                    return cv::v_pack_u(cv::v_pack(x[0], x[1]), cv::v_pack(x[2], x[3]));
                };
                cv::v_store_interleave(out + 3 * c, channel(red), channel(green), channel(blue));
            }
#endif
            for (; c < width; ++c) {
                const int luma = yr[c] * m.luma;
                out[3 * c] = clip(luma + red[c]);
                out[3 * c + 1] = clip(luma + green[c]);
                out[3 * c + 2] = clip(luma + blue[c]);
            }
        }
    });
    return true;
}

}  // namespace yuv
