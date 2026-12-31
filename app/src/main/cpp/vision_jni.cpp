// FOSS computational-photography primitives built on OpenCV (Apache-2.0).
// Replaces the previous TensorFlow Lite / MediaPipe based features so the app
// ships without any proprietary or telemetry-bearing dependencies.
//
// Bound to: com.fearmikey.camera.data.engine.processing.NativeVisionBridge

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <opencv2/core.hpp>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>
#include <opencv2/objdetect.hpp>

#include "FaceNet.hpp"
#include "HandLandmarks.hpp"
#include "HdrFusion.hpp"
#include "NightPipeline.hpp"
#include "PalmDetector.hpp"
#include "PalmHeuristic.hpp"
#include "PictureMotion.hpp"
#include "PortraitDepthNet.hpp"
#include "PortraitEngine.hpp"
#include "PortraitSegNet.hpp"
#include "ScanEngine.hpp"
#include "ScanMosaic.hpp"
#include "YuvDecode.hpp"
#include "ZoomBurst.hpp"
#include "ZoomEnhanceNet.hpp"

#include <malloc.h>

#include <new>
#include <algorithm>
#include <array>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstring>
#include <string>
#include <vector>

#define LOG_TAG "VisionNDK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// ---------------------------------------------------------------------------
// Bitmap helpers
// ---------------------------------------------------------------------------

class LockedBitmap {
public:
    LockedBitmap(JNIEnv* env, jobject bitmap) : mEnv(env), mBitmap(bitmap) {
        if ((mError = AndroidBitmap_getInfo(env, bitmap, &mInfo)) < 0) return;
        if (mInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            LOGE("Bitmap must be ARGB_8888 (format %d)", static_cast<int>(mInfo.format));
            mError = -100;
            return;
        }
        if ((mError = AndroidBitmap_lockPixels(env, bitmap, &mPixels)) < 0) {
            mPixels = nullptr;
            return;
        }
        mMat = cv::Mat(static_cast<int>(mInfo.height), static_cast<int>(mInfo.width), CV_8UC4,
                       mPixels, static_cast<size_t>(mInfo.stride));
    }

    ~LockedBitmap() {
        if (mPixels) AndroidBitmap_unlockPixels(mEnv, mBitmap);
    }

    bool ok() const { return mPixels != nullptr; }
    /** AndroidBitmap result code of the failed step (negative), -100 = wrong format. */
    int error() const { return mError; }
    cv::Mat& mat() { return mMat; }

private:
    JNIEnv* mEnv;
    jobject mBitmap;
    AndroidBitmapInfo mInfo{};
    void* mPixels = nullptr;
    int mError = 0;
    cv::Mat mMat;
};

void writeRgbToRgba(const cv::Mat& rgb, cv::Mat& rgba) {
    cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
}

void rotateInPlace(cv::Mat& img, int degrees) {
    switch (((degrees % 360) + 360) % 360) {
        case 90: cv::rotate(img, img, cv::ROTATE_90_CLOCKWISE); break;
        case 180: cv::rotate(img, img, cv::ROTATE_180); break;
        case 270: cv::rotate(img, img, cv::ROTATE_90_COUNTERCLOCKWISE); break;
        default: break;
    }
}

// OpenCV's worker threads (its parallel_for_ pool, which the networks and filters run on).
// The default is one per core, but the stripes of a loop are only as fast as the slowest
// core they land on, and the phone's little cores are needed by the camera anyway: measured
// on a Pixel 10 Pro XL (Tensor G5, 1 + 5 + 2 cores), 4 threads ran both Portrait networks
// faster than 8 and the Portrait capture pipeline equally fast.
constexpr int kOpenCvThreads = 4;

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    cv::setNumThreads(kOpenCvThreads);
    return JNI_VERSION_1_6;
}

// ===========================================================================
// Night mode / Long exposure
// ===========================================================================

JNIEXPORT jlong JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightCreate(
        JNIEnv*, jobject, jint width, jint height, jboolean longExposure, jfloat zoom) {
    return reinterpret_cast<jlong>(new night::NightStacker(width, height, longExposure == JNI_TRUE, zoom));
}

JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightAddFrame(
        JNIEnv* env, jobject, jlong ptr, jobject yBuf, jobject uBuf, jobject vBuf,
        jint yRowStride, jint uvRowStride, jint uvPixelStride, jboolean fullRange) {
    auto* s = reinterpret_cast<night::NightStacker*>(ptr);
    if (!s) return JNI_FALSE;
    auto* y = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuf));
    auto* u = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuf));
    auto* v = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!y || !u || !v) return JNI_FALSE;

    try {
        return s->add({y, u, v, yRowStride, uvRowStride, uvPixelStride,
                       fullRange ? yuv::Range::kFull : yuv::Range::kLimited}) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("Night add frame failed: %s", e.what());
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightSetBias(
        JNIEnv*, jobject, jlong ptr, jfloat bias) {
    auto* s = reinterpret_cast<night::NightStacker*>(ptr);
    if (s) s->bias = bias;
}

JNIEXPORT jint JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightFrameCount(
        JNIEnv*, jobject, jlong ptr) {
    auto* s = reinterpret_cast<night::NightStacker*>(ptr);
    return s ? s->frames : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightFinish(
        JNIEnv* env, jobject, jlong ptr, jobject outBitmap, jint rotationDegrees, jfloat minGain,
        jfloat maxGain) {
    auto* s = reinterpret_cast<night::NightStacker*>(ptr);
    if (!s || s->frames == 0) return JNI_FALSE;
    LockedBitmap out(env, outBitmap);
    if (!out.ok()) return JNI_FALSE;

    try {
        cv::Mat rgb;
        if (!s->finish(static_cast<double>(minGain), static_cast<double>(maxGain), rgb)) return JNI_FALSE;
        rotateInPlace(rgb, rotationDegrees);
        if (rgb.cols != out.mat().cols || rgb.rows != out.mat().rows) {
            LOGE("Night: output bitmap size mismatch");
            return JNI_FALSE;
        }
        writeRgbToRgba(rgb, out.mat());
        LOGI("%s: merged %d frames", s->longExposure ? "Long exposure" : "Night", s->frames);
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Night finish failed: %s", e.what());
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightPreview(
        JNIEnv* env, jobject, jlong ptr, jobject outBitmap, jint rotationDegrees, jfloat minGain,
        jfloat maxGain) {
    auto* s = reinterpret_cast<night::NightStacker*>(ptr);
    if (!s) return JNI_FALSE;
    LockedBitmap out(env, outBitmap);
    if (!out.ok()) return JNI_FALSE;
    try {
        const bool swap = rotationDegrees % 180 != 0;
        const cv::Size size = swap ? cv::Size(out.mat().rows, out.mat().cols) : out.mat().size();
        cv::Mat rgb;
        if (!s->preview(size, static_cast<double>(minGain), static_cast<double>(maxGain), rgb)) return JNI_FALSE;
        rotateInPlace(rgb, rotationDegrees);
        if (rgb.size() != out.mat().size()) return JNI_FALSE;
        writeRgbToRgba(rgb, out.mat());
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Night preview failed: %s", e.what());
        return JNI_FALSE;
    }
}

JNIEXPORT jstring JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightReport(
        JNIEnv* env, jobject, jlong ptr) {
    const auto* s = reinterpret_cast<night::NightStacker*>(ptr);
    std::string text;
    if (s) for (const std::string& line : s->log.lines) text += line + "\n";
    return env->NewStringUTF(text.c_str());
}

JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeNightRelease(
        JNIEnv*, jobject, jlong ptr) {
    delete reinterpret_cast<night::NightStacker*>(ptr);
}

// ===========================================================================
// HDR: MTB alignment + fast Mertens exposure fusion (HdrFusion.cpp)
// ===========================================================================

JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeFuseExposures(
        JNIEnv* env, jobject, jobjectArray inputs, jobject outBitmap) {
    const jsize count = env->GetArrayLength(inputs);
    if (count < 2) return JNI_FALSE;

    try {
        // Lock the output first: if it can't be written, fail in milliseconds instead of after
        // seconds of fusion. It stays locked until we return.
        LockedBitmap out(env, outBitmap);
        if (!out.ok()) {
            LOGE("HDR fusion: output bitmap couldn't be locked (error %d)", out.error());
            return JNI_FALSE;
        }
        std::vector<cv::Mat> frames;
        frames.reserve(static_cast<size_t>(count));
        for (jsize i = 0; i < count; ++i) {
            jobject bmp = env->GetObjectArrayElement(inputs, i);
            {
                LockedBitmap in(env, bmp);
                if (!in.ok()) {
                    LOGE("HDR fusion: input bitmap %d couldn't be locked (error %d)", static_cast<int>(i), in.error());
                    return JNI_FALSE;
                }
                cv::Mat rgb;
                cv::cvtColor(in.mat(), rgb, cv::COLOR_RGBA2RGB);
                frames.push_back(rgb);
            }
            env->DeleteLocalRef(bmp);
        }
        for (const auto& f : frames) {
            if (f.size() != frames[0].size()) {
                LOGE("HDR fusion: frame sizes differ");
                return JNI_FALSE;
            }
        }
        LOGI("HDR fusion: %d frames of %dx%d", static_cast<int>(count), frames[0].cols, frames[0].rows);

        // Whole-pixel alignment to the middle exposure that keeps the full size, then Mertens
        // on quarter-size frames plus full-resolution detail (several times faster than
        // Mertens at full size and far less memory, same look: tools/hdr-harness).
        const auto start = std::chrono::steady_clock::now();
        hdr::alignToMiddle(frames);
        const double alignMs = millisSince(start);
        cv::Mat fused = hdr::fuseFast(frames);
        frames.clear();
        LOGI("HDR fusion: aligned in %.0f ms, fused in %.0f ms", alignMs, millisSince(start) - alignMs);

        cv::Mat rgb8;
        fused.convertTo(rgb8, CV_8UC3, 255.0);

        if (out.mat().size() != rgb8.size()) {  // not expected any more (alignment keeps the size)
            LOGI("HDR fusion: result %dx%d, output %dx%d; resizing", rgb8.cols, rgb8.rows,
                 out.mat().cols, out.mat().rows);
            cv::resize(rgb8, rgb8, out.mat().size(), 0, 0, cv::INTER_AREA);
        }
        writeRgbToRgba(rgb8, out.mat());
        return JNI_TRUE;
    } catch (const std::exception& e) {  // cv::Exception, std::bad_alloc (Mertens is memory-hungry)
        LOGE("HDR fusion failed: %s", e.what());
        return JNI_FALSE;
    }
}

// ===========================================================================
// Portrait: person segmentation (PortraitSegNet.cpp, else face-seeded GrabCut) + lens
// bokeh, in place (PortraitEngine.cpp)
// ===========================================================================

// Both models arrive as direct ByteBuffers (native memory: the depth model is 67 MB, too much
// for the Java heap); OpenCV copies what it keeps, so the buffer can be dropped afterwards.
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeLoadPortraitModel(
        JNIEnv* env, jobject, jobject model) {
    const void* bytes = model ? env->GetDirectBufferAddress(model) : nullptr;
    const jlong size = bytes ? env->GetDirectBufferCapacity(model) : 0;
    const bool ok = size > 0 && portrait::loadSegmentationModel(static_cast<const char*>(bytes), static_cast<size_t>(size));
    if (!ok) LOGE("Portrait: segmentation model failed to load (%lld bytes)", static_cast<long long>(size));
    return ok ? JNI_TRUE : JNI_FALSE;
}

// The depth model (ONNX Runtime, PortraitDepthNet.cpp): the viewfinder's session (`preview`) or
// the photo's; ONNX Runtime copies what it keeps, so the buffer can be dropped.
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeLoadPortraitDepthModel(
        JNIEnv* env, jobject, jobject model, jboolean preview) {
    const void* bytes = model ? env->GetDirectBufferAddress(model) : nullptr;
    const jlong size = bytes ? env->GetDirectBufferCapacity(model) : 0;
    const auto t0 = std::chrono::steady_clock::now();
    const auto load = preview ? portrait::loadPreviewDepthModel : portrait::loadCaptureDepthModel;
    const bool ok = size > 0 && load(static_cast<const char*>(bytes), static_cast<size_t>(size));
    if (ok) {
        LOGI("Portrait: %s depth model loaded in %.0f ms", preview ? "viewfinder" : "photo", millisSince(t0));
    } else {
        LOGE("Portrait: depth model failed to load (%lld bytes)", static_cast<long long>(size));
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Frees Portrait's networks (waits for runs in progress) and hands the memory back to Android.
JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeUnloadPortraitModels(JNIEnv*, jobject) {
    portrait::unloadDepthModel();
    portrait::unloadSegmentationModel();
    mallopt(M_PURGE, 0);
}

namespace {

// A map passed as {width, height, values...} (copied into `buffer`, which the result views);
// anything else, or null, counts as none.
cv::Mat unpackMap(JNIEnv* env, jfloatArray packed, std::vector<jfloat>& buffer) {
    if (!packed) return {};
    const jsize n = env->GetArrayLength(packed);
    if (n <= 2) return {};
    buffer.resize(static_cast<size_t>(n));
    env->GetFloatArrayRegion(packed, 0, n, buffer.data());
    const int w = static_cast<int>(buffer[0]), h = static_cast<int>(buffer[1]);
    if (w <= 0 || h <= 0 || static_cast<jsize>(w) * h != n - 2) return {};
    return cv::Mat(h, w, CV_32F, buffer.data() + 2);
}

void packMap(const cv::Mat& m, std::vector<jfloat>& out) {
    out.push_back(static_cast<jfloat>(m.cols));
    out.push_back(static_cast<jfloat>(m.rows));
    for (int r = 0; r < m.rows; ++r) {
        const float* row = m.ptr<float>(r);
        out.insert(out.end(), row, row + m.cols);
    }
}

// Normalized head boxes passed as {left, top, right, bottom, ...}; null = none.
std::vector<cv::Rect2f> readFaceBoxes(JNIEnv* env, jfloatArray boxes) {
    std::vector<cv::Rect2f> faces;
    if (!boxes) return faces;
    const jsize n = env->GetArrayLength(boxes) / 4;
    std::vector<jfloat> v(static_cast<size_t>(n) * 4);
    if (n > 0) env->GetFloatArrayRegion(boxes, 0, n * 4, v.data());
    for (jsize i = 0; i < n; ++i) {
        const float l = v[i * 4], t = v[i * 4 + 1], r = v[i * 4 + 2], b = v[i * 4 + 3];
        if (r > l && b > t) faces.emplace_back(l, t, r - l, b - t);
    }
    return faces;
}

}  // namespace

// Live blur preview: writes the premultiplied background-blur overlay for [frame] into
// [overlay] (same size). [farness] (may be null) is the farness part of what
// nativePortraitPreviewDepth returned for a recent frame: with it the blur is graded by
// distance. [subject] (may be null) is its subject part, given while the picture has not
// moved since: then that is what stays sharp and the person network is not run. False without
// a loaded model or on failure.
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativePortraitPreview(
        JNIEnv* env, jobject, jobject frame, jobject overlay, jfloat strength, jfloatArray farness,
        jfloatArray subject) {
    std::vector<jfloat> farBuffer, subjectBuffer;
    cv::Mat farMat = unpackMap(env, farness, farBuffer);
    const cv::Mat subjectMat = unpackMap(env, subject, subjectBuffer);

    LockedBitmap in(env, frame);
    LockedBitmap out(env, overlay);
    if (!in.ok() || !out.ok() || in.mat().size() != out.mat().size()) return JNI_FALSE;
    try {
        // All of it on the calling thread: OpenCV runs a parallel_for_ inside another one
        // serially, so this outer single-stripe loop keeps the network's layers off the
        // worker threads. Spread over workers, each is busy a fraction of the time, and the
        // phone runs threads that are mostly idle on slow cores at low clock rates (measured
        // on a Pixel 10 Pro XL: 12-24 ms per frame back to back, 100 ms at one frame per
        // camera frame). One thread that is busy nearly all the time is clocked up instead.
        // While it runs, parallel loops on other threads are serial too (the flag is global):
        // fine for the depth thread, and the analyzer pauses during a capture.
        bool ok = false;
        double networkTime = 0, overlayTime = 0;
        cv::parallel_for_(cv::Range(0, 1), [&](const cv::Range&) {
            const auto t0 = std::chrono::steady_clock::now();
            const cv::Mat subjectProb = subjectMat.empty() ? portrait::personProbability(in.mat()) : subjectMat;
            if (subjectProb.empty()) return;
            networkTime = millisSince(t0);
            const auto t1 = std::chrono::steady_clock::now();
            portrait::renderPreviewOverlay(in.mat(), subjectProb, strength, out.mat(), &farMat, !subjectMat.empty());
            overlayTime = millisSince(t1);
            ok = true;
        });
        if (!ok) return JNI_FALSE;

        // Where the time goes, now and then (one analyzer thread calls this at a time).
        static int frames = 0;
        static double networkMs = 0, overlayMs = 0;
        networkMs += networkTime;
        overlayMs += overlayTime;
        if (++frames == 90) {
            LOGI("Portrait preview: network %.1f ms, overlay %.1f ms per frame, %s blur, on one thread",
                 networkMs / frames, overlayMs / frames, farMat.empty() ? "uniform" : "graded");
            frames = 0;
            networkMs = overlayMs = 0;
        }
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Portrait preview failed: %s", e.what());
        return JNI_FALSE;
    }
}

// Live blur grading: how far the background of [frame] (as nativePortraitPreview gets it) is
// from the subject (portrait::previewFarness), as {width, height, values...} ({0, 0} when the
// depth shows no usable range), and when [faceBoxes] (normalized {l, t, r, b, ...} found in
// this frame; null or empty = none) is empty or the person network does not mark its main
// face, also what the photo would keep sharp (portrait::previewSubject), appended as
// {width, height, values..., focus}; the farness is then measured from that subject's depth of
// field. [previousFocus] is the focus returned with the subject of the previous run when that
// was for the same scene, else negative: what is still at that distance stays the subject
// (portrait::PreviewFocus::level). Runs both networks, so it is far slower than a
// preview frame. Null without the models, on failure, or when there is neither.
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativePortraitPreviewDepth(
        JNIEnv* env, jobject, jobject frame, jfloatArray faceBoxes, jfloat previousFocus) {
    const std::vector<cv::Rect2f> faces = readFaceBoxes(env, faceBoxes);
    LockedBitmap in(env, frame);
    if (!in.ok()) return nullptr;
    try {
        const auto t0 = std::chrono::steady_clock::now();
        const cv::Mat subjectProb = portrait::personProbability(in.mat());
        if (subjectProb.empty()) return nullptr;
        const cv::Mat disparity = portrait::previewDisparity(in.mat());
        if (disparity.empty()) return nullptr;
        portrait::PreviewFocus focus;
        focus.level = previousFocus;
        portrait::PreviewChoice choice;
        const cv::Mat subject = portrait::previewSubject(in.mat(), subjectProb, disparity, faces, &focus, &choice);
        const cv::Mat far = portrait::previewFarness(subject.empty() ? subjectProb : subject, disparity, in.mat().size(),
                                                     subject.empty() ? nullptr : &focus);
        // Every run (about one a second while Portrait is open): how the subject was chosen,
        // so a blur that changes while nothing moves can be traced. Levels in percent of the
        // frame's depth range (100 = nearest), -1 = none.
        const auto percent = [](float level) { return level < 0 ? -1 : cvRound(level * 100.f); };
        LOGI("Portrait preview depth: %.0f ms, %s, %s: focus %d (was %d), vote %d, rival %d at %d%%, guess %d "
             "(agreement %d%%), kept %d%%, faces %d",
             millisSince(t0), far.empty() ? "no usable range" : "graded",
             subject.empty() ? (choice.person ? "people (the network backs a face)" : "no subject")
                             : (choice.network ? "subject by network + depth" : "subject by depth"),
             percent(choice.level), percent(choice.previous), percent(choice.vote), percent(choice.rival),
             cvRound(choice.rivalScore * 100.f), percent(choice.guess), percent(choice.agreement),
             cvRound(choice.kept * 100.f), static_cast<int>(faces.size()));
        if (far.empty() && subject.empty()) return nullptr;

        std::vector<jfloat> packed;
        packed.reserve(far.total() + subject.total() + 5);
        if (far.empty()) {
            packed.push_back(0.f);
            packed.push_back(0.f);
        } else {
            packMap(far, packed);
        }
        if (!subject.empty()) {
            packMap(subject, packed);
            packed.push_back(focus.level);
        }
        jfloatArray result = env->NewFloatArray(static_cast<jsize>(packed.size()));
        if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(packed.size()), packed.data());
        return result;
    } catch (const std::exception& e) {
        LOGE("Portrait preview depth failed: %s", e.what());
        return nullptr;
    }
}

// How far the picture moved since the previous analysis frame, as a fraction of the frame's
// long side: the fastest-moving part of a 4 x 4 grid, so a person moving in front of a still
// room counts as much as the whole view panning. [rgba] is the frame's RGBA_8888 plane (a
// direct buffer, rows [rowStride] bytes apart); [state] (portrait::kFrameMotionStateSize
// floats, the caller's, zeroed to start over) carries the previous frame's thumbnail. [shift]
// (2 floats, may be null) receives the whole picture's signed shift in long sides, NaN when
// unknown. -1 for the first frame, a new frame size, or bad arguments. See
// portrait::frameMotion.
JNIEXPORT jfloat JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeFrameMotion(
        JNIEnv* env, jobject, jobject rgba, jint width, jint height, jint rowStride, jfloatArray state,
        jfloatArray shift) {
    constexpr int kStateSize = portrait::kFrameMotionStateSize;
    auto* pixels = static_cast<uint8_t*>(rgba ? env->GetDirectBufferAddress(rgba) : nullptr);
    if (!pixels || width < 64 || height < 64 || rowStride < width * 4 || !state) return -1.f;
    if (env->GetDirectBufferCapacity(rgba) < static_cast<jlong>(rowStride) * (height - 1) + width * 4LL) return -1.f;
    if (env->GetArrayLength(state) < kStateSize) return -1.f;
    try {
        const cv::Mat frame(height, width, CV_8UC4, pixels, static_cast<size_t>(rowStride));
        // The Kotlin array has a fixed size; the engine's state is as long as its thumbnail.
        std::vector<float> previous(static_cast<size_t>(kStateSize));
        env->GetFloatArrayRegion(state, 0, kStateSize, previous.data());
        const int tw = static_cast<int>(previous[0]), th = static_cast<int>(previous[1]);
        if (tw > 0 && th > 0 && 2 + tw * th <= kStateSize) {
            previous.resize(static_cast<size_t>(2 + tw * th));
        } else {
            previous.clear();
        }
        cv::Point2f picture;
        const float moved = portrait::frameMotion(frame, previous, &picture);
        if (previous.size() <= static_cast<size_t>(kStateSize)) {
            env->SetFloatArrayRegion(state, 0, static_cast<jsize>(previous.size()), previous.data());
        }
        if (shift && env->GetArrayLength(shift) >= 2) {
            const jfloat xy[2] = {picture.x, picture.y};
            env->SetFloatArrayRegion(shift, 0, 2, xy);
        }
        return moved;
    } catch (const std::exception& e) {
        LOGE("Frame motion failed: %s", e.what());
        return -1.f;
    }
}

// Returns 0 on failure, else bit flags: 1 = done, 2 = the network made the subject mask, 8 =
// no face: the subject is what is at the distance in focus (2 | 8: the network's mask merged
// with it; neither: GrabCut), 4 = the blur is graded by depth (else uniform).
// ===========================================================================
// Zoom Enhance (ZoomEnhanceNet.cpp, ONNX Runtime)
// ===========================================================================

// The last nativeZoomEnhance run (enhancements run one at a time, from one queue).
static zoom::Stats gZoomLastRun;

// The model arrives as a direct ByteBuffer; ZoomEnhanceNet copies it.
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeLoadZoomEnhanceModel(
        JNIEnv* env, jobject, jobject model) {
    const void* bytes = model ? env->GetDirectBufferAddress(model) : nullptr;
    const jlong size = bytes ? env->GetDirectBufferCapacity(model) : 0;
    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = size > 0 && zoom::loadEnhanceModel(static_cast<const char*>(bytes), static_cast<size_t>(size));
    if (ok) {
        LOGI("Zoom Enhance: model loaded in %.0f ms", millisSince(t0));
    } else {
        LOGE("Zoom Enhance: model failed to load (%lld bytes)", static_cast<long long>(size));
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Upscales [src] into [out] (both ARGB_8888, normally the same size) through an
// inputWidth x inputHeight network input; see zoom::enhance.
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomEnhance(
        JNIEnv* env, jobject, jobject src, jint inputWidth, jint inputHeight, jfloat denoise,
        jfloat keepSigma, jobject out) {
    LockedBitmap source(env, src);
    LockedBitmap target(env, out);
    if (!source.ok() || !target.ok()) return JNI_FALSE;
    zoom::Stats stats;
    zoom::Finish finish;
    finish.keepSigma = keepSigma;
    const bool ok = zoom::enhance(source.mat(), cv::Size(inputWidth, inputHeight), denoise, finish, target.mat(), &stats);
    gZoomLastRun = stats;
    if (ok) {
        LOGI("Zoom Enhance: %dx%d -> %dx%d (input %dx%d, denoise %.2f): %d tiles on %s%s, network %.0f ms, total %.0f ms",
             source.mat().cols, source.mat().rows, target.mat().cols, target.mat().rows, inputWidth, inputHeight,
             denoise, stats.tiles, zoom::backendName(stats.backend),
             stats.fellBack ? " (the chosen backend failed)" : "", stats.networkMs, stats.totalMs);
    } else {
        LOGE("Zoom Enhance failed (model loaded: %d)", zoom::enhanceModelLoaded() ? 1 : 0);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

static bool zoomBackendFromId(jint id, zoom::Backend& backend) {
    if (id < 0 || id >= zoom::kBackendCount) return false;
    backend = static_cast<zoom::Backend>(id);
    return true;
}

// {ok, ms, cpuMs, maxDiff, meanDiff}; see zoom::probeBackend.
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomEnhanceProbe(
        JNIEnv* env, jobject, jint backendId) {
    zoom::Probe probe;
    zoom::Backend backend = zoom::Backend::Cpu;
    if (zoomBackendFromId(backendId, backend)) probe = zoom::probeBackend(backend);
    LOGI("Zoom Enhance probe %s: %s, %.0f ms (CPU %.0f ms), max diff %.4f, mean diff %.5f", zoom::backendName(backend),
         probe.ok ? "ran" : "unavailable", probe.ms, probe.cpuMs, probe.maxDiff, probe.meanDiff);
    const jfloat values[5] = {probe.ok ? 1.f : 0.f, static_cast<jfloat>(probe.ms), static_cast<jfloat>(probe.cpuMs),
                              probe.maxDiff, probe.meanDiff};
    jfloatArray result = env->NewFloatArray(5);
    if (result) env->SetFloatArrayRegion(result, 0, 5, values);
    return result;
}

JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomEnhanceSetBackend(
        JNIEnv*, jobject, jint backendId) {
    zoom::Backend backend = zoom::Backend::Cpu;
    if (zoomBackendFromId(backendId, backend)) zoom::setBackend(backend);
}

// {backend id, fellBack} of the last nativeZoomEnhance call.
JNIEXPORT jintArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomEnhanceLastRun(JNIEnv* env, jobject) {
    const zoom::Stats stats = gZoomLastRun;
    const jint values[2] = {static_cast<jint>(stats.backend), stats.fellBack ? 1 : 0};
    jintArray result = env->NewIntArray(2);
    if (result) env->SetIntArrayRegion(result, 0, 2, values);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativePortraitBokeh(
        JNIEnv* env, jobject, jobject bitmap, jfloatArray faceBoxes, jfloat strength, jfloat focusX, jfloat focusY,
        jfloatArray depthOut, jint depthWidth, jint depthHeight, jboolean freeDepthNetwork) {
    // A held tap (normalized); NaN = none.
    const bool tapped = std::isfinite(focusX) && std::isfinite(focusY);
    const cv::Point2f focusPoint(tapped ? focusX : 0.f, tapped ? focusY : 0.f);
    const std::vector<cv::Rect2f> faces = readFaceBoxes(env, faceBoxes);

    LockedBitmap bmp(env, bitmap);
    if (!bmp.ok()) return 0;
    try {
        // Each is empty without its model or when inference fails: GrabCut / uniform blur then.
        const auto t0 = std::chrono::steady_clock::now();
        const cv::Mat subjectProb = portrait::personProbability(bmp.mat());
        const double personMs = millisSince(t0);
        const auto t1 = std::chrono::steady_clock::now();
        const cv::Mat disparity = portrait::relativeDisparity(bmp.mat());
        const double depthMs = millisSince(t1);
        if (freeDepthNetwork) {
            // The network (about 270 MB) and the blur (about 150 MB) never at the same time.
            portrait::unloadDepthModel();
            mallopt(M_PURGE, 0);
        }
        // "Editable blur": the same depth, stretched back to the photo's shape
        // (depthWidth x depthHeight, row-major), before renderBokeh blurs the frame it came from.
        bool depthExported = false;
        if (depthOut != nullptr && !disparity.empty() && depthWidth > 0 && depthHeight > 0 &&
            env->GetArrayLength(depthOut) >= static_cast<jsize>(depthWidth) * depthHeight) {
            cv::Mat sized;
            cv::resize(disparity, sized, cv::Size(depthWidth, depthHeight), 0, 0, cv::INTER_LINEAR);
            if (!sized.isContinuous()) sized = sized.clone();
            env->SetFloatArrayRegion(depthOut, 0, depthWidth * depthHeight, sized.ptr<float>());
            depthExported = true;
        }
        const auto t2 = std::chrono::steady_clock::now();
        portrait::Stats stats;
        portrait::renderBokeh(bmp.mat(), faces, strength, &stats, nullptr, &subjectProb, &disparity,
                              tapped ? &focusPoint : nullptr);
        LOGI("Portrait: person %.0f ms, depth %.0f ms, render %.0f ms; faces=%d ignored=%d tap=%s trimmed=%d "
             "mask=%s blur=%s noise=%.2f subject=%.2f agreement=%.2f",
             personMs, depthMs, millisSince(t2), stats.faces, stats.facesIgnored ? 1 : 0,
             tapped ? "yes" : "no", stats.trimmed ? 1 : 0,
             stats.network ? (stats.byDepth ? "network+depth" : "network") : stats.byDepth ? "depth" : "grabcut",
             stats.graded ? "graded" : "uniform", stats.noiseSigma, stats.subjectArea, stats.networkDepthAgreement);
        return 1 | (stats.network ? 2 : 0) | (stats.graded ? 4 : 0) | (stats.byDepth ? 8 : 0) |
               (depthExported ? 16 : 0);
    } catch (const std::exception& e) {  // cv::Exception, std::bad_alloc
        LOGE("Portrait failed: %s", e.what());
        return 0;
    }
}

// ===========================================================================
// Palm timer (PalmDetector.cpp: MediaPipe's palm detection network + an open-hand check;
// HandLandmarks.cpp: MediaPipe's hand landmark network on the palms found, whose landmarks
// HandPose.kt judges; the older face-calibrated skin heuristic in PalmHeuristic.cpp is the
// fallback without the palm model).
// ===========================================================================

// The palm detection model ([model] = the ONNX file's content in a direct buffer; ONNX Runtime
// copies what it keeps).
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeLoadFaceModel(
        JNIEnv* env, jobject, jobject model) {
    const void* bytes = model ? env->GetDirectBufferAddress(model) : nullptr;
    const jlong size = bytes ? env->GetDirectBufferCapacity(model) : 0;
    const bool ok = size > 0 && face::loadModel(static_cast<const char*>(bytes), static_cast<size_t>(size));
    if (!ok) LOGE("Face detection model failed to load (%lld bytes)", static_cast<long long>(size));
    return ok ? JNI_TRUE : JNI_FALSE;
}

/** {box x, y, width, height, eyes' middle x, y, score} per face, in pixels of [bitmap]; null after an error. */
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeDetectFaces(
        JNIEnv* env, jobject, jobject bitmap, jint maxSide, jfloat minScore) {
    LockedBitmap bmp(env, bitmap);
    if (!bmp.ok()) return nullptr;
    try {
        std::vector<jfloat> values;
        for (const face::Face& f : face::detect(bmp.mat(), maxSide, minScore)) {
            values.insert(values.end(), {f.box.x, f.box.y, f.box.width, f.box.height, f.eyes.x, f.eyes.y, f.score});
        }
        jfloatArray out = env->NewFloatArray(static_cast<jsize>(values.size()));
        if (out) env->SetFloatArrayRegion(out, 0, static_cast<jsize>(values.size()), values.data());
        return out;
    } catch (const std::exception& e) {
        LOGE("Face detection failed: %s", e.what());
        return nullptr;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeLoadPalmModel(
        JNIEnv* env, jobject, jobject model) {
    const void* bytes = model ? env->GetDirectBufferAddress(model) : nullptr;
    const jlong size = bytes ? env->GetDirectBufferCapacity(model) : 0;
    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = size > 0 && palm::loadModel(static_cast<const char*>(bytes), static_cast<size_t>(size));
    if (ok) {
        LOGI("Palm timer: palm detection model loaded in %.0f ms (%lld bytes)", millisSince(t0),
             static_cast<long long>(size));
    } else {
        LOGE("Palm timer: palm detection model failed to load (%lld bytes)", static_cast<long long>(size));
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Palms in [bitmap] (upright frame): the network runs on each region of [regions] (normalized
// {l, t, r, b, ...}). Returns {networkMs, count, then per palm PALM_FIELDS values: score, palm
// box l t r b, hand box l t r b, 7 keypoints x y, palmPx, fingers, palmSkin, edges, fingerRuns,
// width, upright, open (0/1)}, all coordinates normalized to the bitmap; null without the model.
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeDetectPalms(
        JNIEnv* env, jobject, jobject bitmap, jfloatArray regions, jfloat minScore) {
    if (!palm::modelLoaded() || !regions) return nullptr;
    LockedBitmap bmp(env, bitmap);
    if (!bmp.ok()) return nullptr;
    const jsize n = env->GetArrayLength(regions) / 4;
    std::vector<jfloat> r(static_cast<size_t>(n) * 4);
    if (n > 0) env->GetFloatArrayRegion(regions, 0, n * 4, r.data());
    const cv::Mat& frame = bmp.mat();
    std::vector<cv::Rect> rects;
    for (jsize i = 0; i < n; ++i) {
        const int l = static_cast<int>(std::floor(r[i * 4] * frame.cols));
        const int t = static_cast<int>(std::floor(r[i * 4 + 1] * frame.rows));
        const int rr = static_cast<int>(std::ceil(r[i * 4 + 2] * frame.cols));
        const int b = static_cast<int>(std::ceil(r[i * 4 + 3] * frame.rows));
        if (rr > l && b > t) rects.emplace_back(l, t, rr - l, b - t);
    }
    std::vector<palm::Palm> palms;
    try {
        palms = palm::detect(frame, rects, minScore);
    } catch (const cv::Exception& e) {
        LOGE("Palm detection failed: %s", e.what());
        return nullptr;
    }
    constexpr int kFields = 1 + 4 + 4 + 2 * palm::kKeypoints + 8;
    std::vector<jfloat> out;
    out.reserve(2 + palms.size() * kFields);
    out.push_back(static_cast<jfloat>(palm::lastNetworkMs()));
    out.push_back(static_cast<jfloat>(palms.size()));
    for (const palm::Palm& p : palms) {
        out.push_back(p.score);
        for (const cv::Rect2f& b : {p.box, p.hand}) {
            out.push_back(b.x);
            out.push_back(b.y);
            out.push_back(b.x + b.width);
            out.push_back(b.y + b.height);
        }
        for (const cv::Point2f& k : p.keypoints) {
            out.push_back(k.x);
            out.push_back(k.y);
        }
        out.push_back(p.palmPx);
        out.push_back(p.fingers);
        out.push_back(p.palmSkin);
        out.push_back(p.edges);
        out.push_back(static_cast<jfloat>(p.fingerRuns));
        out.push_back(p.width);
        out.push_back(p.upright);
        out.push_back(p.open ? 1.f : 0.f);
    }
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(out.size()), out.data());
    return result;
}

// The hand landmark model (HandLandmarks.cpp; [model] = hand_landmark_full.onnx's content in a
// direct buffer). The palm timer's second stage: finger joints of the palms the detector found.
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeLoadHandLandmarkModel(
        JNIEnv* env, jobject, jobject model) {
    const void* bytes = model ? env->GetDirectBufferAddress(model) : nullptr;
    const jlong size = bytes ? env->GetDirectBufferCapacity(model) : 0;
    const auto t0 = std::chrono::steady_clock::now();
    const bool ok = size > 0 && hand::loadModel(static_cast<const char*>(bytes), static_cast<size_t>(size));
    if (ok) {
        LOGI("Palm timer: hand landmark model loaded in %.0f ms (%lld bytes)", millisSince(t0),
             static_cast<long long>(size));
    } else {
        LOGE("Palm timer: hand landmark model failed to load (%lld bytes)", static_cast<long long>(size));
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

// Hand landmarks for palms found in [bitmap] (the same upright frame nativeDetectPalms ran on).
// [palms]: per palm the palm box l t r b, wrist x y and middle finger base x y, normalized.
// Returns {networkMs, count, then per palm: ok (0/1), presence, handedness, 21 landmarks x y z in
// bitmap pixels} (HandLandmarks.parse), or null without the model.
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeHandLandmarks(
        JNIEnv* env, jobject, jobject bitmap, jfloatArray palms) {
    if (!hand::modelLoaded() || !palms) return nullptr;
    constexpr int kIn = 8;
    const jsize n = env->GetArrayLength(palms) / kIn;
    std::vector<jfloat> in(static_cast<size_t>(n) * kIn);
    if (n > 0) env->GetFloatArrayRegion(palms, 0, n * kIn, in.data());
    LockedBitmap bmp(env, bitmap);
    if (!bmp.ok()) return nullptr;
    const cv::Mat& frame = bmp.mat();
    const float W = static_cast<float>(frame.cols), H = static_cast<float>(frame.rows);
    constexpr int kFields = 3 + 3 * hand::kLandmarks;
    std::vector<jfloat> out(2 + static_cast<size_t>(n) * kFields, 0.f);
    out[1] = static_cast<jfloat>(n);
    hand::takeNetworkMs();
    for (jsize i = 0; i < n; ++i) {
        const jfloat* v = in.data() + static_cast<size_t>(i) * kIn;
        const cv::Rect2f box(v[0] * W, v[1] * H, (v[2] - v[0]) * W, (v[3] - v[1]) * H);
        const hand::Roi roi = hand::roiFromPalm(box, cv::Point2f(v[4] * W, v[5] * H), cv::Point2f(v[6] * W, v[7] * H));
        hand::Hand h;
        bool ok = false;
        try {
            ok = hand::run(frame, roi, h);
        } catch (const cv::Exception& e) {
            LOGE("Hand landmarks failed: %s", e.what());
        }
        if (!ok) continue;
        jfloat* o = out.data() + 2 + static_cast<size_t>(i) * kFields;
        o[0] = 1.f;
        o[1] = h.presence;
        o[2] = h.handedness;
        for (int k = 0; k < hand::kLandmarks; ++k) {
            o[3 + 3 * k] = h.landmarks[k].x;
            o[4 + 3 * k] = h.landmarks[k].y;
            o[5 + 3 * k] = h.landmarks[k].z;
        }
    }
    out[0] = static_cast<jfloat>(hand::takeNetworkMs());
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(out.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(out.size()), out.data());
    return result;
}

// Fallback without the model: face-calibrated skin segmentation + hand-shape scoring
// (PalmHeuristic.cpp). Returns null if no open palm, otherwise {left, top, right, bottom}
// normalized. otherFaces: normalized {l, t, r, b} per other person (may be null); their skin is
// ignored.
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeDetectOpenPalm(
        JNIEnv* env, jobject, jobject bitmap, jfloat faceL, jfloat faceT, jfloat faceR, jfloat faceB,
        jfloatArray otherFaces) {
    std::vector<jfloat> others;
    if (otherFaces) {
        const jsize n = env->GetArrayLength(otherFaces) / 4 * 4;
        others.resize(static_cast<size_t>(n));
        if (n > 0) env->GetFloatArrayRegion(otherFaces, 0, n, others.data());
    }
    LockedBitmap bmp(env, bitmap);
    if (!bmp.ok()) return nullptr;
    cv::Rect2f box;
    if (!palm::detectOpenPalmHeuristic(bmp.mat(), faceL, faceT, faceR, faceB, others, box)) return nullptr;
    jfloatArray result = env->NewFloatArray(4);
    const jfloat values[4] = {box.x, box.y, box.x + box.width, box.y + box.height};
    env->SetFloatArrayRegion(result, 0, 4, values);
    return result;
}

// ===========================================================================
// QR code + 1-D barcode decoding (OpenCV objdetect).
//
// Returns an interleaved array {format0, payload0, format1, payload1, ...} of raw
// bytes (payloads are not guaranteed to be valid UTF-8, so Kotlin decodes them),
// or null when nothing was decoded. For code i, cornersOut[8i..8i+7] receives the
// four (x, y) corners normalized to the bitmap size. At most cornersOut.length / 8
// codes are returned. tryHarder adds an inverted-image pass (for still images).
// qrCodes: false when QrReader (ZXing) has already found the QR codes.
// ===========================================================================

JNIEXPORT jobjectArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeDecodeCodes(
        JNIEnv* env, jobject, jobject bitmap, jfloatArray cornersOut, jboolean tryHarder, jboolean qrCodes) {
    struct Found {
        std::string format;
        std::string text;
        float corners[8];
    };
    const size_t maxCodes = cornersOut ? static_cast<size_t>(env->GetArrayLength(cornersOut) / 8) : 0;
    if (maxCodes == 0) return nullptr;

    cv::Mat gray;
    {
        LockedBitmap bmp(env, bitmap);
        if (!bmp.ok()) return nullptr;
        cv::cvtColor(bmp.mat(), gray, cv::COLOR_RGBA2GRAY);
    }
    if (gray.empty()) return nullptr;
    const float w = static_cast<float>(gray.cols);
    const float h = static_cast<float>(gray.rows);

    std::vector<Found> found;
    // Detector point outputs are N x 4 CV_32FC2 (layout varies); flatten to (4N) x 2 floats.
    auto toQuads = [](const cv::Mat& pts) -> cv::Mat {
        if (pts.empty()) return {};
        cv::Mat f;
        pts.convertTo(f, CV_32F);
        f = f.reshape(1, static_cast<int>(f.total() * f.channels() / 2));
        return f.cols == 2 ? f : cv::Mat();
    };
    auto add = [&](const std::string& format, const std::string& text, const cv::Mat& quads, size_t index) {
        if (text.empty() || found.size() >= maxCodes) return;
        for (const auto& f : found) if (f.text == text) return;
        Found f{format, text, {}};
        const int row = static_cast<int>(index * 4);
        if (quads.rows >= row + 4) {
            for (int i = 0; i < 4; ++i) {
                f.corners[2 * i] = std::clamp(quads.at<float>(row + i, 0) / w, 0.f, 1.f);
                f.corners[2 * i + 1] = std::clamp(quads.at<float>(row + i, 1) / h, 0.f, 1.f);
            }
        }
        found.push_back(std::move(f));
    };
    auto decodeQr = [&](const cv::Mat& img) {
        try {
            // Aruco-based detector: more robust to blur/perspective and finds several codes.
            static thread_local cv::QRCodeDetectorAruco aruco;
            std::vector<std::string> texts;
            cv::Mat pts;
            if (aruco.detectAndDecodeMulti(img, texts, pts)) {
                cv::Mat quads = toQuads(pts);
                for (size_t i = 0; i < texts.size(); ++i) add("QR_CODE", texts[i], quads, i);
            }
        } catch (const cv::Exception& e) {
            LOGE("QR (aruco) decode failed: %s", e.what());
        }
        if (!found.empty()) return;
        try {
            // The classic detector still wins on some small, sharp codes.
            static thread_local cv::QRCodeDetector classic;
            cv::Mat pts;
            std::string text = classic.detectAndDecode(img, pts);
            add("QR_CODE", text, toQuads(pts), 0);
        } catch (const cv::Exception& e) {
            LOGE("QR decode failed: %s", e.what());
        }
    };
    auto decodeBarcodes = [&](const cv::Mat& img) {
        try {
            static thread_local cv::barcode::BarcodeDetector barcode;
            std::vector<std::string> texts, types;
            cv::Mat pts;
            if (barcode.detectAndDecodeWithType(img, texts, types, pts)) {
                cv::Mat quads = toQuads(pts);
                for (size_t i = 0; i < texts.size(); ++i) {
                    add(i < types.size() && !types[i].empty() ? types[i] : "BARCODE", texts[i], quads, i);
                }
            }
        } catch (const cv::Exception& e) {
            LOGE("Barcode decode failed: %s", e.what());
        }
    };

    if (qrCodes) decodeQr(gray);
    decodeBarcodes(gray);
    if (found.empty() && tryHarder && qrCodes) {
        // Light-on-dark (inverted) QR codes.
        cv::Mat inverted;
        cv::bitwise_not(gray, inverted);
        decodeQr(inverted);
    }
    if (found.empty()) return nullptr;

    jclass byteArrayClass = env->FindClass("[B");
    if (!byteArrayClass) return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(found.size() * 2), byteArrayClass, nullptr);
    if (!result) return nullptr;
    std::vector<float> corners(found.size() * 8, 0.f);
    for (size_t i = 0; i < found.size(); ++i) {
        const std::string* parts[2] = {&found[i].format, &found[i].text};
        for (int p = 0; p < 2; ++p) {
            const auto len = static_cast<jsize>(parts[p]->size());
            jbyteArray bytes = env->NewByteArray(len);
            if (!bytes) return nullptr;
            env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte*>(parts[p]->data()));
            env->SetObjectArrayElement(result, static_cast<jsize>(i * 2 + p), bytes);
            env->DeleteLocalRef(bytes);
        }
        std::copy(found[i].corners, found[i].corners + 8, corners.begin() + static_cast<long>(i * 8));
    }
    env->SetFloatArrayRegion(cornersOut, 0, static_cast<jsize>(corners.size()), corners.data());
    return result;
}

// ===========================================================================
// Document scanning (Scan mode, ScanEngine.cpp)
// ===========================================================================

/**
 * Document outline in [bitmap]: 8 floats (TL TR BR BL, x/y normalized 0..1) and a 9th that is 1
 * when all four sides are clear edges, 0 when the outline needs checking. Null if none.
 */
JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeDetectDocument(
        JNIEnv* env, jobject, jobject bitmap) {
    LockedBitmap bmp(env, bitmap);
    if (!bmp.ok()) return nullptr;
    try {
        std::array<cv::Point2f, 4> q{};
        bool certain = false;
        if (!scan::detectDocument(bmp.mat(), q, &certain)) return nullptr;
        jfloat v[9];
        for (int i = 0; i < 4; ++i) {
            v[2 * i] = q[i].x;
            v[2 * i + 1] = q[i].y;
        }
        v[8] = certain ? 1.f : 0.f;
        jfloatArray out = env->NewFloatArray(9);
        if (out) env->SetFloatArrayRegion(out, 0, 9, v);
        return out;
    } catch (const std::exception& e) {
        LOGE("Document detection failed: %s", e.what());
        return nullptr;
    }
}

/**
 * Flattens the quad [cornersPx] (TL TR BR BL, pixels of [src]) into [out], whose size is the
 * page size, then applies the scan look [mode] (scan::Mode) in place.
 */
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeWarpDocument(
        JNIEnv* env, jobject, jobject src, jfloatArray cornersPx, jobject outBitmap, jint mode) {
    if (env->GetArrayLength(cornersPx) < 8) return JNI_FALSE;
    jfloat c[8];
    env->GetFloatArrayRegion(cornersPx, 0, 8, c);
    LockedBitmap in(env, src);
    LockedBitmap out(env, outBitmap);
    if (!in.ok() || !out.ok()) {
        LOGE("Document warp: bitmap couldn't be locked (%d, %d)", in.error(), out.error());
        return JNI_FALSE;
    }
    try {
        const std::array<cv::Point2f, 4> px = {
            cv::Point2f(c[0], c[1]), cv::Point2f(c[2], c[3]), cv::Point2f(c[4], c[5]), cv::Point2f(c[6], c[7])};
        cv::Mat& dst = out.mat();
        scan::warpDocument(in.mat(), px, dst);
        scan::applyLook(dst, mode);
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Document warp failed: %s", e.what());
        return JNI_FALSE;
    }
}

// Multi-shot scans (ScanMosaic.cpp). A match travels as floats, laid out as in ShotMatch.kt:
// verdict, magnification, agreement, the homography, then per cell its state, and its offsets.
constexpr int kShotCells = scan::GRID_COLS * scan::GRID_ROWS;
constexpr int kShotHeader = 12;
constexpr int kShotFloats = kShotHeader + 3 * kShotCells;

JNIEXPORT jfloatArray JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeMatchScanShot(
        JNIEnv* env, jobject, jobject page, jobject shot) {
    LockedBitmap map(env, page), closeUp(env, shot);
    if (!map.ok() || !closeUp.ok()) return nullptr;
    try {
        const scan::ShotMatch m = scan::matchShot(map.mat(), closeUp.mat());
        std::vector<jfloat> v(kShotFloats);
        v[0] = static_cast<jfloat>(m.verdict);
        v[1] = static_cast<jfloat>(m.magnification);
        v[2] = static_cast<jfloat>(m.agreement);
        const double w = m.toMap(2, 2);
        for (int i = 0; i < 9; ++i) v[3 + i] = static_cast<jfloat>(m.toMap.val[i] / w);
        for (int i = 0; i < kShotCells; ++i) {
            v[kShotHeader + i] = static_cast<jfloat>(m.cells[i]);
            v[kShotHeader + kShotCells + 2 * i] = m.offsets[i].x;
            v[kShotHeader + kShotCells + 2 * i + 1] = m.offsets[i].y;
        }
        jfloatArray out = env->NewFloatArray(kShotFloats);
        if (out) env->SetFloatArrayRegion(out, 0, kShotFloats, v.data());
        return out;
    } catch (const std::exception& e) {
        LOGE("Matching a close-up failed: %s", e.what());
        return nullptr;
    }
}

JNIEXPORT jlong JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeScanMosaicStart(
        JNIEnv* env, jobject, jobject page, jobject outBitmap) {
    LockedBitmap map(env, page), out(env, outBitmap);
    if (!map.ok() || !out.ok()) return 0;
    try {
        return reinterpret_cast<jlong>(new scan::Mosaic(map.mat(), out.mat()));
    } catch (const std::exception& e) {
        LOGE("Starting a merged scan failed: %s", e.what());
        return 0;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeScanMosaicAdd(
        JNIEnv* env, jobject, jlong mosaic, jobject page, jobject outBitmap, jobject shot, jfloatArray match) {
    if (!mosaic || env->GetArrayLength(match) != kShotFloats) return JNI_FALSE;
    std::vector<jfloat> v(kShotFloats);
    env->GetFloatArrayRegion(match, 0, kShotFloats, v.data());
    LockedBitmap map(env, page), out(env, outBitmap), closeUp(env, shot);
    if (!map.ok() || !out.ok() || !closeUp.ok()) return JNI_FALSE;
    try {
        scan::ShotMatch m;
        m.verdict = static_cast<int>(v[0]);
        m.magnification = v[1];
        for (int i = 0; i < 9; ++i) m.toMap.val[i] = v[3 + i];
        for (int i = 0; i < kShotCells; ++i) {
            m.cells[i] = static_cast<unsigned char>(v[kShotHeader + i]);
            m.offsets[i] = {v[kShotHeader + kShotCells + 2 * i], v[kShotHeader + kShotCells + 2 * i + 1]};
        }
        reinterpret_cast<scan::Mosaic*>(mosaic)->add(map.mat(), out.mat(), closeUp.mat(), m);
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Merging a close-up failed: %s", e.what());
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeScanMosaicEnd(JNIEnv*, jobject, jlong mosaic) {
    delete reinterpret_cast<scan::Mosaic*>(mosaic);
}

// ===========================================================================
// Zoom Enhance burst: multi-frame super-resolution merge (ZoomBurst.cpp)
// ===========================================================================

JNIEXPORT jlong JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomBurstCreate(
        JNIEnv*, jobject, jint gridWidth, jint gridHeight, jfloat crop) {
    if (gridWidth < 16 || gridHeight < 16) return 0;
    try {
        return reinterpret_cast<jlong>(new zoomsr::BurstMerger(cv::Size(gridWidth, gridHeight), crop));
    } catch (const std::exception& e) {
        LOGE("Zoom burst: create failed: %s", e.what());
        return 0;
    }
}

/** Adds one YUV_420_888 frame (converted to RGB here; the merger keeps only its grid-sized copy). */
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomBurstAddFrame(
        JNIEnv* env, jobject, jlong ptr, jobject yBuf, jobject uBuf, jobject vBuf, jint width, jint height,
        jint yRowStride, jint uvRowStride, jint uvPixelStride, jboolean fullRange) {
    auto* merger = reinterpret_cast<zoomsr::BurstMerger*>(ptr);
    if (!merger) return JNI_FALSE;
    auto* y = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBuf));
    auto* u = static_cast<uint8_t*>(env->GetDirectBufferAddress(uBuf));
    auto* v = static_cast<uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!y || !u || !v) return JNI_FALSE;
    try {
        cv::Mat rgb;
        if (!yuv::toRgb(y, u, v, width, height, yRowStride, uvRowStride, uvPixelStride,
                        fullRange ? yuv::Range::kFull : yuv::Range::kLimited, rgb)) {
            return JNI_FALSE;
        }
        return merger->addFrame(rgb) ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("Zoom burst: add frame failed: %s", e.what());
        return JNI_FALSE;
    }
}

/**
 * Finishes the merge: [gridOut] gets the merged image at the grid size, turned upright by
 * [rotationDegrees] (its size is the rotated one) and in the tone of [photo], the upright
 * still taken with the burst. Writes {frames received, frames merged, share
 * of the picture the merged frames matched, share blown out in the merge only; both in
 * percent} to [counts].
 */
JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomBurstFinish(
        JNIEnv* env, jobject, jlong ptr, jint rotationDegrees, jobject photo, jobject gridOut,
        jintArray counts) {
    auto* merger = reinterpret_cast<zoomsr::BurstMerger*>(ptr);
    if (!merger) return JNI_FALSE;
    LockedBitmap still(env, photo);
    LockedBitmap grid(env, gridOut);
    if (!still.ok() || !grid.ok()) return JNI_FALSE;
    try {
        cv::Mat rgb;
        if (!merger->finish(rgb)) return JNI_FALSE;
        const zoomsr::Stats& s = merger->stats();
        LOGI("Zoom burst: %d of %d frames merged (%d left out, %.0f%% matched) at %dx%d; prepare %.0f ms, "
             "align %.0f ms, merge %.0f ms, finish %.0f ms",
             s.merged, s.received, s.leftOut, s.matched * 100, rgb.cols, rgb.rows, s.prepareMs, s.alignMs, s.mergeMs,
             s.finishMs);
        if (counts && env->GetArrayLength(counts) >= 3) {
            const jint c[3] = {s.received, s.merged, static_cast<jint>(std::lround(s.matched * 100))};
            env->SetIntArrayRegion(counts, 0, 3, c);
        }
        rotateInPlace(rgb, rotationDegrees);
        if (rgb.cols != grid.mat().cols || rgb.rows != grid.mat().rows) {
            LOGE("Zoom burst: grid bitmap size mismatch");
            return JNI_FALSE;
        }
        const cv::Scalar before = cv::mean(rgb);
        const double blown = zoomsr::matchTone(rgb, still.mat());
        const cv::Scalar after = cv::mean(rgb);
        LOGI("Zoom burst: tone matched to the photo, mean RGB %.0f %.0f %.0f -> %.0f %.0f %.0f, %.0f%% blown out",
             before[0], before[1], before[2], after[0], after[1], after[2], blown * 100);
        if (counts && env->GetArrayLength(counts) >= 4) {
            const jint percent = static_cast<jint>(std::lround(blown * 100));
            env->SetIntArrayRegion(counts, 3, 1, &percent);
        }
        writeRgbToRgba(rgb, grid.mat());
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Zoom burst: finish failed: %s", e.what());
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeZoomBurstRelease(
        JNIEnv*, jobject, jlong ptr) {
    delete reinterpret_cast<zoomsr::BurstMerger*>(ptr);
}

}  // extern "C"// ---- Gyro delay (PictureMotion.cpp): how far the picture moved between small gray frames

extern "C" JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeMotionShrink(
        JNIEnv* env, jobject, jobject rgba, jint width, jint height, jint rowStride, jbyteArray out, jint outWidth,
        jint outHeight) {
    auto* pixels = static_cast<uint8_t*>(rgba ? env->GetDirectBufferAddress(rgba) : nullptr);
    if (!pixels || !out || width < 16 || height < 16 || rowStride < width * 4) return JNI_FALSE;
    if (env->GetDirectBufferCapacity(rgba) < static_cast<jlong>(rowStride) * (height - 1) + width * 4LL) return JNI_FALSE;
    try {
        cv::Mat small;
        motion::shrink(cv::Mat(height, width, CV_8UC4, pixels, static_cast<size_t>(rowStride)), small);
        if (small.cols != outWidth || small.rows != outHeight || !small.isContinuous() ||
            env->GetArrayLength(out) != small.cols * small.rows) return JNI_FALSE;
        env->SetByteArrayRegion(out, 0, small.cols * small.rows, reinterpret_cast<const jbyte*>(small.data));
        return JNI_TRUE;
    } catch (const std::exception& e) {
        LOGE("Picture motion: shrink failed: %s", e.what());
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeMotionCreate(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(new (std::nothrow) motion::Tracker());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeMotionNext(
        JNIEnv* env, jobject, jlong ptr, jbyteArray gray, jint width, jint height, jfloatArray out) {
    auto* tracker = reinterpret_cast<motion::Tracker*>(ptr);
    if (!tracker || !gray || !out || width < 16 || height < 16 || env->GetArrayLength(gray) != width * height ||
        env->GetArrayLength(out) < 5) return JNI_FALSE;
    try {
        cv::Mat frame(height, width, CV_8UC1);
        env->GetByteArrayRegion(gray, 0, width * height, reinterpret_cast<jbyte*>(frame.data));
        motion::Shift shift;
        const bool ok = tracker->next(frame, shift);
        const jfloat v[5] = {shift.dx, shift.dy, shift.turn, shift.growth, static_cast<jfloat>(shift.blocks)};
        env->SetFloatArrayRegion(out, 0, 5, v);
        return ok ? JNI_TRUE : JNI_FALSE;
    } catch (const std::exception& e) {
        LOGE("Picture motion failed: %s", e.what());
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_fearmikey_camera_data_engine_processing_NativeVisionBridge_nativeMotionRelease(JNIEnv*, jobject, jlong ptr) {
    delete reinterpret_cast<motion::Tracker*>(ptr);
}


