// Night merge quality: which burst frame is the reference, which frames are left out, and a
// merge that weights each region of a frame by how well it matches the reference. See
// NightMerge.hpp.

#include "NightMerge.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <iterator>
#include <mutex>
#include <vector>

namespace night {
namespace {

// Median of a CV_32F image (approximate: on a subsample of at most ~64k pixels).
double approxMedian(const cv::Mat& m) {
    std::vector<float> v;
    const int step = std::max(1, static_cast<int>(std::sqrt(static_cast<double>(m.total()) / 65536.0)));
    v.reserve(m.total() / (step * step) + 1);
    for (int r = 0; r < m.rows; r += step) {
        const auto* p = m.ptr<float>(r);
        for (int c = 0; c < m.cols; c += step) v.push_back(p[c]);
    }
    if (v.empty()) return 0.0;
    auto mid = v.begin() + static_cast<long>(v.size() / 2);
    std::nth_element(v.begin(), mid, v.end());
    return *mid;
}

inline int lumaOf(const uint8_t* rgb) { return (77 * rgb[0] + 150 * rgb[1] + 29 * rgb[2] + 128) >> 8; }

// Brightness steps for the tolerance of matchWeights (8-bit levels).
constexpr float kLevelSteps[] = {0, 3, 7, 14, 28, 56, 112, 180, 256};
constexpr int kLevelBins = static_cast<int>(std::size(kLevelSteps)) - 1;
// A tile's typical difference between two frames, from the calm quarter of the reference's own
// fine structure at that brightness (measured on simulated noise). It keeps something that moved,
// and is alone at its brightness, from passing for noise.
constexpr float kDifferencePerStructure = 2.6f;

// A tile that differs by less than this many times the noise counts as its surroundings do (a
// square of kAround pixels, by this much more), if they match better.
constexpr float kSpeckNoise = 4.0f;
constexpr int kAround = 3 * kTile;
constexpr float kSpeckAround = 1.3f;
// Along an edge two frames also differ by its slope times what alignment leaves (in small pixels). Taken for
// movement, edges came from the reference alone and stood out ragged from the smooth rest.
constexpr float kEdgeShift = 0.35f;

float quantile(std::vector<float>& v, double q) {
    auto at = v.begin() + static_cast<long>(static_cast<double>(v.size() - 1) * q);
    std::nth_element(v.begin(), at, v.end());
    return *at;
}

}  // namespace

double sharpness(const cv::Mat& small) {
    CV_Assert(small.type() == CV_8UC1 && !small.empty());
    // A light blur first: in a dark frame the Laplacian of the raw pixels is mostly noise,
    // which is about the same in every frame and would hide the difference that shake makes.
    cv::Mat blurred, lap;
    cv::GaussianBlur(small, blurred, cv::Size(0, 0), kSharpnessBlurSigma);
    cv::Laplacian(blurred, lap, CV_32F, 3);
    cv::Scalar mean, stddev;
    cv::meanStdDev(lap, mean, stddev);
    return stddev[0] * stddev[0];
}

double calmDetail(const cv::Mat& small) {
    CV_Assert(small.type() == CV_8UC1 && !small.empty());
    constexpr int kSide = 32;
    cv::Mat blurred, lap;
    cv::GaussianBlur(small, blurred, cv::Size(0, 0), kSharpnessBlurSigma);
    cv::Laplacian(blurred, lap, CV_32F, 3);
    std::vector<float> tiles;
    for (int y = 0; y + kSide <= lap.rows; y += kSide) {
        for (int x = 0; x + kSide <= lap.cols; x += kSide) {
            cv::Scalar mean, stddev;
            cv::meanStdDev(lap(cv::Rect(x, y, kSide, kSide)), mean, stddev);
            tiles.push_back(static_cast<float>(stddev[0] * stddev[0]));
        }
    }
    return tiles.empty() ? 0.0 : quantile(tiles, 0.25);
}

Match matchWeights(const cv::Mat& refSmall, const cv::Mat& alignedSmall) {
    CV_Assert(refSmall.type() == CV_8UC1 && alignedSmall.type() == CV_8UC1 && refSmall.size() == alignedSmall.size());
    Match match;
    cv::Mat a, b, diff;
    refSmall.convertTo(a, CV_32F);
    alignedSmall.convertTo(b, CV_32F);
    cv::absdiff(a, b, diff);
    // Mean difference over a tile around each pixel (kTile small pixels = 4x that at full size).
    cv::Mat local;
    cv::boxFilter(diff, local, CV_32F, cv::Size(kTile, kTile));
    // Noise comes in blotches as large as a tile: here and there one stands out on a plain wall. Left
    // out in every frame, it would stay in the picture as a dark or colored speck.
    cv::Mat around;
    cv::boxFilter(diff, around, CV_32F, cv::Size(kAround, kAround));
    // What a well-aligned region differs by (noise between the two frames): the typical tile,
    // since most of a handheld frame is static and aligned. Never below kNoiseFloor levels.
    match.noise = std::max(approxMedian(local), kNoiseFloor);
    // In a mostly black frame that is the noise of black, nearly none, and the few lit parts would
    // all be taken for moving: brighter parts than most of the frame have their own.
    cv::Mat level, structure;
    cv::boxFilter(a, level, CV_32F, cv::Size(kTile, kTile));
    cv::GaussianBlur(a, structure, cv::Size(0, 0), 1.5);
    cv::absdiff(a, structure, structure);
    cv::boxFilter(structure, structure, CV_32F, cv::Size(kTile, kTile));
    cv::Mat slopeX, slopeY, slope, smooth;
    cv::GaussianBlur(a, smooth, cv::Size(0, 0), 0.8);
    cv::Sobel(smooth, slopeX, CV_32F, 1, 0, 3, 1.0 / 8);
    cv::Sobel(smooth, slopeY, CV_32F, 0, 1, 3, 1.0 / 8);
    cv::magnitude(slopeX, slopeY, slope);
    cv::boxFilter(slope, slope, CV_32F, cv::Size(kTile, kTile));
    std::vector<float> differences[kLevelBins], structures[kLevelBins];
    const auto binOf = [](float v) {
        int i = 0;
        while (i + 1 < kLevelBins && v >= kLevelSteps[i + 1]) ++i;
        return i;
    };
    for (int r = 0; r < local.rows; r += 2) {
        const auto* d = local.ptr<float>(r);
        const auto* l = level.ptr<float>(r);
        const auto* s = structure.ptr<float>(r);
        for (int c = 0; c < local.cols; c += 2) {
            const int i = binOf(l[c]);
            differences[i].push_back(d[c]);
            structures[i].push_back(s[c]);
        }
    }
    const double typicalLevel = approxMedian(level);
    std::array<float, 256> tolerated;
    float bins[kLevelBins];
    for (int i = 0; i < kLevelBins; ++i) {
        bins[i] = static_cast<float>(match.noise);
        if (kLevelSteps[i + 1] <= typicalLevel || differences[i].size() < 100) continue;
        bins[i] = std::max(bins[i], std::min(quantile(differences[i], 0.5), kDifferencePerStructure * quantile(structures[i], 0.25)));
        match.mostNoise = std::max(match.mostNoise, static_cast<double>(bins[i]));
    }
    for (int v = 0; v < 256; ++v) tolerated[v] = bins[binOf(static_cast<float>(v))];
    match.weights.create(local.size(), CV_8UC1);
    double sum = 0.0;
    for (int r = 0; r < local.rows; ++r) {
        const auto* d = local.ptr<float>(r);
        const auto* l = level.ptr<float>(r);
        const auto* o = around.ptr<float>(r);
        const auto* e = slope.ptr<float>(r);
        auto* w = match.weights.ptr<uint8_t>(r);
        for (int c = 0; c < local.cols; ++c) {
            // Full weight up to lo, none from hi, linear in between.
            const float n = tolerated[std::clamp(static_cast<int>(l[c]), 0, 255)];
            const float lo = static_cast<float>(kAcceptNoise) * n, hi = static_cast<float>(kRejectNoise) * n;
            const float differs = d[c] < kSpeckNoise * n ? std::min(d[c], kSpeckAround * o[c]) : d[c];
            const float moved = std::max(0.f, differs - kEdgeShift * e[c]);
            const float t = std::clamp((hi - moved) / (hi - lo), 0.f, 1.f);
            w[c] = static_cast<uint8_t>(std::lround(t * kWeightOne));
            sum += t;
        }
    }
    match.meanWeight = sum / static_cast<double>(local.total());
    return match;
}

void RobustSum::add(const cv::Mat& rgb, const cv::Mat& smallWeights) {
    CV_Assert(rgb.type() == CV_8UC3 && !rgb.empty());
    if (frames_ >= kMaxFrames) return;  // the 16-bit sums are full
    if (sum_.empty()) {
        sum_ = cv::Mat::zeros(rgb.size(), CV_16UC3);
        weight_ = cv::Mat::zeros(rgb.size(), CV_16UC1);
        turns_ = cv::Mat::zeros(rgb.size(), CV_16SC1);
        turnWeight_ = cv::Mat::zeros(rgb.size(), CV_8SC1);
    }
    CV_Assert(rgb.size() == sum_.size());
    cv::Mat w;
    if (!smallWeights.empty()) cv::resize(smallWeights, w, rgb.size(), 0, 0, cv::INTER_LINEAR);
    const int turn = frames_ % 2 ? -1 : 1;
    cv::parallel_for_(cv::Range(0, rgb.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* src = rgb.ptr<uint8_t>(r);
            const auto* wr = w.empty() ? nullptr : w.ptr<uint8_t>(r);
            auto* dst = sum_.ptr<uint16_t>(r);
            auto* ws = weight_.ptr<uint16_t>(r);
            auto* t = turns_.ptr<int16_t>(r);
            auto* tw = turnWeight_.ptr<int8_t>(r);
            for (int c = 0; c < rgb.cols; ++c, src += 3, dst += 3) {
                const int k = wr ? wr[c] : kWeightOne;
                if (k == 0) continue;
                t[c] = cv::saturate_cast<int16_t>(t[c] + turn * k * lumaOf(src));
                tw[c] = cv::saturate_cast<int8_t>(tw[c] + turn * k);
                dst[0] = static_cast<uint16_t>(dst[0] + k * src[0]);
                dst[1] = static_cast<uint16_t>(dst[1] + k * src[1]);
                dst[2] = static_cast<uint16_t>(dst[2] + k * src[2]);
                ws[c] = static_cast<uint16_t>(ws[c] + k);
            }
        }
    });
    ++frames_;
}

