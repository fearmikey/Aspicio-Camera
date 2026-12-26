// Checks with known answers for the native Night code; exits with 1 when one fails. No photos needed.
#include "NightAlign.hpp"
#include "NightDenoise.hpp"
#include "NightPipeline.hpp"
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

// A burst like a dark room with sunlight at the curtain's edge: black but for 2% of it, where the
// noise is far stronger than in the black around it. [cell]: sensor pixels per frame pixel (a crop).
struct Burst {
    std::vector<cv::Mat> frames;
    cv::Mat lit;  // where the light is, in the first frame
};

constexpr int kDarkW = 2048, kDarkH = 1536;

Burst darkBurst(int count, int cell, double step) {
    Burst burst;
    cv::RNG rng(11);
    cv::Mat scene(kDarkH, kDarkW, CV_32F, cv::Scalar(0));
    cv::rectangle(scene, {900, 700, 330, 170}, cv::Scalar(50), cv::FILLED);
    cv::ellipse(scene, {1320, 940}, {190, 40}, 12, 0, 360, cv::Scalar(56), cv::FILLED);
    cv::GaussianBlur(scene, scene, cv::Size(0, 0), 1.5);
    burst.lit = scene > 40;
    for (int i = 0; i < count; ++i) {
        cv::Mat f, noise(kDarkH / cell, kDarkW / cell, CV_32F), rgb;
        cv::warpAffine(scene, f, cv::Matx23d(1, 0, i * step, 0, 1, -i * step / 2), f.size());
        rng.fill(noise, cv::RNG::NORMAL, 0, 1);
        if (cell > 1) cv::resize(noise, noise, scene.size(), 0, 0, cv::INTER_CUBIC);
        cv::Mat strength = 1.0 + f * 0.12;
        f += noise.mul(strength);
        f.convertTo(f, CV_8U);
        cv::cvtColor(f, rgb, cv::COLOR_GRAY2RGB);
        burst.frames.push_back(rgb);
    }
    return burst;
}

