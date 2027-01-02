// Host test of Page Scan's multi-shot mode (ScanMosaic.cpp). Photographs the pages drawn by
// make_pages.py with a simulated phone (pinhole camera, curled paper, uneven light, soft lens,
// noise): one 12 MP photo of the whole page, then close-ups, matches and merges them as the app
// does, and compares the result with the page itself. Every scene also gives the same numbers for
// the single photo, because beating it is the point. Fails when
//   - a usable close-up is refused, or one of another page, a blurred or a distant one is taken,
//   - close-ups are lined up worse than the limit of the scene,
//   - the merged page is less like the real one than the single photo, there or along the seams.
// Usage: scan_mosaic <folder with the pages> <out prefix>
#include "ScanEngine.hpp"
#include "ScanMosaic.hpp"

#include <opencv2/calib3d.hpp>
#include <opencv2/imgproc.hpp>

#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

namespace {

constexpr double PAGE_W = 210;  // mm
const cv::Size PHOTO(3072, 4096);
constexpr double FOCAL = 0.72 * 4096;  // a phone's main camera

cv::Mat readPpm(const std::string& path) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return {};
    int w, h, most;
    cv::Mat img;
    if (std::fscanf(f, "P6 %d %d %d", &w, &h, &most) == 3) {
        std::fgetc(f);
        img.create(h, w, CV_8UC3);
        if (std::fread(img.data, 1, img.total() * 3, f) != img.total() * 3) img.release();
    }
    std::fclose(f);
    return img;
}

void writePpm(const std::string& path, const cv::Mat& rgba) {
    cv::Mat rgb;
    cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
    FILE* f = std::fopen(path.c_str(), "wb");
    if (!f) return;
    std::fprintf(f, "P6\n%d %d\n255\n", rgb.cols, rgb.rows);
    std::fwrite(rgb.data, 1, rgb.total() * 3, f);
    std::fclose(f);
}

/** Where the phone is and how it is held. Lengths in mm on the page, angles in degrees. */
struct View {
    double x, y, distance, tiltX = 0, tiltY = 0, roll = 0;
    double blur = 0.8;     // of the lens, or a shaken photo, in pixels
    double light = 1;      // exposure
    double lightTurn = 0;  // where the light falls from, degrees
    double shadow = 0;     // the phone's own, across the photo
    bool finger = false;   // in the picture
    double color = 1;      // saturation: each zoom and exposure gets its own colors from a phone
    double lift = 1;       // how much of the folds' height: a leaflet moves when it is touched
    double glare = 0;      // glossy paper: a bright reflection near the middle of the photo ...
    double lampX = -1, lampY = -1;  // ... or at this place of the page, mm
};

struct Paper {
    cv::Mat image;    // RGB
    double curl = 0;  // height of the bulge in the middle, mm
    // A folded leaflet, opened: how high the left edge, both folds and the right edge lie, mm.
    std::array<double, 4> folds{};
    bool wood = false;  // on a wooden table, not a plain one
    bool bent() const { return curl > 0 || folds != std::array<double, 4>{}; }
    double tall() const { return PAGE_W * image.rows / image.cols; }
    double heightAt(double x) const {
        const double t = std::clamp(x / PAGE_W, 0.0, 1.0) * 3;
        const int panel = std::min(2, int(t));
        return curl * std::sin(CV_PI * t / 3) + folds[panel] + (folds[panel + 1] - folds[panel]) * (t - panel);
    }
};

