// See NightPipeline.hpp.

#include "NightPipeline.hpp"

#include <opencv2/core/hal/intrin.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace night {
namespace {

inline double srgbToLinear(double c) {
    return c <= 0.04045 ? c / 12.92 : std::pow((c + 0.055) / 1.055, 2.4);
}

inline double linearToSrgb(double c) {
    return c <= 0.0031308 ? c * 12.92 : 1.055 * std::pow(c, 1.0 / 2.4) - 0.055;
}

// Night tone mapping parameters (linear light unless noted). See nightToneMap.
constexpr double kNightKey = 0.14;         // target log-average luminance (a third of a stop under middle grey)
constexpr double kNightHighTarget = 0.5;   // ...but the 90th percentile lands at most here (pre shoulder)
constexpr double kNightHighPercentile = 0.90;
// A small lit area in a black frame (a doorway down a dark hallway) is past the 90th percentile:
// the 99th percentile of the pixels that are not clipped lights lands at most here (pre shoulder).
constexpr double kNightPeakTarget = 3.0;
constexpr double kNightPeakPercentile = 0.99;
constexpr float kNightClipped = 0.9f;      // linear luminance from which a pixel is a clipped light
// Frames the camera could expose fully (a dim room, not a dark one) are bright enough as they are:
// lifted to kNightKey, their walls and shadows turned into a pale, flat haze.
constexpr double kNightExposedKey = 0.08;    // target of such frames
constexpr double kNightExposedFrom = 0.03;   // log-average luminance of the frames where that starts...
constexpr double kNightExposedFull = 0.075;  // ...and where it holds in full
// They get the look (black point, contrast) in full all the same. Brighter frames have contrast of their own, and
// so have those whose 90th percentile lies far above their log-average (stops): their shadows would close.
constexpr double kNightLookFull = 0.085;
constexpr double kNightLookNone = 0.13;
constexpr double kNightFlatFull = 1.7;
constexpr double kNightFlatNone = 2.2;
constexpr double kNightExposedMaxBlack = 0.0125;  // most of the black point such frames get, brighter flat ones too
// A black object before a pale wall (a picture frame, zoomed in) pulls the log-average down although most of the
// frame is the wall: with its median this many stops above the log-average, the median says how bright it gets.
constexpr double kNightWallFromStops = 0.5;
constexpr double kNightWallFullStops = 1.1;
constexpr double kNightWallTarget = 0.30;
constexpr double kNightMaxGain = 32.0;     // brightening cap (5 EV), incl. the capture plan's shortfall
constexpr double kNightBlackPercentile = 0.005;
constexpr double kNightMaxBlack = 0.02;    // black point never above this...
constexpr double kNightBlackShare = 0.6;   // ...nor above this share of the channel's log-average
// Nearly black frames with a small lit part: the 99th percentile this many stops above the
// log-average, and that as good as black (a street at night with its signs is not).
constexpr double kSparseFromStops = 3.0;
constexpr double kSparseFullStops = 4.5;
constexpr double kSparseBlackLevel = 0.002;
constexpr double kSparseMostLevel = 0.004;
constexpr double kSparseBlackShare = 1.3;
constexpr double kSparseBlackNoise = 0.7;  // and this many standard deviations of the noise above it
constexpr double kSparseBlackPercentile = 0.5;
// Such a frame may be brightened past the capture plan's ceiling, by this much at most and only
// while its noise (before noise reduction, 8-bit levels of the photo) stays below these.
constexpr double kSparseMoreGain = 8.0;
// Less of it the noisier black itself is in the merged frames (8-bit levels), none from the second value on:
// there it only turned the curtain around the lit part into colored specks.
constexpr double kSparseCleanBlack = 1.5;
constexpr double kSparseNoisyBlack = 2.5;
constexpr double kSparseDarkNoise = 9.0;
constexpr double kSparseLitNoise = 22.0;
constexpr double kNightContrast = 1.35;    // S-curve slope at the pivot (sRGB-encoded) at full strength
constexpr double kNightPivot = 0.40;       // sRGB-encoded value the S-curve leaves alone (~ the key)
constexpr double kNightSaturation = 1.15;  // chroma scale at full strength
constexpr double kNightFullLookStops = 2.0;  // contrast/saturation reach full strength at this gain (EV)
// From this gain on, chroma is denoised at 1/4 resolution: color blotches are the ugliest part
// of a 4+ EV push, at the price of slightly rounded corners on small saturated shapes.
constexpr double kNightStrongChromaGain = 16.0;
// Luma sharpening after the merge (the frames are captured with EDGE_MODE_OFF).
constexpr double kNightSharpenSigma = 1.2;
constexpr double kNightSharpenAmount = 0.8;
constexpr int kNightSharpenCoring = 2 * 257;  // ~2 8-bit levels: leave residual noise alone

// Long exposure merge parameters (see longExposureMerge).
constexpr double kLongTrailClipLo = 0.90;  // brightest frame value (sRGB) where trail recovery starts
constexpr double kLongTrailClipHi = 0.99;
constexpr float kLongTrailExcessLo = 0.10f;  // linear peak-over-mean needed (static areas: ~0)
constexpr float kLongTrailExcessHi = 0.35f;
constexpr float kLongTrailDarkLo = 0.08f;    // linear mean where recovery starts fading out:
constexpr float kLongTrailDarkHi = 0.30f;    // only emissive lights in dark surroundings saturate
constexpr double kLongSharpenAmount = 0.6;
constexpr double kLongMaxGain = 4.0;

inline uint32_t hash32(uint32_t x) {
    x ^= x >> 16;
    x *= 0x7feb352dU;
    x ^= x >> 15;
    x *= 0x846ca68bU;
    x ^= x >> 16;
    return x;
}

inline float smoothstepf(float lo, float hi, float x) {
    const float t = std::clamp((x - lo) / (hi - lo), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

// 8-bit sRGB code value -> linear light.
const std::array<float, 256>& srgb8ToLinear() {
    static const std::array<float, 256> lut = [] {
        std::array<float, 256> t{};
        for (int i = 0; i < 256; ++i) t[i] = static_cast<float>(srgbToLinear(i / 255.0));
        return t;
    }();
    return lut;
}

struct FinishParams {
    int chromaDenoiseScale = 0;  // 0 = off, else chroma median at 1/scale resolution
    NoiseCurve noise;            // of the tone mapped luma, if known
    bool lumaDenoise = false;    // as much as the measured noise asks for (NightDenoise.cpp)
    double saturation = 1.0;     // chroma scale
    double sharpenAmount = 0.0;
    int sharpenCoring = kNightSharpenCoring;  // 16-bit luma differences below this are left alone
};

// Shared 16-bit finishing for merged stacks. Releases `rgb16` (CV_16UC3, display-encoded).
//  1. YCrCb; optional chroma median at reduced resolution (gain amplifies color blotches)
//     and chroma scale (saturation).
//  2. Cored unsharp mask on luma: frames are captured with EDGE_MODE_OFF, so this restores
//     the detail the ISP's edge enhancement would add, once, without sharpening noise.
//  3. Triangular dither to 8 bits. Staying at 16 bits until here keeps smooth gradients
//     (dark walls, skies) free of contour bands.
void finishRgb16(cv::Mat& rgb16, const FinishParams& params, cv::Mat& rgbOut, Log& log) {
    std::vector<cv::Mat> ch;
    {
        cv::Mat ycc;
        cv::cvtColor(rgb16, ycc, cv::COLOR_RGB2YCrCb);
        rgb16.release();
        cv::split(ycc, ch);
    }
    const cv::Size full = ch[0].size();
    int chromaScale = params.chromaDenoiseScale;
    double strength = 0.0;
    if (params.lumaDenoise) {
        try {
            if (params.noise.valid) {
                double most = 0.0;
                for (int l = 0; l < NoiseCurve::kLevels; ++l) most = std::max(most, params.noise.visible(l));
                strength = denoiseStrength(most);
                log.add("Night: noise between frames %.2f / %.2f / %.2f / %.2f at brightness 4 / 24 / 80 / 160, noise reduction up to %.2f",
                        params.noise.visible(4), params.noise.visible(24), params.noise.visible(80), params.noise.visible(160), strength);
                denoiseLuma(ch[0], params.noise);
            } else {
                const double noise = lumaNoise(ch[0]) / 257.0;
                strength = denoiseStrength(noise);
                log.add("Night: luma noise %.2f, noise reduction %.2f", noise, strength);
                denoiseLuma(ch[0], strength);
            }
        } catch (const std::exception& e) {  // out of memory: a noisy photo is better than none
            log.add("Night noise reduction failed: %s", e.what());
        }
        // The color blotches come from the same frames: they go where the luma's do.
        if (params.noise.valid) strength = std::max(strength, params.noise.blotches(params.noise.typical));
        if (strength >= 0.5) chromaScale = std::max(chromaScale, 4);
    }
    const bool saturate = std::abs(params.saturation - 1.0) > 1e-3;
    for (int c = 1; c <= 2; ++c) {
        if (chromaScale > 0) {
            const cv::Size reduced(std::max(1, full.width / chromaScale), std::max(1, full.height / chromaScale));
            cv::Mat small;
            cv::resize(ch[c], small, reduced, 0, 0, cv::INTER_AREA);
            cv::medianBlur(small, small, 5);
            if (chromaScale >= 4) denoiseSmallChroma(small, strength);
            if (params.noise.valid && strength > 0.0) {
                cv::Mat luma;
                cv::resize(ch[0], luma, reduced, 0, 0, cv::INTER_AREA);
                fadeDarkChroma(small, luma, params.noise);
            }
            cv::resize(small, ch[c], full, 0, 0, cv::INTER_LINEAR);
        }
        // 16-bit YCrCb chroma is centered on 32768.
        if (saturate) ch[c].convertTo(ch[c], CV_16U, params.saturation, 32768.0 * (1.0 - params.saturation));
    }
    if (params.sharpenAmount > 0.0) {
        cv::Mat blur;
        cv::GaussianBlur(ch[0], blur, cv::Size(0, 0), kNightSharpenSigma);
        cv::Mat& luma = ch[0];
        const double amount = params.sharpenAmount;
        const int coring = params.sharpenCoring;
        cv::parallel_for_(cv::Range(0, luma.rows), [&](const cv::Range& range) {
            for (int r = range.start; r < range.end; ++r) {
                auto* y = luma.ptr<uint16_t>(r);
                const auto* b = blur.ptr<uint16_t>(r);
                for (int c = 0; c < luma.cols; ++c) {
                    const int d = static_cast<int>(y[c]) - static_cast<int>(b[c]);
                    const int mag = std::max(std::abs(d) - coring, 0);
                    if (mag == 0) continue;
                    const double boost = amount * (d > 0 ? mag : -mag);
                    y[c] = cv::saturate_cast<uint16_t>(y[c] + boost);
                }
            }
        });
    }
    cv::Mat ycc;
    cv::merge(ch, ycc);
    ch.clear();
    cv::cvtColor(ycc, rgb16, cv::COLOR_YCrCb2RGB);
    ycc.release();

    // Triangular dither (+-1 level) down to 8 bits.
    rgbOut.create(rgb16.rows, rgb16.cols, CV_8UC3);
    cv::parallel_for_(cv::Range(0, rgb16.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* src = rgb16.ptr<uint16_t>(r);
            auto* dst = rgbOut.ptr<uint8_t>(r);
            const int n = rgb16.cols * 3;
            const uint32_t rowSeed = static_cast<uint32_t>(r) * 0x9E3779B9U;
            for (int i = 0; i < n; ++i) {
                const uint32_t h = hash32(rowSeed ^ static_cast<uint32_t>(i));
                // Sum of two uniform [0, 257) values minus 257: triangular in (-257, 257).
                const int noise = static_cast<int>(((h & 0xFFFFU) + (h >> 16)) * 257U / 65536U) - 257;
                dst[i] = cv::saturate_cast<uint8_t>((static_cast<int>(src[i]) + noise + 128) / 257);
            }
        }
    });
    rgb16.release();
}

// The S-curve of the tone map: sRGB-encoded in and out.
inline double contrasted(double e, double contrast) {
    return e < kNightPivot ? kNightPivot * std::pow(e / kNightPivot, contrast)
                           : 1.0 - (1.0 - kNightPivot) * std::pow((1.0 - e) / (1.0 - kNightPivot), contrast);
}

// How much of the night look a picture gets, 0..1: with its brightening, at least [least].
inline double lookFor(double gain, double least) {
    return std::max(least, std::clamp(std::log2(gain) / kNightFullLookStops, 0.0, 1.0));
}

inline double contrastFor(double look) { return 1.0 + (kNightContrast - 1.0) * look; }

// What nightToneMap makes of a gray of [level] (8-bit levels in and out).
double toned(double level, double black, double gain, double contrast) {
    const double x = std::max(0.0, srgbToLinear(std::clamp(level / 255.0, 0.0, 1.0)) - black) / (1.0 - black) * gain;
    const double y = std::min(1.0, x * (1.0 + x / (gain * gain)) / (1.0 + x));
    return 255.0 * contrasted(linearToSrgb(y), contrast);
}

int levelOf(int level, double black, double gain, double contrast) {
    return std::clamp(static_cast<int>(std::lround(toned(level, black, gain, contrast))), 0, 255);
}

// The noise of the frames' mean as the tone map shows it: per brightness of the finished luma.
NoiseCurve toneMapped(const NoiseCurve& noise, double black, double gain, double contrast) {
    NoiseCurve out;
    out.typical = levelOf(noise.typical, black, gain, contrast);
    for (int b = 0; b < NoiseCurve::kBands; ++b) {
        float* sigma = out.sigma[b];
        std::fill_n(sigma, NoiseCurve::kLevels, -1.0f);
        for (int l = 0; l < NoiseCurve::kLevels; ++l) {
            const double s = noise.sigma[b][l];
            if (s <= 0.0) continue;
            const double here = toned(l, black, gain, contrast), up = toned(std::min(255.0, l + s), black, gain, contrast),
                         down = toned(std::max(0.0, l - s), black, gain, contrast);
            // At black only the specks above it are left.
            const float shown = static_cast<float>(std::max((up - down) / 2.0, 0.7 * (up - here)));
            float& at = sigma[std::clamp(static_cast<int>(std::lround(here)), 0, 255)];
            at = std::max(at, shown);
        }
        // Brightnesses no level maps to: between their neighbors.
        int last = -1;
        for (int l = 0; l < NoiseCurve::kLevels; ++l) {
            if (sigma[l] < 0.0f) continue;
            for (int k = last + 1; k < l; ++k) {
                sigma[k] = last < 0 ? sigma[l] : sigma[last] + (sigma[l] - sigma[last]) * static_cast<float>(k - last) / static_cast<float>(l - last);
            }
            last = l;
        }
        for (int k = last + 1; k < NoiseCurve::kLevels; ++k) sigma[k] = last < 0 ? 0.0f : sigma[last];
        // The tone curve is steeper further down, but what is darker than its surroundings there is
        // mostly a thin line or a gap, and more noise reduction would fill it in.
        for (int k = 0; k < out.typical; ++k) sigma[k] = std::min(sigma[k], 1.4f * sigma[out.typical]);
    }
    out.valid = true;
    return out;
}

}  // namespace

// Night tone mapping of an accumulated stack (CV_16UC3 sum of `frames` 8-bit RGB frames).
// Releases `acc`. The ISP output is display-encoded, so brightening it directly (the old
// gamma lift) muddies and flattens the image. Everything below runs at 16 bits and is only
// dithered down to 8 bits at the very end: a smooth dark wall spans just a few 8-bit levels,
// and any 8-bit intermediate step turns the brightened gradient into visible contour bands.
// The look follows what a phone night mode produces: a bright frame (log-average near middle
// grey) with firm contrast and blacks that stay black, instead of the scene's own dimness.
//  1. Measure the merged frame in linear light on an area-averaged 1/8 copy:
//     - black point per channel: a low percentile (the sensor/ISP pedestal, which a large gain
//       would turn into a colored haze), capped so it can never eat the picture;
//     - log-average and 90th percentile luminance above the black point.
//     Frames of a dim room that auto-exposure managed to expose are meant to look about as they
//     are: brightened to kNightKey the owner's room came out pale next to Pixel Camera's (walls
//     at 112 instead of 80, shadows at 39 instead of 13). Their target falls to kNightExposedKey,
//     and they get the black point and the contrast even without brightening (`leastLook`).
//     Gain = key / log-average, limited so the 90th percentile is not pushed past
//     kNightHighTarget (a lit facade under a black sky sets the exposure, not the sky) nor
//     the 99th percentile of the unclipped pixels past kNightPeakTarget (a lit doorway down
//     a black hallway is less than a tenth of the frame), never below 1 (never darker than
//     the frames) or `minGain` (exposure the capture plan could not reach), at most
//     kNightMaxGain and `maxGain` (the capture plan's ceiling: past it there is only noise).
//  2. Per pixel: a LUT per channel indexed by the exact frame sum linearizes, subtracts the
//     black point and multiplies by the gain; an extended Reinhard shoulder with white point
//     = gain (original white stays white) rolls street lights off instead of clipping them;
//     an S-curve around kNightPivot gives back the contrast the roll-off took and lets the
//     deepest shadows (and their noise) fall to black. Shoulder and S-curve are one factor
//     per pixel, so colors keep their hue. Black point, contrast and saturation fade in with
//     the brightening (at least `leastLook`), so a bright scene comes out unchanged.
//  3. YCrCb clean-up: chroma median (the gain amplifies color blotches; coarser at high
//     gains), chroma scale, cored unsharp mask on luma (gentler at high gains, where the
//     "detail" is mostly noise).
//  4. Triangular dither to 8 bits.
void nightToneMap(cv::Mat& acc, int frames, double minGain, double maxGain, const NoiseCurve& noise, cv::Mat& rgbOut, Log& log,
                  bool reduced) {
    const double toUnit = 1.0 / (255.0 * frames);
    constexpr double kLumWeight[3] = {0.2126, 0.7152, 0.0722};

    // --- 1. statistics on a small copy ---
    cv::Mat small;
    const int sw = std::max(1, acc.cols / 8);
    const int sh = std::max(1, acc.rows / 8);
    cv::resize(acc, small, cv::Size(sw, sh), 0, 0, cv::INTER_AREA);
    const size_t count = static_cast<size_t>(sw) * sh;
    std::array<std::vector<float>, 3> lin;  // linear channel values, pixel order
    for (auto& v : lin) v.resize(count);
    double rawLogSum = 0.0;
    double channelLogSum[3] = {0.0, 0.0, 0.0};
    for (int r = 0; r < small.rows; ++r) {
        const auto* p = small.ptr<uint16_t>(r);
        size_t i = static_cast<size_t>(r) * sw;
        for (int c = 0; c < small.cols; ++c, p += 3, ++i) {
            double y = 0.0;
            for (int k = 0; k < 3; ++k) {
                const double v = srgbToLinear(p[k] * toUnit);
                lin[k][i] = static_cast<float>(v);
                channelLogSum[k] += std::log(1e-4 + v);
                y += kLumWeight[k] * v;
            }
            rawLogSum += std::log(1e-4 + y);
        }
    }
    const double rawLogAvg = std::exp(rawLogSum / static_cast<double>(count));
    const auto percentile = [](std::vector<float> v, double p) {  // by value: reorders its copy
        auto nth = v.begin() + static_cast<long>(static_cast<double>(v.size() - 1) * p);
        std::nth_element(v.begin(), nth, v.end());
        return static_cast<double>(*nth);
    };
    // The pedestal only shows once it is amplified: a scene that needs no brightening keeps
    // its own blacks (and comes out unchanged). Each channel's black point is capped by that
    // channel's own level: clipped sensor noise leaves more pedestal in the channels white
    // balance amplifies most (purple shadows), while a flat scene (fog, a bare wall) must not
    // lose most of its signal.
    // A nearly black frame with a small lit part (sunlight at a curtain's edge) is all pedestal but
    // for that part: there all of it goes, or black comes out as a gray, grainy haze.
    std::vector<float> rawLum(count);
    for (size_t i = 0; i < count; ++i) rawLum[i] = static_cast<float>(kLumWeight[0] * lin[0][i] + kLumWeight[1] * lin[1][i] + kLumWeight[2] * lin[2][i]);
    const double highStops = std::log2(std::max(percentile(rawLum, kNightHighPercentile), 1e-4) / rawLogAvg);
    const double middle = percentile(rawLum, 0.5);
    const double litShare = percentile(std::move(rawLum), kNightPeakPercentile) / std::max(rawLogAvg, 1e-4);
    const double sparse = (1.0 - smoothstepf(static_cast<float>(kSparseBlackLevel), static_cast<float>(kSparseMostLevel), static_cast<float>(rawLogAvg)))
        * smoothstepf(static_cast<float>(kSparseFromStops), static_cast<float>(kSparseFullStops), static_cast<float>(std::log2(std::max(litShare, 1.0))));
    const double blackShare = kNightBlackShare + (kSparseBlackShare - kNightBlackShare) * sparse;
    const double blackPercentile = kNightBlackPercentile + (kSparseBlackPercentile - kNightBlackPercentile) * sparse;
    const auto rampOf = [&](double from, double full) {
        return smoothstepf(static_cast<float>(std::log2(from)), static_cast<float>(std::log2(full)), static_cast<float>(std::log2(rawLogAvg)));
    };
    const double exposed = rampOf(kNightExposedFrom, kNightExposedFull);
    const double key = kNightKey * std::pow(kNightExposedKey / kNightKey, exposed);
    const double flat = 1.0 - smoothstepf(static_cast<float>(kNightFlatFull), static_cast<float>(kNightFlatNone), static_cast<float>(highStops));
    const double leastLook = exposed * flat * (1.0 - rampOf(kNightLookFull, kNightLookNone));
    // Black is as gray in a brighter frame, only contrast isn't needed there.
    const double leastBlack = exposed * flat;
    const double wall = leastBlack * smoothstepf(static_cast<float>(kNightWallFromStops), static_cast<float>(kNightWallFullStops),
                                                 static_cast<float>(std::log2(std::max(middle, 1e-4) / rawLogAvg)));
    const double need = std::clamp(std::log2(kNightKey / rawLogAvg) / kNightFullLookStops, 0.0, 1.0);
    double black[3];
    for (int k = 0; k < 3; ++k) {
        const double channelLogAvg = std::exp(channelLogSum[k] / static_cast<double>(count));
        const double cap = std::max(std::min(kNightMaxBlack, blackShare * channelLogAvg) * need,
                                    std::min(kNightExposedMaxBlack, blackShare * channelLogAvg) * leastBlack);
        black[k] = std::clamp(percentile(lin[k], blackPercentile), 0.0, cap);
        if (sparse > 0.0 && noise.valid) {
            // Noise around the pedestal is cut off below it only, which would leave a haze again.
            const double level = 255.0 * linearToSrgb(channelLogAvg), sigma = noise.total(static_cast<int>(std::lround(level)));
            black[k] = std::min(kNightMaxBlack, black[k] + sparse * kSparseBlackNoise * (srgbToLinear((level + sigma) / 255.0) - srgbToLinear(level / 255.0)));
        }
    }

    std::vector<float> lum(count);
    double logSum = 0.0;
    for (size_t i = 0; i < count; ++i) {
        double y = 0.0;
        for (int k = 0; k < 3; ++k) {
            y += kLumWeight[k] * std::max(0.0, lin[k][i] - black[k]) / (1.0 - black[k]);
        }
        lum[i] = static_cast<float>(y);
        logSum += std::log(1e-4 + y);
    }
    const double logAvg = std::exp(logSum / static_cast<double>(count));
    // The lit part of a mostly black frame: pixels that are not clipped lights (those are white
    // at any gain). Too few of them to measure: no limit from here.
    std::vector<float> unclipped;
    unclipped.reserve(count);
    for (const float y : lum) {
        if (y < kNightClipped) unclipped.push_back(y);
    }
    const double peak = unclipped.size() * 100 >= count ? percentile(std::move(unclipped), kNightPeakPercentile) : 0.0;
    const double high = percentile(std::move(lum), kNightHighPercentile);

    const double wallGain = std::pow(std::max(1.0, kNightWallTarget / std::max(middle, 1e-4) * logAvg / key), wall);
    const double autoGain = std::min({key * wallGain / std::max(logAvg, 1e-4), kNightHighTarget / std::max(high, 1e-4),
                                      kNightPeakTarget / std::max(peak, 1e-4)});
    // `maxGain` (what the collected light supports) limits the automatic brightening, but never
    // the exposure the capture plan asked the merge to make up.
    const double ceiling = std::max({std::min(maxGain, kNightMaxGain), minGain, 1.0});
    double gain = std::clamp(std::max(autoGain, minGain), 1.0, std::min(ceiling, kNightMaxGain));
    const double grayBlack = kLumWeight[0] * black[0] + kLumWeight[1] * black[1] + kLumWeight[2] * black[2];
    if (sparse > 0.0 && noise.valid) {
        const int dark = static_cast<int>(std::lround(255.0 * linearToSrgb(rawLogAvg)));
        const int lit = static_cast<int>(std::lround(255.0 * linearToSrgb(std::min(1.0, peak + grayBlack))));
        const double blackNoise = noise.total(dark);
        const double room = std::clamp((kSparseNoisyBlack - blackNoise) / (kSparseNoisyBlack - kSparseCleanBlack), 0.0, 1.0);
        const double most = std::min({autoGain, gain * std::pow(kSparseMoreGain, sparse * room), kNightMaxGain});
        for (double g = most; g > gain; g /= 1.1) {
            const double c = contrastFor(lookFor(g, leastLook));
            const NoiseCurve shown = toneMapped(noise, grayBlack, g, c);
            if (shown.visible(levelOf(dark, grayBlack, g, c)) <= kSparseDarkNoise && shown.visible(levelOf(lit, grayBlack, g, c)) <= kSparseLitNoise) gain = g;
        }
        log.add("Night: %.1f stops between the lit part and the rest, noise of black %.1f, gain up to %.2f, taken %.2f", std::log2(std::max(litShare, 1.0)), blackNoise, most, gain);
    }
    const double stops = std::log2(gain);
    const double look = lookFor(gain, leastLook);
    const double contrast = contrastFor(look);
    log.add("Night tone map: logAvg %.4f p90 %.4f p99 %.4f black %.4f/%.4f/%.4f gain limits %.2f..%.2f -> gain %.2f "
         "contrast %.2f key %.3f median %.3f wall %.2f",
         logAvg, high, peak, black[0], black[1], black[2], minGain, maxGain, gain, contrast, key, middle, wall);

    // --- 2. tone curve ---
    // Frame sum (exact; no intermediate rounding) -> linear light above black, x gain.
    const int lutSize = 255 * frames + 1;
    std::array<std::vector<float>, 3> toScene;
    for (int k = 0; k < 3; ++k) {
        toScene[k].resize(static_cast<size_t>(lutSize));
        for (int i = 0; i < lutSize; ++i) {
            const double x = srgbToLinear(i / static_cast<double>(lutSize - 1));
            toScene[k][i] = static_cast<float>(std::max(0.0, x - black[k]) / (1.0 - black[k]) * gain);
        }
    }
    // Both curves below are driven by the pixel's largest channel and applied as one factor to
    // all three, so colors keep their hue and saturation: per channel, a warm window or a neon
    // sign rolls off to white and the S-curve oversaturates every dark tone.
    // S-curve, as a factor per linear value: two power segments in sRGB-encoded space that
    // meet at the pivot with slope `contrast`. 1/65535 linear steps are ~0.05 8-bit levels
    // even in deep shadows.
    constexpr int kEncSize = 65536;
    std::vector<float> curve(kEncSize);
    std::vector<uint16_t> encode(kEncSize);  // linear [0, 1] -> 16-bit sRGB
    for (int i = 0; i < kEncSize; ++i) {
        const double v = i / static_cast<double>(kEncSize - 1);
        const double e = linearToSrgb(v);
        const double s = contrasted(e, contrast);
        curve[i] = i == 0 ? 0.0f : static_cast<float>(srgbToLinear(s) / v);
        encode[i] = cv::saturate_cast<uint16_t>(e * 65535.0 + 0.5);
    }
    // Extended Reinhard shoulder with white point = gain: slope 1 in the shadows, the brightest
    // input maps to exactly 1, identity when gain == 1.
    const float invWhiteSq = static_cast<float>(1.0 / (gain * gain));
    cv::Mat rgb16(acc.rows, acc.cols, CV_16UC3);
    cv::parallel_for_(cv::Range(0, acc.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* src = acc.ptr<uint16_t>(r);
            auto* dst = rgb16.ptr<uint16_t>(r);
            for (int c = 0; c < acc.cols; ++c, src += 3, dst += 3) {
                float x[3];
                for (int k = 0; k < 3; ++k) x[k] = toScene[k][std::min<int>(src[k], lutSize - 1)];
                const float m = std::max({x[0], x[1], x[2]});
                const float shoulder = (1.0f + m * invWhiteSq) / (1.0f + m);
                const float top = std::min(m * shoulder, 1.0f);
                const float factor = shoulder * curve[static_cast<int>(top * (kEncSize - 1) + 0.5f)];
                for (int k = 0; k < 3; ++k) {
                    const float y = std::min(x[k] * factor, 1.0f);
                    dst[k] = encode[static_cast<int>(y * (kEncSize - 1) + 0.5f)];
                }
            }
        }
    });
    acc.release();

