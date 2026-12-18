// The palm timer's first detector, kept as the fallback for when the palm detection network
// cannot be loaded: an open hand beside a face found by android.media.FaceDetector, by color and
// shape. See PalmHeuristic.hpp.

#include "PalmHeuristic.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <climits>
#include <cmath>
#include <vector>

namespace palm {
namespace {

double angleBetween(const cv::Point& s, const cv::Point& f, const cv::Point& e) {
    cv::Point2d a = s - f;
    cv::Point2d b = e - f;
    double denom = std::sqrt(a.dot(a)) * std::sqrt(b.dot(b));
    if (denom < 1e-6) return CV_PI;
    return std::acos(std::clamp(a.dot(b) / denom, -1.0, 1.0));
}

}  // namespace

bool detectOpenPalmHeuristic(const cv::Mat& rgba, float faceL, float faceT, float faceR, float faceB,
                             const std::vector<float>& others, cv::Rect2f& out) {
    if (!(faceR > faceL && faceB > faceT)) return false;
    CV_Assert(rgba.type() == CV_8UC4);
    try {
        cv::Mat rgb;
        cv::cvtColor(rgba, rgb, cv::COLOR_RGBA2RGB);
        const int w = rgb.cols;
        const int h = rgb.rows;
        cv::GaussianBlur(rgb, rgb, cv::Size(5, 5), 0);

        cv::Mat ycrcb;
        cv::cvtColor(rgb, ycrcb, cv::COLOR_RGB2YCrCb);

        cv::Rect face(static_cast<int>(faceL * w), static_cast<int>(faceT * h),
                      static_cast<int>((faceR - faceL) * w), static_cast<int>((faceB - faceT) * h));
        face &= cv::Rect(0, 0, w, h);
        if (face.area() < 16) return false;

        // Calibrate the skin model from the cheeks and nose (below the eyes and brows, above
        // the mouth), the most uniformly skin-colored part of the face box.
        cv::Rect sample(face.x + face.width / 4, face.y + static_cast<int>(face.height * 0.48),
                        std::max(1, face.width / 2), std::max(1, static_cast<int>(face.height * 0.24)));
        sample &= cv::Rect(0, 0, w, h);
        if (sample.area() < 4) return false;
        cv::Scalar mean, stddev;
        cv::meanStdDev(ycrcb(sample), mean, stddev);
        // Palms are usually a little paler/pinker than the face: keep some slack.
        const double crTol = std::max(2.5 * stddev[1], 11.0);
        const double cbTol = std::max(2.5 * stddev[2], 11.0);

        cv::Mat skin;
        cv::inRange(ycrcb,
                    cv::Scalar(std::max(0.0, mean[0] * 0.35), mean[1] - crTol, mean[2] - cbTol),
                    cv::Scalar(255, mean[1] + crTol, mean[2] + cbTol), skin);

        // Remove faces and necks (yours and anyone else's) so they are not mistaken for a hand.
        auto removeFaceAndNeck = [&](const cv::Rect& f) {
            cv::Rect r(f.x - f.width / 6, f.y - f.height / 6, f.width + f.width / 3,
                       static_cast<int>(f.height * 1.9));
            r &= cv::Rect(0, 0, w, h);
            if (r.area() > 0) skin(r).setTo(0);
        };
        removeFaceAndNeck(face);
        for (size_t i = 0; i + 3 < others.size(); i += 4) {
            removeFaceAndNeck(cv::Rect(static_cast<int>(others[i] * w), static_cast<int>(others[i + 1] * h),
                                       static_cast<int>((others[i + 2] - others[i]) * w),
                                       static_cast<int>((others[i + 3] - others[i + 1]) * h)));
        }

        // Scale the clean-up to the face size. Keep the close small: a larger one fills the
        // gaps between fingers that are only slightly apart.
        auto oddKernel = [](int k) { k = std::max(3, k); return k | 1; };
        const int openK = oddKernel(face.width / 36);
        const int closeK = oddKernel(face.width / 20);
        cv::morphologyEx(skin, skin, cv::MORPH_OPEN,
                         cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(openK, openK)));
        cv::morphologyEx(skin, skin, cv::MORPH_CLOSE,
                         cv::getStructuringElement(cv::MORPH_ELLIPSE, cv::Size(closeK, closeK)));

        std::vector<std::vector<cv::Point>> contours;
        cv::findContours(skin, contours, cv::RETR_EXTERNAL, cv::CHAIN_APPROX_SIMPLE);

        const double faceArea = face.area();
        // A hand (wrist to fingertips) is about as long as the face box is tall.
        const int maxHandH = std::max(8, static_cast<int>(1.5 * face.height));
        double bestScore = 0;
        cv::Rect bestBox;

        for (size_t ci = 0; ci < contours.size(); ++ci) {
            if (cv::contourArea(contours[ci]) < 0.3 * faceArea) continue;
            std::vector<cv::Point> contour = contours[ci];
            cv::Rect box = cv::boundingRect(contour);

            // A bare forearm, or arm + shoulder, merges with the hand into one tall blob that
            // failed the size/aspect checks. Fingers point up, so keep only the top of it.
            if (box.height > maxHandH) {
                const cv::Rect top(box.x, box.y, box.width, maxHandH);
                cv::Mat blob = cv::Mat::zeros(top.size(), CV_8UC1);
                cv::drawContours(blob, contours, static_cast<int>(ci), cv::Scalar(255), cv::FILLED,
                                 cv::LINE_8, cv::noArray(), INT_MAX, -top.tl());
                std::vector<std::vector<cv::Point>> parts;
                cv::findContours(blob, parts, cv::RETR_EXTERNAL, cv::CHAIN_APPROX_SIMPLE, top.tl());
                if (parts.empty()) continue;
                contour = *std::max_element(parts.begin(), parts.end(), [](const auto& a, const auto& b) {
                    return cv::contourArea(a) < cv::contourArea(b);
                });
                box = cv::boundingRect(contour);
            }

            const double area = cv::contourArea(contour);
            if (area < 0.3 * faceArea || area > 3.5 * faceArea) continue;
            const double aspect = static_cast<double>(box.height) / std::max(1, box.width);
            if (aspect < 0.6 || aspect > 2.6) continue;

            std::vector<int> hullIdx;
            cv::convexHull(contour, hullIdx, false, false);
            if (hullIdx.size() < 4) continue;
            std::vector<cv::Point> hullPts;
            hullPts.reserve(hullIdx.size());
            for (int i : hullIdx) hullPts.push_back(contour[static_cast<size_t>(i)]);
            const double solidity = area / std::max(1.0, cv::contourArea(hullPts));
            std::sort(hullIdx.begin(), hullIdx.end());
            std::vector<cv::Vec4i> defects;
            cv::convexityDefects(contour, hullIdx, defects);

            // Valleys between fingers (or thumb and index finger). Widely spread fingers give
            // several deep, narrow ones; a relaxed open hand gives shallower ones, usually at
            // least the thumb's.
            int gaps = 0;
            int deepGaps = 0;
            const double minDepth = std::max(2.0, 0.07 * box.height);
            for (const auto& d : defects) {
                const cv::Point& s = contour[d[0]];
                const cv::Point& e = contour[d[1]];
                const cv::Point& f = contour[d[2]];
                const double depth = d[3] / 256.0;
                if (depth < minDepth) continue;
                const double angle = angleBetween(s, f, e);
                if (angle > CV_PI * 0.6) continue;
                // Fingers point upward: the valley lies below both tips.
                if (f.y < std::min(s.y, e.y)) continue;
                gaps++;
                if (depth >= 0.15 * box.height && angle <= CV_PI * 0.5) deepGaps++;
            }

            // Without spread fingers the shape alone is weaker evidence, so also require the
            // pose: held beside the head (from above it to about chin height), fully in view
            // (blobs running into the crop edge are usually background), and not a perfectly
            // convex block (walls, door frames).
            const double cy = box.y + box.height * 0.5;
            const bool atHeadHeight = cy >= face.y - 1.6 * face.height && cy <= face.y + 1.3 * face.height;
            const bool inside = box.x > 1 && box.y > 1 && box.x + box.width < w - 1 &&
                                box.y + box.height < h - 1;
            const bool posed = atHeadHeight && inside && solidity <= 0.97;

            double score = 0;
            if (deepGaps >= 3) {
                score = 3.0 + deepGaps;                        // fingers spread wide
            } else if (posed && gaps >= 1 && solidity >= 0.7 && aspect >= 1.0) {
                score = 2.0 + 0.3 * gaps + solidity;           // relaxed open hand
            } else if (posed && gaps == 0 && solidity >= 0.85 && aspect >= 1.25 && aspect <= 2.4 &&
                       area >= 0.45 * faceArea && area <= 2.5 * faceArea) {
                score = 1.0 + solidity;                        // fingers and thumb together
            }
            if (score > bestScore) {
                bestScore = score;
                bestBox = box;
            }
        }

        if (bestBox.area() == 0) return false;
        out = cv::Rect2f(static_cast<float>(bestBox.x) / w, static_cast<float>(bestBox.y) / h,
                         static_cast<float>(bestBox.width) / w, static_cast<float>(bestBox.height) / h);
        return true;
    } catch (const cv::Exception&) {
        return false;
    }
}

}  // namespace palm