class Camera {
public:
    explicit Camera(const View& v) {
        const double a = v.tiltX * CV_PI / 180, b = v.tiltY * CV_PI / 180, c = v.roll * CV_PI / 180;
        const cv::Matx33d rx(1, 0, 0, 0, std::cos(a), -std::sin(a), 0, std::sin(a), std::cos(a));
        const cv::Matx33d ry(std::cos(b), 0, std::sin(b), 0, 1, 0, -std::sin(b), 0, std::cos(b));
        const cv::Matx33d rz(std::cos(c), -std::sin(c), 0, std::sin(c), std::cos(c), 0, 0, 0, 1);
        r_ = rx * ry * rz;
        // Looks at (x, y) from [distance] away; z points into the table.
        eye_ = cv::Vec3d(v.x, v.y, 0) - r_ * cv::Vec3d(0, 0, v.distance);
        f_ = FOCAL;
        size_ = PHOTO;
    }
    cv::Size size() const { return size_; }
    cv::Point2d project(cv::Point2d page, const Paper& paper) const {
        const cv::Vec3d p = r_.t() * (cv::Vec3d(page.x, page.y, -paper.heightAt(page.x)) - eye_);
        return {f_ * p[0] / p[2] + size_.width / 2.0, f_ * p[1] / p[2] + size_.height / 2.0};
    }
    cv::Point2d onPage(double u, double v, const Paper& paper) const {
        const cv::Vec3d d = r_ * cv::Vec3d((u - size_.width / 2.0) / f_, (v - size_.height / 2.0) / f_, 1);
        double z = 0;
        cv::Point2d p;
        for (int i = 0; i < (paper.bent() ? 8 : 1); ++i) {
            const double t = (z - eye_[2]) / d[2];
            p = {eye_[0] + t * d[0], eye_[1] + t * d[1]};
            z = -paper.heightAt(p.x);
        }
        return p;
    }

private:
    cv::Matx33d r_;
    cv::Vec3d eye_;
    double f_;
    cv::Size size_;
};

/** Wood grain, 5 pixels per mm. */
cv::Mat makeWood() {
    cv::Mat grain(600, 2600, CV_32F), knots(40, 60, CV_32F), wood(2600, 2600, CV_8UC3);
    cv::RNG rng(3);
    rng.fill(grain, cv::RNG::NORMAL, 0, 1);
    cv::GaussianBlur(grain, grain, {}, 1.5, 25);
    cv::normalize(grain, grain, -1, 1, cv::NORM_MINMAX);
    cv::resize(grain, grain, wood.size(), 0, 0, cv::INTER_CUBIC);
    rng.fill(knots, cv::RNG::UNIFORM, -1, 1);
    cv::resize(knots, knots, wood.size(), 0, 0, cv::INTER_CUBIC);
    for (int y = 0; y < wood.rows; ++y) for (int x = 0; x < wood.cols; ++x) {
        const double v = 1 + 0.9 * grain.at<float>(y, x) + 0.12 * knots.at<float>(y, x);
        wood.at<cv::Vec3b>(y, x) = {cv::saturate_cast<uchar>(92 * v), cv::saturate_cast<uchar>(58 * v), cv::saturate_cast<uchar>(36 * v)};
    }
    return wood;
}

Paper asSeen(Paper paper, const View& view) {
    for (double& h : paper.folds) h *= view.lift;
    return paper;
}

