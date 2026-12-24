// Checks with known answers for the native Night code; exits with 1 when one fails. No photos needed.
#include "NightAlign.hpp"
#include "NightDenoise.hpp"
#include "YuvDecode.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

namespace {

int failures = 0;

void check(bool ok, const std::string& what) {
    std::printf("%s  %s\n", ok ? "ok  " : "FAIL", what.c_str());
    if (!ok) ++failures;
}

struct Color {
    const char* name;
    int y, cb, cr;
    std::array<int, 3> rgb;
};

// One flat color in each plane layout an Image can have, with padded rows.
void checkColor(const Color& color, yuv::Range range) {
    constexpr int kW = 36, kH = 20, kStride = 48;
    struct Layout { const char* name; int step; bool vFirst; };
    for (const Layout& l : {Layout{"NV12", 2, false}, Layout{"NV21", 2, true}, Layout{"I420", 1, false}}) {
        std::vector<uint8_t> y(kStride * kH, 77), a(kStride * kH / 2, 77), b(kStride * kH / 2, 77);
        const uint8_t *u = nullptr, *v = nullptr;
        for (int r = 0; r < kH; ++r) std::fill_n(y.begin() + r * kStride, kW, static_cast<uint8_t>(color.y));
        for (int r = 0; r < kH / 2; ++r) {
            for (int c = 0; c < kW / 2; ++c) {
                if (l.step == 1) {
                    a[r * kStride + c] = static_cast<uint8_t>(color.cb);
                    b[r * kStride + c] = static_cast<uint8_t>(color.cr);
                } else {
                    a[r * kStride + 2 * c] = static_cast<uint8_t>(l.vFirst ? color.cr : color.cb);
                    a[r * kStride + 2 * c + 1] = static_cast<uint8_t>(l.vFirst ? color.cb : color.cr);
                }
            }
        }
        u = l.step == 1 ? a.data() : a.data() + (l.vFirst ? 1 : 0);
        v = l.step == 1 ? b.data() : a.data() + (l.vFirst ? 0 : 1);
        cv::Mat rgb;
        bool ok = yuv::toRgb(y.data(), u, v, kW, kH, kStride, kStride, l.step, range, rgb);
        int worst = 0;
        for (int r = 0; ok && r < kH; ++r) {
            for (int c = 0; c < kW; ++c) {
                for (int k = 0; k < 3; ++k) worst = std::max(worst, std::abs(rgb.at<cv::Vec3b>(r, c)[k] - color.rgb[k]));
            }
        }
        ok = ok && worst <= 1;
        const cv::Vec3b got = rgb.empty() ? cv::Vec3b() : rgb.at<cv::Vec3b>(0, 0);
        check(ok, std::string(range == yuv::Range::kFull ? "full " : "limited ") + l.name + " " + color.name + " -> " +
                      std::to_string(got[0]) + "," + std::to_string(got[1]) + "," + std::to_string(got[2]));
    }
}

void checkYuv() {
    for (const Color& c : {
             Color{"black", 0, 128, 128, {0, 0, 0}},
             Color{"near black (Y 8)", 8, 128, 128, {8, 8, 8}},
             Color{"dark gray (Y 16)", 16, 128, 128, {16, 16, 16}},
             Color{"gray", 128, 128, 128, {128, 128, 128}},
             Color{"light gray (Y 235)", 235, 128, 128, {235, 235, 235}},
             Color{"white", 255, 128, 128, {255, 255, 255}},
             Color{"red", 76, 85, 255, {254, 0, 0}},
             Color{"blue", 29, 255, 107, {0, 0, 254}},
         }) {
        checkColor(c, yuv::Range::kFull);
    }
    for (const Color& c : {
             Color{"black", 16, 128, 128, {0, 0, 0}},
             Color{"gray", 126, 128, 128, {128, 128, 128}},
             Color{"white", 235, 128, 128, {255, 255, 255}},
             Color{"red", 81, 90, 240, {254, 0, 0}},
         }) {
        checkColor(c, yuv::Range::kLimited);
    }
    // Every pixel gets its own luma and its 2x2 block's chroma, and limited range is what OpenCV does.
    cv::Mat i420(96, 64, CV_8UC1), want, got;
    cv::RNG rng(1);
    rng.fill(i420, cv::RNG::UNIFORM, 16, 236);
    cv::cvtColor(i420, want, cv::COLOR_YUV2RGB_I420);
    yuv::toRgb(i420.data, i420.data + 64 * 64, i420.data + 64 * 80, 64, 64, 64, 32, 1, yuv::Range::kLimited, got);
    check(cv::norm(want, got, cv::NORM_INF) <= 1, "limited range matches OpenCV on random pixels");
    check(!yuv::toRgb(i420.data, i420.data, i420.data, 4, 4, 4, 4, 3, yuv::Range::kFull, got), "unknown layout is refused");
}

void checkAlign() {
    const auto isStill = [](const night::Motion& m) {
        return std::hypot(m.shift.x, m.shift.y) < 0.01 && std::abs(m.turn) < 1e-5 && std::hypot(m.skew.x, m.skew.y) < 1e-4;
    };
    const auto align = [](const cv::Mat& a, const cv::Mat& b) {
        night::Aligner aligner;
        aligner.setReference(a);
        return aligner.align(b);
    };
    const cv::Size size(1020, 768);
    for (const int level : {0, 7, 128, 255}) {
        const cv::Mat flat(size, CV_8UC1, cv::Scalar(level));
        check(isStill(align(flat, flat)), "two identical blank frames (" + std::to_string(level) + ") don't move");
    }
    check(isStill(align(cv::Mat(size, CV_8UC1, cv::Scalar(40)), cv::Mat(size, CV_8UC1, cv::Scalar(42)))),
          "a blank frame that gets brighter doesn't move");
    cv::Mat ramp(size, CV_8UC1);
    for (int r = 0; r < size.height; ++r) ramp.row(r) = cv::Scalar(20 + r / 8);
    check(isStill(align(ramp, ramp)), "two identical gradients don't move");
    cv::Mat scene(size, CV_8UC1), moved;
    cv::RNG rng(3);
    rng.fill(scene, cv::RNG::UNIFORM, 0, 256);
    cv::GaussianBlur(scene, scene, cv::Size(0, 0), 4.0);
    check(isStill(align(scene, scene)), "two identical textured frames don't move");
    const cv::Matx23d m(1, 0, 9, 0, 1, -5);
    cv::warpAffine(scene, moved, m, size, cv::INTER_LINEAR, cv::BORDER_REFLECT);
    const night::Motion found = align(scene, moved);
    check(std::hypot(found.shift.x + 9, found.shift.y - 5) < 0.1, "a shift of 9,-5 is found");
}

void checkDenoise() {
    // A star of one pixel on a noisy night sky.
    cv::Mat f(1024, 1024, CV_32F), luma;
    cv::RNG rng(5);
    rng.fill(f, cv::RNG::NORMAL, 20 * 257, 4 * 257);
    f.convertTo(luma, CV_16U);
    for (int i = 0; i < 9; ++i) luma.at<uint16_t>(150 + i * 80 + i % 2, 200 + i * 70) = 65535;
    const double before = night::lumaNoise(luma) / 257.0;
    night::denoiseLuma(luma, 1.0);
    double dimmest = 255;
    for (int i = 0; i < 9; ++i) dimmest = std::min(dimmest, luma.at<uint16_t>(150 + i * 80 + i % 2, 200 + i * 70) / 257.0);
    const double after = night::lumaNoise(luma) / 257.0;
    check(dimmest > 245, "single 255 pixels stay bright (dimmest " + std::to_string(dimmest) + ")");
    check(after < 0.35 * before, "noise goes down (" + std::to_string(before) + " -> " + std::to_string(after) + ")");
    // Measured in tiles, the noise must be what the whole picture's finest band gives.
    cv::Mat big(1536, 2040, CV_32F), low, up;
    rng.fill(big, cv::RNG::NORMAL, 60 * 257, 3 * 257);
    cv::GaussianBlur(big, big, cv::Size(0, 0), 0.8);
    big.convertTo(luma, CV_16U);
    luma.convertTo(big, CV_32F);
    cv::pyrDown(big, low);
    cv::pyrUp(low, up, big.size());
    big = cv::abs(big - up);
    std::vector<float> v(big.begin<float>(), big.end<float>());
    std::nth_element(v.begin(), v.begin() + static_cast<long>(v.size() / 2), v.end());
    const double whole = v[v.size() / 2] / 0.6745;
    const double tiles = night::lumaNoise(luma);
    check(std::abs(tiles / whole - 1.0) < 0.12, "noise measured in tiles " + std::to_string(tiles / 257) + ", over the picture " + std::to_string(whole / 257));
}

void checkCaptureStops() {
    // ISO 800 frames count as clean; NightExposure allows ISO 102400 in total.
    const auto near = [](double a, double b) { return std::abs(a - b) < 1e-6; };
    check(near(night::captureStops(102400.0 / 800), 0) && near(night::captureStops(1e30), 0), "frames up to ISO 800 have no extra noise");
    check(near(night::captureStops(102400.0 / 3200), 2), "ISO 3200 frames count 2 stops");
    check(near(night::captureStops(102400.0 / 25600), 5), "ISO 25600 frames count 5 stops");
}

}  // namespace

int main() {
    cv::setNumThreads(4);
    checkYuv();
    checkAlign();
    checkDenoise();
    checkCaptureStops();
    std::printf("%d failed\n", failures);
    return failures ? 1 : 0;
}
