// Palm timer: finds hands with MediaPipe's palm detector (palm_detection_full, Apache-2.0; see
// NOTICE.txt in app/src/main/assets/models), converted to palm_detection_full.onnx by
// tools/palm-detector/convert_palm.py and run with ONNX Runtime (MIT) like Portrait's depth
// network. The network finds palms (open or closed, any rotation) in a 192 x 192 letterboxed
// image: an SSD head over 2016 anchors whose boxes and seven keypoints (wrist, the four finger
// bases, two on the thumb) are decoded and merged here (weighted non-maximum suppression, as
// MediaPipe's TensorsToDetections + NonMaxSuppression calculators do).
//
// It also finds fists, so every palm is checked here for an open hand: the hand is turned
// fingers-up from its own keypoints and the band just past the finger bases must hold fingers,
// by color (nearer to the middle of that palm than to the background around the hand: the
// hand's own color, so mixed light and skin tones matter less than with the old face-calibrated
// skin model) and by edges along the fingers; past a fist's knuckles there is background. The
// verdict and its measurements go back to Kotlin (PalmTriggerPolicy decides when to fire).
//
// Like PortraitDepthNet.cpp this has no JNI/Android headers, so tools/palm-harness builds it on
// a desktop too. All functions are thread-safe (one run at a time).
#pragma once

#include <opencv2/core.hpp>

#include <array>
#include <cstddef>
#include <vector>

namespace palm {

// Keypoint order of the network's output.
enum Keypoint : int {
    kWrist = 0,
    kIndexBase = 1,
    kMiddleBase = 2,
    kRingBase = 3,
    kPinkyBase = 4,
    kThumbBase = 5,
    kThumbMiddle = 6,
};
constexpr int kKeypoints = 7;

struct Palm {
    float score = 0;                               // the network's confidence, 0..1
    cv::Rect2f box;                                // palm box (no fingers), normalized
    std::array<cv::Point2f, kKeypoints> keypoints;  // normalized
    cv::Rect2f hand;                               // whole hand, fingers included, normalized

    // The open-hand check (verify()).
    float palmPx = 0;      // palm length (wrist to middle finger base) in image pixels
    float fingers = 0;     // hand-colored share of the band just past the finger bases, 0..1
    float palmSkin = 0;    // hand-colored share of the palm itself (sanity of the color split), 0..1
    float edges = 0;       // that band's edges along the fingers vs across them (~2 open, ~1 fist)
    int fingerRuns = 0;    // separate hand-colored stretches across the band (spread fingers), 0..
    float width = 0;       // index-to-pinky base distance / palm length: ~0.7 facing the camera, small edge-on
    float upright = 0;     // cosine between wrist->middle base and image up: 1 = fingers up, -1 = down
    bool open = false;     // verdict: an open hand seen from the front or back
};

// Loads the ONNX model from memory (the caller keeps ownership; ONNX Runtime copies what it
// needs). False, keeping any previously loaded model, when it cannot be loaded or is not the
// expected graph (one 1x192x192x3 input; [1,2016,18] boxes and [1,2016,1] scores).
bool loadModel(const char* data, size_t size);

bool modelLoaded();

// Palms in the given regions (pixel rectangles of the RGBA CV_8UC4 image, clipped; each is
// letterboxed into the network's square input and run on its own) with a score of at least
// minScore, merged across regions, each checked by verify(). Normalized to the whole image,
// best first. Empty without a model or on failure.
std::vector<Palm> detect(const cv::Mat& rgba, const std::vector<cv::Rect>& regions, float minScore);

// The open-hand check on a palm found in this image (fills the measurement fields).
void verify(const cv::Mat& rgba, Palm& palm);

// Last detect()'s network time in milliseconds (all regions), for logs and the harness.
double lastNetworkMs();

}  // namespace palm
