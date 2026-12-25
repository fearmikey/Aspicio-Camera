// Zoom burst: multi-frame super-resolution merge. See ZoomBurst.hpp.

#include "ZoomBurst.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>

namespace zoomsr {
namespace {

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

// aligned(p) = img(m p): [m] maps the reference's pixels to the frame's.
cv::Mat warped(const cv::Mat& img, const cv::Matx23d& m, cv::Size size, int interpolation) {
    cv::Mat out;
    cv::warpAffine(img, out, m, size, interpolation | cv::WARP_INVERSE_MAP, cv::BORDER_REFLECT);
    return out;
}

cv::Point2d apply(const cv::Matx23d& m, const cv::Point2d& p) {
    return {m(0, 0) * p.x + m(0, 1) * p.y + m(0, 2), m(1, 0) * p.x + m(1, 1) * p.y + m(1, 2)};
}

// a after b (both as 2x3 affine maps).
cv::Matx23d compose(const cv::Matx23d& a, const cv::Matx23d& b) {
    cv::Matx23d r;
    for (int i = 0; i < 2; ++i) {
        for (int j = 0; j < 3; ++j) r(i, j) = a(i, 0) * b(0, j) + a(i, 1) * b(1, j) + (j == 2 ? a(i, 2) : 0.0);
    }
    return r;
}

// The same map in an image [factor] times larger (pixel centers at integers).
cv::Matx23d scaled(cv::Matx23d m, double factor) {
    const double c = 0.5 * factor - 0.5;  // small p -> large p * factor + c
    const double tx = factor * m(0, 2) + c - (m(0, 0) + m(0, 1)) * c;
    const double ty = factor * m(1, 2) + c - (m(1, 0) + m(1, 1)) * c;
    m(0, 2) = tx;
    m(1, 2) = ty;
    return m;
}

// Where one tile of the reference is found in a frame.
struct TileMatch {
    cv::Point2d at;     // tile center in the reference
    cv::Point2d shift;  // the frame's content minus the reference's, at that tile
    bool ok = false;    // enough texture and a clear match
};

// Phase correlation of nx x ny tiles (side [tile]) spread over [ref] and [img].
std::vector<TileMatch> matchTiles(const cv::Mat& ref, const cv::Mat& img, int tile, int nx, int ny,
                                  const cv::Mat& hann) {
    std::vector<TileMatch> tiles(static_cast<size_t>(nx) * ny);
    cv::parallel_for_(cv::Range(0, nx * ny), [&](const cv::Range& range) {
        for (int i = range.start; i < range.end; ++i) {
            const int tx = i % nx, ty = i / nx;
            const int x = nx > 1 ? (ref.cols - tile) * tx / (nx - 1) : (ref.cols - tile) / 2;
            const int y = ny > 1 ? (ref.rows - tile) * ty / (ny - 1) : (ref.rows - tile) / 2;
            const cv::Rect box(x, y, tile, tile);
            TileMatch& t = tiles[i];
            t.at = cv::Point2d(x + (tile - 1) * 0.5, y + (tile - 1) * 0.5);
            cv::Scalar mean, dev;
            cv::meanStdDev(ref(box), mean, dev);
            if (dev[0] < kMinTileContrast) continue;
            double response = 0;
            t.shift = cv::phaseCorrelate(ref(box).clone(), img(box).clone(), hann, &response);
            t.ok = response >= kMinTileResponse && std::abs(t.shift.x) < tile * 0.4 && std::abs(t.shift.y) < tile * 0.4;
        }
    });
    return tiles;
}

// The motion most of the picture agrees on: the similarity (shift, roll, breathing) of two
// tiles that the most other tiles follow within [tolerance], then the least-squares affine map
// (rolling shutter shears the frame) of those. A subject that moves on its own is outvoted,
// where one shift for the whole frame can lock onto it. [share]: the tiles that agree.
bool fitMotion(const std::vector<TileMatch>& tiles, double tolerance, cv::Matx23d& m, double& share) {
    std::vector<const TileMatch*> ok;
    for (const TileMatch& t : tiles) {
        if (t.ok) ok.push_back(&t);
    }
    share = 0;
    if (ok.size() < kMinTiles) return false;
    auto agrees = [&](const cv::Matx23d& c, const TileMatch& t) {
        const cv::Point2d d = apply(c, t.at) - t.at - t.shift;
        return d.x * d.x + d.y * d.y <= tolerance * tolerance;
    };
    size_t bestCount = 0;
    cv::Matx23d best;
    for (size_t i = 0; i < ok.size(); ++i) {
        for (size_t j = i + 1; j < ok.size(); ++j) {
            const cv::Point2d p = ok[j]->at - ok[i]->at;
            const cv::Point2d q = p + ok[j]->shift - ok[i]->shift;
            const double n = p.dot(p);
            const double a = p.dot(q) / n, b = p.cross(q) / n;  // scale x cos, scale x sin
            if (std::abs(a - 1.0) > kMaxDeform || std::abs(b) > kMaxDeform) continue;
            const cv::Point2d o = ok[i]->at;
            const cv::Matx23d c(a, -b, o.x + ok[i]->shift.x - a * o.x + b * o.y,
                                b, a, o.y + ok[i]->shift.y - b * o.x - a * o.y);
            size_t count = 0;
            for (const TileMatch* t : ok) count += agrees(c, *t);
            if (count > bestCount) {
                bestCount = count;
                best = c;
            }
        }
    }
    share = static_cast<double>(bestCount) / static_cast<double>(ok.size());
    if (bestCount < kMinTiles || share < kMinTileShare) return false;
    cv::Mat lhs(static_cast<int>(bestCount), 3, CV_64F), rhs(static_cast<int>(bestCount), 2, CV_64F);
    int r = 0;
    for (const TileMatch* t : ok) {
        if (!agrees(best, *t)) continue;
        lhs.at<double>(r, 0) = t->at.x;
        lhs.at<double>(r, 1) = t->at.y;
        lhs.at<double>(r, 2) = 1.0;
        rhs.at<double>(r, 0) = t->at.x + t->shift.x;
        rhs.at<double>(r, 1) = t->at.y + t->shift.y;
        ++r;
    }
    m = best;
    cv::Mat x;
    if (cv::solve(lhs, rhs, x, cv::DECOMP_SVD)) {
        const cv::Matx23d f(x.at<double>(0, 0), x.at<double>(1, 0), x.at<double>(2, 0),
                            x.at<double>(0, 1), x.at<double>(1, 1), x.at<double>(2, 1));
        const double worst = std::max({std::abs(f(0, 0) - 1), std::abs(f(1, 1) - 1), std::abs(f(0, 1)), std::abs(f(1, 0))});
        if (worst <= kMaxDeform) m = f;
    }
    return true;
}

// Mean absolute high-frequency luma per region: what noise and texture look like there.
cv::Mat regionDetail(const cv::Mat& luma8) {
    cv::Mat f, blur;
    luma8.convertTo(f, CV_32F);
    cv::GaussianBlur(f, blur, cv::Size(0, 0), 1.0);
    cv::absdiff(f, blur, f);
    cv::boxFilter(f, f, CV_32F, cv::Size(kRegion, kRegion));
    return f;
}

double percentile(const cv::Mat& m, double share) {
    std::vector<float> v;
    const int step = std::max(1, static_cast<int>(std::sqrt(static_cast<double>(m.total()) / 65536.0)));
    for (int r = 0; r < m.rows; r += step) {
        for (int c = 0; c < m.cols; c += step) v.push_back(m.at<float>(r, c));
    }
    auto at = v.begin() + static_cast<long>(static_cast<double>(v.size() - 1) * share);
    std::nth_element(v.begin(), at, v.end());
    return *at;
}

// Largest length <= n that the DFT handles fast (phase correlation of awkward sizes, e.g. a
// prime, took several times longer).
int fastDftLength(int n) {
    for (int k = n; k > 16; --k) {
        if (cv::getOptimalDFTSize(k) == k) return k;
    }
    return n;
}

// The middle [size] of [img].
cv::Mat middle(const cv::Mat& img, cv::Size size) {
    return img(cv::Rect((img.cols - size.width) / 2, (img.rows - size.height) / 2, size.width, size.height));
}

}  // namespace

BurstMerger::BurstMerger(cv::Size grid, double crop, double sharpen)
    : grid_(grid), crop_(std::max(crop, 1.0)), sharpen_(std::max(sharpen, 0.0)) {
    // The coarse motion is measured on at most kAlignPixels (a 2 MP grid at 0.4x).
    alignScale_ = std::min(1.0, std::sqrt(kAlignPixels / (static_cast<double>(grid_.width) * grid_.height)));
    scaledSize_ = cv::Size(std::max(16, static_cast<int>(std::lround(grid_.width * alignScale_))),
                           std::max(16, static_cast<int>(std::lround(grid_.height * alignScale_))));
    alignSize_ = cv::Size(fastDftLength(scaledSize_.width), fastDftLength(scaledSize_.height));
    cv::createHanningWindow(hannAlign_, alignSize_, CV_32F);
    const int side = std::min(scaledSize_.width, scaledSize_.height);
    coarseTile_ = side >= 2 * kCoarseTile ? kCoarseTile : fastDftLength(std::max(16, side / 2));
    const int fineSide = std::min(grid_.width, grid_.height);
    fineTile_ = fineSide >= 2 * kFineTile ? kFineTile : fastDftLength(std::max(16, fineSide / 2));
    cv::createHanningWindow(hannCoarse_, cv::Size(coarseTile_, coarseTile_), CV_32F);
    cv::createHanningWindow(hannFine_, cv::Size(fineTile_, fineTile_), CV_32F);
}

bool BurstMerger::addFrame(const cv::Mat& rgb) {
    if (rgb.empty() || rgb.type() != CV_8UC3 || rgb.cols < 16 || rgb.rows < 16) return false;
    if (static_cast<int>(frames_.size()) >= kMaxFrames) return false;
    const auto start = std::chrono::steady_clock::now();
    // Zoom past the camera's own range: only the middle of the frame is kept.
    cv::Mat src = rgb;
    if (crop_ > 1.0) {
        const int w = std::max(8, static_cast<int>(std::lround(rgb.cols / crop_)));
        const int h = std::max(8, static_cast<int>(std::lround(rgb.rows / crop_)));
        src = rgb(cv::Rect((rgb.cols - w) / 2, (rgb.rows - h) / 2, w, h));
    }
    frames_.push_back(src.clone());
    ++stats_.received;
    stats_.prepareMs += millisSince(start);
    return true;
}

BurstMerger::Frame BurstMerger::prepare(const cv::Mat& src) const {
    Frame f;
    if (src.size() == grid_) {
        f.rgb = src;
    } else {
        // Shrinking keeps everything the frame holds (the grid has room for twice the real
        // detail); a frame smaller than the grid (the camera's stream at about the crop's own
        // resolution) is interpolated onto it.
        const bool shrink = src.cols >= grid_.width && src.rows >= grid_.height;
        cv::resize(src, f.rgb, grid_, 0, 0, shrink ? cv::INTER_AREA : cv::INTER_CUBIC);
    }
    cv::Mat y8;
    cv::cvtColor(f.rgb, y8, cv::COLOR_RGB2GRAY);
    y8.convertTo(f.luma, CV_32F);
    if (scaledSize_ == grid_) {
        f.align = f.luma;
    } else {
        cv::resize(f.luma, f.align, scaledSize_, 0, 0, cv::INTER_AREA);
    }
    cv::resize(y8, f.cmp, cv::Size(grid_.width / 2, grid_.height / 2), 0, 0, cv::INTER_AREA);
    return f;
}

double BurstMerger::frameSharpness(const cv::Mat& src) const {
    cv::Mat y8, small;
    cv::cvtColor(src, y8, cv::COLOR_RGB2GRAY);
    cv::resize(y8, small, cv::Size(grid_.width / kCoarseScale, grid_.height / kCoarseScale), 0, 0, cv::INTER_AREA);
    return night::sharpness(small);
}

void BurstMerger::setReference(const Frame& ref) {
    ref_ = ref;
    // What two well-aligned frames may differ by, from the reference alone: its noise (the
    // high frequencies of its flattest regions) plus a share of each region's own texture
    // (sub-pixel interpolation). Taking it from the difference to the other frame instead lets a
    // frame that is misaligned everywhere raise its own tolerance and blur the whole photo.
    const cv::Mat texture = regionDetail(ref.cmp);
    const double noise = std::clamp(percentile(texture, kFlatShare), night::kNoiseFloor, kMaxNoise);
    tolerance_ = kNoiseTolerance * noise + kTextureTolerance * cv::max(texture - noise, 0.0);
    robust_.add(ref.rgb, cv::Mat());
    ++stats_.merged;
}

bool BurstMerger::align(const Frame& f, cv::Matx23d& motion) const {
    // Whole frame first: phase correlation finds shake of tens of pixels at high zoom. It may
    // have locked onto a large moving subject, so it is only the starting point.
    cv::Point2d start = cv::phaseCorrelate(middle(ref_.align, alignSize_).clone(), middle(f.align, alignSize_).clone(), hannAlign_);
    if (std::abs(start.x) > kMaxShiftShare * scaledSize_.width || std::abs(start.y) > kMaxShiftShare * scaledSize_.height) {
        start = cv::Point2d(0, 0);
    }
    cv::Matx23d m(1, 0, start.x, 0, 1, start.y);
    // Then tiles vote on the motion of the scene, reduced...
    cv::Matx23d step;
    double share = 0;
    const int nx = kTilesX, ny = kTilesY;
    std::vector<TileMatch> tiles =
            matchTiles(ref_.align, warped(f.align, m, scaledSize_, cv::INTER_LINEAR), coarseTile_, nx, ny, hannCoarse_);
    if (!fitMotion(tiles, kCoarseTolerance, step, share)) return false;
    m = scaled(compose(m, step), 1.0 / alignScale_);
    if (std::abs(m(0, 2)) > 2 * kMaxShiftShare * grid_.width || std::abs(m(1, 2)) > 2 * kMaxShiftShare * grid_.height) return false;
    // ... and at full resolution.
    tiles = matchTiles(ref_.luma, warped(f.luma, m, grid_, cv::INTER_LINEAR), fineTile_, nx, ny, hannFine_);
    if (!fitMotion(tiles, kFineTolerance, step, share)) return false;
    motion = compose(m, step);
    return true;
}

double BurstMerger::weights(const cv::Mat& aligned, cv::Mat& out) const {
    cv::Mat diff;
    cv::absdiff(ref_.cmp, aligned, diff);
    diff.convertTo(diff, CV_32F);
    cv::boxFilter(diff, diff, CV_32F, cv::Size(kRegion, kRegion));
    out.create(diff.size(), CV_8UC1);
    double sum = 0;
    for (int r = 0; r < diff.rows; ++r) {
        const auto* d = diff.ptr<float>(r);
        const auto* t = tolerance_.ptr<float>(r);
        auto* w = out.ptr<uint8_t>(r);
        for (int c = 0; c < diff.cols; ++c) {
            // Full weight up to the tolerance, none from twice it, linear in between.
            const float k = std::clamp(2.f - d[c] / t[c], 0.f, 1.f);
            w[c] = static_cast<uint8_t>(std::lround(k * night::kWeightOne));
            sum += k;
        }
    }
    // A region next to a rejected one is touched by what moved there too.
    cv::erode(out, out, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(kRegion / 2 + 1, kRegion / 2 + 1)));
    return sum / static_cast<double>(diff.total());
}

