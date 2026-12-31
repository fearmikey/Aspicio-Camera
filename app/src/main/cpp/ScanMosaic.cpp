// Page Scan's multi-shot mode (ScanMosaic.hpp).
#include "ScanMosaic.hpp"

#include <opencv2/calib3d.hpp>
#include <opencv2/features2d.hpp>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <cmath>
#include <functional>

namespace scan {

namespace {

/** Canvas pixels per pixel of the coarse grid that decides which shot is used where. */
constexpr int COARSE = 8;
/** Rows of the canvas worked on at a time, which bounds the memory needed. */
constexpr int STRIP = 128;
/** Score of the map itself: any close-up beats it, except at its very edge. */
constexpr float MAP_SCORE = 0.03f;
/** Correlation from which two places show the same print; other words in the same table reach about 0.7. */
constexpr double ALIKE = 0.8;
/** Share of the compared places that must. A finger or a fold may hide some of them. */
constexpr double AGREEMENT = 0.8;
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

/** One place compared between the map and the close-up laid over it. */
struct Place {
    int cell;
    cv::Point2d at;      // on the map
    cv::Point2d offset;  // how far off the close-up is there
    enum { BLANK, SAME, DIFFERENT, COVERED_UP } state;
    double sharpness;    // of the close-up against the map
};

double deviation(const cv::Mat& m) {
    cv::Scalar mean, dev;
    cv::meanStdDev(m, mean, dev);
    return dev[0];
}

/** Compares the middle of every grid cell, looking for the close-up up to [reach] pixels around it. */
std::vector<Place> compare(const cv::Mat& map, const cv::Mat& shot, const cv::Matx33d& toMap, int half, int reach) {
    std::vector<Place> places;
    const auto q = outline(toMap, shot.size());
    const std::vector<cv::Point2f> poly(q.begin(), q.end());
    cv::Rect box = cv::boundingRect(poly) & cv::Rect(0, 0, map.cols, map.rows);
    if (box.empty()) return places;
    cv::Mat laid, laplace;
    const cv::Matx33d shift(1, 0, -box.x, 0, 1, -box.y, 0, 0, 1);
    cv::warpPerspective(shot, laid, shift * toMap, box.size(), cv::INTER_LINEAR, cv::BORDER_REPLICATE);
    const int margin = half + reach + 2;
    for (int r = 0; r < GRID_ROWS; ++r) {
        for (int c = 0; c < GRID_COLS; ++c) {
            const cv::Point2d at((c + 0.5) * map.cols / GRID_COLS, (r + 0.5) * map.rows / GRID_ROWS);
            if (cv::pointPolygonTest(poly, cv::Point2f(at), true) < margin) continue;
            const cv::Point p(cvRound(at.x), cvRound(at.y));
            const cv::Rect outer(p.x - half - reach, p.y - half - reach, 2 * (half + reach), 2 * (half + reach));
            const cv::Rect inner(p.x - half, p.y - half, 2 * half, 2 * half);
            if ((inner & cv::Rect(0, 0, map.cols, map.rows)) != inner) continue;
            if (((outer - box.tl()) & cv::Rect(0, 0, box.width, box.height)) != outer - box.tl()) continue;
            Place place{r * GRID_COLS + c, at, {0, 0}, Place::BLANK, 0};
            const cv::Mat wanted = map(inner), area = laid(outer - box.tl()), same = laid(inner - box.tl());
            const double contrast = deviation(wanted), contrastShot = deviation(same);
            if (contrast < 7) {
                if (contrastShot > 20) place.state = Place::COVERED_UP;
                places.push_back(place);
                continue;
            }
            cv::Mat score;
            cv::matchTemplate(area, wanted, score, cv::TM_CCOEFF_NORMED);
            double best;
            cv::Point top;
            cv::minMaxLoc(score, nullptr, &best, nullptr, &top);
            place.offset = cv::Point2d(top.x - reach, top.y - reach);
            place.state = best > ALIKE ? Place::SAME : Place::DIFFERENT;
            if (place.state == Place::SAME) {
                // A ruled line fits anywhere along itself: it can't say how far off this place is.
                bool unique = top.x > 0 && top.y > 0 && top.x < score.cols - 1 && top.y < score.rows - 1;
                const int far = std::max(2, half / 10);
                for (int k = 0; k < 8 && unique; ++k) {
                    const double angle = k * CV_PI / 4;
                    const cv::Point n(top.x + cvRound(far * std::cos(angle)), top.y + cvRound(far * std::sin(angle)));
                    if (n.x < 0 || n.y < 0 || n.x >= score.cols || n.y >= score.rows) continue;
                    unique = score.at<float>(n) < best - 0.03;
                }
                if (!unique) {
                    place.state = Place::BLANK;
                } else {
                    const float mid = score.at<float>(top);
                    const auto peak = [&](float a, float b) {
                        const float d = a - 2 * mid + b;
                        return d < -1e-6f ? std::clamp(0.5f * (a - b) / d, -0.5f, 0.5f) : 0.f;
                    };
                    place.offset.x += peak(score.at<float>(top.y, top.x - 1), score.at<float>(top.y, top.x + 1));
                    place.offset.y += peak(score.at<float>(top.y - 1, top.x), score.at<float>(top.y + 1, top.x));
                    cv::Mat a, b;
                    cv::Laplacian(wanted, a, CV_16S);
                    cv::Laplacian(area(cv::Rect(top, inner.size())), b, CV_16S);
                    place.sharpness = deviation(b) / std::max(1e-3, contrastShot) / (deviation(a) / contrast);
                }
            }
            places.push_back(place);
        }
    }
    return places;
}

double median(std::vector<double> v) {
    if (v.empty()) return 0;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

/** Homography through the compared places; false when they are too few or too close together. */
bool refit(const std::vector<Place>& places, cv::Size map, double scale, cv::Matx33d& toMap) {
    std::vector<cv::Point2d> from, to;
    const cv::Matx33d back = toMap.inv();
    for (const Place& p : places) {
        if (p.state != Place::SAME) continue;
        // What lies on the map at [at] was found at [at + offset] in the overlay.
        from.push_back(apply(back, p.at + p.offset));
        to.push_back(p.at);
    }
    if (from.size() < 8) return false;
    cv::Rect2d spread(to[0], to[0]);
    for (const auto& p : to) spread |= cv::Rect2d(p.x, p.y, 1e-3, 1e-3);
    if (spread.width < 0.06 * map.width || spread.height < 0.06 * map.height) return false;
    cv::Mat used;
    const cv::Mat m = cv::findHomography(from, to, cv::RANSAC, std::max(1.5, 0.001 * scale), used, 5000, 0.999);
    if (m.empty() || cv::countNonZero(used) < std::max<int>(8, static_cast<int>(from.size() / 3))) return false;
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
 * The offsets measured in [places] as a smooth field over all cells. Paper bends smoothly: a place
 * more than [tolerance] off its surroundings was measured wrong and becomes DIFFERENT.
 */
void smoothOffsets(std::vector<Place>& places, double tolerance, std::array<cv::Point2f, GRID_COLS * GRID_ROWS>& out) {
    const auto around = [&](int cell, double sigma, const Place* without) {
        cv::Point2d sum;
        double weight = 1e-12;
        for (const Place& p : places) {
            if (p.state != Place::SAME || &p == without) continue;
            const double dx = p.cell % GRID_COLS - cell % GRID_COLS, dy = p.cell / GRID_COLS - cell / GRID_COLS;
            const double w = std::exp(-(dx * dx + dy * dy) / (2 * sigma * sigma)) + 1e-9;
            sum += p.offset * w;
            weight += w;
        }
        return sum / weight;
    };
    std::vector<Place*> wrong;
    for (Place& p : places) {
        if (p.state == Place::SAME && cv::norm(p.offset - around(p.cell, 1.0, &p)) > tolerance) wrong.push_back(&p);
    }
    for (Place* p : wrong) p->state = Place::DIFFERENT;
    for (int cell = 0; cell < GRID_COLS * GRID_ROWS; ++cell) out[cell] = around(cell, 0.7, nullptr);
}

}  // namespace

ShotMatch matchShot(const cv::Mat& map, const cv::Mat& shot) {
    ShotMatch best;
    const cv::Mat mapGray = evened(grayAt(map, 2200)), slideMap = evened(grayAt(map, 1000)), fullMap = grayAt(map, 1e9);
    const Features mapFeatures = featuresOf(mapGray, 20000);
    const double side = longSide(map);
    const int half = std::max(14, cvRound(side / 100)), reach = std::max(6, half / 2);
    const double tolerance = std::max(1.5, 0.0007 * side);
    // From the pixels of [to] to those of [from], two sizes of the same picture.
    const auto between = [](const cv::Mat& to, const cv::Mat& from) {
        return resized(double(to.cols) / from.cols, double(to.rows) / from.rows);
    };
    const auto magnificationOf = [&](const cv::Matx33d& toMap) {
        return std::sqrt(double(shot.cols) * shot.rows / std::max(1.0, areaOf(outline(toMap, shot.size()))));
    };

    // Lines the close-up up from a first estimate and keeps the result if it is the best so far.
    // [small] is the close-up at the map's scale, so that both have the same detail.
    const auto tryFrom = [&](const cv::Mat& small, cv::Matx33d toMap) {
        for (int round = 0; round < 2; ++round) {
            if (!refit(compare(fullMap, small, toMap, half, reach), map.size(), side, toMap)) return;
        }
        if (!plausible(toMap, small.size(), map.size())) return;
        ShotMatch m;
        std::vector<Place> places = compare(fullMap, small, toMap, half, reach);
        smoothOffsets(places, tolerance, m.offsets);
        int same = 0, other = 0;
        std::vector<double> off, sharp;
        for (const Place& p : places) {
            m.cells[p.cell] = p.state == Place::BLANK || p.state == Place::SAME ? COVERED : EXCLUDED;
            if (p.state == Place::BLANK) continue;
            ++(p.state == Place::SAME ? same : other);
            if (p.state != Place::SAME) continue;
            off.push_back(cv::norm(p.offset));
            sharp.push_back(p.sharpness);
        }
        m.toMap = toMap * between(small, shot).inv();
        m.magnification = magnificationOf(m.toMap);
        m.agreement = same + other ? double(same) / (same + other) : 0;
        m.residual = median(off);
        // Blur makes everything a little less alike; being refused anyway, it only needs the right hint.
        const bool blurred = median(sharp) < 0.6;
        if (same < 8 || m.agreement < (blurred ? 0.65 : AGREEMENT) || m.agreement <= best.agreement) return;
        m.verdict = m.magnification < 1.15 ? TOO_FAR : blurred ? BLURRED : MATCHED;
        best = m;
    };

    // The second size is for close-ups from very near, whose letters are huge in the first.
    for (const double shotSide : {1500.0, 800.0}) {
        const cv::Mat shotGray = evened(grayAt(shot, shotSide));
        coarseMatches(mapFeatures, shotGray, mapGray.size(), [&](const cv::Matx33d& h) {
            const cv::Matx33d toMap = between(mapGray, map) * h * between(shotGray, shot).inv();
            const cv::Mat small = grayAt(shot, longSide(shot) * std::min(1.0, 1 / magnificationOf(toMap)));
            const cv::Mat tiny = evened(grayAt(small, longSide(small) * longSide(slideMap) / side));
            cv::Matx33d slid = between(slideMap, map).inv() * toMap * between(tiny, shot);
            if (slideIntoPlace(slideMap, tiny, slid)) tryFrom(small, between(slideMap, map) * slid * between(tiny, small).inv());
            if (best.agreement < SURE) tryFrom(small, toMap * between(small, shot));
            return best.agreement >= SURE;
        });
        if (best.agreement > 0) return best;
    }
    return best;
}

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

    // Light: the map's brightness and tint over the close-up's, both blurred over the same area.
    const double lightScale = std::min(1.0, 320 / longSide(map));
    cv::Mat mapLight, shotLight, inside;
    cv::resize(map, mapLight, cv::Size(), lightScale, lightScale, cv::INTER_AREA);
    const cv::Matx33d toLight = resized(double(mapLight.cols) / map.cols, double(mapLight.rows) / map.rows).inv() * toMap;
    {
        const double s = std::min(1.0, 1.2 * std::sqrt(std::abs(areaOf(outline(toLight, shot.size()))) / shot.total()));
        cv::Mat tiny;
        cv::resize(shot, tiny, cv::Size(), s, s, cv::INTER_AREA);
        const cv::Matx33d m = toLight * resized(double(tiny.cols) / shot.cols, double(tiny.rows) / shot.rows);
        cv::warpPerspective(tiny, shotLight, m, mapLight.size(), cv::INTER_LINEAR);
        cv::warpPerspective(cv::Mat(tiny.size(), CV_8U, cv::Scalar(255)), inside, m, mapLight.size(), cv::INTER_LINEAR);
        inside = inside == 255;
    }
    // Places that differ (a finger in the close-up) say nothing about the light.
    const cv::Mat cells(GRID_ROWS, GRID_COLS, CV_8U, const_cast<unsigned char*>(match.cells.data()));
    cv::Mat dropped;
    cv::resize(cells == EXCLUDED, dropped, mapLight.size(), 0, 0, cv::INTER_NEAREST);
    inside.setTo(0, dropped);
    cv::Mat gain;
    {
        cv::Mat a, b, weight;
        mapLight.convertTo(a, CV_32F);
        shotLight.convertTo(b, CV_32F);
        inside.convertTo(weight, CV_32F, 1 / 255.0);
        a.setTo(cv::Scalar::all(0), inside == 0);
        b.setTo(cv::Scalar::all(0), inside == 0);
        const double sigma = 4;
        cv::GaussianBlur(a, a, {}, sigma);
        cv::GaussianBlur(b, b, {}, sigma);
        cv::GaussianBlur(weight, weight, {}, sigma);
        gain.create(a.size(), CV_32FC3);
        for (int y = 0; y < a.rows; ++y) {
            const auto *pa = a.ptr<cv::Vec4f>(y), *pb = b.ptr<cv::Vec4f>(y);
            const float* w = weight.ptr<float>(y);
            auto* g = gain.ptr<cv::Vec3f>(y);
            for (int x = 0; x < a.cols; ++x) {
                for (int c = 0; c < 3; ++c) {
                    g[x][c] = w[x] < 0.02f ? 1.f : std::clamp((pa[x][c] + 2 * w[x]) / (pb[x][c] + 2 * w[x]), 0.25f, 4.f);
                }
            }
        }
    }

    // Score on the coarse grid: closer shots win, and of two alike the one whose edge is farther.
    cv::Mat drop;
    {
        cv::Mat excluded = cells == EXCLUDED, soft;
        excluded.convertTo(soft, CV_32F, 1 / 255.0);
        cv::resize(soft, drop, best_.size(), 0, 0, cv::INTER_LINEAR);
    }
    cv::Mat score(best_.size(), CV_32F), where(best_.size(), CV_32FC2);
    cv::Mat offsets;
    cv::resize(cv::Mat(GRID_ROWS, GRID_COLS, CV_32FC2, const_cast<cv::Point2f*>(match.offsets.data())), offsets, best_.size(), 0, 0, cv::INTER_LINEAR);
    const double halfShort = std::min(shot.cols, shot.rows) / 2.0;
    const double edge = 1.5 * COARSE / halfShort;
    for (int y = 0; y < score.rows; ++y) {
        float* s = score.ptr<float>(y);
        const float* d = drop.ptr<float>(y);
        for (int x = 0; x < score.cols; ++x) {
            const cv::Point2f o = offsets.at<cv::Point2f>(y, x);
            const cv::Point2d p = apply(fromCanvas, {x * COARSE + o.x * sx, y * COARSE + o.y * sy});
            where.at<cv::Point2f>(y, x) = p;
            const double border = std::min({p.x, p.y, shot.cols - 1 - p.x, shot.rows - 1 - p.y}) / halfShort - edge;
            const double ramp = std::min(1.0, border / 0.1);  // negative outside
            s[x] = static_cast<float>(ramp * match.magnification * (0.7 + 0.3 * std::max(0.0, border)) * (1 - 2 * d[x]));
        }
    }

    // Strips overlap by [pad] rows, so that the soft seams don't show where they meet.
    const int pad = 6;
    for (int top = box.y; top < box.y + box.height; top += STRIP) {
        const int bottom = std::min(top + STRIP, box.y + box.height);
        const int from = std::max(0, top - pad), to = std::min(canvas.rows, bottom + pad);
        const cv::Rect area(box.x, from, box.width, to - from);
        // The coarse grid's point (i, j) is canvas pixel (8i, 8j).
        const cv::Matx23d coarse(1.0 / COARSE, 0, double(area.x) / COARSE, 0, 1.0 / COARSE, double(area.y) / COARSE);
        cv::Mat ours, theirs, mask;
        cv::warpAffine(score, ours, coarse, area.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        cv::warpAffine(best_, theirs, coarse, area.size(), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP, cv::BORDER_REPLICATE);
        mask = ours > theirs;
        if (!cv::countNonZero(mask)) continue;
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
    }
    sources_.setTo(++added_, score > best_);
    cv::max(best_, score, best_);
}

}  // namespace scan
