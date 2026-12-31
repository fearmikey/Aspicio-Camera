// Scan mode: document outline, perspective flattening and the scanned look (ScanEngine.hpp).
// Adapted from @theogatsios's fork (github.com/theogatsios/Camera, GPL-3.0-or-later).
#include "ScanEngine.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cfloat>
#include <climits>
#include <cmath>
#include <utility>
#include <vector>

namespace scan {

namespace {

/** Share of the frame a page must cover when all its sides are clear edges. */
constexpr double SMALL_PAGE = 0.04;

/** Pages with more pixels than a single scan has are given their look in strips, to save memory. */
constexpr size_t STRIPS_FROM = 13'000'000;

using Quad = std::array<cv::Point2f, 4>;

/**
 * Corners of a convex quad in the order TL, TR, BR, BL: around its center, starting at the one
 * nearest the top left. Every corner is used once, however far the page is turned.
 */
Quad orderCorners(Quad q) {
    const cv::Point2f c = (q[0] + q[1] + q[2] + q[3]) * 0.25f;
    std::sort(q.begin(), q.end(), [&](const cv::Point2f& a, const cv::Point2f& b) {
        return std::atan2(a.y - c.y, a.x - c.x) < std::atan2(b.y - c.y, b.x - c.x);
    });
    const auto first = std::min_element(q.begin(), q.end(), [](const cv::Point2f& a, const cv::Point2f& b) {
        return a.x + a.y < b.x + b.y;
    });
    std::rotate(q.begin(), first, q.end());
    return q;
}

/** Best 4-corner outline of [contour]: its own polygon, else its convex hull simplified. */
bool quadOf(const std::vector<cv::Point>& contour, std::vector<cv::Point>& quad) {
    const double peri = cv::arcLength(contour, true);
    cv::approxPolyDP(contour, quad, 0.02 * peri, true);
    if (quad.size() == 4 && cv::isContourConvex(quad)) return true;
    std::vector<cv::Point> hull;
    cv::convexHull(contour, hull);
    const double hullPeri = cv::arcLength(hull, true);
    for (double eps = 0.02; eps <= 0.08; eps += 0.01) {
        cv::approxPolyDP(hull, quad, eps * hullPeri, true);
        if (quad.size() == 4) return cv::isContourConvex(quad);
        if (quad.size() < 4) return false;
    }
    return false;
}

double quadArea(const Quad& q) {
    double a = 0;
    for (int i = 0; i < 4; ++i) a += q[i].cross(q[(i + 1) % 4]);
    return std::abs(a) / 2;
}

/** Convex, no very short side and no very flat or sharp corner (35 to 145 degrees). */
bool pageShaped(const Quad& q, float minSide) {
    for (int i = 0; i < 4; ++i) {
        const cv::Point2f a = q[(i + 1) % 4] - q[i], b = q[(i + 2) % 4] - q[(i + 1) % 4];
        const float la = static_cast<float>(cv::norm(a)), lb = static_cast<float>(cv::norm(b));
        if (la < minSide || lb < minSide) return false;
        if (a.cross(b) / (la * lb) < 0.57f) return false;  // clockwise on screen, so positive
    }
    return true;
}

/** Bilinear sample of a CV_32F image; false outside it. */
bool sampleAt(const cv::Mat& img, cv::Point2f p, float& v) {
    const int x = static_cast<int>(std::floor(p.x)), y = static_cast<int>(std::floor(p.y));
    if (x < 0 || y < 0 || x + 1 >= img.cols || y + 1 >= img.rows) return false;
    const float fx = p.x - x, fy = p.y - y;
    const float *a = img.ptr<float>(y), *b = img.ptr<float>(y + 1);
    v = (a[x] * (1 - fx) + a[x + 1] * fx) * (1 - fy) + (b[x] * (1 - fx) + b[x + 1] * fx) * fy;
    return true;
}

/**
 * Brightness step across the edge at [p]: [in] side minus the other; false off the frame.
 * [ratio], if given, gets the logarithm of the two sides' brightness ratio.
 */
bool stepAt(const cv::Mat& gray, cv::Point2f p, cv::Point2f in, float& step, float* ratio = nullptr) {
    float a, b, c, d;
    if (!sampleAt(gray, p + in * 2.f, a) || !sampleAt(gray, p + in * 4.f, b) ||
        !sampleAt(gray, p - in * 2.f, c) || !sampleAt(gray, p - in * 4.f, d)) return false;
    step = (a + b - c - d) / 2;
    if (ratio) *ratio = std::log((a + b + 4) / (c + d + 4));
    return true;
}

/** How well the picture backs one side of an outline. */
struct Side {
    double support = 0;  // share of the side with a brightness step of the wanted sign
    double gap = 1;      // longest stretch without one, as a share of the side
    bool runsOn = false; // the edge goes straight on past both corners: a shadow or a tile joint
};

/** Checks the side from [a] to [b]; [in] points into the page, [sign] is +1 for a page brighter than its surroundings. */
Side checkSide(const cv::Mat& gray, cv::Point2f a, cv::Point2f b, cv::Point2f in, float sign, float minStep) {
    const cv::Point2f along = b - a;
    const double len = cv::norm(along);
    const int n = std::max(16, static_cast<int>(len / 3));
    Side s;
    // The step at [p] or a pixel beside it, and its ratio; -FLT_MAX off the frame.
    const auto bestStep = [&](cv::Point2f p, float& ratio) {
        float best = -FLT_MAX;
        for (int o = -1; o <= 1; ++o) {
            float v, r;
            if (stepAt(gray, p + in * static_cast<float>(o), in, v, &r) && v * sign > best) { best = v * sign; ratio = r * sign; }
        }
        return best;
    };
    std::vector<float> ratios;
    int hits = 0, run = 0, longest = 0, seen = 0;
    for (int i = 0; i < n; ++i) {
        float ratio = 0;
        const float best = bestStep(a + along * ((i + 0.5f) / n), ratio);
        if (best == -FLT_MAX) continue;  // at the frame's border: says nothing
        ++seen;
        ratios.push_back(ratio);
        if (best >= minStep) { ++hits; run = 0; } else { longest = std::max(longest, ++run); }
    }
    if (seen < n / 2) return s;
    s.support = static_cast<double>(hits) / seen;
    s.gap = static_cast<double>(longest) / seen;

    // Beyond the corners a page's edge is gone. A shadow's goes on, darkening the table by the
    // same ratio as the page; the grain of a wooden table is far weaker than that.
    std::nth_element(ratios.begin(), ratios.begin() + ratios.size() / 2, ratios.end());
    const float usual = ratios[ratios.size() / 2];
    const cv::Point2f dir = along * static_cast<float>(1 / len);
    int beyond[2] = {0, 0}, looked[2] = {0, 0};
    for (int end = 0; end < 2; ++end) {
        for (int k = 8; k <= 40; k += 2) {
            const cv::Point2f p = end ? b + dir * static_cast<float>(k) : a - dir * static_cast<float>(k);
            float ratio = 0;
            const float best = bestStep(p, ratio);
            if (best == -FLT_MAX) continue;
            ++looked[end];
            beyond[end] += best >= minStep && ratio > 0.5f * usual ? 1 : 0;
        }
    }
    s.runsOn = looked[0] >= 6 && looked[1] >= 6 && beyond[0] > 0.75 * looked[0] && beyond[1] > 0.75 * looked[1];
    return s;
}

cv::Point2f inwardNormal(cv::Point2f a, cv::Point2f b);

/** Cheap first look: most of every side of [q] has a step within a few pixels. */
bool plausible(const cv::Mat& gray, const Quad& q, float sign, float minStep) {
    for (int i = 0; i < 4; ++i) {
        const cv::Point2f a = q[i], b = q[(i + 1) % 4], in = inwardNormal(a, b);
        int misses = 0;
        for (int k = 0; k < 16; ++k) {
            const cv::Point2f p = a + (b - a) * ((k + 0.5f) / 16);
            bool hit = false;
            for (int o = -6; o <= 6 && !hit; o += 2) {
                float v;
                hit = stepAt(gray, p + in * static_cast<float>(o), in, v) && v * sign >= minStep;
            }
            if (!hit && ++misses > 4) return false;
        }
    }
    return true;
}

cv::Point2f inwardNormal(cv::Point2f a, cv::Point2f b) {  // corners run clockwise on screen
    const cv::Point2f d = b - a;
    const float len = std::max(1e-3f, static_cast<float>(cv::norm(d)));
    return {-d.y / len, d.x / len};
}

/** Every side of [q] is a real edge with the page on the inside. */
bool backed(const cv::Mat& gray, const Quad& q, float sign, float minStep) {
    for (int i = 0; i < 4; ++i) {
        const cv::Point2f a = q[i], b = q[(i + 1) % 4];
        const Side s = checkSide(gray, a, b, inwardNormal(a, b), sign, minStep);
        if (s.support < 0.88 || s.gap > 0.05 || s.runsOn) return false;
    }
    return true;
}

bool intersect(const cv::Vec4f& l1, const cv::Vec4f& l2, cv::Point2f& p) {  // vx vy x0 y0
    const float det = l1[0] * l2[1] - l1[1] * l2[0];
    if (std::abs(det) < 0.2f) return false;
    const float t = ((l2[2] - l1[2]) * l2[1] - (l2[3] - l1[3]) * l2[0]) / det;
    p = {l1[2] + t * l1[0], l1[3] + t * l1[1]};
    return true;
}

/**
 * Moves each side of [q] onto the edge next to it (a robust line through the strongest steps
 * within [reach] px) and takes the corners from where the sides cross. The simplified contour
 * can cut a corner off; the sides themselves are long and well defined.
 */
Quad refine(const cv::Mat& gray, const Quad& q, float sign, float minStep, int reach) {
    std::array<cv::Vec4f, 4> lines;
    for (int i = 0; i < 4; ++i) {
        const cv::Point2f a = q[i], b = q[(i + 1) % 4], in = inwardNormal(a, b);
        std::vector<cv::Point2f> pts;
        for (int k = 0; k < 48; ++k) {
            const cv::Point2f p = a + (b - a) * (0.06f + 0.88f * k / 47);
            float best = minStep;
            int at = INT_MAX;
            for (int o = -reach; o <= reach; ++o) {
                float v;
                if (stepAt(gray, p + in * static_cast<float>(o), in, v) && v * sign > best) { best = v * sign; at = o; }
            }
            if (at != INT_MAX) pts.push_back(p + in * static_cast<float>(at));
        }
        if (pts.size() < 16) return q;
        cv::fitLine(pts, lines[i], cv::DIST_WELSCH, 2.0, 0.01, 0.01);
    }
    Quad r;
    for (int i = 0; i < 4; ++i) {
        if (!intersect(lines[(i + 3) % 4], lines[i], r[i])) return q;
        if (cv::norm(r[i] - q[i]) > 4 * reach) return q;
    }
    return r;
}

/** Straight edges in the picture that could be page sides, longest first: x1 y1 x2 y2. */
std::vector<cv::Vec4i> pageLines(const cv::Mat& gray8, double cannyLow, double cannyHigh) {
    // Text is dark and thin: closing it leaves the paper blank, and mostly page edges remain.
    cv::Mat blank, edges;
    cv::morphologyEx(gray8, blank, cv::MORPH_CLOSE, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(13, 13)));
    cv::Canny(blank, edges, cannyLow, cannyHigh);
    std::vector<cv::Vec4i> found, lines;
    const int side = std::max(gray8.cols, gray8.rows);
    cv::HoughLinesP(edges, found, 1, CV_PI / 180, 40, 0.07 * side, 0.02 * side);
    const auto length = [](const cv::Vec4i& l) { return std::hypot(l[2] - l[0], l[3] - l[1]); };
    std::sort(found.begin(), found.end(), [&](const cv::Vec4i& a, const cv::Vec4i& b) { return length(a) > length(b); });
    for (const cv::Vec4i& l : found) {
        // The same edge comes back several times: keep the longest of each.
        const bool known = std::any_of(lines.begin(), lines.end(), [&](const cv::Vec4i& k) {
            const double kl = length(k), dx = (k[2] - k[0]) / kl, dy = (k[3] - k[1]) / kl;
            return std::abs((l[0] - k[0]) * dy - (l[1] - k[1]) * dx) < 5 && std::abs((l[2] - k[0]) * dy - (l[3] - k[1]) * dx) < 5;
        });
        if (!known) lines.push_back(l);
        if (lines.size() == 20) break;
    }
    return lines;
}

/** All page-shaped outlines four of [lines] can make, largest first. */
std::vector<Quad> quadsFromLines(const std::vector<cv::Vec4i>& lines, cv::Size size, double minArea) {
    struct Pair { int a, b; float angle; };
    std::vector<cv::Vec4f> l;
    std::vector<float> angle;
    for (const cv::Vec4i& s : lines) {
        const float dx = static_cast<float>(s[2] - s[0]), dy = static_cast<float>(s[3] - s[1]);
        const float n = std::hypot(dx, dy);
        l.emplace_back(dx / n, dy / n, static_cast<float>(s[0]), static_cast<float>(s[1]));
        angle.push_back(std::atan2(dy, dx));
    }
    const auto between = [](float a, float b) {  // 0..90 degrees
        const float d = std::fmod(std::abs(a - b), static_cast<float>(CV_PI));
        return std::min(d, static_cast<float>(CV_PI) - d);
    };
    const float minSide = 0.08f * std::min(size.width, size.height);
    std::vector<Pair> pairs;
    for (int i = 0; i < static_cast<int>(l.size()); ++i) {
        for (int j = i + 1; j < static_cast<int>(l.size()); ++j) {
            if (between(angle[i], angle[j]) < 0.45f) pairs.push_back({i, j, angle[i]});
        }
    }
    std::vector<std::pair<double, Quad>> quads;
    const float mx = 0.01f * size.width, my = 0.01f * size.height;
    for (size_t i = 0; i < pairs.size(); ++i) {
        for (size_t j = i + 1; j < pairs.size(); ++j) {
            const Pair &p = pairs[i], &q = pairs[j];
            if (between(p.angle, q.angle) < 0.9f) continue;
            Quad c;
            if (!intersect(l[p.a], l[q.a], c[0]) || !intersect(l[p.a], l[q.b], c[1]) ||
                !intersect(l[p.b], l[q.b], c[2]) || !intersect(l[p.b], l[q.a], c[3])) continue;
            const bool inside = std::all_of(c.begin(), c.end(), [&](const cv::Point2f& v) {
                return v.x > mx && v.y > my && v.x < size.width - mx && v.y < size.height - my;
            });
            if (!inside || quadArea(c) < minArea) continue;
            c = orderCorners(c);
            if (pageShaped(c, minSide)) quads.emplace_back(quadArea(c), c);
        }
    }
    std::sort(quads.begin(), quads.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
    std::vector<Quad> out;
    for (const auto& q : quads) out.push_back(q.second);
    return out;
}

/** How bright [q] is inside (its lighter parts: the paper between the ink) and right around it. */
struct Levels { int inside, around; };

Levels levelsOf(const cv::Mat& frame, const Quad& q) {
    const std::vector<cv::Point2f> corners(q.begin(), q.end());
    cv::Rect box = cv::boundingRect(corners);
    box = cv::Rect(box.x - 14, box.y - 14, box.width + 28, box.height + 28) & cv::Rect(0, 0, frame.cols, frame.rows);
    const cv::Mat gray8 = frame(box);
    std::vector<cv::Point> poly;
    for (const auto& p : q) poly.emplace_back(cvRound(p.x) - box.x, cvRound(p.y) - box.y);
    cv::Mat in = cv::Mat::zeros(gray8.size(), CV_8U), near, ring;
    cv::fillConvexPoly(in, poly, 255);
    cv::dilate(in, near, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(9, 9)));
    cv::dilate(in, ring, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(25, 25)));
    ring.setTo(0, near);
    const auto percentile = [&](const cv::Mat& mask, double share) {
        int hist[256] = {}, total = 0;
        for (int y = 0; y < gray8.rows; ++y) {
            const uchar *g = gray8.ptr(y), *m = mask.ptr(y);
            for (int x = 0; x < gray8.cols; ++x) if (m[x]) { ++hist[g[x]]; ++total; }
        }
        int sum = 0, v = 0;
        while (v < 255 && (sum += hist[v]) <= share * total) ++v;
        return v;
    };
    return {percentile(in, 0.8), percentile(ring, 0.5)};
}

