// Hand landmark network for the palm timer. See HandLandmarks.hpp.

#include "HandLandmarks.hpp"

#include <onnxruntime_cxx_api.h>
#include <opencv2/imgproc.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace hand {
namespace {

// Two threads, like the palm detector: about 0.7 GFLOP per hand, at most two hands a frame.
constexpr int kThreads = 2;
constexpr float kPi = 3.14159265358979f;

// MediaPipe hand_landmarker's palm -> hand region transformation.
constexpr float kScale = 2.6f;
constexpr float kShiftY = -0.5f;

struct Net {
    std::mutex mutex;
    Ort::Session* session = nullptr;  // never destroyed (see ortEnv)
    std::string inputName;
    std::string landmarksName;
    std::string presenceName;
    std::string handednessName;
    double ms = 0;
};

Net& net() {
    static Net* n = new Net();
    return *n;
}

// Heap-allocated and never torn down (the same rule as in PalmDetector.cpp / ZoomEnhanceNet.cpp).
Ort::Env& ortEnv() {
    static Ort::Env* env = new Ort::Env(ORT_LOGGING_LEVEL_WARNING, "hand-landmarks");
    return *env;
}

float normalizeRadians(float a) {
    return a - 2 * kPi * std::floor((a + kPi) / (2 * kPi));
}

}  // namespace

Roi roiFromPalm(const cv::Rect2f& box, cv::Point2f wrist, cv::Point2f middleBase) {
    Roi roi;
    roi.rotation = normalizeRadians(kPi / 2 - std::atan2(-(middleBase.y - wrist.y), middleBase.x - wrist.x));
    const float w = box.width, h = box.height;
    const float c = std::cos(roi.rotation), s = std::sin(roi.rotation);
    // shift_x = 0, shift_y = -0.5 of the box height, along the rotated axes (toward the fingers).
    roi.center = cv::Point2f(box.x + w / 2 - h * kShiftY * s, box.y + h / 2 + h * kShiftY * c);
    roi.size = std::max(w, h) * kScale;
    return roi;
}

cv::Point2f cropToImage(const Roi& roi, cv::Point2f crop) {
    const float x = crop.x / kInput - 0.5f, y = crop.y / kInput - 0.5f;
    const float c = std::cos(roi.rotation), s = std::sin(roi.rotation);
    return cv::Point2f(roi.center.x + (c * x - s * y) * roi.size, roi.center.y + (s * x + c * y) * roi.size);
}

bool loadModel(const char* data, size_t size) {
    if (!data || size == 0) return false;
    try {
        Ort::SessionOptions options;
        options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_ALL);
        options.SetExecutionMode(ExecutionMode::ORT_SEQUENTIAL);
        options.SetIntraOpNumThreads(kThreads);
        options.SetInterOpNumThreads(1);
        options.AddConfigEntry("session.intra_op.allow_spinning", "0");
        auto session = std::make_unique<Ort::Session>(ortEnv(), data, size, options);
        if (session->GetInputCount() != 1 || session->GetOutputCount() < 3) return false;
        const auto inShape = session->GetInputTypeInfo(0).GetTensorTypeAndShapeInfo().GetShape();
        if (inShape != std::vector<int64_t>{1, kInput, kInput, 3}) return false;
        const auto shapeOf = [&](size_t i) { return session->GetOutputTypeInfo(i).GetTensorTypeAndShapeInfo().GetShape(); };
        if (shapeOf(0) != std::vector<int64_t>{1, 3 * kLandmarks} || shapeOf(1) != std::vector<int64_t>{1, 1} ||
            shapeOf(2) != std::vector<int64_t>{1, 1}) {
            return false;
        }
        Ort::AllocatorWithDefaultOptions allocator;
        const std::string input = session->GetInputNameAllocated(0, allocator).get();
        const std::string landmarks = session->GetOutputNameAllocated(0, allocator).get();
        const std::string presence = session->GetOutputNameAllocated(1, allocator).get();
        const std::string handedness = session->GetOutputNameAllocated(2, allocator).get();
        Net& n = net();
        std::lock_guard<std::mutex> lock(n.mutex);
        delete n.session;  // only on a reload (none in the app)
        n.session = session.release();
        n.inputName = input;
        n.landmarksName = landmarks;
        n.presenceName = presence;
        n.handednessName = handedness;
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

double takeNetworkMs() {
    Net& n = net();
    std::lock_guard<std::mutex> lock(n.mutex);
    const double ms = n.ms;
    n.ms = 0;
    return ms;
}

bool run(const cv::Mat& rgba, const Roi& roi, Hand& out) {
    CV_Assert(rgba.type() == CV_8UC4);
    if (!(roi.size > 4.f) || !std::isfinite(roi.center.x) || !std::isfinite(roi.center.y)) return false;
    Net& n = net();
    std::lock_guard<std::mutex> lock(n.mutex);
    if (!n.session) return false;
    const auto t0 = std::chrono::steady_clock::now();
    try {
        // Crop pixel (u, v) (centers at u + 0.5) -> image pixel (OpenCV: centers at integers),
        // like MediaPipe's ImageToTensorCalculator (bilinear, edges replicated).
        const float k = roi.size / kInput;
        const float c = std::cos(roi.rotation) * k, s = std::sin(roi.rotation) * k;
        const float half = kInput / 2.f - 0.5f;  // crop pixel u at offset (u - half) from the center
        const cv::Matx23d m(c, -s, roi.center.x - 0.5f - c * half + s * half,
                            s, c, roi.center.y - 0.5f - s * half - c * half);
        cv::Mat crop, rgb, input;
        cv::warpAffine(rgba, crop, cv::Mat(m), cv::Size(kInput, kInput), cv::INTER_LINEAR | cv::WARP_INVERSE_MAP,
                       cv::BORDER_REPLICATE);
        cv::cvtColor(crop, rgb, cv::COLOR_RGBA2RGB);
        rgb.convertTo(input, CV_32FC3, 1.0 / 255.0);  // NHWC, RGB in [0, 1]

        const int64_t shape[4] = {1, kInput, kInput, 3};
        const Ort::MemoryInfo memory = Ort::MemoryInfo::CreateCpu(OrtDeviceAllocator, OrtMemTypeCPU);
        Ort::Value tensor = Ort::Value::CreateTensor<float>(memory, input.ptr<float>(), input.total() * 3, shape, 4);
        const char* inputNames[] = {n.inputName.c_str()};
        const char* outputNames[] = {n.landmarksName.c_str(), n.presenceName.c_str(), n.handednessName.c_str()};
        std::vector<Ort::Value> outputs = n.session->Run(Ort::RunOptions{nullptr}, inputNames, &tensor, 1, outputNames, 3);
        if (outputs.size() != 3 ||
            outputs[0].GetTensorTypeAndShapeInfo().GetElementCount() != static_cast<size_t>(3 * kLandmarks)) {
            return false;
        }
        const float* lm = outputs[0].GetTensorData<float>();
        out.presence = outputs[1].GetTensorData<float>()[0];
        out.handedness = outputs[2].GetTensorData<float>()[0];
        out.roi = roi;
        for (int i = 0; i < kLandmarks; ++i) {
            const cv::Point2f p = cropToImage(roi, cv::Point2f(lm[3 * i], lm[3 * i + 1]));
            out.landmarks[i] = cv::Point3f(p.x, p.y, lm[3 * i + 2] * k);
        }
    } catch (const std::exception&) {  // Ort::Exception, cv::Exception, std::bad_alloc
        return false;
    }
    n.ms += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
    return true;
}

}  // namespace hand