cv::Mat RobustSum::smallFrameSum(const cv::Size& size) const {
    cv::Mat sum, weight;
    cv::resize(sum_, sum, size, 0, 0, cv::INTER_AREA);
    cv::resize(weight_, weight, size, 0, 0, cv::INTER_AREA);
    cv::Mat out(size, CV_16UC3);
    for (int r = 0; r < size.height; ++r) {
        const auto* s = sum.ptr<uint16_t>(r);
        const auto* w = weight.ptr<uint16_t>(r);
        auto* d = out.ptr<uint16_t>(r);
        for (int c = 0; c < size.width; ++c, s += 3, d += 3) {
            const double scale = static_cast<double>(frames_) / std::max<int>(w[c], 1);
            // Sum and weight are rounded separately: stay inside the tone map's table.
            for (int k = 0; k < 3; ++k) {
                d[k] = static_cast<uint16_t>(std::min(std::lround(s[k] * scale), 255L * frames_));
            }
        }
    }
    return out;
}

NoiseCurve RobustSum::noise(int every) const {
    if (frames_ < 3) return {};
    constexpr int kSide = 256;
    const int across = sum_.cols / kSide, down = sum_.rows / kSide;
    if (across < 1 || down < 1) return {};
    NoiseMeter all;
    std::mutex lock;
    cv::parallel_for_(cv::Range(0, (across * down + every - 1) / every), [&](const cv::Range& range) {
        NoiseMeter meter;
        cv::Mat noise(kSide, kSide, CV_32F), mean(kSide, kSide, CV_32F);
        for (int k = range.start; k < range.end; ++k) {
            const int i = k * every;
            const int x = i % across * kSide, y = i / across * kSide;
            for (int r = 0; r < kSide; ++r) {
                const auto* s = sum_.ptr<uint16_t>(y + r) + 3 * x;
                const auto* w = weight_.ptr<uint16_t>(y + r) + x;
                const auto* t = turns_.ptr<int16_t>(y + r) + x;
                const auto* tw = turnWeight_.ptr<int8_t>(y + r) + x;
                auto* n = noise.ptr<float>(r);
                auto* m = mean.ptr<float>(r);
                for (int c = 0; c < kSide; ++c, s += 3) {
                    const float inv = 1.0f / static_cast<float>(w[c]);  // the reference has full weight
                    const float share = static_cast<float>(tw[c]) * inv;
                    const float luma = (77.0f * s[0] + 150.0f * s[1] + 29.0f * s[2]) * inv / 256.0f;
                    // Few frames match there: nothing to compare.
                    const bool known = std::abs(share) < 0.6f;
                    n[c] = known ? (static_cast<float>(t[c]) * inv - share * luma) / std::sqrt(1.0f - share * share) : 0.0f;
                    m[c] = known ? luma : -1000.0f;  // still negative after smoothing next to it
                }
            }
            meter.add(noise, mean);
        }
        const std::lock_guard<std::mutex> hold(lock);
        all.add(meter);
    });
    return all.curve();
}

cv::Mat RobustSum::frameSum() {
    turns_.release();
    turnWeight_.release();
    cv::Mat out(sum_.size(), CV_16UC3);
    const int n = frames_;
    cv::parallel_for_(cv::Range(0, sum_.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* s = sum_.ptr<uint16_t>(r);
            const auto* ws = weight_.ptr<uint16_t>(r);
            auto* d = out.ptr<uint16_t>(r);
            for (int c = 0; c < sum_.cols; ++c, s += 3, d += 3) {
                // The reference always has full weight, so ws > 0.
                const double scale = static_cast<double>(n) / std::max<int>(ws[c], 1);
                for (int k = 0; k < 3; ++k) d[k] = static_cast<uint16_t>(std::lround(s[k] * scale));
            }
        }
    });
    sum_.release();
    weight_.release();
    return out;
}

}  // namespace night