void BurstMerger::mergeFrame(const Frame& f) {
    const auto start = std::chrono::steady_clock::now();
    cv::Matx23d motion;
    if (!align(f, motion)) {
        ++stats_.leftOut;
        return;
    }
    cv::Mat w;
    const double matched = weights(warped(f.cmp, scaled(motion, 0.5), f.cmp.size(), cv::INTER_LINEAR), w);
    stats_.alignMs += millisSince(start);
    if (matched < kMinMatched) {
        ++stats_.leftOut;
        return;
    }
    const auto mergeStart = std::chrono::steady_clock::now();
    // Lanczos keeps more of the frame's fine detail through the sub-pixel warp than cubic.
    robust_.add(warped(f.rgb, motion, grid_, cv::INTER_LANCZOS4), w);
    stats_.matched += matched;
    ++stats_.merged;
    stats_.mergeMs += millisSince(mergeStart);
}

bool BurstMerger::finish(cv::Mat& out) {
    if (frames_.empty()) return false;
    auto start = std::chrono::steady_clock::now();
    // The reference: the sharpest of the first few frames, whose framing is closest to the
    // photo's (the picture sways on during the burst), or a later one that is clearly sharper.
    // It is also the result wherever nothing else fits it.
    std::vector<double> sharpness;
    for (const cv::Mat& f : frames_) sharpness.push_back(frameSharpness(f));
    size_t best = 0;
    for (size_t i = 1; i < sharpness.size(); ++i) {
        const double need = i < static_cast<size_t>(night::kReferenceCandidates) ? 1.0 : kLateReferenceGain;
        if (sharpness[i] > need * sharpness[best]) best = i;
    }
    setReference(prepare(frames_[best]));
    frames_[best].release();
    stats_.prepareMs += millisSince(start);
    for (size_t i = 0; i < frames_.size(); ++i) {
        if (i == best) continue;
        // Shaken during its exposure: alignment can't undo blur.
        if (sharpness[i] < kMinSharpness * sharpness[best]) {
            ++stats_.leftOut;
        } else {
            start = std::chrono::steady_clock::now();
            const Frame f = prepare(frames_[i]);
            stats_.prepareMs += millisSince(start);
            mergeFrame(f);
        }
        frames_[i].release();
    }
    frames_.clear();
    start = std::chrono::steady_clock::now();
    const int n = stats_.merged;
    if (n > 1) stats_.matched /= n - 1;
    cv::Mat mean;
    robust_.frameSum().convertTo(mean, CV_32FC3, 1.0 / n);
    // The average of sub-pixel-warped frames is slightly soft (interpolation, residual
    // misalignment): one unsharp mask on the merged image (a single frame keeps its own look).
    if (n > 1 && sharpen_ > 0) {
        cv::Mat blur;
        cv::GaussianBlur(mean, blur, cv::Size(0, 0), kSharpenSigma);
        cv::addWeighted(mean, 1.0 + sharpen_, blur, -sharpen_, 0.0, mean);
    }
    mean.convertTo(out, CV_8UC3);  // saturates
    // Last check: a merge that is softer than its own reference is worth less than that frame.
    if (n > 1 && frameSharpness(out) < kMinMergedSharpness * sharpness[best]) {
        out = ref_.rgb.clone();
        stats_.merged = 1;
        stats_.leftOut = stats_.received - 1;
    }
    ref_ = Frame();
    stats_.finishMs = millisSince(start);
    return true;
}