/**
 * Much darker than its surroundings, unlike paper (even gray or brown paper on a white table):
 * a keyboard, a tablet, a mat.
 */
bool tooDark(int inside, int around) { return inside < 0.62 * around; }

bool holds(const Quad& outer, const Quad& inner) {
    const std::vector<cv::Point2f> poly(outer.begin(), outer.end());
    return std::all_of(inner.begin(), inner.end(), [&](const cv::Point2f& p) { return cv::pointPolygonTest(poly, p, true) > -4; });
}

/**
 * Fills the holes of [mask] in [img] (normalized convolution): each pixel becomes the
 * Gaussian-weighted mean of the masked pixels around it. [weight] returns how much masked
 * area was nearby (0 = none).
 */
cv::Mat maskedBlur(const cv::Mat& img, const cv::Mat& mask, double sigma, cv::Mat& weight) {
    cv::Mat masked;
    img.copyTo(masked);
    masked.setTo(cv::Scalar::all(0), mask == 0);
    cv::Mat m;
    mask.convertTo(m, CV_32F, 1.0 / 255.0);
    cv::GaussianBlur(masked, masked, cv::Size(), sigma);
    cv::GaussianBlur(m, weight, cv::Size(), sigma);
    cv::Mat w3, safe;
    cv::max(weight, 1e-6f, safe);
    cv::merge(std::vector<cv::Mat>{safe, safe, safe}, w3);
    cv::divide(masked, w3, masked);
    return masked;
}

