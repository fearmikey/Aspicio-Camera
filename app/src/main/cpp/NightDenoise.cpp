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
#include <iterator>
#include <utility>
#include <vector>

namespace night {
namespace {

constexpr int kBands = NoiseCurve::kBands;
// Threshold per band, in units of that band's noise (finest first).
constexpr float kThreshold[kBands] = {1.65f, 1.5f, 1.3f, 1.0f, 0.7f, 0.0f};
// Most noise a band can have, as a share of the finest band's.
constexpr float kMostNoise[kBands] = {1.0f, 1.0f, 0.75f, 0.5f, 0.35f, 0.25f};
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

// Middle of each brightness bin of NoiseMeter, in 8-bit levels.
constexpr float kLevelCenters[] = {0.5f, 1.5f, 3.0f, 5.5f, 9.0f, 14.0f, 22.0f, 34.0f, 52.0f, 78.0f, 114.0f, 160.0f, 220.0f};
// Threshold per band where the noise is known, in units of it: where there may be texture...
constexpr float kKnownThreshold[kBands] = {1.3f, 1.2f, 1.0f, 0.8f, 0.55f, 0.4f};
// ...and where there is none to protect: in the dark, or where the noise is coarser than a camera's
// own frames have it (a digital crop: detail that fine isn't in them).
constexpr float kFeaturelessThreshold[kBands] = {1.65f, 1.6f, 1.5f, 1.4f, 1.3f, 1.2f};

// 1 where the picture is as good as black, 0 from a brightness where texture shows.
double darkness(int level) { return std::clamp((24.0 - level) / 16.0, 0.0, 1.0); }

// Noise reduction for [noise] at [level] (8-bit levels). In the dark a grain of a level or two is
// already as strong as the picture there, which holds no texture to protect.
double strengthAt(double noise, int level) {
    constexpr double kDarkFrom = 0.5, kDarkFull = 1.8;
    const double dark = darkness(level);
    return std::max(denoiseStrength(noise), dark * std::clamp((noise - kDarkFrom) / (kDarkFull - kDarkFrom), 0.0, 1.0));
}

// Coarse noise shows long before fine grain does: on a plain wall blotches of a fifth of a level are
// what tells a phone's Night photo from a clean one (measured on a burst from a Pixel 10 Pro XL).
// So the bands from kFirstCoarse on are cleaned as soon as they show. Only where they are stronger
// than the finest band explains, though: what is left of a texture that was moved by parts of a pixel
// also passes for noise, but for fine noise.
constexpr int kFirstCoarse = 2;

// 0: no more coarse noise than merged fine noise has, 1: twice that or more.
double blotchy(const NoiseCurve& noise, int level) {
    double most = 0.0;
    for (int b = kFirstCoarse; b < NoiseCurve::kSeenBands; ++b) {
        most = std::max(most, noise.sigma[b][level] / (kMostNoise[b] * std::max(noise.sigma[0][level], 0.05f)) - 1.0);
    }
    return std::min(most, 1.0);
}

double bandStrength(const NoiseCurve& noise, int band, int level) {
    constexpr double kBlotchFrom = 0.08, kBlotchFull = 0.20;
    const double all = strengthAt(noise.visible(level), level);
    if (band < kFirstCoarse) return all;
    return std::max(all, blotchy(noise, level) * std::clamp((noise.sigma[band][level] - kBlotchFrom) / (kBlotchFull - kBlotchFrom), 0.0, 1.0));
}

float knownThreshold(const NoiseCurve& noise, int band, int level) {
    const double expected = kMostNoise[band] * std::max(noise.sigma[0][level], 0.05f);
    const double coarse = std::clamp(noise.sigma[band][level] / expected - 1.0, 0.0, 1.0);
    const double dark = darkness(level);
    return kKnownThreshold[band] + (kFeaturelessThreshold[band] - kKnownThreshold[band]) * static_cast<float>(std::max(coarse, dark));
}

// Most noise of a darker part, in units of the typical part's.
constexpr float kDarkerNoise = 1.3f;

int levelBin(float level) {
    constexpr int kCount = static_cast<int>(std::size(kLevelCenters));
    for (int i = 0; i + 1 < kCount; ++i) {
        if (level < 0.5f * (kLevelCenters[i] + kLevelCenters[i + 1])) return i;
    }
    return kCount - 1;
}

// Like shrink() with a threshold per brightness: [level] is the picture without the band.
void shrinkByLevel(cv::Mat& band, const cv::Mat& level, const std::vector<float>& t2) {
    cv::Mat energy;
    cv::multiply(band, band, energy);
    cv::GaussianBlur(energy, energy, cv::Size(7, 7), 1.8);
    cv::parallel_for_(cv::Range(0, band.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            auto* x = band.ptr<float>(r);
            const auto* e = energy.ptr<float>(r);
            const auto* l = level.ptr<float>(r);
            for (int c = 0; c < band.cols; ++c) {
                const float t = t2[std::clamp(static_cast<int>(l[c] * (1.0f / 257.0f) + 0.5f), 0, 255)];
                x[c] *= std::max(0.0f, 1.0f - t / std::max(e[c], 1e-3f));
            }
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

namespace {

// Splits [luma] into bands, lets [reduce] shrink each one (band, the picture without it, index)
// and puts it together again.
template <typename Reduce>
void denoiseBands(cv::Mat& luma, const Reduce& reduce) {
    cv::Mat current;
    luma.convertTo(current, CV_32F);
    std::vector<cv::Mat> bands;
    for (int i = 0; i < kBands; ++i) {
        cv::Mat low, up;
        cv::pyrDown(current, low);
        cv::pyrUp(low, up, current.size());
        current -= up;
        reduce(current, up, i);
        up.release();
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

}  // namespace

void denoiseLuma(cv::Mat& luma, double strength) {
    CV_Assert(luma.type() == CV_16UC1);
    if (strength <= 0.0 || std::min(luma.cols, luma.rows) < (1 << (kBands + 2))) return;
    float finest = 0.0f;
    denoiseBands(luma, [&](cv::Mat& band, const cv::Mat& low, int i) {
        const float measured = bandSigma(band, low);
        if (i == 0) finest = measured;
        shrink(band, static_cast<float>(strength) * kThreshold[i] * std::min(measured, kMostNoise[i] * finest));
    });
}

void denoiseLuma(cv::Mat& luma, const NoiseCurve& noise) {
    CV_Assert(luma.type() == CV_16UC1 && noise.valid);
    if (std::min(luma.cols, luma.rows) < (1 << (kBands + 2))) return;
    bool any = false;
    for (int b = 0; b < kBands && !any; ++b) {
        for (int l = 0; l < NoiseCurve::kLevels && !any; ++l) any = bandStrength(noise, b, l) > 0.0;
    }
    if (!any) return;
    denoiseBands(luma, [&](cv::Mat& band, const cv::Mat& low, int i) {
        std::vector<float> t2(NoiseCurve::kLevels);
        for (int l = 0; l < NoiseCurve::kLevels; ++l) {
            const float t = 257.0f * static_cast<float>(bandStrength(noise, i, l)) * knownThreshold(noise, i, l) * noise.sigma[i][l];
            t2[l] = t * t;
        }
        shrinkByLevel(band, low, t2);
    });
}

double NoiseCurve::visible(int level) const {
    double most = 0.0;
    for (int b = 0; b < kSeenBands; ++b) most = std::max(most, static_cast<double>(sigma[b][level] / kMostNoise[b]));
    return most;
}

double NoiseCurve::blotches(int level) const {
    double most = 0.0;
    for (int b = kFirstCoarse; b < kBands; ++b) most = std::max(most, bandStrength(*this, b, level));
    return most;
}

double NoiseCurve::total(int level) const {
    double sum = 0.0;
    for (int b = 0; b < kSeenBands; ++b) sum += sigma[b][level] * sigma[b][level];
    return std::sqrt(sum);
}

NoiseMeter::NoiseMeter() : counts_(static_cast<size_t>(kBands) * kLevelBins * kSteps) {
    static_assert(kLevelBins == std::size(kLevelCenters) && NoiseCurve::kBands == kBands);
}

void NoiseMeter::add(cv::Mat noise, cv::Mat mean) {
    constexpr int kEdge = 2;  // the pyramid's filters see a border there
    for (int b = 0; b < kBands && std::min(noise.cols, noise.rows) >= 8; ++b) {
        cv::Mat low, up, meanLow;
        cv::pyrDown(noise, low);
        cv::pyrUp(low, up, noise.size());
        cv::pyrDown(mean, meanLow);
        for (int r = kEdge; r < noise.rows - kEdge; ++r) {
            const auto* n = noise.ptr<float>(r);
            const auto* u = up.ptr<float>(r);
            const auto* m = mean.ptr<float>(r);
            for (int c = kEdge; c < noise.cols - kEdge; ++c) {
                if (m[c] < 0.0f) continue;
                const int step = std::min(kSteps - 1, static_cast<int>(std::abs(n[c] - u[c]) * 16.0f));
                ++counts_[(static_cast<size_t>(b) * kLevelBins + levelBin(m[c])) * kSteps + step];
            }
        }
        noise = low;
        mean = meanLow;
    }
}

void NoiseMeter::add(const NoiseMeter& other) {
    for (size_t i = 0; i < counts_.size(); ++i) counts_[i] += other.counts_[i];
}

NoiseCurve NoiseMeter::curve() const {
    // The brightness most of the picture is darker than.
    uint64_t pixels[kLevelBins] = {}, all = 0, darker = 0;
    for (int l = 0; l < kLevelBins; ++l) {
        for (int i = 0; i < kSteps; ++i) pixels[l] += counts_[static_cast<size_t>(l) * kSteps + i];
        all += pixels[l];
    }
    int typical = 0;
    while (typical + 1 < kLevelBins && (darker += pixels[typical]) * 2 < all) ++typical;
    NoiseCurve out;
    for (int b = 0; b < kBands; ++b) {
        float at[kLevelBins];
        bool known[kLevelBins];
        bool any = false;
        for (int l = 0; l < kLevelBins; ++l) {
            const uint32_t* h = &counts_[(static_cast<size_t>(b) * kLevelBins + l) * kSteps];
            uint64_t total = 0;
            for (int i = 0; i < kSteps; ++i) total += h[i];
            known[l] = total >= 150;
            at[l] = 0.0f;
            if (!known[l]) continue;
            any = true;
            // Of noise cut off at black the middle says little: also ask how far the rare specks go.
            uint64_t seen = 0;
            float one = -1.0f, two = -1.0f;
            for (int i = 0; i < kSteps; ++i) {
                seen += h[i];
                if (one < 0.0f && static_cast<double>(seen) >= 0.6827 * static_cast<double>(total)) one = (i + 0.5f) / 16.0f;
                if (static_cast<double>(seen) >= 0.9545 * static_cast<double>(total)) { two = (i + 0.5f) / 16.0f; break; }
            }
            at[l] = std::max(one, two / 2.0f);
        }
        if (!any) return out;
        // Darker parts have no more noise than that. If they seem to, frames were laid a period
        // apart on a pattern (the joints of tiles), and the pattern must not be smoothed away.
        for (int l = 0; l < typical; ++l) {
            if (known[typical]) at[l] = std::min(at[l], kDarkerNoise * at[typical]);
        }
        // Brightnesses the picture hardly has: like the nearest one it has.
        for (int l = 0; l < kLevelBins; ++l) {
            if (known[l]) continue;
            for (int d = 1; d < kLevelBins; ++d) {
                if (l + d < kLevelBins && known[l + d]) { at[l] = at[l + d]; break; }
                if (l - d >= 0 && known[l - d]) { at[l] = at[l - d]; break; }
            }
        }
        for (int v = 0; v < NoiseCurve::kLevels; ++v) {
            int l = 0;
            while (l + 1 < kLevelBins && kLevelCenters[l + 1] < static_cast<float>(v)) ++l;
            const int k = std::min(l + 1, kLevelBins - 1);
            const float f = k == l ? 0.0f : std::clamp((static_cast<float>(v) - kLevelCenters[l]) / (kLevelCenters[k] - kLevelCenters[l]), 0.0f, 1.0f);
            out.sigma[b][v] = at[l] + f * (at[k] - at[l]);
        }
    }
    out.typical = static_cast<int>(std::lround(kLevelCenters[typical]));
    out.valid = true;
    return out;
}

void fadeDarkChroma(cv::Mat& small, const cv::Mat& luma, const NoiseCurve& noise) {
    CV_Assert(small.type() == CV_16UC1 && luma.type() == CV_16UC1 && small.size() == luma.size());
    constexpr double kNone = 1.0, kAll = 3.0;  // brightness in units of the noise
    float keep[NoiseCurve::kLevels];
    for (int l = 0; l < NoiseCurve::kLevels; ++l) {
        const double visible = noise.visible(l), rise = visible > 0.0 ? l / visible : kAll;
        const double t = std::clamp((rise - kNone) / (kAll - kNone), 0.0, 1.0);
        keep[l] = static_cast<float>(1.0 - strengthAt(visible, l) * (1.0 - t * t * (3.0 - 2.0 * t)));
    }
    cv::Mat smooth;
    cv::GaussianBlur(luma, smooth, cv::Size(0, 0), 3.0);
    for (int r = 0; r < small.rows; ++r) {
        auto* c = small.ptr<uint16_t>(r);
        const auto* y = smooth.ptr<uint16_t>(r);
        for (int x = 0; x < small.cols; ++x) {
            const float level = y[x] / 257.0f;
            const int l = std::min(static_cast<int>(level), NoiseCurve::kLevels - 2);
            const float k = keep[l] + (level - l) * (keep[l + 1] - keep[l]);
            c[x] = static_cast<uint16_t>(32768.5f + (c[x] - 32768.0f) * k);
        }
    }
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
