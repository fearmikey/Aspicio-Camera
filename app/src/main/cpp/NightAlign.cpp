// The median-threshold bitmaps used before compare single bits per pixel: in a dark frame those
// bits are noise, and the shift they report is random, which smears every detail of the merge
// (seen on a phone at 5x: the drawer knobs in each frame, none in the photo). Here the frames are
// compared by the correlation of smoothed copies, coarse to fine, over the whole frame, so the
// noise averages out over millions of pixels.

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

// Normalized correlation of ref(x) with frame(x - (dx, dy)) over the part that is inside for
// every shift up to [margin].
double correlation(const cv::Mat& ref, const cv::Mat& frame, int dx, int dy, int margin) {
    const cv::Rect in(margin, margin, ref.cols - 2 * margin, ref.rows - 2 * margin);
    const cv::Mat a = ref(in);
    const cv::Mat b = frame(in - cv::Point(dx, dy));
    const double ab = a.dot(b);
    const double bb = b.dot(b);
    return bb > 0.0 ? ab / std::sqrt(bb) : 0.0;
}

double peakOffset(double left, double mid, double right) {
    const double curve = left - 2.0 * mid + right;
    return curve < 0.0 ? std::clamp(0.5 * (left - right) / curve, -0.5, 0.5) : 0.0;
}

}  // namespace

void Aligner::setReference(const cv::Mat& small) {
    CV_Assert(small.type() == CV_8UC1 && !small.empty());
    ref_ = pyramid(small);
}

cv::Point2d Aligner::align(const cv::Mat& small) const {
    CV_Assert(!ref_.empty() && small.type() == CV_8UC1 && small.size() == ref_.front().size());
    const std::vector<cv::Mat> levels = pyramid(small);
    cv::Point best(0, 0);
    double l = 0, r = 0, u = 0, d = 0, peak = 0;
    for (int i = static_cast<int>(levels.size()) - 1; i >= 0; --i) {
        const cv::Mat& a = ref_[i];
        const cv::Mat& b = levels[i];
        const int longest = static_cast<int>(std::ceil(kMaxShiftShare * std::max(a.cols, a.rows))) + 1;
        const bool coarsest = i == static_cast<int>(levels.size()) - 1;
        const int reach = coarsest ? longest : 2;
        if (!coarsest) best *= 2;
        const int margin = std::min(longest + 4, std::min(a.cols, a.rows) / 4);
        const auto at = [&](int x, int y) {
            if (std::abs(x) > margin || std::abs(y) > margin) return -std::numeric_limits<double>::infinity();
            return correlation(a, b, x, y, margin);
        };
        const cv::Point center = best;
        peak = -std::numeric_limits<double>::infinity();
        for (int y = center.y - reach; y <= center.y + reach; ++y) {
            for (int x = center.x - reach; x <= center.x + reach; ++x) {
                const double c = at(x, y);
                if (c > peak) {
                    peak = c;
                    best = {x, y};
                }
            }
        }
        if (i == 0) {
            l = at(best.x - 1, best.y);
            r = at(best.x + 1, best.y);
            u = at(best.x, best.y - 1);
            d = at(best.x, best.y + 1);
        }
    }
    if (!std::isfinite(l + r + u + d + peak)) return best;
    return {best.x + peakOffset(l, peak, r), best.y + peakOffset(u, peak, d)};
}

}  // namespace night
