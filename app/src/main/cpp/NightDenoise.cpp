// A dark Night photo is limited by noise, and its merged noise is coarse (the camera's own
// processing smears it over several pixels), so a small median or blur leaves blotches. The luma
// is split into bands of a Laplacian pyramid; in each band the noise level is measured on the
// calmest parts of the picture and coefficients that do not rise above it are shrunk, judged on
// their neighborhood so that edges stay and single specks go.
//
// Measured over the whole band instead, a brick wall or foliage passes for noise and is smoothed
// away, and window blinds vanish altogether: their slats fill every part of the coarse bands. So
// a coarse band also never counts as noisier than merged noise can be next to the finest band.

#include "NightDenoise.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <utility>
#include <vector>

namespace night {
namespace {

constexpr int kBands = 5;
// Threshold per band, in units of that band's noise (finest first).
constexpr float kThreshold[kBands] = {1.65f, 1.5f, 1.3f, 1.0f, 0.7f};
// Most noise a band can have, as a share of the finest band's.
constexpr float kMostNoise[kBands] = {1.0f, 1.0f, 0.75f, 0.5f, 0.35f};
// The noise is measured in tiles, this many across; this share of them is calmer than the level.
constexpr int kTilesAcross = 32;
constexpr double kCalmShare = 0.10;
// Tiles darker or brighter than this (8-bit levels) are clipped: no noise left to measure.
constexpr double kDarkest = 8.0;
constexpr double kBrightest = 247.0;
// The gain left for frames at ISO 800: NightExposure.MAX_MERGED_SENSITIVITY (102400) / 800. Change
// both together (NightExposureTest checks the Kotlin side).
constexpr double kCleanMaxGain = 128.0;
// Color blotches: what is left at 1/4 scale after a blur of this many (small) pixels, and the
// threshold in units of its noise.
constexpr double kBlotchSigma = 4.0;
constexpr double kBlotchThreshold = 3.0;

// Shrinks [band] where its local energy does not rise above the threshold [t] (Wiener-like gain:
// 0 where it is all noise). The neighborhood is wide enough that single specks go too.
void shrink(cv::Mat& band, float t) {
    if (t <= 0.0f) return;
    cv::Mat energy;
    cv::multiply(band, band, energy);
    cv::GaussianBlur(energy, energy, cv::Size(7, 7), 1.8);
    const float t2 = t * t;
    cv::parallel_for_(cv::Range(0, band.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            auto* x = band.ptr<float>(r);
            const auto* e = energy.ptr<float>(r);
            for (int c = 0; c < band.cols; ++c) x[c] *= std::max(0.0f, 1.0f - t2 / std::max(e[c], 1e-3f));
        }
    });
}

int tileSize(const cv::Mat& image) { return std::max(8, image.cols / kTilesAcross); }

// median(|x|) of one tile of a zero-mean band, or -1 where the picture is clipped. [low] is the
// picture without the band (16-bit levels).
float tileNoise(const cv::Mat& band, const cv::Mat& low) {
    const double level = cv::mean(low)[0] / 257.0;
    if (level < kDarkest || level > kBrightest) return -1.0f;
    const int step = std::max(1, band.cols / 24);
    std::vector<float> v;
    for (int r = 0; r < band.rows; r += step) {
        const auto* p = band.ptr<float>(r);
        for (int c = 0; c < band.cols; c += step) v.push_back(std::abs(p[c]));
    }
    auto mid = v.begin() + static_cast<long>(v.size() / 2);
    std::nth_element(v.begin(), mid, v.end());
    return *mid;
}

// Noise (standard deviation) of the calm tiles, from their tileNoise.
float calmSigma(std::vector<float> tiles) {
    tiles.erase(std::remove_if(tiles.begin(), tiles.end(), [](float t) { return t < 0.0f; }), tiles.end());
    if (tiles.empty()) return 0.0f;
    auto calm = tiles.begin() + static_cast<long>(static_cast<double>(tiles.size() - 1) * kCalmShare);
    std::nth_element(tiles.begin(), calm, tiles.end());
    return *calm / 0.6745f;
}

float bandSigma(const cv::Mat& band, const cv::Mat& low) {
    const int size = tileSize(band);
    std::vector<float> tiles;
    for (int y = 0; y + size <= band.rows; y += size) {
        for (int x = 0; x + size <= band.cols; x += size) {
            const cv::Rect tile(x, y, size, size);
            tiles.push_back(tileNoise(band(tile), low(tile)));
        }
    }
    return calmSigma(std::move(tiles));
}

}  // namespace

