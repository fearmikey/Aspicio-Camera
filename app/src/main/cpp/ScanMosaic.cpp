// Page Scan's multi-shot mode (ScanMosaic.hpp).
#include "ScanMosaic.hpp"

#include <opencv2/calib3d.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <atomic>
#include <climits>
#include <cmath>
#include <functional>

namespace scan {

namespace {

/** Canvas pixels per pixel of the coarse grid that decides which shot is used where. */
constexpr int COARSE = 8;
/** Rows of the canvas worked on at a time, which bounds the memory needed. */
constexpr int STRIP = 48;
/** Strips worked on at once. Each needs about 15 MB at 50 MP. */
constexpr int AT_ONCE = 4;
/** Score of the map itself: any close-up beats it, except at its very edge. */
constexpr float MAP_SCORE = 0.03f;
/** Correlation from which two places show the same print; other words in the same table reach about 0.7. */
constexpr double ALIKE = 0.8;
/** Share of the compared places that must. A finger or a fold may hide some of them. */
constexpr double AGREEMENT = 0.8;
/** How much the offsets may change per pixel of the map: a page folded to 15 degrees stays below 0.15. */
constexpr double STEEP = 0.25;
/** From here on no other placement is tried. */
constexpr double SURE = 0.95;

double longSide(cv::Size s) { return std::max(s.width, s.height); }
double longSide(const cv::Mat& m) { return longSide(m.size()); }

/** Gray, with the longer side shrunk to [side]. */
cv::Mat grayAt(const cv::Mat& image, double side) {
    cv::Mat gray = image;
    if (image.channels() == 4) cv::cvtColor(image, gray, cv::COLOR_RGBA2GRAY);
    if (side < longSide(image)) {
        const double s = side / longSide(image);
        cv::resize(gray, gray, cv::Size(), s, s, cv::INTER_AREA);
    }
    return gray;
}

/** Brightness evened out: the same print has the same contrast in a shadow as in the light. */
cv::Mat evened(const cv::Mat& gray) {
    cv::Mat light, out;
    const int size = cvRound(longSide(gray) / 40) | 1;
    cv::blur(gray, light, {size, size});
    cv::divide(gray, light, out, 170);
    return out;
}

cv::Point2d apply(const cv::Matx33d& h, cv::Point2d p) {
    const cv::Vec3d v = h * cv::Vec3d(p.x, p.y, 1);
    return {v[0] / v[2], v[1] / v[2]};
}

/** Pixel centers of an image resized by [x], [y]: old = scaled * new. */
cv::Matx33d resized(double x, double y) { return {1 / x, 0, 0.5 / x - 0.5, 0, 1 / y, 0.5 / y - 0.5, 0, 0, 1}; }

std::array<cv::Point2d, 4> outline(const cv::Matx33d& h, cv::Size size) {
    const double w = size.width - 1, l = size.height - 1;
    return {apply(h, {0, 0}), apply(h, {w, 0}), apply(h, {w, l}), apply(h, {0, l})};
}

double areaOf(const std::array<cv::Point2d, 4>& q) {
    double a = 0;
    for (int i = 0; i < 4; ++i) a += q[i].cross(q[(i + 1) % 4]);
    return a / 2;
}

/**
 * The view of a flat page from another place: not mirrored or folded, no strong perspective,
 * about the same scale both ways, and its middle on the map.
 */
bool plausible(const cv::Matx33d& h, cv::Size shot, cv::Size map) {
    if (!cv::checkRange(cv::Mat(h)) || std::abs(h(2, 2)) < 1e-9) return false;
    double w[4];
    const double cx[4] = {0, 1, 1, 0}, cy[4] = {0, 0, 1, 1};
    for (int i = 0; i < 4; ++i) {
        w[i] = h(2, 0) * cx[i] * shot.width + h(2, 1) * cy[i] * shot.height + h(2, 2);
        if (w[i] * h(2, 2) <= 0) return false;
    }
    const auto [least, most] = std::minmax({std::abs(w[0]), std::abs(w[1]), std::abs(w[2]), std::abs(w[3])});
    if (most > 2.2 * least) return false;
    const auto q = outline(h, shot);
    for (int i = 0; i < 4; ++i) {
        const cv::Point2d a = q[(i + 1) % 4] - q[i], b = q[(i + 2) % 4] - q[(i + 1) % 4];
        const double sine = a.cross(b) / std::max(1e-9, cv::norm(a) * cv::norm(b));
        if (sine < 0.6) return false;  // corners of 37 to 143 degrees, clockwise
    }
    const double across = cv::norm(q[1] - q[0] + q[2] - q[3]) / shot.width;
    const double down = cv::norm(q[3] - q[0] + q[2] - q[1]) / shot.height;
    if (across > 1.7 * down || down > 1.7 * across) return false;
    const cv::Point2d middle = apply(h, {shot.width / 2.0, shot.height / 2.0});
    return middle.x > 0 && middle.y > 0 && middle.x < map.width && middle.y < map.height;
}

struct Features {
    std::vector<cv::KeyPoint> points;
    cv::Mat descriptors;
};

Features featuresOf(const cv::Mat& gray, int count) {
    Features f;
    // The low threshold also finds small gray print; the count keeps the strongest.
    cv::ORB::create(count, 1.2f, 8, 31, 0, 2, cv::ORB::HARRIS_SCORE, 31, 10)
        ->detectAndCompute(gray, cv::noArray(), f.points, f.descriptors);
    return f;
}

/**
 * First estimates from matching features, the best supported first, handed to [use] until it
 * returns true. Images are the scaled-down gray ones.
 */
void coarseMatches(const Features& map, const cv::Mat& shot, cv::Size mapSize, const std::function<bool(const cv::Matx33d&)>& use) {
    const Features f = featuresOf(shot, 9000);
    if (f.points.size() < 40 || map.points.size() < 40) return;
    std::vector<std::vector<cv::DMatch>> pairs;
    cv::BFMatcher(cv::NORM_HAMMING).knnMatch(f.descriptors, map.descriptors, pairs, 2);

    // Letters repeat all over a page, so most matches are wrong. The right ones agree on how the
    // close-up lies: each match by itself says at what scale, how turned and where.
    struct Vote { cv::Point2f from, to, middle; float scale, angle, reach; };
    std::vector<Vote> votes;
    const float mapSide = static_cast<float>(longSide(mapSize)), shotSide = static_cast<float>(longSide(shot.size()));
    const cv::Point2f middle(shot.cols / 2.f, shot.rows / 2.f);
    for (const auto& p : pairs) {
        if (p.size() < 2 || p[0].distance > 70 || p[0].distance > 0.9f * p[1].distance) continue;
        const cv::KeyPoint &a = f.points[p[0].queryIdx], &b = map.points[p[0].trainIdx];
        const float scale = b.size / a.size;
        if (scale * shotSide < mapSide / 9 || scale * shotSide > 1.3f * mapSide) continue;
        const float angle = (b.angle - a.angle) * static_cast<float>(CV_PI / 180);
        const cv::Point2f d = (middle - a.pt) * scale;
        const cv::Point2f turned(d.x * std::cos(angle) - d.y * std::sin(angle), d.x * std::sin(angle) + d.y * std::cos(angle));
        votes.push_back({a.pt, b.pt, b.pt + turned, std::log(scale), angle, 0.12f * shotSide * scale});
    }
    // Checked for every pair of votes: the cheap and telling conditions first.
    const auto agree = [&](const Vote& a, const Vote& b) {
        const cv::Point2f d = a.middle - b.middle;
        return std::abs(a.scale - b.scale) < 0.3f && std::abs(d.x) < b.reach && std::abs(d.y) < b.reach &&
            d.dot(d) < b.reach * b.reach && std::cos(a.angle - b.angle) > 0.95f;
    };
    for (int candidate = 0; candidate < 5; ++candidate) {
        size_t most = 0, center = 0;
        for (size_t i = 0; i < votes.size(); ++i) {
            const size_t n = std::count_if(votes.begin(), votes.end(), [&](const Vote& v) { return agree(v, votes[i]); });
            if (n > most) { most = n; center = i; }
        }
        if (most < 12) break;
        std::vector<cv::Point2f> from, to;
        std::vector<Vote> rest;
        const Vote chosen = votes[center];
        for (const Vote& v : votes) {
            if (!agree(v, chosen)) { rest.push_back(v); continue; }
            from.push_back(v.from);
            to.push_back(v.to);
        }
        votes.swap(rest);
        cv::Mat inliers;
        const cv::Mat m = cv::findHomography(from, to, cv::USAC_MAGSAC, 4.0, inliers, 5000, 0.999);
        if (m.empty() || cv::countNonZero(inliers) < 10) continue;
        if (plausible(cv::Matx33d(m), shot.size(), mapSize) && use(cv::Matx33d(m))) return;
    }
}

/** Middle of a grid cell, map pixels. */
cv::Point2d middleOf(int cell, cv::Size map) {
    return {(cell % GRID_COLS + 0.5) * map.width / GRID_COLS, (cell / GRID_COLS + 0.5) * map.height / GRID_ROWS};
}

/** One grid cell compared between the map and the close-up. */
struct Place {
    enum State : unsigned char {
        OUTSIDE,     // not in the close-up
        EDGE,        // in it, but too close to its edge to compare
        BLANK,       // nothing there to tell a position by
        SAME,
        DIFFERENT,   // other print, the table, or not where it was looked for
        COVERED_UP,  // blank on the map, something in the close-up
    } state = OUTSIDE;
    cv::Point2d offset;    // the map's point p is where toMap puts p + offset
    double sharpness = 0;  // of the close-up against the map
    bool line = false;     // BLANK because of a straight edge or line: right across it, unknown along it
};
using Places = std::array<Place, GRID_COLS * GRID_ROWS>;

/** How far the paper around a cell lies off, and how that changes from there, as the cells around say. */
struct Lean {
    cv::Point2d offset;
    cv::Matx22d slope = cv::Matx22d::zeros();
    int from = 0;  // cells it is taken from
};

/**
 * Fitted to the SAME cells at most [reach] cells away, the closer the more they count. A plane,
 * because each part of a folded page leans its own way; the average when there are too few.
 */
Lean leanAt(const Places& places, int cell, int reach, double sigma, cv::Size map, bool withItself) {
    const int c0 = cell % GRID_COLS, r0 = cell / GRID_COLS;
    const double cw = double(map.width) / GRID_COLS, ch = double(map.height) / GRID_ROWS;
    cv::Matx33d a = cv::Matx33d::zeros();
    cv::Matx<double, 3, 2> b = cv::Matx<double, 3, 2>::zeros();
    Lean lean;
    for (int r = std::max(0, r0 - reach); r <= std::min(GRID_ROWS - 1, r0 + reach); ++r) {
        for (int c = std::max(0, c0 - reach); c <= std::min(GRID_COLS - 1, c0 + reach); ++c) {
            const Place& p = places[r * GRID_COLS + c];
            if (p.state != Place::SAME || (!withItself && r == r0 && c == c0)) continue;
            const double w = std::exp(-((c - c0) * (c - c0) + (r - r0) * (r - r0)) / (2 * sigma * sigma));
            const cv::Vec3d v(1, c - c0, r - r0);
            a += w * (v * v.t());
            for (int i = 0; i < 3; ++i) { b(i, 0) += w * v[i] * p.offset.x; b(i, 1) += w * v[i] * p.offset.y; }
            ++lean.from;
        }
    }
    if (!lean.from) return lean;
    // Pulls the slope gently to zero, which settles it when all cells are in one row.
    const double settle = 0.05 * a(0, 0);
    a(1, 1) += settle;
    a(2, 2) += settle;
    const cv::Matx<double, 3, 2> x = a.inv() * b;
    lean.offset = {x(0, 0), x(0, 1)};
    lean.slope = {x(1, 0) / cw, x(2, 0) / ch, x(1, 1) / cw, x(2, 1) / ch};
    // Paper doesn't lean more than this between two views; a few wrong cells may say so.
    const double most = cv::norm(lean.slope);
    if (most > STEEP) {
        lean.offset = {b(0, 0) / a(0, 0), b(0, 1) / a(0, 0)};
        lean.slope = cv::Matx22d::zeros();
    }
    return lean;
}

double deviation(const cv::Mat& m) {
    cv::Scalar mean, dev;
    cv::meanStdDev(m, mean, dev);
    return dev[0];
}

/** The map and the close-up in gray at one scale, and how the close-up's pixels lie on the full map. */
struct Level {
    cv::Mat map, shot;
    double scale;             // pixels here per pixel of the map
    int half;                 // of the compared square
    cv::Matx33d shotToMap;    // without the offsets
};

/** Looks for the map's [cell] in the close-up where [lean] says, and up to [reach] pixels around. */
Place compare(const Level& l, cv::Size map, int cell, const Lean& lean, int reach) {
    Place place;
    const cv::Matx33d back = l.shotToMap.inv();
    const cv::Point2d at = middleOf(cell, map), there = at + lean.offset;
    const cv::Point2d p0 = apply(back, there);
    if (p0.x < 0 || p0.y < 0 || p0.x > l.shot.cols - 1 || p0.y > l.shot.rows - 1) return place;
    place.state = Place::EDGE;
    place.offset = lean.offset;
    const cv::Point here(cvRound((at.x + 0.5) * l.scale - 0.5), cvRound((at.y + 0.5) * l.scale - 0.5));
    const cv::Rect inner(here.x - l.half, here.y - l.half, 2 * l.half, 2 * l.half);
    if ((inner & cv::Rect(0, 0, l.map.cols, l.map.rows)) != inner) return place;
    // The close-up around it, as the map would show it: so small a part is an affine view.
    const double step = 8 / l.scale;
    const cv::Point2d dx = (apply(back, there + cv::Point2d(step, 0)) - p0) * (1 / step), dy = (apply(back, there + cv::Point2d(0, step)) - p0) * (1 / step);
    const cv::Matx22d j = cv::Matx22d(dx.x, dy.x, dx.y, dy.y) * (cv::Matx22d::eye() + lean.slope) * (1 / l.scale);
    const int side = l.half + reach;
    // Pixel (side, side) of the patch is the map's pixel [here], not quite the middle of the cell.
    const cv::Point2d rest((here.x + 0.5) - (at.x + 0.5) * l.scale, (here.y + 0.5) - (at.y + 0.5) * l.scale);
    const cv::Point2d o(p0.x + j(0, 0) * (rest.x - side) + j(0, 1) * (rest.y - side), p0.y + j(1, 0) * (rest.x - side) + j(1, 1) * (rest.y - side));
    for (const int x : {0, 2 * side}) for (const int y : {0, 2 * side}) {
        const double u = o.x + j(0, 0) * x + j(0, 1) * y, v = o.y + j(1, 0) * x + j(1, 1) * y;
        if (u < 0 || v < 0 || u > l.shot.cols - 1 || v > l.shot.rows - 1) return place;
    }
    cv::Mat area;
    cv::warpAffine(l.shot, area, cv::Matx23d(j(0, 0), j(0, 1), o.x, j(1, 0), j(1, 1), o.y), {2 * side, 2 * side}, cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
    const cv::Mat wanted = l.map(inner);
    const double contrast = deviation(wanted), contrastShot = deviation(area(cv::Rect(reach, reach, 2 * l.half, 2 * l.half)));
    if (contrast < 7) {
        place.state = contrastShot > 20 ? Place::COVERED_UP : Place::BLANK;
        return place;
    }
    cv::Mat score;
    cv::matchTemplate(area, wanted, score, cv::TM_CCOEFF_NORMED);
    double best;
    cv::Point top;
    cv::minMaxLoc(score, nullptr, &best, nullptr, &top);
    if (best <= ALIKE) {
        place.state = Place::DIFFERENT;
        return place;
    }
    // A ruled line fits anywhere along itself: it can't say how far off this place is. It takes the
    // spot nearest to where it was expected, which puts it right across the line at least.
    place.state = Place::BLANK;
    {
        int nearest = INT_MAX;
        cv::Point spot;
        for (int y = 0; y < score.rows; ++y) for (int x = 0; x < score.cols; ++x) {
            const int d = (x - reach) * (x - reach) + (y - reach) * (y - reach);
            if (score.at<float>(y, x) >= best - 0.004 && d < nearest) { nearest = d; spot = {x, y}; }
        }
        place.line = spot.x > 0 && spot.y > 0 && spot.x < score.cols - 1 && spot.y < score.rows - 1;
        const cv::Vec2d moved = (cv::Matx22d::eye() + lean.slope) * cv::Vec2d((spot.x - reach) / l.scale, (spot.y - reach) / l.scale);
        if (place.line) place.offset += cv::Point2d(moved[0], moved[1]);
    }
    const cv::Point2d expected = lean.offset;
    if (top.x == 0 || top.y == 0 || top.x == score.cols - 1 || top.y == score.rows - 1) return place;
    const int far = std::min(reach, std::max(2, l.half / 10));
    for (int k = 0; k < 8; ++k) {
        const cv::Point n(top.x + cvRound(far * std::cos(k * CV_PI / 4)), top.y + cvRound(far * std::sin(k * CV_PI / 4)));
        if (n.x < 0 || n.y < 0 || n.x >= score.cols || n.y >= score.rows) continue;
        if (score.at<float>(n) >= best - 0.03) return place;
    }
    place.state = Place::SAME;
    place.line = false;
    place.offset = expected;
    const float mid = score.at<float>(top);
    const auto peak = [&](float a, float b) {
        const float d = a - 2 * mid + b;
        return d < -1e-6f ? std::clamp(0.5f * (a - b) / d, -0.5f, 0.5f) : 0.f;
    };
    const cv::Vec2d off((top.x - reach + peak(score.at<float>(top.y, top.x - 1), score.at<float>(top.y, top.x + 1))) / l.scale,
                        (top.y - reach + peak(score.at<float>(top.y - 1, top.x), score.at<float>(top.y + 1, top.x))) / l.scale);
    const cv::Vec2d moved = (cv::Matx22d::eye() + lean.slope) * off;
    place.offset += cv::Point2d(moved[0], moved[1]);
    cv::Mat a, b;
    cv::Laplacian(wanted, a, CV_16S);
    cv::Laplacian(area(cv::Rect(top, inner.size())), b, CV_16S);
    place.sharpness = deviation(b) / std::max(1e-3, contrastShot) / (deviation(a) / contrast);
    return place;
}

/** [work] for every cell, on all cores. */
void forCells(const std::function<void(int)>& work) {
    cv::parallel_for_(cv::Range(0, GRID_ROWS), [&](const cv::Range& rows) {
        for (int cell = rows.start * GRID_COLS; cell < rows.end * GRID_COLS; ++cell) work(cell);
    });
}

double median(std::vector<double> v) {
    if (v.empty()) return 0;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

/** Homography through the SAME cells; false when they are too few or too close together. */
bool refit(const Places& places, cv::Size map, cv::Matx33d& toMap) {
    std::vector<cv::Point2d> from, to;
    const cv::Matx33d back = toMap.inv();
    for (int cell = 0; cell < GRID_COLS * GRID_ROWS; ++cell) {
        if (places[cell].state != Place::SAME) continue;
        to.push_back(middleOf(cell, map));
        from.push_back(apply(back, to.back() + places[cell].offset));
    }
    if (from.size() < 12) return false;
    cv::Rect2d spread(to[0], to[0]);
    for (const auto& p : to) spread |= cv::Rect2d(p.x, p.y, 1e-3, 1e-3);
    if (spread.width < 0.06 * map.width || spread.height < 0.06 * map.height) return false;
    cv::Mat used;
    // On a folded page this settles on one of its flat parts; the others are followed from there.
    const cv::Mat m = cv::findHomography(from, to, cv::RANSAC, std::max(1.5, 0.001 * longSide(map)), used, 5000, 0.999);
    if (m.empty() || cv::countNonZero(used) < std::max<int>(12, static_cast<int>(from.size() / 5))) return false;
    toMap = cv::Matx33d(m);
    return true;
}

/**
 * Rows of a table or lines of a letter can match a few lines off. Slides the close-up, laid flat
 * by [toMap], over the whole map and moves the match to where the two are most alike.
 * [map] is gray and small; [toMap] maps to its pixels. False if it was there already.
 */
bool slideIntoPlace(const cv::Mat& map, const cv::Mat& shot, cv::Matx33d& toMap) {
    const auto q = outline(toMap, shot.size());
    // The largest upright rectangle around the middle that the close-up fills.
    const std::vector<cv::Point2f> poly(q.begin(), q.end());
    const cv::Rect box = cv::boundingRect(poly);
    const cv::Point2d middle = apply(toMap, {shot.cols / 2.0, shot.rows / 2.0});
    double half = 0.5;
    const auto fits = [&](double k) {
        for (const int sx : {-1, 1}) for (const int sy : {-1, 1}) {
            if (cv::pointPolygonTest(poly, cv::Point2f(middle + cv::Point2d(sx * k * box.width, sy * k * box.height)), false) <= 0) return false;
        }
        return true;
    };
    while (half > 0.1 && !fits(half)) half -= 0.02;
    const cv::Size size(cvRound(2 * half * box.width), cvRound(2 * half * box.height));
    if (half <= 0.1 || size.width < 40 || size.height < 40 || size.width >= map.cols || size.height >= map.rows) return false;
    const cv::Point corner(cvRound(middle.x - size.width / 2.0), cvRound(middle.y - size.height / 2.0));
    cv::Mat laid, score;
    const cv::Matx33d shift(1, 0, -corner.x, 0, 1, -corner.y, 0, 0, 1);
    cv::warpPerspective(shot, laid, shift * toMap, size, cv::INTER_LINEAR, cv::BORDER_REPLICATE);
    cv::matchTemplate(map, laid, score, cv::TM_CCOEFF_NORMED);
    cv::Point top;
    cv::minMaxLoc(score, nullptr, nullptr, nullptr, &top);
    const cv::Point move = top - corner;
    if (std::abs(move.x) <= 2 && std::abs(move.y) <= 2) return false;
    toMap = cv::Matx33d(1, 0, move.x, 0, 1, move.y, 0, 0, 1) * toMap;
    return true;
}

/**
 * Follows the paper from where the close-up fits already to where it leans another way: across
 * folds and curls, each cell is looked for where its neighbors say it should be.
 */
void follow(const Level& l, cv::Size map, Places& places) {
    std::array<int, GRID_COLS * GRID_ROWS> lookedFrom{};
    std::array<unsigned char, GRID_COLS * GRID_ROWS> tries{};
    for (int round = 0; round < GRID_COLS + GRID_ROWS; ++round) {
        const Places before = places;
        std::atomic<int> found{0};
        forCells([&](int cell) {
            if (before[cell].state == Place::SAME || tries[cell] >= 4) return;
            // From the cells next to it, or from farther when only blank paper is between.
            for (const int reach : {1, 2, 4}) {
                const Lean lean = leanAt(before, cell, std::max(2, reach), 1.2, map, false);
                if (reach < 4 && leanAt(before, cell, reach, 1.2, map, false).from < 2) continue;
                const Lean& use = reach < 4 ? lean : leanAt(before, cell, 4, 2, map, false);
                if (use.from < 2 || use.from <= lookedFrom[cell]) return;
                lookedFrom[cell] = use.from;
                ++tries[cell];
                places[cell] = compare(l, map, cell, use, 3 + 2 * reach);
                if (places[cell].state == Place::SAME) ++found;
                return;
            }
        });
        if (!found) break;
    }
}

/**
 * Leaves out cells that jump against those around them, and ones by themselves: a letter would be
 * torn there. Until nothing changes, as each one left out may have held up another.
 */
void dropStrays(ShotMatch& m, double tolerance) {
    for (bool changed = true; changed;) {
        changed = false;
        const auto before = m.cells;
        for (int cell = 0; cell < GRID_COLS * GRID_ROWS; ++cell) {
            if (before[cell] != COVERED) continue;
            const int c0 = cell % GRID_COLS, r0 = cell / GRID_COLS;
            std::vector<double> x, y;
            for (int r = std::max(0, r0 - 1); r <= std::min(GRID_ROWS - 1, r0 + 1); ++r) {
                for (int c = std::max(0, c0 - 1); c <= std::min(GRID_COLS - 1, c0 + 1); ++c) {
                    const int other = r * GRID_COLS + c;
                    if (other == cell || before[other] != COVERED) continue;
                    x.push_back(m.offsets[other].x);
                    y.push_back(m.offsets[other].y);
                }
            }
            if (x.size() >= 3 && std::hypot(median(x) - m.offsets[cell].x, median(y) - m.offsets[cell].y) <= tolerance) continue;
            m.cells[cell] = EXCLUDED;
            changed = true;
        }
    }
}

}  // namespace

ShotMatch matchShot(const cv::Mat& map, const cv::Mat& shot) {
    ShotMatch best;
    // Of the best: cells that are the same less those that differ, and the share that is the same. Here
    // all count, the table as well, so a place where the close-up fits as a whole always wins.
    int bestBalance = 0;
    double bestShare = 0;
    const cv::Mat fullMap = grayAt(map, 1e9), mapGray = evened(grayAt(fullMap, 2200)), slideMap = evened(grayAt(fullMap, 1000));
    const cv::Mat fullShot = grayAt(shot, 1e9);
    const Features mapFeatures = featuresOf(mapGray, 20000);
    const cv::Size size = map.size();
    const double side = longSide(map);
    const double tolerance = std::max(2.0, 0.0009 * side);
    // From the pixels of [to] to those of [from], two sizes of the same picture.
    const auto between = [](const cv::Mat& to, const cv::Mat& from) {
        return resized(double(to.cols) / from.cols, double(to.rows) / from.rows);
    };
    const auto magnificationOf = [&](const cv::Matx33d& toMap) {
        return std::sqrt(double(shot.cols) * shot.rows / std::max(1.0, areaOf(outline(toMap, shot.size()))));
    };
    // Both pictures with [side] pixels along the map: the close-up at the map's scale has the same detail.
    const auto levelAt = [&](double levelSide, const cv::Matx33d& shotToMap) {
        Level l;
        l.map = grayAt(fullMap, levelSide);
        l.scale = longSide(l.map) / side;
        l.half = std::max(12, cvRound(longSide(l.map) / 100));
        l.shot = grayAt(fullShot, longSide(shot) * std::min(1.0, l.scale / magnificationOf(shotToMap)));
        l.shotToMap = shotToMap * between(l.shot, shot);
        return l;
    };

    // Lines the close-up up from a first estimate and keeps the result if it is the best so far.
    const auto tryFrom = [&](cv::Matx33d toMap) {
        Level l = levelAt(side / 2, toMap);
        Places places;
        const auto everywhere = [&](int reach) { forCells([&](int cell) { places[cell] = compare(l, size, cell, Lean{}, reach); }); };
        for (const int reach : {10, 6}) {
            everywhere(reach);
            if (!refit(places, size, l.shotToMap)) return;
        }
        toMap = l.shotToMap * between(l.shot, shot).inv();
        if (!plausible(toMap, shot.size(), size)) return;
        everywhere(3);
        // Cells off by themselves may have matched other words.
        for (Place& p : places) if (p.state == Place::SAME && cv::norm(p.offset) > 2 * tolerance) p.state = Place::DIFFERENT;
        follow(l, size, places);

        // To the fraction of a pixel, at full size.
        l = levelAt(side, toMap);
        Places rough = places;
        forCells([&](int cell) {
            if (rough[cell].state == Place::SAME) places[cell] = compare(l, size, cell, leanAt(rough, cell, 2, 1, size, true), 3);
        });
        // Paper bends smoothly and folds without a gap: a cell far off its surroundings was measured wrong.
        rough = places;
        forCells([&](int cell) {
            if (rough[cell].state != Place::SAME) return;
            const Lean lean = leanAt(rough, cell, 2, 1, size, false);
            if (lean.from < 2 || cv::norm(rough[cell].offset - lean.offset) > tolerance) places[cell].state = Place::DIFFERENT;
        });

        // Everything with print on it, where it will be merged: the edges of bars and pictures, which
        // can't be followed by themselves, are put right across, and what still doesn't fit is left out.
        rough = places;
        forCells([&](int cell) {
            const Place& p = rough[cell];
            if (p.state == Place::SAME || p.state == Place::OUTSIDE || p.state == Place::EDGE) return;
            const Lean lean = leanAt(rough, cell, 2, 0.8, size, false);
            if (lean.from >= 2) places[cell] = compare(l, size, cell, lean, 5);
            if (places[cell].state == Place::SAME && cv::norm(places[cell].offset - lean.offset) > tolerance) places[cell].state = Place::DIFFERENT;
        });

        ShotMatch m;
        std::vector<double> off, sharp;
        std::vector<cv::Point2f> found;
        for (int cell = 0; cell < GRID_COLS * GRID_ROWS; ++cell) {
            if (places[cell].state != Place::SAME) continue;
            found.push_back(cv::Point2f(static_cast<float>(cell % GRID_COLS), static_cast<float>(cell / GRID_COLS)));
            off.push_back(cv::norm(places[cell].offset));
            sharp.push_back(places[cell].sharpness);
        }
        const int same = static_cast<int>(found.size());
        if (same < 24) return;
        // What differs counts only amid what is the same: around it is the table.
        std::vector<cv::Point2f> hull;
        cv::convexHull(found, hull);
        int other = 0;
        int anywhere = 0;
        for (int cell = 0; cell < GRID_COLS * GRID_ROWS; ++cell) {
            const cv::Point2f at(static_cast<float>(cell % GRID_COLS), static_cast<float>(cell / GRID_COLS));
            const Place& p = places[cell];
            if (p.state == Place::DIFFERENT || p.state == Place::COVERED_UP) {
                ++anywhere;
                if (cv::pointPolygonTest(hull, at, false) > 0) ++other;
            }
            // Near print that was found, the offset is known well enough; blank paper needs none.
            const Lean near = leanAt(places, cell, 2, 0.8, size, true);
            const Lean lean = near.from >= 3 ? near : leanAt(places, cell, 6, 3, size, true);
            if (p.state == Place::SAME || p.line) {
                m.offsets[cell] = cv::Point2f(p.offset);
                m.cells[cell] = COVERED;
                continue;
            }
            m.offsets[cell] = cv::Point2f(near.from >= 3 || lean.from >= 8 ? lean.offset : cv::Point2d());
            const bool known = (p.state == Place::BLANK && lean.from >= 3) || (p.state == Place::EDGE && near.from >= 3);
            m.cells[cell] = known ? COVERED : p.state == Place::OUTSIDE ? UNCOVERED : EXCLUDED;
        }
        dropStrays(m, 2 * tolerance);
        m.toMap = toMap;
        m.magnification = magnificationOf(toMap);
        m.agreement = double(same) / (same + other);
        m.residual = median(off);
        // Blur makes everything a little less alike; being refused anyway, it only needs the right hint.
        const bool blurred = median(sharp) < 0.6;
        if (m.agreement < (blurred ? 0.65 : AGREEMENT) || (best.agreement > 0 && same - anywhere <= bestBalance)) return;
        m.verdict = m.magnification < 1.15 ? TOO_FAR : blurred ? BLURRED : MATCHED;
        best = m;
        bestBalance = same - anywhere;
        bestShare = double(same) / (same + anywhere);
    };

    // The second size is for close-ups from very near, whose letters are huge in the first.
    for (const double shotSide : {1500.0, 800.0}) {
        const cv::Mat shotGray = evened(grayAt(fullShot, shotSide));
        coarseMatches(mapFeatures, shotGray, mapGray.size(), [&](const cv::Matx33d& h) {
            const cv::Matx33d toMap = between(mapGray, map) * h * between(shotGray, shot).inv();
            const cv::Mat tiny = evened(grayAt(fullShot, longSide(shot) * longSide(slideMap) / side * std::min(1.0, 1 / magnificationOf(toMap))));
            cv::Matx33d slid = between(slideMap, map).inv() * toMap * between(tiny, shot);
            if (slideIntoPlace(slideMap, tiny, slid)) tryFrom(between(slideMap, map) * slid * between(tiny, shot).inv());
            if (bestShare < SURE) tryFrom(toMap);
            return bestShare >= SURE;
        });
        if (best.agreement > 0) return best;
    }
    return best;
}

namespace {

/**
 * Which of two lined-up RGBA pictures of the same print has haze over it: 1 = [a], -1 = [b], 0 =
 * neither, or the signs don't agree. Haze lifts the darkest parts, both against the other picture
 * and against the paper around them. Uneven haze over a plain area passes only one of the two tests.
 * Blank paper shows none of it and goes with the print near by. [proven] gets how far each place has
 * such print itself, 0..1.
 */
cv::Mat hazeBetween(const cv::Mat& a, const cv::Mat& b, const cv::Mat& valid, cv::Mat& proven) {
    cv::Mat x, y, w;
    cv::cvtColor(b, x, cv::COLOR_RGBA2GRAY);
    cv::cvtColor(a, y, cv::COLOR_RGBA2GRAY);
    x.convertTo(x, CV_32F);
    y.convertTo(y, CV_32F);
    valid.convertTo(w, CV_32F, 1 / 255.0);
    const auto around = [&](const cv::Mat& m, double sigma) {
        cv::Mat r;
        cv::GaussianBlur(m.mul(w), r, {}, sigma);
        return r;
    };
    const cv::Mat one = cv::Mat::ones(x.size(), CV_32F), n = around(one, 5);
    const cv::Mat mx = around(x, 5), my = around(y, 5), xx = around(x.mul(x), 5), yy = around(y.mul(y), 5), xy = around(x.mul(y), 5);
    // The light of the two, from so far around that a reflection hardly counts.
    const cv::Mat farX = around(x, 60), farY = around(y, 60);
    const auto extreme = [](const cv::Mat& m, bool dark) {
        cv::Mat r;
        cv::GaussianBlur(m, r, {}, 0.8);
        const cv::Mat disc = cv::getStructuringElement(cv::MORPH_ELLIPSE, {11, 11});
        if (dark) cv::erode(r, r, disc); else cv::dilate(r, r, disc);
        cv::GaussianBlur(r, r, {}, 2);
        return r;
    };
    const cv::Mat darkX = extreme(x, true), darkY = extreme(y, true), paperX = extreme(x, false), paperY = extreme(y, false);
    cv::Mat haze = cv::Mat::zeros(x.size(), CV_32F), told = haze.clone();
    for (int r = 0; r < haze.rows; ++r) {
        for (int c = 0; c < haze.cols; ++c) {
            const float k = n.at<float>(r, c);
            if (k < 0.3f || valid.at<uchar>(r, c) == 0) continue;
            const float ax = mx.at<float>(r, c) / k, ay = my.at<float>(r, c) / k;
            const float vx = xx.at<float>(r, c) / k - ax * ax, vy = yy.at<float>(r, c) / k - ay * ay;
            const float cov = xy.at<float>(r, c) / k - ax * ay;
            // Print on both, and the same print.
            if (vx < 60 || vy < 60 || cov < 0.7f * std::sqrt(vx * vy)) continue;
            const float light = farY.at<float>(r, c) / std::max(1.f, farX.at<float>(r, c));
            const float lifted = darkY.at<float>(r, c) - light * darkX.at<float>(r, c);
            const float paler = 200 * (darkY.at<float>(r, c) / std::max(1.f, paperY.at<float>(r, c)) - darkX.at<float>(r, c) / std::max(1.f, paperX.at<float>(r, c)));
            told.at<float>(r, c) = 1;
            if (lifted * paler <= 0) continue;
            const float amount = std::min(std::abs(lifted), std::abs(paler));
            haze.at<float>(r, c) = std::clamp((amount - 14) / 12, 0.f, 1.f) * (lifted > 0 ? 1.f : -1.f);
        }
    }
    cv::Mat near, nearTold, wide, wideTold;
    cv::GaussianBlur(haze, near, {}, 2);
    cv::GaussianBlur(told, nearTold, {}, 2);
    cv::GaussianBlur(haze, wide, {}, 10);
    cv::GaussianBlur(told, wideTold, {}, 10);
    for (int r = 0; r < haze.rows; ++r) {
        for (int c = 0; c < haze.cols; ++c) {
            const float t = nearTold.at<float>(r, c), f = wideTold.at<float>(r, c);
            const float own = t > 1e-3f ? near.at<float>(r, c) / t : 0, other = f > 0.02f ? wide.at<float>(r, c) / f : 0;
            haze.at<float>(r, c) = own * std::min(1.f, t) + other * (1 - std::min(1.f, t));
        }
    }
    proven = nearTold;
    return haze;
}

}  // namespace

Mosaic::Mosaic(const cv::Mat& map, cv::Mat& canvas) {
    cv::resize(map, canvas, canvas.size(), 0, 0, canvas.cols > map.cols ? cv::INTER_CUBIC : cv::INTER_AREA);
    best_ = cv::Mat((canvas.rows + COARSE - 1) / COARSE + 1, (canvas.cols + COARSE - 1) / COARSE + 1, CV_32F, cv::Scalar(MAP_SCORE));
    sources_ = cv::Mat::zeros(best_.size(), CV_8U);
}

/**
 * Every canvas pixel comes from one shot: the one that shows it largest and farthest from its own
 * edge. Shots are only mixed over a few pixels along the seams, because mixing over a wider band
 * shows letters twice wherever the shots are not lined up to the pixel. Seams stay invisible
 * because each close-up is first brought to the map's light.
 */
void Mosaic::add(const cv::Mat& map, cv::Mat& canvas, const cv::Mat& shotFull, const ShotMatch& match) {
    const double sx = double(canvas.cols) / map.cols, sy = double(canvas.rows) / map.rows;
    // Finer than the canvas: averaged down first, or thin lines would come out broken.
    cv::Mat shot = shotFull;
    cv::Matx33d shotScale = cv::Matx33d::eye();
    const double shrink = std::sqrt(sx * sy) / match.magnification;
    if (shrink < 0.8) {
        cv::resize(shotFull, shot, cv::Size(), shrink, shrink, cv::INTER_AREA);
        shotScale = resized(double(shot.cols) / shotFull.cols, double(shot.rows) / shotFull.rows);
    }
    const cv::Matx33d toMap = match.toMap * shotScale;
    const cv::Matx33d toCanvas = resized(sx, sy).inv() * toMap;
    const cv::Matx33d fromCanvas = toCanvas.inv();

    const auto q = outline(toCanvas, shot.size());
    const cv::Rect box = cv::boundingRect(std::vector<cv::Point2f>(q.begin(), q.end())) & cv::Rect(0, 0, canvas.cols, canvas.rows);
    if (box.empty()) return;

    // Light and color: the map's over the close-up's, both averaged over the same few millimeters of
    // print. Lined up with the offsets, or a colored bar would be compared with the paper next to it.
    const double lightScale = std::min(1.0, 640 / longSide(map));
    const cv::Mat shifts(GRID_ROWS, GRID_COLS, CV_32FC2, const_cast<cv::Point2f*>(match.offsets.data()));
    cv::Mat mapLight, shotLight, inside;
    cv::resize(map, mapLight, cv::Size(), lightScale, lightScale, cv::INTER_AREA);
    {
        const cv::Matx33d lightToMap = resized(double(mapLight.cols) / map.cols, double(mapLight.rows) / map.rows);
        const double s = std::min(1.0, lightScale / match.magnification * longSide(shotFull) / longSide(shot));
        cv::Mat tiny, from, at(mapLight.size(), CV_32FC2);
        cv::resize(shot, tiny, cv::Size(), s, s, cv::INTER_AREA);
        const cv::Matx33d back = (toMap * resized(double(tiny.cols) / shot.cols, double(tiny.rows) / shot.rows)).inv();
        cv::resize(shifts, from, mapLight.size(), 0, 0, cv::INTER_LINEAR);
        inside.create(mapLight.size(), CV_8U);
        for (int y = 0; y < at.rows; ++y) {
            for (int x = 0; x < at.cols; ++x) {
                const cv::Point2f o = from.at<cv::Point2f>(y, x);
                const cv::Point2d p = apply(back, apply(lightToMap, {double(x), double(y)}) + cv::Point2d(o));
                at.at<cv::Point2f>(y, x) = p;
                inside.at<uchar>(y, x) = p.x >= 0 && p.y >= 0 && p.x <= tiny.cols - 1 && p.y <= tiny.rows - 1 ? 255 : 0;
            }
        }
        cv::remap(tiny, shotLight, at, cv::noArray(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
    }
    // A lamp mirrored in glossy paper lies over the print like haze: ink turns gray, paper hardly
    // changes. Above 0 where the map has more of it, below where the close-up has. Always against the
    // map, never the page merged so far, whose parts come from different photos.
    cv::Mat proven;
    const cv::Mat hazy = hazeBetween(mapLight, shotLight, inside, proven);
    // Places that differ (a finger in the close-up) say nothing about the light.
    const cv::Mat cells(GRID_ROWS, GRID_COLS, CV_8U, const_cast<unsigned char*>(match.cells.data()));
    cv::Mat dropped;
    cv::resize(cells == EXCLUDED, dropped, mapLight.size(), 0, 0, cv::INTER_NEAREST);
    inside.setTo(0, dropped);
    cv::Mat gain, unlike;
    {
        cv::Mat a, b, weight;
        mapLight.convertTo(a, CV_32F);
        shotLight.convertTo(b, CV_32F);
        inside.setTo(0, cv::abs(hazy) > 0.5);  // says nothing about the light either
        inside.convertTo(weight, CV_32F, 1 / 255.0);
        a.setTo(cv::Scalar::all(0), inside == 0);
        b.setTo(cv::Scalar::all(0), inside == 0);
        // Where little can be compared, next to parts left out, the light from farther away counts.
        const auto spread = [](cv::Mat& m) {
            cv::Mat sum, wide, small;
            cv::GaussianBlur(m, sum, {}, 2.5);
            cv::GaussianBlur(m, wide, {}, 10);
            sum += 0.03 * wide;
            cv::resize(m, small, cv::Size(), 0.125, 0.125, cv::INTER_AREA);
            cv::GaussianBlur(small, small, {}, 8);
            cv::resize(small, wide, m.size(), 0, 0, cv::INTER_LINEAR);
            sum += 0.001 * wide;
            m = sum;
        };
        spread(a);
        spread(b);
        spread(weight);
        gain.create(a.size(), CV_32FC3);
        for (int y = 0; y < a.rows; ++y) {
            const auto *pa = a.ptr<cv::Vec4f>(y), *pb = b.ptr<cv::Vec4f>(y);
            const float* w = weight.ptr<float>(y);
            auto* g = gain.ptr<cv::Vec3f>(y);
            for (int x = 0; x < a.cols; ++x) {
                for (int c = 0; c < 3; ++c) {
                    g[x][c] = w[x] < 1e-7f ? 1.f : std::clamp((pa[x][c] + 2 * w[x]) / (pb[x][c] + 2 * w[x]), 0.25f, 4.f);
                }
            }
        }
        // What light doesn't explain: a reflection on glossy paper that burnt out the print, or
        // print that is somewhere else after all.
        unlike = cv::Mat::zeros(a.size(), CV_32F);
        for (int y = 0; y < a.rows; ++y) {
            const auto *pa = mapLight.ptr<cv::Vec4b>(y), *pb = shotLight.ptr<cv::Vec4b>(y);
            const auto* g = gain.ptr<cv::Vec3f>(y);
            const uchar* in = inside.ptr(y);
            for (int x = 0; x < a.cols; ++x) {
                if (!in[x]) continue;
                float most = 0;
                for (int c = 0; c < 3; ++c) most = std::max(most, std::abs(std::min(255.f, pb[x][c] * g[x][c]) - pa[x][c]));
                unlike.at<float>(y, x) = most;
            }
        }
        cv::GaussianBlur(unlike, unlike, {}, 2);
        unlike = (unlike - 14) / 10;
        cv::min(cv::max(unlike, 0), 1, unlike);
        // Haze on the map: of course it differs, and the close-up is the better one.
        cv::Mat share = 1 - 2 * hazy;
        cv::min(cv::max(share, 0), 1, share);
        unlike = unlike.mul(share);
        cv::max(unlike, -hazy, unlike);
    }

    // Score on the coarse grid: one without the haze the map has wins, then closer shots, and of two
    // alike the one whose edge is farther.
    cv::Mat drop, clearer;
    cv::resize(hazy, clearer, best_.size(), 0, 0, cv::INTER_LINEAR);
    {
        cv::Mat excluded = cells != COVERED, soft;
        excluded.convertTo(soft, CV_32F, 1 / 255.0);
        cv::resize(soft, drop, best_.size(), 0, 0, cv::INTER_LINEAR);
        // A place that only differs by the haze on the map is no finger: the print is the same.
        cv::Mat same = (hazy > 0.5) & (proven > 0.5), clear;
        same.convertTo(soft, CV_32F, 1 / 255.0);
        cv::resize(soft, clear, best_.size(), 0, 0, cv::INTER_LINEAR);
        drop = drop.mul(1 - clear);
        cv::resize(unlike, soft, best_.size(), 0, 0, cv::INTER_LINEAR);
        cv::max(drop, soft, drop);
    }
    cv::Mat score(best_.size(), CV_32F), where(best_.size(), CV_32FC2);
    cv::Mat offsets;
    cv::resize(shifts, offsets, best_.size(), 0, 0, cv::INTER_LINEAR);
    const double halfShort = std::min(shot.cols, shot.rows) / 2.0;
    const double edge = 1.5 * COARSE / halfShort;
    for (int y = 0; y < score.rows; ++y) {
        float* s = score.ptr<float>(y);
        const float* d = drop.ptr<float>(y);
        const float* h = clearer.ptr<float>(y);
        for (int x = 0; x < score.cols; ++x) {
            const cv::Point2f o = offsets.at<cv::Point2f>(y, x);
            const cv::Point2d p = apply(fromCanvas, {x * COARSE + o.x * sx, y * COARSE + o.y * sy});
            where.at<cv::Point2f>(y, x) = p;
            const double border = std::min({p.x, p.y, shot.cols - 1 - p.x, shot.rows - 1 - p.y}) / halfShort - edge;
            const double ramp = std::min(1.0, border / 0.1);  // negative outside
            // Outside it stays negative, left out or not: there are only smeared edge pixels.
            const double wanted = ramp > 0 ? (1 - 2 * d[x]) * (1 + 4 * std::max(0.f, h[x])) : 1;
            s[x] = static_cast<float>(ramp * match.magnification * (0.7 + 0.3 * std::max(0.0, border)) * wanted);
        }
    }

    // Strips overlap by [pad] rows, so that the soft seams don't show where they meet.
    const int pad = 6;
    const auto lay = [&](int top) {
        const int bottom = std::min(top + STRIP, box.y + box.height);
        const int from = std::max(0, top - pad), to = std::min(canvas.rows, bottom + pad);
        const cv::Rect area(box.x, from, box.width, to - from);
        // The coarse grid's point (i, j) is canvas pixel (8i, 8j).
        const cv::Matx23d coarse(1.0 / COARSE, 0, double(area.x) / COARSE, 0, 1.0 / COARSE, double(area.y) / COARSE);
        cv::Mat ours, theirs, mask;
        cv::warpAffine(score, ours, coarse, area.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        cv::warpAffine(best_, theirs, coarse, area.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        mask = ours > theirs;
        if (!cv::countNonZero(mask)) return;
        cv::blur(mask, mask, {5, 5});

        cv::Mat laid, light, from8;
        cv::warpAffine(where, from8, coarse, area.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        cv::remap(shot, laid, from8, cv::noArray(), cv::INTER_CUBIC, cv::BORDER_REPLICATE);
        const cv::Matx33d fromGain = resized(double(gain.cols) / canvas.cols, double(gain.rows) / canvas.rows).inv();
        const cv::Matx23d g(fromGain(0, 0), 0, fromGain(0, 2) + fromGain(0, 0) * area.x, 0, fromGain(1, 1), fromGain(1, 2) + fromGain(1, 1) * area.y);
        cv::warpAffine(gain, light, g, area.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        for (int y = top; y < bottom; ++y) {
            const uchar* m = mask.ptr(y - from);
            const auto* s = laid.ptr<cv::Vec4b>(y - from);
            const auto* l = light.ptr<cv::Vec3f>(y - from);
            auto* out = canvas.ptr<cv::Vec4b>(y) + area.x;
            for (int x = 0; x < area.width; ++x) {
                if (!m[x]) continue;
                const float k = m[x] / 255.f;
                for (int c = 0; c < 3; ++c) out[x][c] = cv::saturate_cast<uchar>(out[x][c] * (1 - k) + s[x][c] * l[x][c] * k);
            }
        }
    };
    const int strips = (box.height + STRIP - 1) / STRIP;
    cv::parallel_for_(cv::Range(0, strips), [&](const cv::Range& some) {
        for (int i = some.start; i < some.end; ++i) lay(box.y + i * STRIP);
    }, AT_ONCE);
    sources_.setTo(++added_, score > best_);
    cv::max(best_, score, best_);
}

}  // namespace scan