    // --- 3./4. chroma denoise + saturation + luma sharpening at 16 bits, dither to 8 bits ---
    // Noise follows the total amplification, and a low `maxGain` means the capture has done
    // most of it on the sensor already (maxGain = ceiling / delivered sensitivity): count those
    // stops like the merge's own, or frames shot at a high ISO would be sharpened like clean ones.
    const double noiseStops = std::min(stops + night::captureStops(maxGain), std::log2(kNightMaxGain));
    FinishParams finish;
    finish.chromaDenoiseScale = noiseStops >= std::log2(kNightStrongChromaGain) ? 4 : 2;
    finish.lumaDenoise = true;
    if (noise.valid && !reduced) finish.noise = toneMapped(noise, grayBlack, gain, contrast);
    finish.saturation = 1.0 + (kNightSaturation - 1.0) * look;
    finish.sharpenAmount = kNightSharpenAmount / (1.0 + 0.25 * noiseStops);
    finish.sharpenCoring = static_cast<int>(kNightSharpenCoring * (1.0 + 0.5 * noiseStops));
    finishRgb16(rgb16, finish, rgbOut, log);
}

// Long exposure merge. `sum` is the CV_32FC3 linear-light sum of `frames` aligned frames,
// `peak` their per-pixel 8-bit maximum. Releases both.
//  - The mean in linear light is what one continuous exposure records. Averaging the
//    display-encoded values instead (the old merge) darkens and muddies light trails and
//    white water, and truncating that to 8 bits banded smooth skies.
//  - Light-trail recovery: a headlight that crosses a pixel clips in the frame(s) it appears
//    in, so the mean (1/N of the clipped value) leaves it as a faint gray trail, while a real
//    long exposure would saturate it. Where the brightest frame clipped, stands well above
//    the mean (moving, not a static highlight) and the surroundings are dark (an emissive
//    light, not a white car in daylight), the result blends toward the peak.
//  - `gain` (exposure the capture plan could not reach) is applied in linear light with an
//    extended-Reinhard roll-off (identity at gain 1), then finishRgb16 sharpens and dithers.
void longExposureMerge(cv::Mat& sum, cv::Mat& peak, int frames, double gain, cv::Mat& rgbOut, Log& log) {
    gain = std::clamp(gain, 1.0, kLongMaxGain);
    const float invFrames = 1.0f / static_cast<float>(frames);
    const auto& toLinear = srgb8ToLinear();

    std::array<float, 256> clipWeight{};
    for (int i = 0; i < 256; ++i) {
        clipWeight[i] = smoothstepf(static_cast<float>(kLongTrailClipLo), static_cast<float>(kLongTrailClipHi),
                                    static_cast<float>(i / 255.0));
    }
    // Linear [0, 1] (before gain) -> gain + roll-off -> 16-bit sRGB. 1/65535 linear steps are
    // ~0.05 8-bit levels even in the deepest shadows.
    constexpr int kEncSize = 65536;
    std::vector<uint16_t> encode(kEncSize);
    const double white = gain;
    for (int i = 0; i < kEncSize; ++i) {
        const double x = i / static_cast<double>(kEncSize - 1) * gain;
        const double y = x * (1.0 + x / (white * white)) / (1.0 + x);
        encode[i] = cv::saturate_cast<uint16_t>(linearToSrgb(std::clamp(y, 0.0, 1.0)) * 65535.0 + 0.5);
    }

    cv::Mat rgb16(sum.rows, sum.cols, CV_16UC3);
    cv::parallel_for_(cv::Range(0, sum.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* s = sum.ptr<float>(r);
            const auto* p = peak.ptr<uint8_t>(r);
            auto* d = rgb16.ptr<uint16_t>(r);
            for (int c = 0; c < sum.cols; ++c, s += 3, p += 3, d += 3) {
                float mean[3];
                float top[3];
                float excess = 0.0f;
                float meanMax = 0.0f;
                for (int k = 0; k < 3; ++k) {
                    mean[k] = s[k] * invFrames;
                    top[k] = toLinear[p[k]];
                    excess = std::max(excess, top[k] - mean[k]);
                    meanMax = std::max(meanMax, mean[k]);
                }
                float w = clipWeight[std::max({p[0], p[1], p[2]})];
                if (w > 0.0f) {
                    w *= smoothstepf(kLongTrailExcessLo, kLongTrailExcessHi, excess) *
                         (1.0f - smoothstepf(kLongTrailDarkLo, kLongTrailDarkHi, meanMax));
                }
                for (int k = 0; k < 3; ++k) {
                    const float v = std::clamp(mean[k] + w * (top[k] - mean[k]), 0.0f, 1.0f);
                    d[k] = encode[static_cast<int>(v * (kEncSize - 1) + 0.5f)];
                }
            }
        }
    });
    sum.release();
    peak.release();
    log.add("Long exposure merge: %d frames, gain %.2f", frames, gain);

    FinishParams finish;
    finish.chromaDenoiseScale = gain > 2.0 ? 2 : 0;
    finish.sharpenAmount = kLongSharpenAmount;
    finishRgb16(rgb16, finish, rgbOut, log);
}

