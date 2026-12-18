// Palm detection network + open-hand check for the palm timer. See PalmDetector.hpp.

#include "PalmDetector.hpp"

#include <onnxruntime_cxx_api.h>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <exception>
#include <memory>
#include <mutex>
#include <string>

namespace palm {
namespace {

// ---- Network ------------------------------------------------------------------------------

constexpr int kInput = 192;
constexpr int kAnchors = 2016;
constexpr int kCoords = 18;  // box cx, cy, w, h + 7 keypoints (x, y)

// Two threads: the network is small (about 0.5 GFLOP) and runs next to the camera pipeline.
constexpr int kThreads = 2;

struct Net {
    std::mutex mutex;
    Ort::Session* session = nullptr;  // never destroyed (see ortEnv)
    std::string inputName;
    std::string boxesName;
    std::string scoresName;
    double lastMs = 0;
};

Net& net() {
    static Net* n = new Net();
    return *n;
}

// Heap-allocated and never torn down: a static env/session destroyed at process exit can abort
// (the same rule as in ZoomEnhanceNet.cpp).
Ort::Env& ortEnv() {
    static Ort::Env* env = new Ort::Env(ORT_LOGGING_LEVEL_WARNING, "palm-detector");
    return *env;
}

// SSD anchor centers of MediaPipe's palm_detection_full (SsdAnchorsCalculator: 4 layers,
// strides 8/16/16/16, one aspect ratio plus the interpolated scale = 2 anchors per layer, fixed
// anchor size). Layers with the same stride share a grid: 24 x 24 x 2 + 12 x 12 x 6 = 2016,
// ordered row, column, anchor.
const std::vector<cv::Point2f>& anchors() {
    static const std::vector<cv::Point2f> centers = [] {
        std::vector<cv::Point2f> out;
        out.reserve(kAnchors);
        const int strides[] = {8, 16, 16, 16};
        const int layers = 4;
        int layer = 0;
        while (layer < layers) {
            int last = layer;
            int perCell = 0;
            while (last < layers && strides[last] == strides[layer]) {
                perCell += 2;
                ++last;
            }
            const int grid = (kInput + strides[layer] - 1) / strides[layer];
            for (int y = 0; y < grid; ++y) {
                for (int x = 0; x < grid; ++x) {
                    for (int a = 0; a < perCell; ++a) {
                        out.emplace_back((x + 0.5f) / grid, (y + 0.5f) / grid);
                    }
                }
            }
            layer = last;
        }
        return out;
    }();
    return centers;
}

struct Candidate {
    float score;
    cv::Rect2f box;  // normalized to the whole image
    std::array<cv::Point2f, kKeypoints> kp;
};

float iou(const cv::Rect2f& a, const cv::Rect2f& b) {
    const float inter = (a & b).area();
    const float uni = a.area() + b.area() - inter;
    return uni > 0 ? inter / uni : 0.f;
}

// MediaPipe's weighted non-maximum suppression (IoU > 0.3 merges, boxes and keypoints averaged
// by score, the best score kept).
std::vector<Candidate> weightedNms(std::vector<Candidate> in) {
    std::sort(in.begin(), in.end(), [](const Candidate& a, const Candidate& b) { return a.score > b.score; });
    std::vector<Candidate> out;
    std::vector<bool> used(in.size(), false);
    for (size_t i = 0; i < in.size(); ++i) {
        if (used[i]) continue;
        float total = 0;
        float l = 0, t = 0, r = 0, b = 0;
        std::array<cv::Point2f, kKeypoints> kp{};
        for (size_t j = i; j < in.size(); ++j) {
            if (used[j] || iou(in[i].box, in[j].box) <= 0.3f) continue;
            used[j] = true;
            const float w = in[j].score;
            total += w;
            l += w * in[j].box.x;
            t += w * in[j].box.y;
            r += w * (in[j].box.x + in[j].box.width);
            b += w * (in[j].box.y + in[j].box.height);
            for (int k = 0; k < kKeypoints; ++k) kp[k] += in[j].kp[k] * w;
        }
        Candidate merged = in[i];
        merged.box = cv::Rect2f(l / total, t / total, (r - l) / total, (b - t) / total);
        for (int k = 0; k < kKeypoints; ++k) merged.kp[k] = kp[k] * (1.f / total);
        out.push_back(merged);
    }
    return out;
}

// Runs the network on one region; appends candidates (normalized to the whole image).
bool runRegion(Net& n, const cv::Mat& rgba, cv::Rect region, float minScore, std::vector<Candidate>& out) {
    region &= cv::Rect(0, 0, rgba.cols, rgba.rows);
    if (region.width < 8 || region.height < 8) return true;

    // Letterbox: keep the aspect ratio, pad the short side equally on both ends (MediaPipe's
    // ImageToTensorCalculator with keep_aspect_ratio).
    const float scale = static_cast<float>(kInput) / std::max(region.width, region.height);
    const int w = std::max(1, std::min(kInput, static_cast<int>(std::lround(region.width * scale))));
    const int h = std::max(1, std::min(kInput, static_cast<int>(std::lround(region.height * scale))));
    const int padX = (kInput - w) / 2;
    const int padY = (kInput - h) / 2;
    cv::Mat rgb(kInput, kInput, CV_8UC3, cv::Scalar::all(0));
    cv::Mat small;
    cv::resize(rgba(region), small, cv::Size(w, h), 0, 0, scale < 1.f ? cv::INTER_AREA : cv::INTER_LINEAR);
    cv::cvtColor(small, rgb(cv::Rect(padX, padY, w, h)), cv::COLOR_RGBA2RGB);
    cv::Mat input;
    rgb.convertTo(input, CV_32FC3, 1.0 / 255.0);  // NHWC, RGB in [0, 1]

    const int64_t shape[4] = {1, kInput, kInput, 3};
    const Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
    Ort::Value tensor = Ort::Value::CreateTensor<float>(memory, input.ptr<float>(), input.total() * 3, shape, 4);
    const char* inputNames[] = {n.inputName.c_str()};
    const char* outputNames[] = {n.boxesName.c_str(), n.scoresName.c_str()};
    std::vector<Ort::Value> outputs = n.session->Run(Ort::RunOptions{nullptr}, inputNames, &tensor, 1, outputNames, 2);
    if (outputs.size() != 2) return false;
    if (outputs[0].GetTensorTypeAndShapeInfo().GetElementCount() != static_cast<size_t>(kAnchors * kCoords) ||
        outputs[1].GetTensorTypeAndShapeInfo().GetElementCount() != static_cast<size_t>(kAnchors)) {
        return false;
    }
    const float* raw = outputs[0].GetTensorData<float>();
    const float* logits = outputs[1].GetTensorData<float>();

    // Network coordinates (0..1 of the 192 px square) -> normalized whole-image coordinates.
    const float invW = 1.f / rgba.cols, invH = 1.f / rgba.rows;
    auto toImage = [&](float u, float v) {
        return cv::Point2f((region.x + (u * kInput - padX) / scale) * invW,
                           (region.y + (v * kInput - padY) / scale) * invH);
    };
    const float minLogit = std::log(minScore / (1.f - minScore));
    const auto& centers = anchors();
    for (int i = 0; i < kAnchors; ++i) {
        const float logit = std::clamp(logits[i], -100.f, 100.f);
        if (logit < minLogit) continue;
        const float* d = raw + static_cast<size_t>(i) * kCoords;
        const cv::Point2f a = centers[static_cast<size_t>(i)];
        const float cx = d[0] / kInput + a.x, cy = d[1] / kInput + a.y;
        const float bw = d[2] / kInput, bh = d[3] / kInput;
        if (bw <= 0 || bh <= 0) continue;
        Candidate c;
        c.score = 1.f / (1.f + std::exp(-logit));
        const cv::Point2f tl = toImage(cx - bw / 2, cy - bh / 2), br = toImage(cx + bw / 2, cy + bh / 2);
        c.box = cv::Rect2f(tl, br);
        for (int k = 0; k < kKeypoints; ++k) c.kp[k] = toImage(d[4 + 2 * k] / kInput + a.x, d[5 + 2 * k] / kInput + a.y);
        out.push_back(c);
    }
    return true;
}

// ---- Open-hand check ----------------------------------------------------------------------
//
// The hand is resampled into a canonical frame: fingers up, kUnit px per palm length (wrist to
// middle finger base), the wrist at (kCenterX, kWristY) and the finger bases one unit above.
// Extended fingers then fill the band just above the bases; past a fist's knuckles there is
// background. Two cues are measured in that band (tuned on tools/palm-harness's labeled photos):
//  * color: each pixel is put with the hand or the background, whichever its color is nearer
//    to (the hand's color is the median of the middle of the palm, the background's the median
//    of the canvas rim; luminance counts less than chroma, so shading matters less); "fingers"
//    is the hand share of the band and "runs" how many separate hand-colored stretches cross it;
//  * edges: fingers make edges along the fingers (vertical in the canonical frame), so the band's
//    horizontal gradient outweighs its vertical one ("edges", ~2 for an open hand, ~1.1 for the
//    band above a fist).
constexpr int kUnit = 32;
constexpr int kCanvasW = 80;  // +-1.25 palm lengths across
constexpr int kCanvasH = 88;  // 0.5 below the wrist to 2.25 above it
constexpr float kCenterX = 40.f;
constexpr float kWristY = 72.f;
constexpr int kBaseY = static_cast<int>(kWristY) - kUnit;  // finger bases (knuckles)
const cv::Rect kFingerBand(21, kBaseY - 24, 38, 19);        // 0.15 .. 0.75 palm lengths past the bases
const cv::Rect kEdgeBand(14, kBaseY - 24, 52, 19);
const cv::Rect kPalmSample(30, static_cast<int>(kWristY) - 26, 20, 20);
const cv::Rect kPalmBand(26, kBaseY + 4, 28, 24);

// Thresholds of the verdict (see verify()).
constexpr float kMinWidth = 0.45f, kMaxWidth = 0.95f;
constexpr float kMinFingers = 0.4f;
constexpr float kMinEdges = 1.6f;
constexpr float kMinEdgesWithRuns = 1.25f;

// Per-channel median of the given pixels (CV_8UC3).
cv::Vec3f median3(const std::vector<cv::Vec3b>& px) {
    cv::Vec3f m;
    std::vector<uchar> c(px.size());
    for (int ch = 0; ch < 3; ++ch) {
        for (size_t i = 0; i < px.size(); ++i) c[i] = px[i][ch];
        std::nth_element(c.begin(), c.begin() + static_cast<long>(c.size() / 2), c.end());
        m[ch] = c.empty() ? 0.f : c[c.size() / 2];
    }
    return m;
}

void collect(const cv::Mat& lab, const cv::Rect& r, std::vector<cv::Vec3b>& out) {
    for (int y = r.y; y < r.y + r.height; ++y) {
        const cv::Vec3b* row = lab.ptr<cv::Vec3b>(y);
        out.insert(out.end(), row + r.x, row + r.x + r.width);
    }
}

float share(const cv::Mat& mask, const cv::Rect& r) {
    return static_cast<float>(cv::countNonZero(mask(r))) / r.area();
}

// Stretches of at least 3 hand pixels along row y.
int runsOnRow(const cv::Mat& mask, int y) {
    const uchar* row = mask.ptr<uchar>(y);
    int runs = 0, len = 0;
    for (int x = 4; x < kCanvasW - 4; ++x) {
        len = row[x] ? len + 1 : 0;
        if (len == 3) ++runs;
    }
    return runs;
}

}  // namespace

bool loadModel(const char* data, size_t size) {
    if (!data || size == 0) return false;
    try {
        Ort::SessionOptions options;
        options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
        options.SetIntraOpNumThreads(kThreads);
        options.SetInterOpNumThreads(1);
        // Runs a few times a second next to the camera: sleep between runs instead of spinning.
        options.AddConfigEntry("session.intra_op.allow_spinning", "0");
        auto session = std::make_unique<Ort::Session>(ortEnv(), data, size, options);
        if (session->GetInputCount() != 1 || session->GetOutputCount() != 2) return false;
        const auto inShape = session->GetInputTypeInfo(0).GetTensorTypeAndShapeInfo().GetShape();
        if (inShape != std::vector<int64_t>{1, kInput, kInput, 3}) return false;
        Ort::AllocatorWithDefaultOptions allocator;
        std::string boxes, scores;
        for (size_t i = 0; i < 2; ++i) {
            const auto shape = session->GetOutputTypeInfo(i).GetTensorTypeAndShapeInfo().GetShape();
            const std::string name = session->GetOutputNameAllocated(i, allocator).get();
            if (shape == std::vector<int64_t>{1, kAnchors, kCoords}) boxes = name;
            if (shape == std::vector<int64_t>{1, kAnchors, 1}) scores = name;
        }
        if (boxes.empty() || scores.empty()) return false;
        const std::string input = session->GetInputNameAllocated(0, allocator).get();
        Net& n = net();
        std::lock_guard<std::mutex> lock(n.mutex);
        delete n.session;  // only on a reload (none in the app)
        n.session = session.release();
        n.inputName = input;
        n.boxesName = boxes;
        n.scoresName = scores;
        return true;
    } catch (const std::exception&) {  // Ort::Exception, std::bad_alloc
        return false;
    }
}

bool modelLoaded() {
    Net& n = net();
    std::lock_guard<std::mutex> lock(n.mutex);
    return n.session != nullptr;
}

double lastNetworkMs() {
    Net& n = net();
    std::lock_guard<std::mutex> lock(n.mutex);
    return n.lastMs;
}

void verify(const cv::Mat& rgba, Palm& p) {
    CV_Assert(rgba.type() == CV_8UC4);
    const float W = static_cast<float>(rgba.cols), H = static_cast<float>(rgba.rows);
    auto px = [&](cv::Point2f q) { return cv::Point2f(q.x * W, q.y * H); };
    const cv::Point2f wrist = px(p.keypoints[kWrist]);
    const cv::Point2f axis = px(p.keypoints[kMiddleBase]) - wrist;
    const float len = std::hypot(axis.x, axis.y);
    p.palmPx = len;
    p.open = false;
    if (len < 6.f) return;  // too small to judge
    const cv::Point2f up = axis * (1.f / len);
    const cv::Point2f across(-up.y, up.x);
    p.upright = -up.y;
    p.width = static_cast<float>(cv::norm(px(p.keypoints[kIndexBase]) - px(p.keypoints[kPinkyBase]))) / len;

    // Canonical -> image: P = wrist + (X - cx) / s * across + (wristY - Y) / s * up.
    const float s = kUnit / len;
    const cv::Matx23d m(across.x / s, -up.x / s, wrist.x - kCenterX * across.x / s + kWristY * up.x / s,
                        across.y / s, -up.y / s, wrist.y - kCenterX * across.y / s + kWristY * up.y / s);
    cv::Mat hand, rgb, blurred, lab, gray, gx, gy;
    cv::warpAffine(rgba, hand, cv::Mat(m), cv::Size(kCanvasW, kCanvasH), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP,
                   cv::BORDER_REPLICATE);
    cv::cvtColor(hand, rgb, cv::COLOR_RGBA2RGB);
    cv::GaussianBlur(rgb, blurred, cv::Size(3, 3), 0);
    cv::cvtColor(blurred, lab, cv::COLOR_RGB2Lab);

    std::vector<cv::Vec3b> palmPx, rimPx;
    collect(lab, kPalmSample, palmPx);
    collect(lab, cv::Rect(0, 0, 5, kCanvasH), rimPx);
    collect(lab, cv::Rect(kCanvasW - 5, 0, 5, kCanvasH), rimPx);
    collect(lab, cv::Rect(0, 0, kCanvasW, 4), rimPx);
    const cv::Vec3f handColor = median3(palmPx), rimColor = median3(rimPx);
    const cv::Vec3f weight(0.35f, 1.f, 1.f);
    cv::Mat mask(lab.size(), CV_8UC1);
    for (int y = 0; y < lab.rows; ++y) {
        const cv::Vec3b* src = lab.ptr<cv::Vec3b>(y);
        uchar* dst = mask.ptr<uchar>(y);
        for (int x = 0; x < lab.cols; ++x) {
            float dh = 0, db = 0;
            for (int c = 0; c < 3; ++c) {
                const float a = (src[x][c] - handColor[c]) * weight[c], b = (src[x][c] - rimColor[c]) * weight[c];
                dh += a * a;
                db += b * b;
            }
            dst[x] = dh < db ? 255 : 0;
        }
    }
    p.fingers = share(mask, kFingerBand);
    p.palmSkin = share(mask, kPalmBand);
    p.fingerRuns = std::max(runsOnRow(mask, kBaseY - 18), runsOnRow(mask, kBaseY - 12));

    cv::cvtColor(rgb, gray, cv::COLOR_RGB2GRAY);
    cv::Sobel(gray, gx, CV_32F, 1, 0, 3);
    cv::Sobel(gray, gy, CV_32F, 0, 1, 3);
    const double ex = cv::mean(cv::abs(gx(kEdgeBand)))[0], ey = cv::mean(cv::abs(gy(kEdgeBand)))[0];
    p.edges = static_cast<float>(ex / (ey + 1e-6));

    // Seen from the front (not edge-on, and not the odd keypoints of a fist), fingers out by color
    // and by edges (a weaker edge cue is enough with three or more fingers crossing the band),
    // and not just two thin stretches (a peace sign, a pointing finger with the thumb).
    const bool frontal = p.width >= kMinWidth && p.width <= kMaxWidth;
    const bool edgy = p.edges >= kMinEdges || (p.fingerRuns >= 3 && p.edges >= kMinEdgesWithRuns);
    const bool twoFingers = p.fingerRuns <= 2 && p.fingers < 0.55f;
    p.open = frontal && p.fingers >= kMinFingers && edgy && !twoFingers;
}

std::vector<Palm> detect(const cv::Mat& rgba, const std::vector<cv::Rect>& regions, float minScore) {
    CV_Assert(rgba.type() == CV_8UC4);
    Net& n = net();
    std::vector<Candidate> candidates;
    {
        std::lock_guard<std::mutex> lock(n.mutex);
        if (!n.session) return {};
        const auto t0 = std::chrono::steady_clock::now();
        try {
            for (const cv::Rect& r : regions) {
                if (!runRegion(n, rgba, r, std::clamp(minScore, 0.01f, 0.99f), candidates)) return {};
            }
        } catch (const std::exception&) {  // Ort::Exception, cv::Exception, std::bad_alloc
            return {};
        }
        n.lastMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    }

    std::vector<Palm> palms;
    for (const Candidate& c : weightedNms(std::move(candidates))) {
        Palm p;
        p.score = c.score;
        p.box = c.box;
        p.keypoints = c.kp;
        // Whole hand: the palm box plus the fingers, about one palm length past the finger bases
        // and a little wider than the palm (worked out in pixels, then normalized again).
        const float W = static_cast<float>(rgba.cols), H = static_cast<float>(rgba.rows);
        const cv::Point2f wrist(c.kp[kWrist].x * W, c.kp[kWrist].y * H);
        const cv::Point2f base(c.kp[kMiddleBase].x * W, c.kp[kMiddleBase].y * H);
        float l = c.box.x * W, t = c.box.y * H, r = (c.box.x + c.box.width) * W, b = (c.box.y + c.box.height) * H;
        const cv::Point2f axis = base - wrist;
        const float len = std::hypot(axis.x, axis.y);
        if (len > 0) {
            const cv::Point2f across(-axis.y, axis.x);  // same length as axis
            const cv::Point2f tip = base + axis;
            for (const cv::Point2f& q : {tip, tip + across * 0.7f, tip - across * 0.7f}) {
                l = std::min(l, q.x);
                t = std::min(t, q.y);
                r = std::max(r, q.x);
                b = std::max(b, q.y);
            }
        }
        l = std::clamp(l / W, 0.f, 1.f);
        t = std::clamp(t / H, 0.f, 1.f);
        r = std::clamp(r / W, 0.f, 1.f);
        b = std::clamp(b / H, 0.f, 1.f);
        p.hand = cv::Rect2f(l, t, std::max(0.f, r - l), std::max(0.f, b - t));
        try {
            verify(rgba, p);
        } catch (const cv::Exception&) {
            p.open = false;
        }
        palms.push_back(p);
    }
    return palms;
}

}  // namespace palm