void checkDarkBurst() {
    for (const int cell : {1, 4}) {
        const std::string name = cell > 1 ? "dark burst, digital crop: " : "dark burst: ";
        Burst burst = darkBurst(10, cell, 9.0);
        night::NightStacker stacker(kDarkW, kDarkH, false, 5.0);
        for (const cv::Mat& f : burst.frames) {
            cv::Mat gray, small;
            cv::cvtColor(f, gray, cv::COLOR_RGB2GRAY);
            cv::resize(gray, small, cv::Size(kDarkW / 4, kDarkH / 4), 0, 0, cv::INTER_AREA);
            stacker.addNightFrame(f.clone(), small);
            ++stacker.frames;
        }
        const int merged = stacker.robust.frames();
        check(merged == 10, name + std::to_string(merged) + " of 10 frames merged");
        const night::NoiseCurve noise = stacker.robust.noise();
        check(noise.valid, name + "noise is measured");
        if (cell == 1) {
            // White noise of 1 + 0.12 x 50 = 7 levels, averaged over 10 frames (and smoothed by moving them).
            const double total = noise.total(50);
            check(total > 1.3 && total < 2.6, name + "noise of the lit part is " + std::to_string(total) + " (2.2 without moving the frames)");
        } else {
            const float coarse = std::max(noise.sigma[1][50], noise.sigma[2][50]);
            check(coarse > 1.3f * noise.sigma[0][50], name + "its noise is in the coarser bands (" + std::to_string(coarse) + ", finest " + std::to_string(noise.sigma[0][50]) + ")");
        }
        cv::Mat out, luma;
        stacker.finish(1.0, 4.0, out);
        cv::cvtColor(out, luma, cv::COLOR_RGB2GRAY);
        cv::Scalar litMean, litSd, darkMean, darkSd;
        cv::Mat lit, dark;
        cv::erode(burst.lit, lit, cv::Mat(), {-1, -1}, 40);
        cv::dilate(burst.lit, dark, cv::Mat(), {-1, -1}, 120);
        // The reference may be one of the first three frames, up to 18 px away.
        cv::meanStdDev(luma, litMean, litSd, lit);
        cv::meanStdDev(luma, darkMean, darkSd, dark == 0);
        check(litMean[0] > 150, name + "the lit part is bright (" + std::to_string(litMean[0]) + ")");
        check(litSd[0] < 0.05 * litMean[0], name + "and smooth (" + std::to_string(litSd[0]) + ")");
        check(darkMean[0] < 6 && darkSd[0] < 2.5, name + "black stays black (" + std::to_string(darkMean[0]) + " +- " + std::to_string(darkSd[0]) + ")");
    }
    // A dark picture frame on a wall, a quarter of a small pixel off after alignment: still the same.
    cv::Mat wall(384, 512, CV_32F, cv::Scalar(100)), nudged, wallA, wallB;
    cv::rectangle(wall, {150, 100, 200, 160}, cv::Scalar(5), 12);
    cv::GaussianBlur(wall, wall, cv::Size(0, 0), 0.8);
    cv::warpAffine(wall, nudged, cv::Matx23d(1, 0, 0.25, 0, 1, 0.25), wall.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
    wall.convertTo(wallA, CV_8U);
    nudged.convertTo(wallB, CV_8U);
    double leastWeight = 0;
    cv::minMaxLoc(night::matchWeights(wallA, wallB).weights, &leastWeight);
    check(leastWeight > 0, "edges a quarter pixel off are merged (least weight " + std::to_string(leastWeight) + ")");
    // Something lit that moved must not pass for noise, even though nothing else is that bright.
    Burst still = darkBurst(1, 1, 0.0);
    cv::Mat a, b, moved;
    cv::cvtColor(still.frames[0], a, cv::COLOR_RGB2GRAY);
    cv::warpAffine(a, moved, cv::Matx23d(1, 0, 300, 0, 1, 120), a.size());
    cv::resize(a, a, cv::Size(), 0.25, 0.25, cv::INTER_AREA);
    cv::resize(moved, b, cv::Size(), 0.25, 0.25, cv::INTER_AREA);
    cv::Mat litSmall;
    cv::resize(still.lit, litSmall, a.size(), 0, 0, cv::INTER_AREA);
    const cv::Mat inside = litSmall > 200;
    const double weight = cv::mean(night::matchWeights(a, b).weights, inside)[0] / night::kWeightOne;
    check(weight < 0.3, "a lit thing that moved is not merged (weight " + std::to_string(weight) + ")");
}

// A pale wall with a black picture frame, zoomed in: the frame must not decide how bright the wall gets, and
// comes out black, also when the wall is bright already.
void checkBlackFrame() {
    constexpr int kFrames = 8;
    for (const int wall : {116, 172}) {
        const int black = wall == 116 ? 6 : 34;
        cv::Mat scene(kDarkH, kDarkW, CV_8UC3, cv::Scalar::all(wall)), sum, out;
        cv::rectangle(scene, {0, 0, kDarkW * 18 / 100, kDarkH}, cv::Scalar::all(black), cv::FILLED);
        // Its glass and the dark parts of the picture are not quite black: only its edge sets the black point.
        if (wall == 116) cv::rectangle(scene, {kDarkW * 2 / 100, 0, kDarkW * 26 / 100, kDarkH}, cv::Scalar::all(22), cv::FILLED);
        scene.convertTo(sum, CV_16UC3, kFrames);
        night::Log log;
        cv::Mat again = sum.clone(), darker;
        night::nightToneMap(sum, kFrames, 1.0, 32.0, night::NoiseCurve{}, out, log);
        night::nightToneMap(again, kFrames, 1.0, 32.0, night::NoiseCurve{}, darker, log, false, 0.5);
        const cv::Rect onWall(kDarkW / 2, 200, 400, 400);
        check(cv::mean(darker(onWall))[0] < cv::mean(out(onWall))[0] - 25, "exposure correction: a stop less is darker");
        const double wallOut = cv::mean(out(cv::Rect(kDarkW / 2, 200, 400, 400)))[0], blackOut = cv::mean(out(cv::Rect(100, 200, 200, 400)))[0];
        const std::string is = " (wall " + std::to_string(wallOut) + ", black " + std::to_string(blackOut) + ")";
        if (wall == 116) check(wallOut > 140 && wallOut < 160, "black frame: a dim wall is brightened" + is);
        else check(wallOut > 140 && wallOut < 160 && blackOut < 24, "black frame: a bright wall comes down to the same level, black is black" + is);
    }
}

// A dim room as auto-exposure hands it over: a gray wall, a lamp and a shadow that light in the lens
// keeps from being black. Its noise comes in blotches. The first frame (the test frame) has more of it.
void checkDimRoom() {
    constexpr int kFrames = 8;
    cv::Mat scene(kDarkH, kDarkW, CV_32F, cv::Scalar(86));
    cv::rectangle(scene, {1200, 500, 420, 260}, cv::Scalar(205), cv::FILLED);
    cv::rectangle(scene, {1700, 300, 160, 900}, cv::Scalar(32), cv::FILLED);
    cv::rectangle(scene, {300, 1300, 500, 40}, cv::Scalar(120), cv::FILLED);
    cv::GaussianBlur(scene, scene, cv::Size(0, 0), 2.0);
    const cv::Rect wall(200, 300, 800, 800), lamp(1260, 560, 300, 140), shadow(1740, 400, 80, 700);
    cv::RNG rng(23);
    night::NightStacker stacker(kDarkW, kDarkH, false, 5.0);
    for (int i = 0; i < kFrames; ++i) {
        cv::Mat f = scene.clone(), rgb, small;
        for (const int cell : {4, 8, 24}) {
            cv::Mat noise(kDarkH / cell, kDarkW / cell, CV_32F);
            rng.fill(noise, cv::RNG::NORMAL, 0, i == 0 ? 2.1 : 1.4);
            cv::resize(noise, noise, scene.size(), 0, 0, cv::INTER_CUBIC);
            f += noise;
        }
        f.convertTo(f, CV_8U);
        cv::resize(f, small, cv::Size(kDarkW / 4, kDarkH / 4), 0, 0, cv::INTER_AREA);
        cv::cvtColor(f, rgb, cv::COLOR_GRAY2RGB);
        stacker.addNightFrame(std::move(rgb), small);
        ++stacker.frames;
    }
    check(stacker.robust.frames() == kFrames, "dim room: all frames merged");
    bool noisyReference = false;
    for (const std::string& line : stacker.log.lines) noisyReference = noisyReference || line.find("reference is frame 0") != std::string::npos;
    check(!noisyReference, "dim room: the noisiest frame is not the reference");
    // Blotches of the plain wall, 8 px and up, before and after.
    const auto blotches = [&](const cv::Mat& image) {
        cv::Mat f, fine, coarse;
        image(wall).convertTo(f, CV_32F);
        cv::GaussianBlur(f, fine, cv::Size(0, 0), 3.0);
        cv::GaussianBlur(f, coarse, cv::Size(0, 0), 24.0);
        cv::Scalar mean, sd;
        cv::meanStdDev(fine - coarse, mean, sd);
        return sd[0];
    };
    const cv::Mat sums = stacker.robust.smallFrameSum(scene.size());
    cv::Mat merged(kDarkH, kDarkW, CV_32F), out, luma;
    for (int r = 0; r < kDarkH; ++r) {
        for (int c = 0; c < kDarkW; ++c) merged.at<float>(r, c) = static_cast<float>(sums.at<cv::Vec3w>(r, c)[1]) / kFrames;
    }
    stacker.finish(1.0, 32.0, out);
    cv::cvtColor(out, luma, cv::COLOR_RGB2GRAY);
    const double wallMean = cv::mean(luma(wall))[0], lampMean = cv::mean(luma(lamp))[0], shadowMean = cv::mean(luma(shadow))[0];
    check(wallMean > 70 && wallMean < 100, "dim room: the wall is not washed out (" + std::to_string(wallMean) + ", 86 in the frames)");
    check(lampMean > 200, "dim room: the lamp stays bright (" + std::to_string(lampMean) + ")");
    check(shadowMean < 20, "dim room: the shadow is dark (" + std::to_string(shadowMean) + ", 32 in the frames)");
    const double before = blotches(merged), after = blotches(luma);
    check(after < 0.5 * before, "dim room: the wall's blotches go (" + std::to_string(before) + " -> " + std::to_string(after) + ")");
}

void checkReach() {
    // Zoomed in, a frame may lie much further away.
    cv::Mat scene(768, 1020, CV_8UC1), moved;
    cv::RNG rng(4);
    rng.fill(scene, cv::RNG::UNIFORM, 0, 256);
    cv::GaussianBlur(scene, scene, cv::Size(0, 0), 4.0);
    cv::warpAffine(scene, moved, cv::Matx23d(1, 0, 85, 0, 1, -40), scene.size(), cv::INTER_LINEAR, cv::BORDER_REFLECT);
    night::Aligner aligner(5.0);
    aligner.setReference(scene);
    const night::Motion found = aligner.align(moved);
    check(std::hypot(found.shift.x + 85, found.shift.y - 40) < 0.2, "at 5x a shift of 85,-40 is found (" + std::to_string(found.shift.x) + "," + std::to_string(found.shift.y) + ")");
}

// The faster stand-in for cv::warpAffine, borders included.
void checkMove() {
    cv::RNG rng(3);
    cv::Mat image(300, 401, CV_8UC3), want, got, difference;
    rng.fill(image, cv::RNG::UNIFORM, 0, 256);
    double worst = 0;
    for (int i = 0; i < 6; ++i) {
        night::Motion motion;
        if (i > 0) motion = {{rng.uniform(-60., 60.), rng.uniform(-60., 60.)}, rng.uniform(-.03, .03), {rng.uniform(-.01, .01), rng.uniform(-.01, .01)}};
        const cv::Matx23d map = motion.map({200, 149.5});
        cv::warpAffine(image, want, map, image.size(), cv::INTER_CUBIC | cv::WARP_INVERSE_MAP, cv::BORDER_REFLECT);
        night::moveCubic(image, map, got);
        cv::absdiff(want, got, difference);
        double most = 0;
        cv::minMaxLoc(difference.reshape(1), nullptr, &most);
        worst = std::max(worst, most);
    }
    check(worst <= 1, "frames are moved like cv::warpAffine does (off by " + std::to_string(worst) + " at most)");
}

}  // namespace

int main() {
    cv::setNumThreads(4);
    checkYuv();
    checkAlign();
    checkDenoise();
    checkCaptureStops();
    checkReach();
    checkMove();
    checkDarkBurst();
    checkDimRoom();
    checkBlackFrame();
    std::printf("%d failed\n", failures);
    return failures ? 1 : 0;
}