// ---------------------------------------------------------------------------
// Stacker: aligned temporal merge of a YUV burst (Night and Long exposure).
// ---------------------------------------------------------------------------

namespace {

double median(std::vector<double>& v) {
    std::sort(v.begin(), v.end());
    const size_t n = v.size();
    return n % 2 ? v[n / 2] : 0.5 * (v[n / 2 - 1] + v[n / 2]);
}

}  // namespace

// Picks up to kMaxPatches well-textured kPatch x kPatch regions in different parts of the
// frame (the center may be a blank wall) as references for sub-pixel refinement. With
// several patches a median outvotes one that sits on a moving subject (the most textured
// region of a waterfall shot is often the water itself), which would otherwise drag every
// frame along with the motion and smear the static scene.
void NightStacker::setReference(const cv::Mat& y, const cv::Mat& small) {
    refSmall = small.clone();
    patches.clear();
    std::vector<cv::Point2f> centers;
    const int win = kPatch / kAlignScale;
    if (small.cols > win * 2 && small.rows > win * 2) {
        cv::Mat lap;
        cv::Laplacian(small, lap, CV_32F, 3);
        lap = cv::abs(lap);
        cv::Mat energy;
        cv::boxFilter(lap, energy, CV_32F, cv::Size(win, win));
        // Centers whose window stays inside the frame, with a margin for the shake.
        const cv::Rect valid(win, win, small.cols - 2 * win, small.rows - 2 * win);
        const cv::Mat e = energy(valid);
        // Strongest center in each cell of a 3x3 grid, then the strongest cells first.
        std::vector<std::pair<double, cv::Point>> cand;
        for (int gy = 0; gy < 3; ++gy) {
            for (int gx = 0; gx < 3; ++gx) {
                const int x0 = gx * e.cols / 3, x1 = (gx + 1) * e.cols / 3;
                const int y0 = gy * e.rows / 3, y1 = (gy + 1) * e.rows / 3;
                if (x1 <= x0 || y1 <= y0) continue;
                double mx = 0.0;
                cv::Point loc;
                cv::minMaxLoc(e(cv::Rect(x0, y0, x1 - x0, y1 - y0)), nullptr, &mx, nullptr, &loc);
                cand.emplace_back(mx, loc + cv::Point(x0 + valid.x, y0 + valid.y));
            }
        }
        std::sort(cand.begin(), cand.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
        for (const auto& [en, pt] : cand) {
            if (static_cast<int>(centers.size()) == kMaxPatches) break;
            // Flat regions: phase correlation would only lock onto noise.
            if (en < 0.25 * cand.front().first) break;
            const cv::Point2f c(static_cast<float>(pt.x * kAlignScale), static_cast<float>(pt.y * kAlignScale));
            const bool apart = std::all_of(centers.begin(), centers.end(), [&](const cv::Point2f& o) {
                return std::abs(o.x - c.x) >= kPatch || std::abs(o.y - c.y) >= kPatch;
            });
            if (apart) centers.push_back(c);
        }
    }
    if (centers.empty()) centers.emplace_back(width / 2.0f, height / 2.0f);
    for (const cv::Point2f& c : centers) {
        Patch p;
        p.center = c;
        cv::getRectSubPix(y, cv::Size(kPatch, kPatch), c, p.ref, CV_32F);
        patches.push_back(std::move(p));
    }
    cv::createHanningWindow(hann, cv::Size(kPatch, kPatch), CV_32F);
}

// Mean absolute difference between patch `p` and frame `y` shifted by `t`
// (aligned(x) = y(x - t)).
double NightStacker::patchError(const cv::Mat& y, const Patch& p, const cv::Point2d& t) {
    cv::Mat patch;
    cv::getRectSubPix(y, p.ref.size(),
                      cv::Point2f(p.center.x - static_cast<float>(t.x), p.center.y - static_cast<float>(t.y)),
                      patch, CV_32F);
    return cv::norm(patch, p.ref, cv::NORM_L1) / static_cast<double>(p.ref.total());
}

// Sub-pixel shift for one patch: phase correlation around the coarse shift. Each candidate
// is checked against the reference, so a failed correlation (no texture, motion) falls
// back to the coarse shift.
cv::Point2d NightStacker::refinePatch(const cv::Mat& y, const Patch& p, const cv::Point2d& coarse) const {
    cv::Mat patch;
    cv::getRectSubPix(y, p.ref.size(),
                      cv::Point2f(p.center.x - static_cast<float>(coarse.x),
                                  p.center.y - static_cast<float>(coarse.y)),
                      patch, CV_32F);
    const cv::Point2d pc = cv::phaseCorrelate(p.ref, patch, hann);
    if (std::abs(pc.x) > 2.0 * kAlignScale || std::abs(pc.y) > 2.0 * kAlignScale) return coarse;
    cv::Point2d best = coarse;
    double bestErr = patchError(y, p, coarse);
    for (const cv::Point2d& cand : {coarse + pc, coarse - pc}) {
        const double err = patchError(y, p, cand);
        if (err < bestErr) {
            bestErr = err;
            best = cand;
        }
    }
    return best;
}

// Refines the coarse (4-pixel-step) MTB shift to sub-pixel precision: the per-axis median
// of the per-patch refinements.
cv::Point2d NightStacker::refineShift(const cv::Mat& y, const cv::Point2d& coarse) const {
    if (patches.empty()) return coarse;
    std::vector<double> xs;
    std::vector<double> ys;
    for (const Patch& p : patches) {
        const cv::Point2d s = refinePatch(y, p, coarse);
        xs.push_back(s.x);
        ys.push_back(s.y);
    }
    return {median(xs), median(ys)};
}

// Long exposure: adds an aligned 8-bit RGB frame in linear light, as a single continuous exposure
// would, and tracks the per-pixel peak for light-trail recovery. (Night sums the display-encoded
// values, RobustSum; its tone map linearizes the exact sum through a LUT.)
void NightStacker::accumulate(const cv::Mat& rgb) {
    if (linearSum.empty()) {
        linearSum = cv::Mat::zeros(rgb.size(), CV_32FC3);
        peak = rgb.clone();
    } else {
        cv::max(peak, rgb, peak);
    }
    const auto& toLinear = srgb8ToLinear();
    cv::parallel_for_(cv::Range(0, rgb.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const auto* src = rgb.ptr<uint8_t>(r);
            auto* dst = linearSum.ptr<float>(r);
            const int n = rgb.cols * 3;
            for (int i = 0; i < n; ++i) dst[i] += toLinear[src[i]];
        }
    });
}