/**
 * Paper color per pixel: the light falling on the page, with its tint and shadows. Dividing by
 * it makes the paper evenly white. Learned only from pixels that look like paper (bright for
 * their surroundings and not strongly colored), on a ~400 px copy with the ink removed by a
 * max filter; pictures, logos and dark blocks are bridged from the paper around them, so they
 * keep their colors instead of being divided away. [small] is that copy, 0..1; so is the result.
 */
cv::Mat smallPaperLight(cv::Mat small) {
    cv::dilate(small, small, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(7, 7)));

    cv::Mat lum;
    cv::cvtColor(small, lum, cv::COLOR_RGB2GRAY);
    // Brightest nearby (about a tenth of the page): shadows are smooth, so shaded paper stays
    // close to it, while a picture is much darker than the paper beside it.
    cv::Mat envelope;
    cv::dilate(lum, envelope, cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(41, 41)));
    cv::GaussianBlur(envelope, envelope, cv::Size(), 8);
    cv::Mat brightEnough = lum > envelope * 0.8f;

    // Saturation (max - min channel): paper is near-neutral (under tinted light, consistently so).
    std::vector<cv::Mat> ch;
    cv::split(small, ch);
    cv::Mat mx, mn, sat;
    cv::max(ch[0], ch[1], mx); cv::max(mx, ch[2], mx);
    cv::min(ch[0], ch[1], mn); cv::min(mn, ch[2], mn);
    sat = mx - mn;
    const double paperSat = cv::mean(sat, brightEnough)[0];
    cv::Mat mask = brightEnough & (sat < paperSat + 0.12);
    if (static_cast<size_t>(cv::countNonZero(mask)) < mask.total() / 20) mask = brightEnough;  // a colored page

    // Fine detail where paper is close by (local shadows), coarser to bridge larger areas.
    cv::Mat w1, w2;
    cv::Mat light = maskedBlur(small, mask, 6, w1);
    const cv::Mat wide = maskedBlur(small, mask, 30, w2);
    for (int y = 0; y < light.rows; ++y) {
        cv::Vec3f* l = light.ptr<cv::Vec3f>(y);
        const cv::Vec3f* g = wide.ptr<cv::Vec3f>(y);
        const float* a = w1.ptr<float>(y);
        for (int x = 0; x < light.cols; ++x) {
            const float k = std::min(1.0f, a[x] / 0.3f);  // little paper nearby -> trust the wide estimate
            l[x] = l[x] * k + g[x] * (1.0f - k);
        }
    }
    return light;
}