double matchTone(cv::Mat& rgb, const cv::Mat& photo) {
    if (rgb.empty() || rgb.type() != CV_8UC3 || photo.empty() || photo.type() != CV_8UC4) return 0.0;
    // The merge may still have more around the edges than the photo (cropped to the viewfinder).
    const double aspect = static_cast<double>(photo.cols) / photo.rows;
    const cv::Size view(std::min(rgb.cols, static_cast<int>(std::lround(rgb.rows * aspect))),
                        std::min(rgb.rows, static_cast<int>(std::lround(rgb.cols / aspect))));
    // Small copies: noise and sharpening, which differ, average out.
    const double shrink = std::min(1.0, 256.0 / std::max(view.width, view.height));
    const cv::Size size(std::max(1, static_cast<int>(view.width * shrink)), std::max(1, static_cast<int>(view.height * shrink)));
    cv::Mat a, b;
    cv::resize(middle(rgb, view), a, size, 0, 0, cv::INTER_AREA);
    cv::resize(photo, b, size, 0, 0, cv::INTER_AREA);
    cv::Mat lut(1, 256, CV_8UC3);
    double blown = 0.0;
    for (int c = 0; c < 3; ++c) {
        std::vector<uchar> va, vb;
        for (int y = 0; y < size.height; ++y) {
            for (int x = 0; x < size.width; ++x) {
                va.push_back(a.at<cv::Vec3b>(y, x)[c]);
                vb.push_back(b.at<cv::Vec4b>(y, x)[c]);
            }
        }
        std::sort(va.begin(), va.end());
        std::sort(vb.begin(), vb.end());
        const auto n = static_cast<double>(va.size());
        auto clipped = [&](const std::vector<uchar>& v) {
            return static_cast<double>(v.end() - std::lower_bound(v.begin(), v.end(), static_cast<uchar>(kClipLevel))) / n;
        };
        blown = std::max(blown, clipped(va) - clipped(vb));
        // The photo's mean level where the merge's is within [lo, hi] (the same ranks), or
        // [otherwise] when next to nothing is.
        auto level = [&](double lo, double hi, double otherwise) {
            const auto from = std::lower_bound(va.begin(), va.end(), cv::saturate_cast<uchar>(lo)) - va.begin();
            const auto to = std::upper_bound(va.begin(), va.end(), cv::saturate_cast<uchar>(hi)) - va.begin();
            if (static_cast<double>(to - from) < 0.02 * n) return otherwise;
            double sum = 0;
            for (auto q = from; q < to; ++q) sum += vb[static_cast<size_t>(q)];
            return sum / static_cast<double>(to - from);
        };
        // Knots at rising input levels; black and white stay where the picture has none.
        const double half = kToneKnotGap / 2;
        std::vector<cv::Point2d> knots{{0, level(0, half, 0)}};
        for (const double p : {0.02, 0.1, 0.25, 0.5, 0.75, 0.9, 0.98}) {
            const double x = va[static_cast<size_t>(p * (n - 1))];
            if (x < knots.back().x + kToneKnotGap || x > 255 - kToneKnotGap) continue;
            knots.emplace_back(x, std::max(level(x - half, x + half, vb[static_cast<size_t>(p * (n - 1))]), knots.back().y));
        }
        knots.emplace_back(255, std::max(level(255 - half, 255, 255), knots.back().y));
        size_t k = 1;
        for (int v = 0; v < 256; ++v) {
            while (v > knots[k].x) ++k;
            const cv::Point2d &p = knots[k - 1], &q = knots[k];
            lut.at<cv::Vec3b>(0, v)[c] = cv::saturate_cast<uchar>(p.y + (q.y - p.y) * (v - p.x) / (q.x - p.x));
        }
    }
    cv::LUT(rgb, lut, rgb);
    return std::max(blown, 0.0);
}

}  // namespace zoomsr