// Night: how a frame (1/4-scale luma `small`) has to move to lie on the reference
// (NightAlign.cpp), in pixels of `small`. False when the shake is too large to trust.
bool NightStacker::alignFrame(int index, const cv::Mat& small, Motion& motion) const {
    motion = aligner.align(small);
    const cv::Point2d& s = motion.shift;
    const double maxShift = 0.8 * aligner.maxShiftShare() * small.cols;
    if (std::abs(s.x) > maxShift || std::abs(s.y) > maxShift) {
        log.add("Night: frame %d left out, shift %.1f,%.1f too large", index, s.x * kAlignScale, s.y * kAlignScale);
        return false;
    }
    return true;
}

namespace {

// Bicubic weights for a position 1/32 px steps past a pixel, for 4 x 4 pixels, sum 1 << 15 (as cv::warpAffine).
struct CubicWeights {
    static constexpr int kSteps = 32;
    alignas(16) int16_t w[kSteps * kSteps][16];

    CubicWeights() {
        float one[kSteps][4];
        for (int i = 0; i < kSteps; ++i) {
            constexpr float kA = -0.75f;
            const float x = static_cast<float>(i) / kSteps;
            one[i][0] = ((kA * (x + 1) - 5 * kA) * (x + 1) + 8 * kA) * (x + 1) - 4 * kA;
            one[i][1] = ((kA + 2) * x - (kA + 3)) * x * x + 1;
            one[i][2] = ((kA + 2) * (1 - x) - (kA + 3)) * (1 - x) * (1 - x) + 1;
            one[i][3] = 1.f - one[i][0] - one[i][1] - one[i][2];
        }
        for (int y = 0; y < kSteps; ++y) {
            for (int x = 0; x < kSteps; ++x) {
                int16_t* to = w[y * kSteps + x];
                int sum = 0, most = 5;
                for (int k = 0; k < 16; ++k) {
                    to[k] = cv::saturate_cast<int16_t>(one[y][k / 4] * one[x][k % 4] * (1 << 15));
                    sum += to[k];
                    if (to[k] > to[most]) most = k;
                }
                // A position right on a pixel: 1 << 15 doesn't fit, and one less rounds to the same.
                to[most] = cv::saturate_cast<int16_t>(to[most] + (1 << 15) - sum);
            }
        }
    }
};

}  // namespace