/** The page about 400 px high, as [smallPaperLight] wants it. */
cv::Mat smallCopy(const cv::Mat& rgb) {
    const double scale = 400.0 / std::max(rgb.cols, rgb.rows);
    cv::Mat small;
    cv::resize(rgb, small, cv::Size(), scale, scale, cv::INTER_AREA);
    return small;
}

cv::Mat paperLight(const cv::Mat& rgb32) {
    cv::Mat light = smallPaperLight(smallCopy(rgb32));
    cv::resize(light, light, rgb32.size(), 0, 0, cv::INTER_LINEAR);
    cv::max(light, 0.08f, light);
    return light;
}

}  // namespace

/**
 * Finds a page's outline on a ~640 px copy. Candidates are the 4-corner contours of three maps
 * (Canny with thresholds from the median, a sensitive one for a white page on a light table,
 * an Otsu brightness split) and outlines made of four straight edges, which survive a shadow
 * that runs through the page and breaks its contour. The largest one whose four sides are all
 * real edges wins; when none passes, the largest contour is returned with [certain] false.
 */
bool detectDocument(const cv::Mat& rgba, std::array<cv::Point2f, 4>& out, bool* certain, double minArea) {
    const double scale = 640.0 / std::max(rgba.cols, rgba.rows);
    cv::Mat small, gray;
    cv::resize(rgba, small, cv::Size(), std::min(1.0, scale), std::min(1.0, scale), cv::INTER_AREA);
    cv::cvtColor(small, gray, cv::COLOR_RGBA2GRAY);
    cv::GaussianBlur(gray, gray, cv::Size(5, 5), 0);
    const double frameArea = static_cast<double>(gray.cols) * gray.rows;

    // Median brightness sets the Canny thresholds (works in dim and bright scenes alike).
    std::vector<uchar> v(gray.begin<uchar>(), gray.end<uchar>());
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    const double med = v[v.size() / 2];
    cv::Mat edges, faint;
    cv::Canny(gray, edges, std::max(10.0, 0.5 * med), std::max(30.0, 1.2 * med));
    cv::Canny(gray, faint, 8, 24);
    const cv::Mat dilateKernel = cv::getStructuringElement(cv::MORPH_RECT, cv::Size(3, 3));
    cv::dilate(edges, edges, dilateKernel);
    cv::dilate(faint, faint, dilateKernel);

    cv::Mat bright;
    cv::threshold(gray, bright, 0, 255, cv::THRESH_BINARY | cv::THRESH_OTSU);
    cv::morphologyEx(bright, bright, cv::MORPH_CLOSE, cv::getStructuringElement(cv::MORPH_RECT, cv::Size(9, 9)));

    // Small pages count only when every side is a clear edge (below).
    const double wanted = minArea * frameArea, least = std::min(minArea, SMALL_PAGE) * frameArea;
    std::vector<Quad> contourQuads;
    for (const cv::Mat& map : {edges, faint, bright}) {
        std::vector<std::vector<cv::Point>> contours;
        cv::findContours(map, contours, cv::RETR_LIST, cv::CHAIN_APPROX_SIMPLE);
        for (const auto& c : contours) {
            if (cv::contourArea(c) < least * 0.8) continue;
            std::vector<cv::Point> quad;
            if (!quadOf(c, quad)) continue;
            // A document lies within the view: outlines running along the frame edge are
            // lighting gradients or the table, not a page.
            int onEdge = 0;
            for (const auto& p : quad) {
                const bool edge = p.x < 0.015 * gray.cols || p.x > 0.985 * gray.cols ||
                    p.y < 0.015 * gray.rows || p.y > 0.985 * gray.rows;
                onEdge += edge ? 1 : 0;
            }
            if (onEdge > 1 || cv::contourArea(quad) < least) continue;
            contourQuads.push_back(orderCorners({cv::Point2f(quad[0]), cv::Point2f(quad[1]), cv::Point2f(quad[2]), cv::Point2f(quad[3])}));
        }
    }
    std::sort(contourQuads.begin(), contourQuads.end(), [](const Quad& a, const Quad& b) { return quadArea(a) > quadArea(b); });

    // The same outline comes back from several maps and from both sides of an edge line.
    std::vector<Quad> distinct;
    for (const Quad& q : contourQuads) {
        const bool known = std::any_of(distinct.begin(), distinct.end(), [&](const Quad& d) {
            for (int i = 0; i < 4; ++i) if (std::abs(d[i].x - q[i].x) + std::abs(d[i].y - q[i].y) > 5) return false;
            return true;
        });
        if (!known) distinct.push_back(q);
        if (distinct.size() == 24) break;
    }
    contourQuads.swap(distinct);

    // Dark things are no pages, and neither is a part of one (the keys of a keyboard). A white
    // page lying on a dark mat still is.
    std::vector<std::pair<Quad, int>> dark;  // outline, brightness around it
    contourQuads.erase(std::remove_if(contourQuads.begin(), contourQuads.end(), [&](const Quad& q) {
        const Levels l = levelsOf(gray, q);
        if (!tooDark(l.inside, l.around)) return false;
        dark.emplace_back(q, l.around);
        return true;
    }), contourQuads.end());
    const auto notPaper = [&](const Quad& q) {
        const Levels l = levelsOf(gray, q);
        return tooDark(l.inside, l.around) || std::any_of(dark.begin(), dark.end(), [&](const auto& d) {
            return tooDark(l.inside, d.second) && holds(d.first, q);
        });
    };

    cv::Mat g32;
    gray.convertTo(g32, CV_32F);
    const float minStep = static_cast<float>(std::clamp(0.05 * med, 3.5, 8.0));
    const float minSide = 0.08f * std::min(gray.cols, gray.rows);
    int fullChecks = 0;  // bounded, so a cluttered scene can't slow the live outline down
    const auto better = [&](const Quad& q, float sign, Quad& best) {  // a confirmed outline larger than [best]
        if (!plausible(g32, q, sign, minStep)) return false;
        ++fullChecks;
        const Quad r = refine(g32, refine(g32, q, sign, minStep, 8), sign, minStep, 3);
        const double area = quadArea(r);
        if (area < least || area <= quadArea(best) || !pageShaped(r, minSide)) return false;
        if (!backed(g32, r, sign, minStep) || notPaper(r)) return false;
        best = r;
        return true;
    };

    // Brighter than its surroundings, as paper nearly always is.
    Quad page{};
    for (const Quad& q : contourQuads) if (better(q, 1, page)) break;
    int looks = 0;
    fullChecks = 0;
    for (const Quad& q : quadsFromLines(pageLines(gray, 8, 24), gray.size(), std::max(least, 1.03 * quadArea(page)))) {
        if (better(q, 1, page) || ++looks == 2000 || fullChecks == 50) break;
    }
    bool sure = quadArea(page) >= least;
    if (quadArea(page) < wanted) {
        // Gray paper on a white table, else the largest outline found, to be checked by the user.
        for (const Quad& q : contourQuads) {
            if (quadArea(q) < wanted) break;
            Quad darker{};
            if (better(q, -1, darker) && quadArea(darker) >= wanted) { page = darker; sure = true; break; }
        }
        if (!sure) {
            for (const Quad& q : contourQuads) {
                if (quadArea(q) < wanted) break;
                if (notPaper(q)) continue;
                page = q;
                break;
            }
        }
    }
    if (certain) *certain = sure;
    if (quadArea(page) <= 0) return false;
    for (int i = 0; i < 4; ++i) {
        out[i] = {std::clamp(page[i].x / gray.cols, 0.f, 1.f), std::clamp(page[i].y / gray.rows, 0.f, 1.f)};
    }
    return true;
}