double lumaNoise(const cv::Mat& luma) {
    CV_Assert(luma.type() == CV_16UC1);
    // Tile by tile: the finest band of the whole picture would take over 100 MB at 12 MP, in the
    // moment the merge needs the most memory anyway.
    const int size = tileSize(luma), across = luma.cols / size, down = luma.rows / size;
    std::vector<float> tiles(static_cast<size_t>(across) * down);
    cv::parallel_for_(cv::Range(0, static_cast<int>(tiles.size())), [&](const cv::Range& range) {
        for (int i = range.start; i < range.end; ++i) {
            const cv::Rect tile(i % across * size, i / across * size, size, size);
            // With the pixels around it that the pyramid's filters reach; an even start keeps its grid.
            constexpr int kReach = 8;
            const cv::Point from(std::max(0, tile.x - kReach) & ~1, std::max(0, tile.y - kReach) & ~1);
            const cv::Point to(std::min(luma.cols, tile.br().x + kReach), std::min(luma.rows, tile.br().y + kReach));
            cv::Mat f, low, up;
            luma(cv::Rect(from, to)).convertTo(f, CV_32F);
            cv::pyrDown(f, low);
            cv::pyrUp(low, up, f.size());
            f -= up;
            tiles[i] = tileNoise(f(tile - from), up(tile - from));
        }
    });
    return calmSigma(std::move(tiles));
}

double denoiseStrength(double noise) {
    constexpr double kFrom = 1.5;
    constexpr double kFull = 4.0;
    return std::clamp((noise - kFrom) / (kFull - kFrom), 0.0, 1.0);
}

double captureStops(double maxGain) {
    return std::log2(kCleanMaxGain / std::clamp(maxGain, 1.0, kCleanMaxGain));
}

void denoiseLuma(cv::Mat& luma, double strength) {
    CV_Assert(luma.type() == CV_16UC1);
    if (strength <= 0.0 || std::min(luma.cols, luma.rows) < (1 << (kBands + 2))) return;
    cv::Mat current;
    luma.convertTo(current, CV_32F);
    std::vector<cv::Mat> bands;
    float finest = 0.0f;
    for (int i = 0; i < kBands; ++i) {
        cv::Mat low, up;
        cv::pyrDown(current, low);
        cv::pyrUp(low, up, current.size());
        current -= up;
        const float measured = bandSigma(current, up);
        up.release();
        if (i == 0) finest = measured;
        const float t = static_cast<float>(strength) * kThreshold[i] * std::min(measured, kMostNoise[i] * finest);
        shrink(current, t);
        // 16-bit is plenty for a difference band and halves the memory (12 MP). Stored at half
        // scale: a star or a distant lamp differs from its surroundings by more than 32767.
        cv::Mat band;
        current.convertTo(band, CV_16S, 0.5);
        bands.push_back(band);
        current = low;
    }
    for (int i = kBands - 1; i >= 0; --i) {
        cv::Mat up;
        cv::pyrUp(current, up, bands[i].size());
        cv::addWeighted(up, 1.0, bands[i], 2.0, 0.0, up, CV_32F);
        bands[i].release();
        current = up;
    }
    current.convertTo(luma, CV_16U);
}

void denoiseSmallChroma(cv::Mat& small, double strength) {
    CV_Assert(small.type() == CV_16UC1);
    if (strength <= 0.0) return;
    cv::Mat detail, smooth;
    small.convertTo(detail, CV_32F);
    cv::GaussianBlur(detail, smooth, cv::Size(0, 0), kBlotchSigma);
    detail -= smooth;
    shrink(detail, static_cast<float>(strength * kBlotchThreshold) * bandSigma(detail, smooth));
    smooth += detail;
    smooth.convertTo(small, CV_16U);
}

}  // namespace night
