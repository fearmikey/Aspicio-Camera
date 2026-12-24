// Simulated handheld Night bursts in ever less light, merged with the app's own code
// (NightAlign, NightMerge, NightDenoise) and, for comparison, with OpenCV's AlignMTB, which the
// app used before. Prints the alignment error, and the PSNR of the brightened luma.
// Usage: night_harness <width> <height> <raw RGB8 file> [output prefix]
#include "NightAlign.hpp"
#include "NightDenoise.hpp"
#include "NightMerge.hpp"

#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>

namespace {

constexpr int kFrames = 12;

// Brightened luma (16-bit, display-encoded) of a frame sum, exposed like the scene in full light.
cv::Mat develop(const cv::Mat& sum, int frames, double light) {
    cv::Mat f, luma;
    sum.convertTo(f, CV_32F, 1.0 / (255.0 * frames));
    cv::pow(f, 2.2, f);
    f /= light;
    cv::min(f, 1.0, f);
    cv::pow(f, 1.0 / 2.2, f);
    cv::cvtColor(f, luma, cv::COLOR_RGB2GRAY);
    luma.convertTo(luma, CV_16U, 65535.0);
    return luma;
}

double psnr(const cv::Mat& a, const cv::Mat& b) {
    const cv::Rect in(100, 100, a.cols - 200, a.rows - 200);
    return 20.0 * std::log10(65535.0 / std::max(1e-9, cv::norm(a(in), b(in), cv::NORM_L2) / std::sqrt(in.area())));
}

void save(const std::string& path, const cv::Mat& luma) {
    cv::Mat out;
    luma.convertTo(out, CV_8U, 1.0 / 257.0);
    std::ofstream(path, std::ios::binary).write(reinterpret_cast<const char*>(out.data), static_cast<long>(out.total()));
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 4) return 1;
    const int w = std::stoi(argv[1]);
    const int h = std::stoi(argv[2]);
    cv::setNumThreads(4);
    cv::Mat truth8(h, w, CV_8UC3), scene;
    std::ifstream(argv[3], std::ios::binary).read(reinterpret_cast<char*>(truth8.data), static_cast<long>(truth8.total() * 3));
    truth8.convertTo(scene, CV_32F, 1.0 / 255.0);
    cv::pow(scene, 2.2, scene);

    std::printf("light | align error px, mean (max): MTB, new | PSNR dB: MTB merge, new merge, + noise reduction | ms per align, denoise\n");
    for (const double light : {1.0, 0.1, 0.03, 0.01, 0.005}) {
        cv::RNG rng(7);
        const auto mtb = cv::createAlignMTB(5, 4, true);
        night::Aligner aligner;
        night::RobustSum before, after;
        cv::Mat refSmall, truth;
        double err[2] = {0, 0}, worst[2] = {0, 0}, alignMs = 0;
        for (int i = 0; i < kFrames; ++i) {
            const cv::Point2d t = i ? cv::Point2d(rng.uniform(-60.0, 60.0), rng.uniform(-60.0, 60.0)) : cv::Point2d();
            const cv::Mat move = (cv::Mat_<double>(2, 3) << 1, 0, -t.x, 0, 1, -t.y);
            cv::Mat f, noise(scene.size(), CV_32FC3), sd, rgb, gray, small;
            cv::warpAffine(scene, f, move, scene.size(), cv::INTER_LINEAR, cv::BORDER_REFLECT);
            // Shot + read noise, smeared over a few pixels like a camera's processed frames.
            rng.fill(noise, cv::RNG::NORMAL, 0, 1);
            cv::GaussianBlur(noise, noise, cv::Size(0, 0), 1.0);
            noise *= 3.5;
            cv::sqrt(f * (light * 2e-3) + cv::Scalar::all(4e-5), sd);
            f = f * light + noise.mul(sd);
            cv::max(f, 0.0, f);
            cv::pow(f, 1.0 / 2.2, f);
            f.convertTo(rgb, CV_8U, 255.0);
            cv::cvtColor(rgb, gray, cv::COLOR_RGB2GRAY);
            cv::resize(gray, small, cv::Size(w / 4, h / 4), 0, 0, cv::INTER_AREA);
            if (i == 0) {
                refSmall = small.clone();
                aligner.setReference(small);
                before.add(rgb, cv::Mat());
                after.add(rgb, cv::Mat());
                continue;
            }
            const auto start = std::chrono::steady_clock::now();
            const cv::Point2d fresh = aligner.align(small);
            alignMs += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
            const cv::Point old = mtb->calculateShift(refSmall, small);
            const cv::Point2d found[2] = {cv::Point2d(old), fresh};
            night::RobustSum* sums[2] = {&before, &after};
            for (int k = 0; k < 2; ++k) {
                const double e = cv::norm(found[k] * 4.0 - t);
                err[k] += e / (kFrames - 1);
                worst[k] = std::max(worst[k], e);
                // As mergeNightFrame: too large a shift or too little in common is left out.
                if (std::max(std::abs(found[k].x), std::abs(found[k].y)) > 0.04 * small.cols) continue;
                cv::Mat ms = (cv::Mat_<double>(2, 3) << 1, 0, found[k].x, 0, 1, found[k].y), as, full;
                cv::warpAffine(small, as, ms, small.size(), cv::INTER_LINEAR, cv::BORDER_REFLECT);
                const night::Match match = night::matchWeights(refSmall, as);
                if (match.meanWeight < night::kMinMeanWeight) continue;
                ms.at<double>(0, 2) *= 4;
                ms.at<double>(1, 2) *= 4;
                cv::warpAffine(rgb, full, ms, rgb.size(), cv::INTER_CUBIC, cv::BORDER_REFLECT);
                sums[k]->add(full, match.weights);
            }
        }
        const int nBefore = before.frames(), nAfter = after.frames();
        const cv::Mat a = develop(before.frameSum(), nBefore, light);
        cv::Mat b = develop(after.frameSum(), nAfter, light);
        cv::Mat sceneSum;
        truth8.convertTo(sceneSum, CV_16U);
        truth = develop(sceneSum, 1, 1.0);
        const double pa = psnr(a, truth), pb = psnr(b, truth);
        const double strength = night::denoiseStrength(night::lumaNoise(b) / 257.0);
        if (argc > 4) save(std::string(argv[4]) + "_" + std::to_string(light) + "_old.gray", a);
        const auto start = std::chrono::steady_clock::now();
        night::denoiseLuma(b, strength);
        const double denoiseMs = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
        if (argc > 4) save(std::string(argv[4]) + "_" + std::to_string(light) + "_new.gray", b);
        std::printf("%.3f | %.1f (%.1f), %.2f (%.2f) | %.1f [%d frames], %.1f [%d], %.1f (strength %.2f) | %.0f, %.0f\n", light,
                    err[0], worst[0], err[1], worst[1], pa, nBefore, pb, nAfter, psnr(b, truth), strength,
                    alignMs / (kFrames - 1), denoiseMs);
    }
}