/** Flattens the quad [cornersPx] (TL TR BR BL, source pixels) of [src] into [dst] (pre-sized). */
void warpDocument(const cv::Mat& src, const std::array<cv::Point2f, 4>& cornersPx, cv::Mat& dst) {
    const float w = static_cast<float>(dst.cols - 1), h = static_cast<float>(dst.rows - 1);
    const cv::Point2f to[4] = {{0, 0}, {w, 0}, {w, h}, {0, h}};
    const cv::Mat m = cv::getPerspectiveTransform(cornersPx.data(), to);
    cv::warpPerspective(src, dst, m, dst.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
}

/**
 * The looks for the large pages of multi-shot scans, a strip at a time: the way [applyLook] does
 * them takes about 35 bytes per pixel, 1.7 GB for 50 MP.
 */
void applyLookInStrips(cv::Mat& rgba, int mode) {
    cv::Mat small;
    cv::cvtColor(smallCopy(rgba), small, cv::COLOR_RGBA2RGB);
    small.convertTo(small, CV_32FC3, 1.0 / 255.0);
    const cv::Mat light = smallPaperLight(small);
    const double sx = double(light.cols) / rgba.cols, sy = double(light.rows) / rgba.rows;
    // The strip from row [y] on, paper evened out to about 1.
    const auto evenStrip = [&](int y, int rows) {
        cv::Mat rgb, f, l;
        cv::cvtColor(rgba.rowRange(y, y + rows), rgb, cv::COLOR_RGBA2RGB);
        rgb.convertTo(f, CV_32FC3, 1.0 / 255.0);
        const cv::Matx23d from(sx, 0, 0.5 * sx - 0.5, 0, sy, (y + 0.5) * sy - 0.5);
        cv::warpAffine(light, l, from, f.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        cv::max(l, 0.08f, l);
        cv::divide(f, l, f);
        return f;
    };
    const auto grayStrip = [&](int y, int rows) {
        cv::Mat gray;
        cv::cvtColor(evenStrip(y, rows), gray, cv::COLOR_RGB2GRAY);
        cv::min(gray, 1.0f, gray);
        return gray;
    };
    constexpr int STRIP = 256;
    float threshold = 0;
    if (mode == BLACK_WHITE) {
        cv::Mat all(rgba.size(), CV_8U);
        for (int y = 0; y < rgba.rows; y += STRIP) {
            const int rows = std::min(STRIP, rgba.rows - y);
            cv::Mat part = all.rowRange(y, y + rows);
            grayStrip(y, rows).convertTo(part, CV_8U, 255.0);
        }
        threshold = static_cast<float>(std::clamp(cv::threshold(all, all, 0, 255, cv::THRESH_BINARY | cv::THRESH_OTSU) / 255.0, 0.45, 0.85));
    }
    for (int y = 0; y < rgba.rows; y += STRIP) {
        const int rows = std::min(STRIP, rgba.rows - y);
        cv::Mat f, out, part = rgba.rowRange(y, y + rows);
        if (mode == ENHANCED) {
            f = evenStrip(y, rows) * 1.03f;
            cv::min(f, 1.0f, f);
            cv::pow(f, 1.6f, f);
        } else {
            f = grayStrip(y, rows);
            if (mode == GRAYSCALE) {
                cv::pow(f, 1.6f, f);
            } else {
                cv::Mat x = (f - threshold) * (-1.0f / 0.035f);
                cv::exp(x, x);
                f = 1.0f / (1.0f + x);
            }
        }
        f.convertTo(out, CV_8U, 255.0);
        cv::cvtColor(out, part, mode == ENHANCED ? cv::COLOR_RGB2RGBA : cv::COLOR_GRAY2RGBA);
    }
}

/**
 * The "scanned" look, in place on RGBA. ENHANCED: even white paper, true colors, deeper ink.
 * GRAYSCALE: the same in gray. BLACK_WHITE: crisp ink on white with soft (anti-aliased) edges.
 */
void applyLook(cv::Mat& rgba, int mode) {
    if (mode == ORIGINAL) return;
    if (rgba.total() > STRIPS_FROM) return applyLookInStrips(rgba, mode);
    cv::Mat rgb, f;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    rgb.convertTo(f, CV_32FC3, 1.0 / 255.0);
    cv::Mat light = paperLight(f);
    cv::divide(f, light, f);  // paper -> ~1.0 in every channel (white balance and shadows at once)
    light.release();

    if (mode == ENHANCED) {
        // Paper slightly below clipping keeps a hint of texture; ink pushed down with a gentle curve.
        f *= 1.03f;
        cv::min(f, 1.0f, f);
        cv::pow(f, 1.6f, f);
        f.convertTo(rgb, CV_8UC3, 255.0);
        cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
        return;
    }
    cv::Mat gray;
    cv::cvtColor(f, gray, cv::COLOR_RGB2GRAY);
    cv::min(gray, 1.0f, gray);
    if (mode == GRAYSCALE) {
        cv::pow(gray, 1.6f, gray);
    } else {
        // Threshold from Otsu on the evened-out page, applied as a steep S-curve, not a hard cut.
        cv::Mat g8;
        gray.convertTo(g8, CV_8U, 255.0);
        cv::Mat tmp;
        const double t = cv::threshold(g8, tmp, 0, 255, cv::THRESH_BINARY | cv::THRESH_OTSU) / 255.0;
        const float thr = static_cast<float>(std::clamp(t, 0.45, 0.85));
        cv::Mat x = (gray - thr) * (-1.0f / 0.035f);
        cv::exp(x, x);
        gray = 1.0f / (1.0f + x);
    }
    gray.convertTo(rgb, CV_8U, 255.0);
    cv::cvtColor(rgb, rgba, cv::COLOR_GRAY2RGBA);
}

}  // namespace scan
