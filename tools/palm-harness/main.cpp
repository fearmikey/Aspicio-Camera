// Desktop harness for the palm timer's detectors (see README.md). For one frame (binary PPM,
// already shrunk to the app's analysis size) and the faces found in it, it runs:
//   * "old": the skin-color heuristic (PalmHeuristic.cpp) the way GestureAnalyzer called it:
//     only with a face, on a crop of +-4 face widths / 2.5 face heights around it, scaled so the
//     face is ~110 px wide (at most 640 px);
//   * "new": the palm detection network (PalmDetector.cpp) on the regions GestureAnalyzer now
//     passes (PalmRegions.kt: the whole frame, plus a square around a small face), with the
//     open-hand check;
//   * with a hand landmark model (HAND_MODEL): MediaPipe's hand landmark network
//     (HandLandmarks.cpp) on every palm (in pixels: 21 landmarks x, y, z, presence, handedness and
//     the time per hand), which palm.py judges with its mirror of HandPose.kt.
// and prints one JSON line with both results, every palm's measurements and the timings.
//
//   palm_bench <model.onnx> <frame.ppm> [face l,t,r,b (normalized) ...]
// Environment: PALM_REPS (timing repetitions, default 5), PALM_MIN_SCORE (default 0.5),
// HAND_MODEL (hand landmark ONNX file; no landmarks without it), HAND_MAX (palms per frame given
// landmarks, best first, default 4; the app checks at most 2, palm.py picks them).
#include "HandLandmarks.hpp"
#include "PalmDetector.hpp"
#include "PalmHeuristic.hpp"

#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <iterator>
#include <sstream>
#include <string>
#include <vector>

