// The palm timer's first detector (before the palm detection network): a face-calibrated YCrCb
// skin mask around a face, scored by hand shape: >= 3 deep finger valleys anywhere, or a relaxed
// open hand / fingers together when "posed" at head height (see feature_map.gesture_palm_timer
// in .agent_manifest.json). The app uses it only when palm_detection_full.onnx cannot be loaded;
// tools/palm-harness runs it next to the network for comparison.
//
// No JNI/Android headers (tools/palm-harness builds it on a desktop). Thread-safe.
#pragma once

#include <opencv2/core.hpp>

#include <vector>

namespace palm {

// An open palm near the face {faceL, faceT, faceR, faceB} (normalized to the RGBA CV_8UC4
// image, which should be a crop around the face scaled so the face is ~110 px wide). [others]
// holds other people's faces as normalized {l, t, r, b, ...}; their skin is ignored. True with
// the hand's box (normalized) in [out].
bool detectOpenPalmHeuristic(const cv::Mat& rgba, float faceL, float faceT, float faceR, float faceB,
                             const std::vector<float>& others, cv::Rect2f& out);

}  // namespace palm
