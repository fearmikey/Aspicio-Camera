// A dark Night photo is limited by noise, and its merged noise is coarse (the camera's own
// processing smears it over several pixels), so a small median or blur leaves blotches. The luma
// is split into bands of a Laplacian pyramid; in each band the noise level is measured on the
// picture itself (the median magnitude: most of a band is flat) and coefficients that do not
// rise above it are shrunk, judged on their neighborhood so that edges stay and single specks go.

#include "NightDenoise.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <vector>

namespace night {
namespace {

constexpr int kBands = 5;
// Threshold per band, in units of that band's noise (finest first).
constexpr float kThreshold[kBands] = {2.2f, 2.0f, 1.7f, 1.3f, 0.9f};

// Noise of a zero-mean band: median(|x|) / 0.6745, on a subsample.
float bandSigma(const cv::Mat& band) {
    std::vector<float> v;
    const int step = std::max(1, static_cast<int>(std::sqrt(static_cast<double>(band.total()) / 65536.0)));
    v.reserve(band.total() / (step * step) + 1);
    for (int r = 0; r < band.rows; r += step) {
        const auto* p = band.ptr<float>(r);
        for (int c = 0; c < band.cols; c += step) v.push_back(std::abs(p[c]));
    }
    if (v.empty()) return 0.0f;
    auto mid = v.begin() + static_cast<long>(v.size() / 2);
    std::nth_element(v.begin(), mid, v.end());
    return *mid / 0.6745f;
}

}  // namespace

double lumaNoise(const cv::Mat& luma) {
    CV_Assert(luma.type() == CV_16UC1);
    cv::Mat f, low, up;
    luma.convertTo(f, CV_32F);
    cv::pyrDown(f, low);
    cv::pyrUp(low, up, f.size());
    f -= up;
    return bandSigma(f);
}

double denoiseStrength(double noise) {
    constexpr double kFrom = 2.5;
    constexpr double kFull = 5.0;
    return std::clamp((noise - kFrom) / (kFull - kFrom), 0.0, 1.0);
}

void denoiseLuma(cv::Mat& luma, double strength) {
    CV_Assert(luma.type() == CV_16UC1);
    if (strength <= 0.0 || std::min(luma.cols, luma.rows) < (1 << (kBands + 2))) return;
    cv::Mat current;
    luma.convertTo(current, CV_32F);
    std::vector<cv::Mat> bands;
    for (int i = 0; i < kBands; ++i) {
        cv::Mat low, up;
        cv::pyrDown(current, low);
        cv::pyrUp(low, up, current.size());
        current -= up;
        up.release();
        const float t = static_cast<float>(strength) * kThreshold[i] * bandSigma(current);
        if (t > 0.0f) {
            // Wiener-like gain from the band's local energy: 0 where it is all noise.
            cv::Mat energy;
            cv::multiply(current, current, energy);
            cv::GaussianBlur(energy, energy, cv::Size(5, 5), 1.2);
            const float t2 = t * t;
            cv::parallel_for_(cv::Range(0, current.rows), [&](const cv::Range& range) {
                for (int r = range.start; r < range.end; ++r) {
                    auto* x = current.ptr<float>(r);
                    const auto* e = energy.ptr<float>(r);
                    for (int c = 0; c < current.cols; ++c) x[c] *= std::max(0.0f, 1.0f - t2 / std::max(e[c], 1e-3f));
                }
            });
        }
        // 16-bit is plenty for a difference band and halves the memory (12 MP).
        cv::Mat band;
        current.convertTo(band, CV_16S);
        bands.push_back(band);
        current = low;
    }
    for (int i = kBands - 1; i >= 0; --i) {
        cv::Mat up;
        cv::pyrUp(current, up, bands[i].size());
        cv::add(up, bands[i], up, cv::noArray(), CV_32F);
        bands[i].release();
        current = up;
    }
    current.convertTo(luma, CV_16U);
}

}  // namespace night
