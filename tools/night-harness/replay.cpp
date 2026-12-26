// Runs a burst recorded on a phone ("Save Night test data") through the app's own native Night code.
// Called by replay.py, which unpacks the zip:
//   night_replay <width> <height> <full range 0/1> <zoom> <min gain> <max gain> <rotation> <out.rgb> <frame> ...
// Frames ending in .res hold each byte minus the prediction of NightTestZip.kt, others plain I420.
#include "NightPipeline.hpp"

#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdio>
#include <fstream>
#include <string>
#include <vector>

namespace {

// Undoes NightTestZip.encode's prediction: the average of the left and the upper neighbor.
void unpredict(std::vector<uint8_t>& data, int width, int height) {
    size_t start = 0;
    for (int plane = 0; plane < 3; ++plane) {
        const int w = plane ? width / 2 : width, h = plane ? height / 2 : height;
        for (int r = 0; r < h; ++r, start += static_cast<size_t>(w)) {
            for (int c = 0; c < w; ++c) {
                const int left = c ? data[start + c - 1] : 0, up = r ? data[start + c - w] : 0;
                data[start + c] = static_cast<uint8_t>(data[start + c] + ((left + up) >> 1));
            }
        }
    }
}

double nowMs() {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

}  // namespace

int main(int argc, char** argv) {
    if (argc < 10) return 2;
    const int width = std::stoi(argv[1]), height = std::stoi(argv[2]);
    const yuv::Range range = std::stoi(argv[3]) ? yuv::Range::kFull : yuv::Range::kLimited;
    const int rotation = std::stoi(argv[7]);
    cv::setNumThreads(4);  // as in the app
    night::NightStacker stacker(width, height, false, std::stod(argv[4]));
    const size_t luma = static_cast<size_t>(width) * height, chroma = static_cast<size_t>(width / 2) * (height / 2);
    double ms = 0;
    for (int i = 9; i < argc; ++i) {
        const std::string path = argv[i];
        std::vector<uint8_t> data(luma + 2 * chroma);
        std::ifstream in(path, std::ios::binary);
        if (!in.read(reinterpret_cast<char*>(data.data()), static_cast<std::streamsize>(data.size()))) {
            std::fprintf(stderr, "%s is too short\n", path.c_str());
            return 1;
        }
        if (path.size() > 4 && path.compare(path.size() - 4, 4, ".res") == 0) unpredict(data, width, height);
        const double start = nowMs();
        stacker.add({data.data(), data.data() + luma, data.data() + luma + chroma, width, width / 2, 1, range});
        ms += nowMs() - start;
    }
    cv::Mat rgb;
    const double start = nowMs();
    if (!stacker.finish(std::stod(argv[5]), std::stod(argv[6]), rgb)) return 1;
    const double finishMs = nowMs() - start;
    for (const std::string& line : stacker.log.lines) std::printf("%s\n", line.c_str());
    std::printf("%.0f ms per frame, %.0f ms to finish\n", ms / (argc - 9), finishMs);
    if (rotation == 90) cv::rotate(rgb, rgb, cv::ROTATE_90_CLOCKWISE);
    if (rotation == 180) cv::rotate(rgb, rgb, cv::ROTATE_180);
    if (rotation == 270) cv::rotate(rgb, rgb, cv::ROTATE_90_COUNTERCLOCKWISE);
    std::ofstream(argv[8], std::ios::binary).write(reinterpret_cast<const char*>(rgb.data), static_cast<std::streamsize>(rgb.total() * 3));
}