// cv::warpAffine for CV_8UC3 with INTER_CUBIC and BORDER_REFLECT, which has no vector code: most of the
// merge's time on a phone. The positions are rounded to 1/32 px like there.
void moveCubic(const cv::Mat& img, const cv::Matx23d& map, cv::Mat& out) {
    static const CubicWeights weights;
    out.create(img.size(), CV_8UC3);
    constexpr int kBits = 10, kSub = 5;
    const auto fixed = [](double v) { return cv::saturate_cast<int>(v * (1 << kBits)); };
    std::vector<int> dx(img.cols), dy(img.cols);
    for (int c = 0; c < img.cols; ++c) {
        dx[c] = fixed(map(0, 0) * c);
        dy[c] = fixed(map(1, 0) * c);
    }
    cv::parallel_for_(cv::Range(0, img.rows), [&](const cv::Range& range) {
        for (int r = range.start; r < range.end; ++r) {
            const int x0 = fixed(map(0, 1) * r + map(0, 2)) + (1 << (kBits - kSub - 1));
            const int y0 = fixed(map(1, 1) * r + map(1, 2)) + (1 << (kBits - kSub - 1));
            uint8_t* to = out.ptr<uint8_t>(r);
            for (int c = 0; c < img.cols; ++c, to += 3) {
                const int x = (x0 + dx[c]) >> (kBits - kSub), y = (y0 + dy[c]) >> (kBits - kSub);
                const int ix = (x >> kSub) - 1, iy = (y >> kSub) - 1;
                const int16_t* w = weights.w[(y & (CubicWeights::kSteps - 1)) * CubicWeights::kSteps + (x & (CubicWeights::kSteps - 1))];
#if CV_SIMD128
                // Each step reads 14 bytes from the first pixel on: 12 for the pixels, 2 past them.
                if (ix >= 0 && iy >= 0 && ix + 5 < img.cols && iy + 3 < img.rows) {
                    cv::v_int32x4 sum = cv::v_setall_s32(1 << 14);
                    for (int k = 0; k < 4; ++k) {
                        const uint8_t* p = img.ptr<uint8_t>(iy + k) + 3 * ix;
                        const auto pairs = [](const uint8_t* q) {  // r r', g g', b b' of two neighbors
                            cv::v_uint8x16 low, high;
                            cv::v_zip(cv::v_load_low(q), cv::v_load_low(q + 3), low, high);
                            return cv::v_reinterpret_as_s16(cv::v_expand_low(low));
                        };
                        int left, right;
                        std::memcpy(&left, w + 4 * k, sizeof(left));
                        std::memcpy(&right, w + 4 * k + 2, sizeof(right));
                        sum = cv::v_dotprod(pairs(p), cv::v_reinterpret_as_s16(cv::v_setall_s32(left)), sum);
                        sum = cv::v_dotprod(pairs(p + 6), cv::v_reinterpret_as_s16(cv::v_setall_s32(right)), sum);
                    }
                    const cv::v_int16x8 packed = cv::v_pack(cv::v_shr<15>(sum), cv::v_setzero_s32());
                    uint8_t rgb[8];
                    cv::v_pack_u_store(rgb, packed);
                    to[0] = rgb[0];
                    to[1] = rgb[1];
                    to[2] = rgb[2];
                    continue;
                }
#endif
                int sum[3] = {1 << 14, 1 << 14, 1 << 14};
                for (int k = 0; k < 16; ++k) {
                    const uint8_t* p = img.ptr<uint8_t>(cv::borderInterpolate(iy + k / 4, img.rows, cv::BORDER_REFLECT)) +
                                       3 * cv::borderInterpolate(ix + k % 4, img.cols, cv::BORDER_REFLECT);
                    for (int i = 0; i < 3; ++i) sum[i] += w[k] * p[i];
                }
                for (int i = 0; i < 3; ++i) to[i] = cv::saturate_cast<uint8_t>(sum[i] >> 15);
            }
        }
    });
}

