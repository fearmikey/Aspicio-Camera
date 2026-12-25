// The median-threshold bitmaps used before compare single bits per pixel: in a dark frame those
// bits are noise, and the shift they report is random, which smears every detail of the merge
// (seen on a phone at 5x: the drawer knobs in each frame, none in the photo). Here the frames are
// compared by the correlation of smoothed copies, coarse to fine, over the whole frame, so the
// noise averages out over millions of pixels. A shift alone is not enough: the hand also turns the
// phone, and a merge of frames that are half a degree apart is sharp in the middle only (worse than
// a single frame in the corners). So one motion (shift, turn, rolling-shutter skew) is found that
// suits all parts of the frame.

#include "NightAlign.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <limits>

namespace night {
namespace {

constexpr int kLevels = 4;              // down to 1/8 of the given (1/4-scale) luma
constexpr double kSmoothing = 1.5;      // before the pyramid, in its pixels

std::vector<cv::Mat> pyramid(const cv::Mat& small) {
    std::vector<cv::Mat> levels;
    cv::Mat f;
    small.convertTo(f, CV_32F);
    cv::GaussianBlur(f, f, cv::Size(0, 0), kSmoothing);
    levels.push_back(f);
    for (int i = 1; i < kLevels && std::min(f.cols, f.rows) >= 64; ++i) {
        cv::Mat down;
        cv::pyrDown(levels.back(), down);
        levels.push_back(down);
        f = down;
    }
    // Without the slow brightness gradients (vignetting, a lamp's glow): they correlate best at
    // no shift at all.
    for (cv::Mat& l : levels) {
        cv::Mat slow;
        const double sigma = std::max(2.0, l.cols / 40.0);
        cv::Mat tiny;
        const int k = std::max(1, static_cast<int>(sigma / 2));
        cv::resize(l, tiny, cv::Size(std::max(1, l.cols / k), std::max(1, l.rows / k)), 0, 0, cv::INTER_AREA);
        cv::GaussianBlur(tiny, tiny, cv::Size(0, 0), 2.0);
        cv::resize(tiny, slow, l.size(), 0, 0, cv::INTER_LINEAR);
        l -= slow;
    }
    return levels;
}

// The frame is compared tile by tile. Each tile's normalized correlation counts at most 1, however
// strong its contrast, so a high-contrast subject that moves cannot outvote a plain but still
// background; in the dark a tile counts by its signal-to-noise ratio.
constexpr int kTilesX = 6;
constexpr int kTilesY = 4;
constexpr int kParams = 5;  // shift x, y, turn, skew x, y
// Pull of the turn and the skew towards none (per squared pixel of movement at the outer tiles):
// without texture they would follow the noise.
constexpr double kTurnPull = 0.02;
constexpr double kSkewPull = 0.03;
// Pull towards no shift at the coarsest level, at the largest shift (each of the 24 tiles counts up
// to 1). It decides between near equals: every period of window blinds or tiles fits, and the
// nearest is the likely one.
constexpr double kShiftPull = 3.0;
// Decides ties in favor of no correction (per squared pixel): where nothing can be compared, every
// shift scores the same.
constexpr double kTiePull = 1e-6;
// A tile with less contrast than this (mean square, 8-bit levels) is blank: what is left of it is
// rounding, which correlates with itself anywhere.
constexpr double kLeastContrast = 1e-4;

struct Tile {
    cv::Point2d center;  // from the image center
    cv::Mat score;       // CV_64F: correlation per shift, (0, 0) in the middle
};

// Correlation of each tile of ref(x) with frame(x - d) for every d up to [reach].
std::vector<Tile> tiles(const cv::Mat& ref, const cv::Mat& frame, const cv::Point2d& center, int margin, int reach) {
    std::vector<Tile> out(kTilesX * kTilesY);
    const cv::Size in(ref.cols - 2 * margin, ref.rows - 2 * margin);
    // Sums of the frame's squares, for the energy of any tile of it.
    cv::Mat plain, squares;
    cv::integral(frame, plain, squares, CV_64F, CV_64F);
    cv::parallel_for_(cv::Range(0, static_cast<int>(out.size())), [&](const cv::Range& range) {
        for (int i = range.start; i < range.end; ++i) {
            const int tx = i % kTilesX, ty = i / kTilesX;
            const int x0 = margin + in.width * tx / kTilesX, x1 = margin + in.width * (tx + 1) / kTilesX;
            const int y0 = margin + in.height * ty / kTilesY, y1 = margin + in.height * (ty + 1) / kTilesY;
            const cv::Rect rect(x0, y0, x1 - x0, y1 - y0);
            const cv::Mat a = ref(rect);
            const double aa = a.dot(a), least = kLeastContrast * rect.area();
            out[i].center = cv::Point2d((x0 + x1 - 1) / 2.0, (y0 + y1 - 1) / 2.0) - center;
            out[i].score = cv::Mat::zeros(2 * reach + 1, 2 * reach + 1, CV_64F);
            for (int dy = -reach; dy <= reach; ++dy) {
                for (int dx = -reach; dx <= reach; ++dx) {
                    const cv::Mat b = frame(rect - cv::Point(dx, dy));
                    const int bx = x0 - dx, by = y0 - dy;
                    const double bb = squares.at<double>(by + rect.height, bx + rect.width) - squares.at<double>(by, bx + rect.width) -
                                      squares.at<double>(by + rect.height, bx) + squares.at<double>(by, bx);
                    if (aa > least && bb > least) out[i].score.at<double>(dy + reach, dx + reach) = a.dot(b) / std::sqrt(aa * bb);
                }
            }
        }
    });
    return out;
}

double sample(const cv::Mat& score, double dx, double dy) {
    const int reach = score.cols / 2;
    const double x = std::clamp(dx + reach, 0.0, score.cols - 1.001), y = std::clamp(dy + reach, 0.0, score.rows - 1.001);
    const int ix = static_cast<int>(x), iy = static_cast<int>(y);
    const double fx = x - ix, fy = y - iy;
    const auto* p = score.ptr<double>(iy);
    const auto* q = score.ptr<double>(iy + 1);
    return (1 - fy) * ((1 - fx) * p[ix] + fx * p[ix + 1]) + fy * ((1 - fx) * q[ix] + fx * q[ix + 1]);
}

}  // namespace

cv::Matx23d Motion::map(const cv::Point2d& center) const {
    const double c = std::cos(turn), s = std::sin(turn);
    // Undoes the shift and the turn, then the skew.
    const double a = c, b = s - skew.x, d = -s, e = c - skew.y;
    const cv::Point2d from = center + shift;
    return {a, b, center.x - a * from.x - b * from.y, d, e, center.y - d * from.x - e * from.y};
}

Aligner::Aligner(double zoom)
    : maxShiftShare_(std::min(kMaxZoomedShiftShare, kMaxShiftShare * std::max(1.0, zoom))) {}

void Aligner::setReference(const cv::Mat& small) {
    CV_Assert(small.type() == CV_8UC1 && !small.empty());
    ref_ = pyramid(small);
}

Motion Aligner::align(const cv::Mat& small) const {
    CV_Assert(!ref_.empty() && small.type() == CV_8UC1 && small.size() == ref_.front().size());
    const std::vector<cv::Mat> levels = pyramid(small);
    const int coarsest = static_cast<int>(levels.size()) - 1;
    Motion motion;  // in pixels of the level at hand
    for (int i = coarsest; i >= 0; --i) {
        const cv::Mat& ref = ref_[i];
        const cv::Mat& raw = levels[i];
        const cv::Point2d center((small.cols - 1) / 2.0 / (1 << i), (small.rows - 1) / 2.0 / (1 << i));
        const int longest = static_cast<int>(std::ceil(maxShiftShare_ * std::max(ref.cols, ref.rows))) + 1;
        const int margin = std::min(longest + 4, std::min(ref.cols, ref.rows) / 4);
        if (i != coarsest) motion = {motion.shift * 2.0, motion.turn, motion.skew};
        // The coarsest level finds shift and turn over the whole range, the next ones correct what
        // is left after moving the frame by the motion so far; the finest a second time.
        const int passes = i == 0 ? 2 : 1;
        for (int pass = 0; pass < passes; ++pass) {
            cv::Mat frame;
            if (i == coarsest) {
                frame = raw;
            } else {
                cv::warpAffine(raw, frame, motion.map(center), raw.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP,
                               cv::BORDER_CONSTANT);
            }
            const int turnReach = 2;
            const int shiftReach = i == coarsest ? std::min(longest, margin - turnReach) : pass == 0 ? 2 : 1;
            const int reach = std::min(shiftReach + turnReach, margin);
            const std::vector<Tile> parts = tiles(ref, frame, center, margin, reach);
            // Where a tile's best shift is expected: shift + turn * (-y, x) + skew * y.
            const double outer = std::hypot(ref.cols / 2.0 - margin, ref.rows / 2.0 - margin);
            const double turnStep = 0.5 / outer;
            const int turnSteps = i == coarsest ? static_cast<int>(std::ceil(kMaxTurnDegrees * CV_PI / 180.0 / turnStep)) : 2;
            double best = -std::numeric_limits<double>::infinity();
            cv::Point2d shift;
            double turn = 0.0;
            for (int t = -turnSteps; t <= turnSteps; ++t) {
                const double w = t * turnStep;
                for (int y = -shiftReach; y <= shiftReach; ++y) {
                    for (int x = -shiftReach; x <= shiftReach; ++x) {
                        double sum = -kTurnPull * (w * outer) * (w * outer) - kTiePull * (x * x + y * y);
                        if (i == coarsest) sum -= kShiftPull * (x * x + y * y) / (longest * longest);
                        for (const Tile& p : parts) sum += sample(p.score, x - w * p.center.y, y + w * p.center.x);
                        if (sum > best) {
                            best = sum;
                            shift = {static_cast<double>(x), static_cast<double>(y)};
                            turn = w;
                        }
                    }
                }
            }
            cv::Point2d skew;
            if (i <= 1) {
                // One Newton step on the tiles' correlation peaks: sub-pixel, with the skew.
                cv::Matx<double, kParams, kParams> h = cv::Matx<double, kParams, kParams>::zeros();
                cv::Matx<double, kParams, 1> g = cv::Matx<double, kParams, 1>::zeros();
                const double turnPull = 2 * kTurnPull * outer * outer, skewPull = 2 * kSkewPull * outer * outer;
                const double pull[kParams] = {1e-3, 1e-3, turnPull, skewPull, skewPull};
                for (int k = 0; k < kParams; ++k) h(k, k) = pull[k];
                g(2) = -pull[2] * turn;
                for (const Tile& p : parts) {
                    const double px = shift.x - turn * p.center.y, py = shift.y + turn * p.center.x;
                    const int r = p.score.cols / 2;
                    const int ix = std::clamp(static_cast<int>(std::lround(px)), 1 - r, r - 1);
                    const int iy = std::clamp(static_cast<int>(std::lround(py)), 1 - r, r - 1);
                    const auto s = [&](int x, int y) { return p.score.at<double>(iy + y + r, ix + x + r); };
                    double xx = s(1, 0) - 2 * s(0, 0) + s(-1, 0), yy = s(0, 1) - 2 * s(0, 0) + s(0, -1);
                    double xy = (s(1, 1) - s(1, -1) - s(-1, 1) + s(-1, -1)) / 4;
                    if (xx >= 0.0 && yy >= 0.0) continue;  // not at a peak: moving, or no texture
                    const double most = 0.95 * std::sqrt(std::max(0.0, -xx) * std::max(0.0, -yy));
                    xy = std::clamp(xy, -most, most);
                    const double fx = px - ix, fy = py - iy;
                    double gx = (s(1, 0) - s(-1, 0)) / 2 + xx * fx + xy * fy;
                    double gy = (s(0, 1) - s(0, -1)) / 2 + yy * fy + xy * fx;
                    // Stripes say something about one direction only.
                    if (xx >= 0.0) xx = gx = 0.0;
                    if (yy >= 0.0) yy = gy = 0.0;
                    const cv::Matx<double, 2, kParams> j(1, 0, -p.center.y, p.center.y, 0, 0, 1, p.center.x, 0, p.center.y);
                    h += j.t() * cv::Matx22d(-xx, -xy, -xy, -yy) * j;
                    g += j.t() * cv::Matx21d(gx, gy);
                }
                cv::Matx<double, kParams, 1> step;
                if (cv::solve(h, g, step, cv::DECOMP_CHOLESKY) && std::hypot(step(0), step(1)) < 1.5 && std::abs(step(2)) * outer < 1.5) {
                    shift += cv::Point2d(step(0), step(1));
                    turn += step(2);
                    skew = {step(3), step(4)};
                }
            }
            // The corrections are small: add them up.
            motion.shift += shift;
            motion.turn += turn;
            motion.skew += skew;
        }
    }
    return motion;
}

}  // namespace night
