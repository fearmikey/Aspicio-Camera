// Desktop harness for Zoom Enhance's burst merge (app/src/main/cpp/ZoomBurst.cpp) and its
// upscaler (ZoomEnhanceNet.cpp). Not part of the Android build. Driven by burst.py:
//
//   zoom_burst selftest
//       a large moving subject and the tone match, checked against known answers
//   zoom_burst merge <out.ppm> <gridW> <gridH> <crop> <sharpen> <frame.ppm>...
//       merges the frames (all one size) onto the grid; prints timings and frame counts
//   zoom_burst enhance <model.onnx> <in.ppm> <inputW> <inputH> <outW> <outH> <denoise> <out.ppm> [keepSigma]
//       Zoom Enhance: <in> resized to the network input, 4x, resized to <out>'s size
//
// PPM (P6) in and out, so the harness needs only OpenCV core + imgproc (and ONNX Runtime).
#include "ZoomBurst.hpp"
#include "ZoomEnhanceNet.hpp"

#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>
#include <vector>

namespace {

cv::Mat readPpm(const std::string& path) {
    std::ifstream in(path, std::ios::binary);
    std::string magic;
    int w = 0, h = 0, maxv = 0;
    in >> magic >> w >> h >> maxv;
    in.get();
    if (magic != "P6" || w <= 0 || h <= 0 || maxv != 255) {
        std::cerr << "not a P6 PPM: " << path << "\n";
        std::exit(2);
    }
    cv::Mat rgb(h, w, CV_8UC3);
    in.read(reinterpret_cast<char*>(rgb.data), static_cast<std::streamsize>(rgb.total() * 3));
    return rgb;
}

void writePpm(const std::string& path, const cv::Mat& rgb) {
    std::ofstream out(path, std::ios::binary);
    out << "P6\n" << rgb.cols << " " << rgb.rows << "\n255\n";
    cv::Mat c = rgb.isContinuous() ? rgb : rgb.clone();
    out.write(reinterpret_cast<const char*>(c.data), static_cast<std::streamsize>(c.total() * 3));
}

double millisSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

int merge(int argc, char** argv) {
    if (argc < 8) return 1;
    const std::string outPath = argv[2];
    const cv::Size grid(std::atoi(argv[3]), std::atoi(argv[4]));
    const double crop = std::atof(argv[5]);
    const double sharpen = std::atof(argv[6]);
    std::vector<cv::Mat> frames;
    for (int i = 7; i < argc; ++i) frames.push_back(readPpm(argv[i]));
    const auto start = std::chrono::steady_clock::now();
    zoomsr::BurstMerger merger(grid, crop, sharpen);
    for (const cv::Mat& f : frames) merger.addFrame(f);
    cv::Mat out;
    if (!merger.finish(out)) {
        std::cerr << "merge failed\n";
        return 3;
    }
    const double total = millisSince(start);
    const zoomsr::Stats& s = merger.stats();
    std::printf("merge: %d received, %d merged, %d left out, matched %.2f; prepare %.1f ms, align %.1f ms, merge %.1f ms, "
                "finish %.1f ms, total %.1f ms (frames %dx%d -> grid %dx%d)\n",
                s.received, s.merged, s.leftOut, s.matched, s.prepareMs, s.alignMs, s.mergeMs, s.finishMs, total,
                frames[0].cols, frames[0].rows, grid.width, grid.height);
    writePpm(outPath, out);
    return 0;
}

int enhance(int argc, char** argv) {
    if (argc < 10) return 1;
    std::ifstream f(argv[2], std::ios::binary);
    std::vector<char> model((std::istreambuf_iterator<char>(f)), std::istreambuf_iterator<char>());
    if (!zoom::loadEnhanceModel(model.data(), model.size())) {
        std::cerr << "model not loaded\n";
        return 3;
    }
    const cv::Mat rgb = readPpm(argv[3]);
    const cv::Size input(std::atoi(argv[4]), std::atoi(argv[5]));
    const cv::Size outSize(std::atoi(argv[6]), std::atoi(argv[7]));
    const float denoise = static_cast<float>(std::atof(argv[8]));
    zoom::Finish finish;
    if (argc > 10) finish.keepSigma = static_cast<float>(std::atof(argv[10]));
    cv::Mat rgba, dst(outSize, CV_8UC4);
    cv::cvtColor(rgb, rgba, cv::COLOR_RGB2RGBA);
    zoom::Stats stats;
    if (!zoom::enhance(rgba, input, denoise, finish, dst, &stats)) {
        std::cerr << "enhance failed\n";
        return 3;
    }
    std::printf("enhance: input %dx%d, %d tiles, network %.1f ms, total %.1f ms\n", input.width, input.height,
                stats.tiles, stats.networkMs, stats.totalMs);
    cv::Mat out;
    cv::cvtColor(dst, out, cv::COLOR_RGBA2RGB);
    writePpm(argv[9], out);
    return 0;
}

// Checks with a known answer; exit code 4 when one fails.
int selftest() {
    int failed = 0;
    auto check = [&](bool ok, const char* what, double value) {
        std::printf("%s %s (%.2f)\n", ok ? "ok  " : "FAIL", what, value);
        failed += !ok;
    };
    cv::RNG rng(7);
    auto texture = [&](cv::Size size) {
        cv::Mat small(size.height / 4, size.width / 4, CV_8UC3), m;
        rng.fill(small, cv::RNG::UNIFORM, 0, 256);
        cv::resize(small, m, size, 0, 0, cv::INTER_CUBIC);
        return m;
    };
    // A still background and a contrasty subject over half of the frame that moves 6 pixels per
    // frame: the background must stay as sharp as in one frame.
    const cv::Size size(1200, 900);
    const cv::Mat back = texture(size) * 0.4 + cv::Scalar::all(60);
    const cv::Mat subject = texture(cv::Size(700, 800));
    zoomsr::BurstMerger merger(size);
    for (int k = 0; k < 8; ++k) {
        cv::Mat f = back.clone();
        subject.copyTo(f(cv::Rect(200 + 6 * k, 50, 700, 800)));
        merger.addFrame(f);
    }
    cv::Mat merged;
    const bool ok = merger.finish(merged);
    const cv::Rect still(1000, 100, 180, 700);
    zoomsr::BurstMerger alone(size);  // the background by itself, through the same sharpening
    for (int k = 0; k < 8; ++k) alone.addFrame(back);
    cv::Mat want;
    alone.finish(want);
    const double diff = ok ? cv::norm(merged(still), want(still), cv::NORM_L1) / (still.area() * 3.0) : 1e9;
    double moved = 0;  // what a merge locked onto the subject would get
    {
        cv::Mat sum = cv::Mat::zeros(still.size(), CV_32FC3), f;
        for (int k = 0; k < 8; ++k) {
            back(still - cv::Point(6 * k, 0)).convertTo(f, CV_32FC3);
            sum += f / 8;
        }
        back(still).convertTo(f, CV_32FC3);
        moved = cv::norm(sum, f, cv::NORM_L1) / (still.area() * 3.0);
    }
    check(merger.stats().merged > 4 && diff < 0.1 * moved, "background next to a large moving subject: mean error", diff);
    std::printf("info locked onto the subject it would be (%.2f)\n", moved);
    // Tone: the burst is darker and warmer than the still.
    cv::Mat photo, dark;
    cv::GaussianBlur(texture(size), dark, cv::Size(0, 0), 6);
    cv::Mat lut(1, 256, CV_8UC3);
    for (int v = 0; v < 256; ++v) {
        const double g = std::pow(v / 255.0, 0.7) * 255;
        lut.at<cv::Vec3b>(0, v) = cv::Vec3b(cv::saturate_cast<uchar>(g * 0.95), cv::saturate_cast<uchar>(g), cv::saturate_cast<uchar>(g));
    }
    cv::Mat bright;
    cv::LUT(dark, lut, bright);
    cv::cvtColor(bright, photo, cv::COLOR_RGB2RGBA);
    const double before = cv::norm(dark, bright, cv::NORM_L1) / (size.area() * 3.0);
    zoomsr::matchTone(dark, photo);
    const double after = cv::norm(dark, bright, cv::NORM_L1) / (size.area() * 3.0);
    check(before > 15 && after < 2, "tone matched to the still: mean error", after);
    // A burst that is blown out over a third of the picture: reported, and brought to the
    // still's level rather than left white.
    cv::Mat blown(300, 400, CV_8UC3, cv::Scalar(120, 90, 80)), still2(300, 400, CV_8UC4, cv::Scalar(100, 80, 70, 255));
    blown(cv::Rect(0, 0, 133, 300)).setTo(cv::Scalar(255, 160, 140));
    still2(cv::Rect(0, 0, 133, 300)).setTo(cv::Scalar(180, 140, 120, 255));
    const double share = zoomsr::matchTone(blown, still2);
    check(std::abs(share - 0.33) < 0.02, "blown-out share of the burst", share);
    const double left = std::abs(blown.at<cv::Vec3b>(150, 50)[0] - 180.0);
    check(left <= 3, "blown-out area takes the still's level: error", left);
    return failed ? 4 : 0;
}

}  // namespace

int main(int argc, char** argv) {
    // The app's OpenCV pool (vision_jni.cpp kOpenCvThreads), so timings scale to the phone.
    const char* threads = std::getenv("ZOOM_BURST_THREADS");
    cv::setNumThreads(threads ? std::atoi(threads) : 4);
    const std::string mode = argc > 1 ? argv[1] : "";
    int rc = 1;
    if (mode == "merge") rc = merge(argc, argv);
    if (mode == "enhance") rc = enhance(argc, argv);
    if (mode == "selftest") rc = selftest();
    if (rc == 1) {
        std::cerr << "usage: zoom_burst selftest\n"
                     "       zoom_burst merge <out.ppm> <gridW> <gridH> <crop> <sharpen> <frame.ppm>...\n"
                     "       zoom_burst enhance <model.onnx> <in.ppm> <inW> <inH> <outW> <outH> <denoise> <out.ppm> [keepSigma]\n";
    }
    return rc;
}