namespace {

cv::Mat moved(const cv::Mat& img, const Motion& motion, int interpolation) {
    const cv::Point2d center((img.cols - 1) / 2.0, (img.rows - 1) / 2.0);
    cv::Mat out;
    if (img.type() == CV_8UC3 && interpolation == cv::INTER_CUBIC) {
        moveCubic(img, motion.map(center), out);
        return out;
    }
    cv::warpAffine(img, out, motion.map(center), img.size(), interpolation | cv::WARP_INVERSE_MAP, cv::BORDER_REFLECT);
    return out;
}

}  // namespace

// Night: a frame after the reference. Left out when it is much blurrier than the reference
// (shake during its exposure) or mostly does not match it; otherwise merged with
// per-region weights, so regions that still differ after alignment don't ghost.
void NightStacker::mergeNightFrame(int index, const cv::Mat& rgb, const cv::Mat& small, double frameSharpness) {
    const double ratio = referenceSharpness > 0.0 ? frameSharpness / referenceSharpness : 1.0;
    if (ratio < kMinSharpness) {
        ++leftOut;
        log.add("Night: frame %d left out, sharpness %.2f of the reference's", index, ratio);
        return;
    }
    Motion motion;
    if (!alignFrame(index, small, motion)) {
        ++leftOut;
        return;
    }
    times.done("align");
    const cv::Mat alignedSmall = moved(small, motion, cv::INTER_LINEAR);
    const Match match = matchWeights(refSmall, alignedSmall);
    times.done("compare");
    if (match.meanWeight < kMinMeanWeight) {
        ++leftOut;
        log.add("Night: frame %d left out, regions matching %.2f (noise %.2f)", index, match.meanWeight, match.noise);
        return;
    }
    const Motion full = motion.scaled(kAlignScale);
    const cv::Mat aligned = moved(rgb, full, cv::INTER_CUBIC);
    times.done("move");
    robust.add(aligned, match.weights);
    times.done("add");
    log.add("Night: frame %d merged, shift %.2f,%.2f, turn %.3f deg, skew %.1f,%.1f px, sharpness %.2f, regions matching %.2f (noise %.2f..%.2f)", index,
         full.shift.x, full.shift.y, full.turn * 180.0 / CV_PI, full.skew.x * height, full.skew.y * height, ratio,
         match.meanWeight, match.noise, match.mostNoise);
}

