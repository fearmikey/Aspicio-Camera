#include "PictureMotion.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>

namespace motion {
namespace {

constexpr int kLevels = 4;
constexpr int kHalf = 8;                      // blocks of 17 x 17 pixels on every level
constexpr int kSide = 2 * kHalf + 1;
constexpr int kColumns = 12;
constexpr int kMinBlocks = 12;
constexpr float kMinDetail = 3.f;             // smaller eigenvalue of the mean gradient tensor, (gray levels / px)^2
constexpr float kMinShape = 0.04f;            // smaller / larger eigenvalue: stripes don't count

struct Block {
    float x, y, dx, dy, weight;
};

/** kSide x kSide patch around (x, y), bilinear. False when it leaves the image. */
bool patch(const cv::Mat& image, float x, float y, float* out) {
    const int x0 = static_cast<int>(std::floor(x)) - kHalf, y0 = static_cast<int>(std::floor(y)) - kHalf;
    if (x0 < 0 || y0 < 0 || x0 + kSide >= image.cols || y0 + kSide >= image.rows) return false;
    const float fx = x - std::floor(x), fy = y - std::floor(y);
    const float a = (1 - fx) * (1 - fy), b = fx * (1 - fy), c = (1 - fx) * fy, d = fx * fy;
    for (int j = 0; j < kSide; ++j) {
        const float* p = image.ptr<float>(y0 + j) + x0;
        const float* q = image.ptr<float>(y0 + j + 1) + x0;
        for (int i = 0; i < kSide; ++i) *out++ = a * p[i] + b * p[i + 1] + c * q[i] + d * q[i + 1];
    }
    return true;
}

/** Lucas-Kanade on one level, from the guess (dx, dy). [detail]: also demand detail in both directions. */
bool follow(const cv::Mat& from, const cv::Mat& to, float x, float y, float& dx, float& dy, bool detail, float* weight) {
    float a[kSide * kSide], l[kSide * kSide], r[kSide * kSide], u[kSide * kSide], d[kSide * kSide], b[kSide * kSide];
    if (!patch(from, x, y, a) || !patch(from, x - 1, y, l) || !patch(from, x + 1, y, r) || !patch(from, x, y - 1, u) ||
        !patch(from, x, y + 1, d)) return false;
    double xx = 0, yy = 0, xy = 0, mean = 0;
    for (int i = 0; i < kSide * kSide; ++i) {
        l[i] = (r[i] - l[i]) / 2;
        u[i] = (d[i] - u[i]) / 2;
        xx += l[i] * l[i];
        yy += u[i] * u[i];
        xy += l[i] * u[i];
        mean += a[i];
    }
    const double n = kSide * kSide;
    const double half = (xx + yy) / 2, root = std::sqrt((xx - yy) * (xx - yy) / 4 + xy * xy);
    const double least = half - root, most = half + root;
    if (detail && (least / n < kMinDetail || least < kMinShape * most)) return false;
    const double det = xx * yy - xy * xy;
    if (det < 1e-6 * most * most || most <= 0) return false;
    if (weight) *weight = static_cast<float>(least / n);
    mean /= n;
    for (int step = 0; step < 12; ++step) {
        if (!patch(to, x + dx, y + dy, b)) return false;
        double other = 0;
        for (float v : b) other += v;
        other = other / n - mean;             // brightness may change between frames
        double ex = 0, ey = 0;
        for (int i = 0; i < kSide * kSide; ++i) {
            const double e = b[i] - other - a[i];
            ex += e * l[i];
            ey += e * u[i];
        }
        const double sx = (yy * ex - xy * ey) / det, sy = (xx * ey - xy * ex) / det;
        dx -= static_cast<float>(sx);
        dy -= static_cast<float>(sy);
        if (sx * sx + sy * sy < 1e-6) return true;
        if (std::abs(dx) > 40 || std::abs(dy) > 40) return false;
    }
    return true;
}

float median(std::vector<float> v) {
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

}  // namespace

void shrink(const cv::Mat& rgba, cv::Mat& small) {
    const int side = std::max(rgba.cols, rgba.rows);
    const double scale = std::min(1.0, static_cast<double>(kSmallSide) / side);
    cv::Mat reduced;
    cv::resize(rgba, reduced, cv::Size(cvRound(rgba.cols * scale), cvRound(rgba.rows * scale)), 0, 0, cv::INTER_AREA);
    if (reduced.channels() == 4) cv::cvtColor(reduced, small, cv::COLOR_RGBA2GRAY);
    else small = reduced;
}

bool Tracker::next(const cv::Mat& small, Shift& out) {
    out = Shift();
    std::vector<cv::Mat> now;
    cv::Mat level;
    small.convertTo(level, CV_32F);
    cv::GaussianBlur(level, level, cv::Size(3, 3), 0.7);
    for (int i = 0; i < kLevels; ++i) {
        now.push_back(level);
        if (std::min(level.cols, level.rows) < 4 * kSide) break;
        cv::Mat half;
        cv::pyrDown(level, half);
        level = half;
    }
    now.swap(previous_);
    const std::vector<cv::Mat>& before = now;
    const std::vector<cv::Mat>& after = previous_;
    if (before.empty() || before[0].size() != after[0].size()) return false;

    const int w = small.cols, h = small.rows;
    const float cx = (w - 1) / 2.f, cy = (h - 1) / 2.f;
    const float pitch = static_cast<float>(std::max(w, h)) / kColumns;
    std::vector<Block> blocks;
    for (float y = pitch / 2; y < h; y += pitch) for (float x = pitch / 2; x < w; x += pitch) {
        float dx = 0, dy = 0, weight = 0;
        // Coarse levels only give a starting point; a block may be featureless there.
        for (int k = static_cast<int>(before.size()) - 1; k > 0; --k) {
            const float s = 1.f / (1 << k);
            float gx = dx * s, gy = dy * s;
            if (follow(before[k], after[k], x * s, y * s, gx, gy, false, nullptr)) {
                dx = gx / s;
                dy = gy / s;
            }
        }
        if (follow(before[0], after[0], x, y, dx, dy, true, &weight)) blocks.push_back({x - cx, y - cy, dx, dy, std::min(weight, 60.f)});
    }
    out.blocks = static_cast<int>(blocks.size());
    if (out.blocks < kMinBlocks) return false;

    // The common movement: an affine map, so the lean from reading the rows one after another stays out of
    // the center's movement. Blocks that move differently (people, reflections) lose their weight.
    std::vector<float> xs, ys;
    for (const Block& b : blocks) {
        xs.push_back(b.dx);
        ys.push_back(b.dy);
    }
    cv::Vec3d px(median(xs), 0, 0), py(median(ys), 0, 0);
    float scale = 2.f;
    std::vector<float> off(blocks.size());
    for (int round = 0; round < 8; ++round) {
        for (size_t i = 0; i < blocks.size(); ++i) {
            const Block& b = blocks[i];
            off[i] = static_cast<float>(std::hypot(px[0] + px[1] * b.x + px[2] * b.y - b.dx, py[0] + py[1] * b.x + py[2] * b.y - b.dy));
        }
        if (round > 0) scale = std::clamp(1.5f * median(off), 0.05f, 2.f);
        cv::Matx33d a = cv::Matx33d::zeros();
        cv::Vec3d bx(0, 0, 0), by(0, 0, 0);
        for (size_t i = 0; i < blocks.size(); ++i) {
            const Block& b = blocks[i];
            const double u = off[i] / (4.7 * scale);
            if (u >= 1) continue;
            const double weight = b.weight * (1 - u * u) * (1 - u * u);
            const cv::Vec3d v(1, b.x, b.y);
            a += weight * (v * v.t());
            bx += weight * b.dx * v;
            by += weight * b.dy * v;
        }
        // A little stiffness: few blocks in one corner mustn't invent a turn or growth.
        const double stiff = 1e-3 * a(0, 0) * w * w;
        a(1, 1) += stiff;
        a(2, 2) += stiff;
        cv::Matx33d inverse = a.inv(cv::DECOMP_CHOLESKY);
        px = inverse * bx;
        py = inverse * by;
    }
    double sum = 0;
    for (size_t i = 0; i < blocks.size(); ++i) {
        const Block& b = blocks[i];
        const double e = std::hypot(px[0] + px[1] * b.x + px[2] * b.y - b.dx, py[0] + py[1] * b.x + py[2] * b.y - b.dy);
        if (e < 0.7) {
            ++out.together;
            sum += e * e;
        }
    }
    out.dx = static_cast<float>(px[0]);
    out.dy = static_cast<float>(py[0]);
    out.turn = static_cast<float>((py[1] - px[2]) / 2);
    out.growth = static_cast<float>((px[1] + py[2]) / 2);
    out.spread = out.together ? static_cast<float>(std::sqrt(sum / out.together)) : 0.f;
    return out.together >= kMinBlocks;
}

}  // namespace motion