cv::Mat photograph(const Paper& lying, const View& view, cv::RNG& rng) {
    const Paper paper = asSeen(lying, view);
    const Camera camera(view);
    const cv::Size size = camera.size();
    const double perMm = paper.image.cols / PAGE_W;
    cv::Mat mapX(size, CV_32F), mapY(size, CV_32F);
    for (int y = 0; y < size.height; ++y) {
        for (int x = 0; x < size.width; ++x) {
            const cv::Point2d p = camera.onPage(x, y, paper);
            mapX.at<float>(y, x) = static_cast<float>(p.x * perMm - 0.5);
            mapY.at<float>(y, x) = static_cast<float>(p.y * perMm - 0.5);
        }
    }
    // The page's detail a photo pixel can't hold is averaged, as a sensor does.
    const double footprint = view.distance / FOCAL * perMm;
    cv::Mat source = paper.image, photo;
    if (footprint > 1) cv::GaussianBlur(source, source, {}, 0.4 * footprint);
    cv::remap(source, photo, mapX, mapY, cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar(92, 70, 48));
    if (paper.wood) {
        // A table with a grain as strong as print, flat below a page whose edges may be lifted.
        static const cv::Mat wood = makeWood();
        const Paper flat{paper.image};
        cv::Mat x(size, CV_32F), y(size, CV_32F), table, off(size, CV_8U);
        for (int r = 0; r < size.height; ++r) {
            for (int c = 0; c < size.width; ++c) {
                const cv::Point2d p = camera.onPage(c, r, flat);
                x.at<float>(r, c) = static_cast<float>((p.x + 150) * 5);
                y.at<float>(r, c) = static_cast<float>((p.y + 150) * 5);
                const float a = mapX.at<float>(r, c), b = mapY.at<float>(r, c);
                off.at<uchar>(r, c) = a < 0 || b < 0 || a > paper.image.cols - 1 || b > paper.image.rows - 1 ? 255 : 0;
            }
        }
        cv::remap(wood, table, x, y, cv::INTER_LINEAR, cv::BORDER_REFLECT);
        table.copyTo(photo, off);
    }
    cv::GaussianBlur(photo, photo, {}, view.blur);
    if (view.finger) cv::ellipse(photo, {size.width / 5, size.height}, {size.width / 9, size.height / 3}, 15, 0, 360, cv::Scalar(205, 150, 125), cv::FILLED, cv::LINE_AA);

    cv::Mat f, noise(size, CV_32FC3);
    photo.convertTo(f, CV_32F, 1 / 255.0);
    const double a = view.lightTurn * CV_PI / 180;
    for (int y = 0; y < size.height; ++y) {
        auto* p = f.ptr<cv::Vec3f>(y);
        for (int x = 0; x < size.width; ++x) {
            const double u = double(x) / size.width - 0.5, v = double(y) / size.height - 0.5;
            double light = view.light * (0.8 + 0.35 * (u * std::cos(a) + v * std::sin(a)));
            light *= 1 - view.shadow / (1 + std::exp((u - 0.1 + 0.3 * v) * 25));
            if (view.color != 1) {
                const float gray = 0.3f * p[x][0] + 0.59f * p[x][1] + 0.11f * p[x][2];
                for (int c = 0; c < 3; ++c) p[x][c] = std::max(0.f, gray + float(view.color) * (p[x][c] - gray));
            }
            const double shine = view.lampX >= 0 ? 0 : view.glare * std::exp(-((u - 0.1) * (u - 0.1) + v * v) / 0.03);
            p[x] = {float(p[x][0] * light * 1.03 + shine), float(p[x][1] * light + shine), float(p[x][2] * light * 0.93 + shine)};
        }
    }
    rng.fill(noise, cv::RNG::NORMAL, 0, 0.012);
    f += noise;
    if (view.lampX >= 0) {
        // A lamp in grainy gloss: speckled light on top of the print, black ink turns gray.
        const cv::Point2d at = camera.project({view.lampX, view.lampY}, paper);
        const double wide = 14 * FOCAL / view.distance;
        cv::Mat grain(size, CV_32F);
        rng.fill(grain, cv::RNG::NORMAL, 0, 1);
        cv::GaussianBlur(grain, grain, {}, 1.5);
        for (int y = 0; y < size.height; ++y) for (int x = 0; x < size.width; ++x) {
            const double dx = (x - at.x) / (1.6 * wide), dy = (y - at.y) / wide;
            const double shine = view.glare * std::exp(-(dx * dx + dy * dy) / 2) * std::max(0.3, 1 + 1.0 * grain.at<float>(y, x));
            f.at<cv::Vec3f>(y, x) += cv::Vec3f::all(float(shine));
        }
    }
    f.convertTo(photo, CV_8U, 255);
    cv::cvtColor(photo, photo, cv::COLOR_RGB2RGBA);
    return photo;
}

/** The page as [image] shows it, straightened with the true camera, at the page image's own size. */
cv::Mat straighten(const cv::Mat& image, const Paper& paper, const Camera& camera, bool color = false) {
    const cv::Size size = paper.image.size();
    const double perMm = size.width / PAGE_W;
    const double s = double(image.cols) / camera.size().width;
    cv::Mat mapX(size, CV_32F), mapY(size, CV_32F), out, gray;
    for (int y = 0; y < size.height; ++y) {
        for (int x = 0; x < size.width; ++x) {
            const cv::Point2d p = camera.project({(x + 0.5) / perMm, (y + 0.5) / perMm}, paper);
            mapX.at<float>(y, x) = static_cast<float>((p.x + 0.5) * s - 0.5);
            mapY.at<float>(y, x) = static_cast<float>((p.y + 0.5) * s - 0.5);
        }
    }
    if (color) gray = image; else cv::cvtColor(image, gray, cv::COLOR_RGBA2GRAY);
    cv::remap(gray, out, mapX, mapY, cv::INTER_LINEAR);
    return out;
}