// Night: picks the sharpest waiting frame as the reference and merges the waiting frames.
void NightStacker::flushPending() {
    if (pending.empty()) return;
    size_t best = 0;
    for (size_t i = 1; i < pending.size(); ++i) {
        if (pending[i].sharpness > pending[best].sharpness) best = i;
    }
    // Noise counts as sharpness there. The test frame is noisier than the burst's: a frame with clearly
    // less noise and as much detail is the better one. (A blurrier frame has less of both.)
    const size_t sharpest = best;
    const auto detail = [this](size_t i) { return pending[i].sharpness - pending[i].calm; };
    for (size_t i = 0; i < pending.size(); ++i) {
        if (pending[i].calm < kLessNoise * pending[sharpest].calm && detail(i) >= kAsSharp * detail(sharpest) &&
            (best == sharpest || detail(i) > detail(best))) {
            best = i;
        }
    }
    Pending& ref = pending[best];
    refSmall = ref.small.clone();
    aligner.setReference(refSmall);
    referenceSharpness = ref.sharpness;
    referenceSet = true;
    robust.add(ref.rgb, cv::Mat());
    times.done("reference");
    log.add("Night: reference is frame %d of the first %d (sharpness %.1f)", static_cast<int>(best),
         static_cast<int>(pending.size()), ref.sharpness);
    ref.rgb.release();
    for (size_t i = 0; i < pending.size(); ++i) {
        if (i != best) mergeNightFrame(static_cast<int>(i), pending[i].rgb, pending[i].small, pending[i].sharpness);
        pending[i].rgb.release();
    }
    pending.clear();
}