namespace {

cv::Mat readPpm(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    std::string magic;
    int w = 0, h = 0, maxv = 0;
    in >> magic >> w >> h >> maxv;
    in.get();
    if (magic != "P6" || w <= 0 || h <= 0 || maxv != 255) return {};
    cv::Mat rgb(h, w, CV_8UC3);
    in.read(reinterpret_cast<char*>(rgb.data), static_cast<std::streamsize>(rgb.total() * 3));
    cv::Mat rgba;
    cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
    return rgba;
}

double msSince(std::chrono::steady_clock::time_point t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

// GestureAnalyzer.findPalm before this change.
bool oldDetector(const cv::Mat& frame, const std::vector<cv::Rect2f>& faces, cv::Rect2f& out) {
    if (faces.empty()) return false;
    const cv::Rect2f face = faces[0];
    const float fw = face.width, fh = face.height;
    cv::Rect2f roi(face.x - 4 * fw, face.y - 2.5f * fh, fw * 9, fh * 6);
    roi &= cv::Rect2f(0, 0, 1, 1);
    const cv::Rect px(cvRound(roi.x * frame.cols), cvRound(roi.y * frame.rows), cvRound(roi.width * frame.cols),
                      cvRound(roi.height * frame.rows));
    const cv::Rect clipped = px & cv::Rect(0, 0, frame.cols, frame.rows);
    if (clipped.width < 16 || clipped.height < 16) return false;
    const float facePx = fw * frame.cols;
    if (facePx < 4) return false;
    const float scale = std::min({1.f, 110.f / facePx, 640.f / std::max(clipped.width, clipped.height)});
    cv::Mat crop;
    cv::resize(frame(clipped), crop, cv::Size(std::max(1, cvRound(clipped.width * scale)), std::max(1, cvRound(clipped.height * scale))),
               0, 0, cv::INTER_LINEAR);
    const cv::Rect2f area(static_cast<float>(clipped.x) / frame.cols, static_cast<float>(clipped.y) / frame.rows,
                          static_cast<float>(clipped.width) / frame.cols, static_cast<float>(clipped.height) / frame.rows);
    auto inCrop = [&](const cv::Rect2f& r) {
        return cv::Rect2f((r.x - area.x) / area.width, (r.y - area.y) / area.height, r.width / area.width,
                          r.height / area.height);
    };
    const cv::Rect2f f = inCrop(face);
    std::vector<float> others;
    for (size_t i = 1; i < faces.size(); ++i) {
        const cv::Rect2f o = inCrop(faces[i]);
        if (o.x + o.width > 0 && o.x < 1 && o.y + o.height > 0 && o.y < 1) {
            others.insert(others.end(), {o.x, o.y, o.x + o.width, o.y + o.height});
        }
    }
    cv::Rect2f box;
    if (!palm::detectOpenPalmHeuristic(crop, f.x, f.y, f.x + f.width, f.y + f.height, others, box)) return false;
    out = cv::Rect2f(area.x + box.x * area.width, area.y + box.y * area.height, box.width * area.width,
                     box.height * area.height);
    return true;
}

// PalmRegions.kt: the whole frame, plus a square of 6 face widths around the main face when the
// face is under 24 px wide at the network's input (hands that far away are too small there).
std::vector<cv::Rect> regionsFor(const cv::Mat& frame, const std::vector<cv::Rect2f>& faces) {
    std::vector<cv::Rect> regions{cv::Rect(0, 0, frame.cols, frame.rows)};
    if (!faces.empty()) {
        const cv::Rect2f f = faces[0];
        const float facePx = f.width * frame.cols;
        const float atInput = facePx * 192.f / std::max(frame.cols, frame.rows);
        if (atInput < 24.f) {
            const float side = std::min(6.f * facePx, static_cast<float>(std::min(frame.cols, frame.rows)));
            const float cx = (f.x + f.width / 2) * frame.cols, cy = (f.y + f.height / 2) * frame.rows;
            float l = std::clamp(cx - side / 2, 0.f, frame.cols - side);
            float t = std::clamp(cy - side / 2, 0.f, frame.rows - side);
            regions.emplace_back(cvRound(l), cvRound(t), cvRound(side), cvRound(side));
        }
    }
    return regions;
}

void jsonRect(std::ostream& o, const cv::Rect2f& r) {
    o << '[' << r.x << ',' << r.y << ',' << r.x + r.width << ',' << r.y + r.height << ']';
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 3) {
        std::cerr << "usage: palm_bench <model.onnx> <frame.ppm> [face l,t,r,b ...]\n";
        return 2;
    }
    std::ifstream mf(argv[1], std::ios::binary);
    const std::string model((std::istreambuf_iterator<char>(mf)), std::istreambuf_iterator<char>());
    if (!palm::loadModel(model.data(), model.size())) {
        std::cerr << "cannot load " << argv[1] << "\n";
        return 1;
    }
    const char* handModelPath = std::getenv("HAND_MODEL");
    if (handModelPath && *handModelPath) {
        std::ifstream hf(handModelPath, std::ios::binary);
        const std::string handModel((std::istreambuf_iterator<char>(hf)), std::istreambuf_iterator<char>());
        if (!hand::loadModel(handModel.data(), handModel.size())) {
            std::cerr << "cannot load " << handModelPath << "\n";
            return 1;
        }
    }
    const int handMax = std::getenv("HAND_MAX") ? std::atoi(std::getenv("HAND_MAX")) : 4;
    const cv::Mat frame = readPpm(argv[2]);
    if (frame.empty()) {
        std::cerr << "cannot read " << argv[2] << "\n";
        return 1;
    }
    std::vector<cv::Rect2f> faces;
    for (int i = 3; i < argc; ++i) {
        float l, t, r, b;
        if (std::sscanf(argv[i], "%f,%f,%f,%f", &l, &t, &r, &b) == 4 && r > l && b > t) faces.emplace_back(l, t, r - l, b - t);
    }
    const int reps = std::max(1, std::atoi(std::getenv("PALM_REPS") ? std::getenv("PALM_REPS") : "5"));
    const float minScore = std::getenv("PALM_MIN_SCORE") ? static_cast<float>(std::atof(std::getenv("PALM_MIN_SCORE"))) : 0.5f;

    cv::Rect2f oldBox;
    bool oldHit = false;
    double oldMs = 1e9;
    for (int i = 0; i < reps; ++i) {
        const auto t0 = std::chrono::steady_clock::now();
        oldHit = oldDetector(frame, faces, oldBox);
        oldMs = std::min(oldMs, msSince(t0));
    }

    const std::vector<cv::Rect> regions = regionsFor(frame, faces);
    std::vector<palm::Palm> palms;
    double newMs = 1e9, netMs = 1e9;
    for (int i = 0; i < reps + 1; ++i) {  // the first run warms up
        const auto t0 = std::chrono::steady_clock::now();
        palms = palm::detect(frame, regions, minScore);
        if (i > 0) {
            newMs = std::min(newMs, msSince(t0));
            netMs = std::min(netMs, palm::lastNetworkMs());
        }
    }

    std::ostringstream o;
    o << "{\"w\":" << frame.cols << ",\"h\":" << frame.rows << ",\"faces\":[";
    for (size_t i = 0; i < faces.size(); ++i) {
        if (i) o << ',';
        jsonRect(o, faces[i]);
    }
    o << "],\"old\":" << (oldHit ? "true" : "false") << ",\"old_box\":";
    if (oldHit) jsonRect(o, oldBox); else o << "null";
    o << ",\"old_ms\":" << oldMs << ",\"regions\":" << regions.size() << ",\"new_ms\":" << newMs << ",\"net_ms\":" << netMs
      << ",\"palms\":[";
    for (size_t i = 0; i < palms.size(); ++i) {
        const palm::Palm& p = palms[i];
        if (i) o << ',';
        o << "{\"score\":" << p.score << ",\"box\":";
        jsonRect(o, p.box);
        o << ",\"hand\":";
        jsonRect(o, p.hand);
        o << ",\"kp\":[";
        for (int k = 0; k < palm::kKeypoints; ++k) o << (k ? "," : "") << p.keypoints[k].x << ',' << p.keypoints[k].y;
        o << "],\"palm_px\":" << p.palmPx << ",\"fingers\":" << p.fingers << ",\"palm_skin\":" << p.palmSkin
          << ",\"edges\":" << p.edges << ",\"runs\":" << p.fingerRuns << ",\"width\":" << p.width
          << ",\"upright\":" << p.upright << ",\"open\":" << (p.open ? "true" : "false");
        if (hand::modelLoaded() && static_cast<int>(i) < handMax) {
            const float W = static_cast<float>(frame.cols), H = static_cast<float>(frame.rows);
            const cv::Rect2f boxPx(p.box.x * W, p.box.y * H, p.box.width * W, p.box.height * H);
            const cv::Point2f wrist(p.keypoints[palm::kWrist].x * W, p.keypoints[palm::kWrist].y * H);
            const cv::Point2f middle(p.keypoints[palm::kMiddleBase].x * W, p.keypoints[palm::kMiddleBase].y * H);
            const hand::Roi roi = hand::roiFromPalm(boxPx, wrist, middle);
            hand::Hand h;
            bool ok = false;
            double handMs = 1e9;
            for (int r = 0; r < reps + 1; ++r) {
                hand::takeNetworkMs();
                const auto t0 = std::chrono::steady_clock::now();
                ok = hand::run(frame, roi, h);
                if (r > 0) handMs = std::min(handMs, msSince(t0));
            }
            if (ok) {
                o << ",\"lm\":{\"presence\":" << h.presence << ",\"handedness\":" << h.handedness << ",\"ms\":" << handMs
                  << ",\"roi\":[" << roi.center.x << ',' << roi.center.y << ',' << roi.size << ',' << roi.rotation
                  << "],\"pts\":[";
                for (int k = 0; k < hand::kLandmarks; ++k) {
                    o << (k ? "," : "") << h.landmarks[k].x << ',' << h.landmarks[k].y << ',' << h.landmarks[k].z;
                }
                o << "]}";
            }
        }
        o << '}';
    }
    o << "]}";
    std::cout << o.str() << std::endl;
    return 0;
}