double median(std::vector<double> v) {
    if (v.empty()) return NAN;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

double percentile(std::vector<double> v, double share) {
    if (v.empty()) return NAN;
    std::sort(v.begin(), v.end());
    return v[std::min(v.size() - 1, size_t(share * v.size()))];
}

bool check(bool ok, const char* what, double value, int& failures) {
    std::printf("  %-58s %8.3f  %s\n", what, value, ok ? "ok" : "FAIL");
    if (!ok) ++failures;
    return ok;
}

const char* NAMES[] = {"matched", "no match", "blurred", "too far"};

struct Scene {
    std::string name;
    Paper paper;
    View whole;
    std::vector<View> closeUps;
    double limit = 1.0;      // 95 % of the points lined up this well, pixels of the first photo
    int refusedAllowed = 0;  // blank parts can't be matched
    double colors = 1;       // room in the color limits: a reflection hides the real ones
    bool soft = false;       // no finer detail to win: the page is a scan itself, or the close-ups are a little soft
};

/** Close-ups in [cols] x [rows] over [area] (mm), held a little differently each time. */
std::vector<View> tour(cv::Rect2d area, int cols, int rows, double distance, cv::RNG& rng, double tilt = 6, double roll = 5) {
    std::vector<View> v;
    for (int r = 0; r < rows; ++r) {
        for (int c = 0; c < cols; ++c) {
            View w{area.x + (c + 0.5) * area.width / cols + rng.uniform(-4.0, 4.0), area.y + (r + 0.5) * area.height / rows + rng.uniform(-4.0, 4.0),
                   distance * rng.uniform(0.92, 1.08)};
            w.tiltX = rng.uniform(-tilt, tilt);
            w.tiltY = rng.uniform(-tilt, tilt);
            w.roll = rng.uniform(-roll, roll);
            w.light = rng.uniform(0.8, 1.15);
            w.lightTurn = rng.uniform(0.0, 360.0);
            v.push_back(w);
        }
    }
    return v;
}

void run(const Scene& scene, const std::string& out, int& failures) {
    std::printf("%s\n", scene.name.c_str());
    cv::RNG rng(7);
    const Camera camera(scene.whole);
    if (const char* seed = std::getenv("SCAN_SEED")) rng = cv::RNG(std::atoi(seed));
    const cv::Mat map = photograph(scene.paper, scene.whole, rng);
    std::vector<scan::ShotMatch> matches;
    std::vector<cv::Mat> shots;
    std::vector<double> errors, magnifications;
    double matchMs = 0;
    int refused = 0;
    for (const View& v : scene.closeUps) {
        const cv::Mat shot = photograph(scene.paper, v, rng);
        const auto t0 = std::chrono::steady_clock::now();
        const scan::ShotMatch m = scan::matchShot(map, shot);
        matchMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
        if (m.verdict != scan::MATCHED) {
            std::printf("  close-up at %.0f,%.0f refused: %s (agreement %.2f, x%.2f)\n", v.x, v.y, NAMES[m.verdict], m.agreement, m.magnification);
            ++refused;
            continue;
        }
        // Where the match puts points of the page, against where the first photo has them.
        const Camera there(v);
        std::vector<double> own;
        for (int cell = 0; cell < scan::GRID_COLS * scan::GRID_ROWS; ++cell) {
            if (m.cells[cell] != scan::COVERED) continue;
            const cv::Point2d at((cell % scan::GRID_COLS + 0.5) * map.cols / scan::GRID_COLS, (cell / scan::GRID_COLS + 0.5) * map.rows / scan::GRID_ROWS);
            const cv::Point2d page = camera.onPage(at.x, at.y, scene.paper);
            if (page.x < 0 || page.y < 0 || page.x > PAGE_W || page.y > scene.paper.tall()) continue;
            const cv::Point2d p = there.project(page, asSeen(scene.paper, v));
            const cv::Vec3d h = m.toMap * cv::Vec3d(p.x, p.y, 1);
            own.push_back(cv::norm(cv::Point2d(h[0] / h[2], h[1] / h[2]) - cv::Point2d(m.offsets[cell]) - at));
        }
        errors.insert(errors.end(), own.begin(), own.end());
        magnifications.push_back(m.magnification);
        std::printf("  close-up at %.0f,%.0f: agreement %.3f, 95 %% within %.2f px\n", v.x, v.y, m.agreement, percentile(own, 0.95));
        matches.push_back(m);
        shots.push_back(shot);
    }
    check(refused <= scene.refusedAllowed, "close-ups refused", refused, failures);
    if (shots.empty()) return;
    std::printf("  %-58s %8.2f\n", "magnification of the close-ups", median(magnifications));
    std::printf("  %-58s %8.2f\n", "median alignment error (px of the first photo)", median(errors));
    check(percentile(errors, 0.95) < scene.limit, "95 % of it", percentile(errors, 0.95), failures);

    const double scale = std::min(2.0, std::max(1.0, median(magnifications)));
    cv::Mat canvas(cvRound(map.rows * scale), cvRound(map.cols * scale), CV_8UC4);
    const auto t0 = std::chrono::steady_clock::now();
    scan::Mosaic mosaic(map, canvas);
    for (size_t i = 0; i < shots.size(); ++i) mosaic.add(map, canvas, shots[i], matches[i]);
    const double mergeMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();

    // Against the page itself, in 8 mm squares: how alike the print is (correlation, so light and
    // paper color don't count), each square lined up by itself.
    const cv::Mat one = straighten(map, scene.paper, camera), merged = straighten(canvas, scene.paper, camera);
    cv::Mat truth;
    cv::cvtColor(scene.paper.image, truth, cv::COLOR_RGB2GRAY);
    const double perMm = truth.cols / PAGE_W;
    const int side = cvRound(8 * perMm), reach = cvRound(0.5 * perMm);
    std::vector<double> single, covered, before, seams;
    for (int y = reach; y + side + reach < truth.rows; y += side) {
        for (int x = reach; x + side + reach < truth.cols; x += side) {
            const cv::Rect inner(x, y, side, side), outer(x - reach, y - reach, side + 2 * reach, side + 2 * reach);
            cv::Scalar mean, dev;
            cv::meanStdDev(truth(inner), mean, dev);
            if (dev[0] < 12) continue;
            // Which shots the square came from.
            int least = 255, most = 0;
            for (int j = 0; j <= 8; ++j) for (int i = 0; i <= 8; ++i) {
                const cv::Point2d p = camera.project({(x + i * side / 8.0) / perMm, (y + j * side / 8.0) / perMm}, scene.paper);
                const int cx = cvRound(p.x * scale / 8), cy = cvRound(p.y * scale / 8);
                if (cx < 0 || cy < 0 || cx >= mosaic.sources().cols || cy >= mosaic.sources().rows) continue;
                const int s = mosaic.sources().at<uchar>(cy, cx);
                least = std::min(least, s);
                most = std::max(most, s);
            }
            if (most == 0) continue;
            const auto like = [&](const cv::Mat& img) {
                cv::Mat r;
                cv::matchTemplate(img(outer), truth(inner), r, cv::TM_CCOEFF_NORMED);
                double best;
                cv::minMaxLoc(r, nullptr, &best);
                return best;
            };
            const double a = like(one), b = like(merged);
            single.push_back(a);
            (least == most ? covered : seams).push_back(b);
            if (least != most) before.push_back(a);
        }
    }
    std::printf("  %-58s %8.3f\n", "single photo: likeness to the page (median)", median(single));
    // Large print is nearly right in the single photo already: then a tenth of what is missing.
    const auto enough = [&](double alone, double most) { return alone + (scene.soft ? -0.003 : std::min(most, 0.1 * (1 - alone))); };
    check(median(covered) > enough(median(single), 0.01), "merged: likeness inside the close-ups", median(covered), failures);
    if (seams.size() > 5) {
        // Where the single photo is nearly right, a seam only must not harm.
        check(median(seams) > (median(before) > 0.99 ? median(before) - 0.002 : enough(median(before), 0.005)), "merged: likeness along the seams", median(seams), failures);
        // Torn letters are few, so the median doesn't show them.
        int torn = 0;
        for (size_t i = 0; i < seams.size(); ++i) torn += seams[i] < before[i] - 0.04;
        check(torn <= int(seams.size()) / 100, "squares along the seams clearly worse than the single photo", torn, failures);
    }
    // Light: paper beside a seam must not step. Taken as the merged page's paper against the map's.
    cv::Mat smallMap, smallMerged, a, b;
    cv::resize(map, smallMap, {384, 512}, 0, 0, cv::INTER_AREA);
    cv::resize(canvas, smallMerged, {384, 512}, 0, 0, cv::INTER_AREA);
    cv::cvtColor(smallMap, a, cv::COLOR_RGBA2GRAY);
    cv::cvtColor(smallMerged, b, cv::COLOR_RGBA2GRAY);
    cv::GaussianBlur(a, a, {}, 3);
    cv::GaussianBlur(b, b, {}, 3);
    cv::Mat difference;
    cv::absdiff(a, b, difference);
    // Under the lamp the merged page is meant to differ from the first photo.
    const bool lamp = scene.whole.lampX >= 0;
    if (lamp) {
        const cv::Point2d at = camera.project({scene.whole.lampX, scene.whole.lampY}, scene.paper);
        cv::ellipse(difference, cv::Point2d(at.x * 384 / map.cols, at.y * 512 / map.rows), {80, 70}, 0, 0, 360, 0, cv::FILLED);
    }
    std::vector<double> steps(difference.begin<uchar>(), difference.end<uchar>());
    check(percentile(steps, 0.99) <= 10, "light: 99 % of the merged picture within (of 255)", percentile(steps, 0.99), failures);
    // Color: a picture or a colored bar must not change where the shots meet. Finer than the light,
    // on the page alone and for each color by itself. The merged page is written as it is saved.
    {
        cv::Mat x = straighten(map, scene.paper, camera, true), y = straighten(canvas, scene.paper, camera, true), look = y.clone(), d;
        scan::applyLook(look, scan::ENHANCED);
        writePpm(out + "_" + scene.name + "_auto.ppm", look);
        cv::resize(x, x, cv::Size(), 0.25, 0.25, cv::INTER_AREA);
        cv::resize(y, y, cv::Size(), 0.25, 0.25, cv::INTER_AREA);
        cv::GaussianBlur(x, x, {}, 3);
        cv::GaussianBlur(y, y, {}, 3);
        cv::absdiff(x, y, d);
        if (lamp) cv::ellipse(d, cv::Point2d(scene.whole.lampX * perMm / 4, scene.whole.lampY * perMm / 4), cv::Size(cvRound(55 * perMm / 4), cvRound(45 * perMm / 4)), 0, 0, 360, cv::Scalar::all(0), cv::FILLED);
        d = d.reshape(1);
        std::vector<double> off(d.begin<uchar>(), d.end<uchar>());
        check(percentile(off, 0.99) <= 8 * scene.colors, "color: 99 % of the page within (of 255)", percentile(off, 0.99), failures);
        check(percentile(off, 0.999) <= 16 * scene.colors, "color: 99.9 % of the page within (of 255)", percentile(off, 0.999), failures);
    }
    // Ink that a reflection turned gray in one photo but not in the others.
    if (scene.whole.lampX >= 0) {
        const auto grayInk = [&](const cv::Mat& photo) {
            const cv::Mat page = straighten(photo, scene.paper, camera);
            cv::Mat solid;
            cv::erode(truth < 60, solid, cv::getStructuringElement(cv::MORPH_RECT, {5, 5}));
            const cv::Rect near = cv::Rect(cvRound((scene.whole.lampX - 25) * perMm), 0, cvRound(50 * perMm), cvRound((scene.whole.lampY + 20) * perMm)) & cv::Rect(0, 0, truth.cols, truth.rows);
            return double(cv::countNonZero((page(near) > 75) & solid(near))) / std::max(1, cv::countNonZero(solid(near))) * 100;
        };
        std::printf("  %-58s %8.1f\n", "ink turned gray by the lamp in the first photo (%)", grayInk(map));
        check(grayInk(canvas) < 3, "ink still gray in the merged page (%)", grayInk(canvas), failures);
    }
    std::printf("  match %.0f ms per close-up, merge %.0f ms for %zu into %.0f MP\n", matchMs / scene.closeUps.size(), mergeMs, shots.size(), canvas.total() / 1e6);

    std::string file = scene.name;
    for (char& c : file) if (c == ' ' || c == ',') c = '_';
    writePpm(out + "_" + file + ".ppm", canvas);
    writePpm(out + "_" + file + "_single.ppm", map);
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::fprintf(stderr, "usage: %s <folder with the pages> <out prefix> [scene]\n", argv[0]);
        return 2;
    }
    const std::string pages = std::string(argv[1]) + "/", out = argv[2], only = argc > 3 ? argv[3] : "";
    const auto page = [&](const char* name, double curl = 0) { return Paper{readPpm(pages + name + ".ppm"), curl}; };
    if (page("dense").image.empty()) {
        std::fprintf(stderr, "no pages in %s\n", pages.c_str());
        return 2;
    }
    int failures = 0;
    cv::RNG rng(11);
    View whole{105, 148, 265, 3, -4, 1};
    const cv::Rect2d all(15, 10, 180, 277);

    std::vector<Scene> scenes;
    scenes.push_back({"dense text", page("dense"), whole, tour(all, 2, 3, 135, rng)});
    scenes.push_back({"dense text, three times as close", page("dense"), whole, tour({15, 25, 180, 130}, 3, 2, 90, rng)});
    scenes.push_back({"table", page("table"), whole, tour(all, 2, 3, 135, rng)});
    scenes.push_back({"same rows", page("rows"), whole, tour(all, 2, 3, 135, rng)});
    scenes.push_back({"wide margins", page("letter"), whole, tour(all, 2, 3, 135, rng), 1.0, 2});
    scenes.push_back({"slightly curled", page("dense", 3), whole, tour(all, 2, 3, 135, rng), 4.0});
    scenes.push_back({"curled", page("dense", 8), whole, tour(all, 2, 3, 135, rng), 5.0});
    {
        Scene s{"uneven light", page("dense"), whole, tour(all, 2, 3, 135, rng)};
        s.whole.shadow = 0.35;
        for (size_t i = 0; i < s.closeUps.size(); ++i) { s.closeUps[i].shadow = i % 2 ? 0.5 : 0; s.closeUps[i].light = i % 3 ? 1.1 : 0.6; }
        scenes.push_back(s);
    }
    scenes.push_back({"tilted and turned", page("dense"), {105, 148, 290, 12, -10, 8}, tour(all, 2, 3, 140, rng, 18, 25)});
    {
        Scene s{"held sideways", page("table"), whole, tour(all, 1, 3, 150, rng)};
        for (View& v : s.closeUps) v.roll += 90;
        scenes.push_back(s);
    }
    {
        Scene s{"finger in the picture", page("dense"), whole, tour(all, 2, 3, 135, rng)};
        for (View& v : s.closeUps) v.finger = true;
        scenes.push_back(s);
    }
    // A glossy leaflet with two folds, as in the first test on a phone: three flat parts that each
    // lean their own way, each close-up with its own colors.
    for (const char* name : {"leaflet", "private"}) {
        const Paper leaflet{readPpm(pages + name + ".ppm"), 0, {12, 0, 2, 16}, true};
        if (leaflet.image.empty()) continue;  // private: a real scan, never in the repository
        const double tall = leaflet.tall();
        Scene s{std::string(name) + ", folded", leaflet, {105, tall / 2, 265, 4, -3, 1}, tour({10, 5, 190, tall - 10}, 3, 2, 135, rng), 5.0, 0, 1, std::string(name) == "private"};
        int i = 0;
        for (View& v : s.closeUps) { v.color = i++ % 2 ? 1.25 : 0.85; }
        scenes.push_back(s);
        s.name = std::string(name) + ", folded, shiny";
        s.whole.glare = 0.25;
        s.colors = 1.5;
        for (View& v : s.closeUps) v.glare = 0.3;
        scenes.push_back(s);
        // The phone's first test: held upright, so each shot shows two of the three parts and the table.
        s.name = std::string(name) + ", folded, half at a time";
        s.whole.glare = 0;
        s.colors = 1;
        s.closeUps = {{50, tall * 0.55, 175, 3, 5, 1}, {165, tall * 0.55, 165, -4, 3, -2}, {55, tall * 0.4, 170, 5, -4, 2}, {150, tall * 0.35, 170, -3, -6, 1}};
        i = 0;
        for (View& v : s.closeUps) { v.color = i++ % 2 ? 1.25 : 0.85; }
        scenes.push_back(s);
    }
    {
        const Paper leaflet{readPpm(pages + "leaflet.ppm"), 0, {18, 0, 0, 22}, true};
        const double tall = leaflet.tall();
        // The phone's second test: a lamp on the middle heading in the first photo, elsewhere in the
        // close-ups, and in one of them on the same heading again.
        Scene lamp{"leaflet, lamp on a heading", {leaflet.image, 0, {12, 0, 2, 16}, true}, {105, tall / 2, 265, 4, -3, 1}, {{50, tall * 0.55, 175, 3, 5, 1}, {165, tall * 0.55, 165, -4, 3, -2}, {55, tall * 0.4, 170, 5, -4, 2}, {150, tall * 0.35, 170, -3, -6, 1}}, 5.0};
        lamp.colors = 1.5;
        lamp.soft = true;  // the lamp's grain is somewhere in every close-up
        lamp.whole.glare = 0.45; lamp.whole.lampX = 104; lamp.whole.lampY = 11;
        const cv::Point2d lamps[] = {{104, 11}, {165, 60}, {30, 80}, {150, 120}};
        for (int i = 0; i < 4; ++i) { lamp.closeUps[i].glare = 0.45; lamp.closeUps[i].lampX = lamps[i].x; lamp.closeUps[i].lampY = lamps[i].y; }
        scenes.push_back(lamp);
        Scene s{"leaflet, steep and moving", leaflet, {105, tall / 2, 265, 4, -3, 1}, tour({10, 5, 190, tall - 10}, 3, 2, 150, rng), 6.0, 0, 1, true};
        int i = 0;
        for (View& v : s.closeUps) { v.lift = 0.75 + 0.1 * (i % 4); v.blur = i % 2 ? 1.1 : 0.8; v.color = i++ % 2 ? 1.25 : 0.85; }
        scenes.push_back(s);
    }
    for (const Scene& s : scenes) if (only.empty() || s.name.find(only) != std::string::npos) run(s, out, failures);

    if (only.empty() || only == "refused") {
        std::printf("close-ups that must be refused\n");
        const auto refuse = [&](const char* what, const Paper& mapPage, const Paper& shotPage, const View& v, int wanted) {
            cv::RNG r(5);
            const scan::ShotMatch m = scan::matchShot(photograph(mapPage, whole, r), photograph(shotPage, v, r));
            const bool ok = wanted < 0 ? m.verdict != scan::MATCHED : m.verdict == wanted;
            check(ok, (std::string(what) + ": " + NAMES[m.verdict]).c_str(), m.agreement, failures);
        };
        for (const double y : {60.0, 150.0, 235.0}) {
            const View close{70, y, 135, 3, 4, 2};
            refuse("another text page", page("dense"), page("dense2"), close, scan::NO_MATCH);
            refuse("the same form filled in differently", page("table"), page("table2"), close, scan::NO_MATCH);
            refuse("a table instead of the text", page("dense"), page("table"), close, scan::NO_MATCH);
        }
        View v{70, 150, 135, 3, 4, 2};
        refuse("blank paper", page("letter"), page("letter"), {100, 245, 100}, scan::NO_MATCH);
        v.blur = 9;
        refuse("shaken", page("dense"), page("dense"), v, -1);
        v.blur = 3.5;
        refuse("a little shaken", page("dense"), page("dense"), v, scan::BLURRED);
        refuse("from as far as the first photo", page("dense"), page("dense"), {100, 150, 262, 2, 2, 1}, scan::TOO_FAR);
    }
    std::printf(failures ? "%d check(s) failed\n" : "all checks passed\n", failures);
    return failures ? 1 : 0;
}