// Night: one frame from the burst.
void NightStacker::addNightFrame(cv::Mat&& rgb, const cv::Mat& small) {
    const double frameSharpness = sharpness(small);
    times.done("sharpness");
    if (!referenceSet) {
        pending.push_back({std::move(rgb), small.clone(), frameSharpness, calmDetail(small)});
        if (static_cast<int>(pending.size()) >= kReferenceCandidates) flushPending();
        return;
    }
    mergeNightFrame(frames, rgb, small, frameSharpness);
}

bool NightStacker::add(const YuvFrame& f) {
    times.start();
    cv::Mat rgb;
    if (!yuv::toRgb(f.y, f.u, f.v, width, height, f.yRowStride, f.uvRowStride, f.uvPixelStride, f.range, rgb)) return false;
    const cv::Mat y(height, width, CV_8UC1, const_cast<uint8_t*>(f.y), static_cast<size_t>(f.yRowStride));
    cv::Mat small;
    cv::resize(y, small, cv::Size(width / kAlignScale, height / kAlignScale), 0, 0, cv::INTER_AREA);
    if (!longExposure) {
        times.done("decode");
        // Counted as received; the log says which frames the merge leaves out.
        addNightFrame(std::move(rgb), small);
        ++frames;
        return true;
    }
    if (frames == 0) {
        setReference(y, small);
        accumulate(rgb);
    } else {
        const cv::Point coarse = mtb->calculateShift(refSmall, small);
        const double maxShift = 0.04 * small.cols;
        if (std::abs(coarse.x) > maxShift || std::abs(coarse.y) > maxShift) {
            log.add("Long exposure: rejecting frame with shift %d,%d", coarse.x, coarse.y);
            return false;
        }
        // MTB works on the 1/4-scale frame, so on its own it is only accurate to ~4 px,
        // which smears fine detail across the stack. Refine to sub-pixel.
        const cv::Point2d shift = refineShift(y, cv::Point2d(coarse.x * kAlignScale, coarse.y * kAlignScale));
        cv::Mat aligned;
        if (std::abs(shift.x) > 0.05 || std::abs(shift.y) > 0.05) {
            cv::Mat m = (cv::Mat_<double>(2, 3) << 1, 0, shift.x, 0, 1, shift.y);
            cv::warpAffine(rgb, aligned, m, rgb.size(), cv::INTER_CUBIC, cv::BORDER_REFLECT);
        } else {
            aligned = rgb;
        }
        accumulate(aligned);
    }
    ++frames;
    return true;
}

bool NightStacker::finish(double minGain, double maxGain, cv::Mat& rgbOut) {
    if (frames == 0) return false;
    if (longExposure) {
        longExposureMerge(linearSum, peak, frames, minGain, rgbOut, log);
        return true;
    }
    times.start();
    flushPending();  // a burst shorter than the reference candidates (finished early)
    if (robust.empty()) return false;
    const int merged = robust.frames();
    log.add("Night: %d of %d frames merged (%d left out)", merged, frames, leftOut);
    const NoiseCurve noise = robust.noise();
    times.done("measure noise");
    cv::Mat sum = robust.frameSum();
    times.done("average");
    nightToneMap(sum, merged, minGain, maxGain, noise, rgbOut, log);
    times.done("finish");
    log.add("Night: ms per step, whole burst: %s (%d threads)", times.text().c_str(), cv::getNumThreads());
    return true;
}

// Every how many tiles the noise is measured for the viewfinder.
constexpr int kPreviewNoiseTiles = 5;

bool NightStacker::preview(const cv::Size& size, double minGain, double maxGain, cv::Mat& rgbOut) const {
    if (longExposure || robust.empty()) return false;
    cv::Mat sum = robust.smallFrameSum(size);
    Log discarded;  // the photo's own numbers are what counts
    nightToneMap(sum, robust.frames(), minGain, maxGain, robust.noise(kPreviewNoiseTiles), rgbOut, discarded, true);
    return true;
}
}  // namespace night
