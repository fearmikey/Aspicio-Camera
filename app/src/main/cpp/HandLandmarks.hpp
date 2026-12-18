// Palm timer, second stage: MediaPipe's hand landmark model (hand_landmark_full, Apache-2.0; see
// NOTICE.txt in app/src/main/assets/models), converted to hand_landmark_full.onnx by
// tools/hand-landmark/convert_hand_landmark.py and run with ONNX Runtime like the palm detector.
//
// For a palm the detector found (PalmDetector.cpp) it cuts the hand out the way MediaPipe's
// hand landmarker does (the palm box turned so the fingers point up, from the wrist -> middle
// finger base keypoints, moved half a palm toward the fingers, squared and enlarged 2.6x), turns
// that into the network's 224 x 224 input and maps its 21 landmarks (wrist, then four joints per
// finger from the thumb to the pinky) back into the image. Whether they make an open hand is
// decided in Kotlin (HandPose.kt), where JVM tests cover it.
//
// Like PalmDetector.cpp this has no JNI/Android headers, so tools/palm-harness builds it on a
// desktop too. All functions are thread-safe (one run at a time).
#pragma once

#include <opencv2/core.hpp>

#include <array>
#include <cstddef>

namespace hand {

constexpr int kLandmarks = 21;
constexpr int kInput = 224;

// The rotated square the network looks at, in image pixels.
struct Roi {
    cv::Point2f center;
    float size = 0;      // side length
    float rotation = 0;  // radians, clockwise on screen (y down); 0 = fingers up
};

struct Hand {
    float presence = 0;    // the network's "this is a hand" score, 0..1
    float handedness = 0;  // MediaPipe's handedness score, 0..1 (which hand depends on mirroring)
    // x, y in image pixels; z in pixels too (MediaPipe's relative depth, same scale as x; smaller
    // = nearer the camera, the wrist about 0).
    std::array<cv::Point3f, kLandmarks> landmarks;
    Roi roi;
};

// MediaPipe's palm detection -> hand region (DetectionsToRectsCalculator with the wrist and
// middle finger base keypoints and a 90 degree target, then RectTransformationCalculator with
// scale 2.6, shift_y -0.5, square_long). All inputs in image pixels.
Roi roiFromPalm(const cv::Rect2f& palmBox, cv::Point2f wrist, cv::Point2f middleBase);

// Crop -> image: a point in the network's input (0..kInput pixels) to image pixels.
cv::Point2f cropToImage(const Roi& roi, cv::Point2f crop);

// Loads the ONNX model from memory (the caller keeps ownership). False, keeping any previously
// loaded model, when it cannot be loaded or is not the expected graph (one 1x224x224x3 input;
// outputs [1,63] landmarks, [1,1] presence, [1,1] handedness, in that order).
bool loadModel(const char* data, size_t size);

bool modelLoaded();

// Runs the network on the region of the RGBA CV_8UC4 image. False without a model or on failure.
bool run(const cv::Mat& rgba, const Roi& roi, Hand& out);

// Network time of the last run() calls since the last call to this (summed), in milliseconds.
double takeNetworkMs();

}  // namespace hand
