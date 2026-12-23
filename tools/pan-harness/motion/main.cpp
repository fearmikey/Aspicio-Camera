// Runs the app's PictureMotion over raw gray frames: picture_motion W H < frames.gray > motion.csv
// (frame, dx, dy, turn, growth, blocks, together, spread; one line per frame) and prints the time per frame.
#include "PictureMotion.hpp"

#include <opencv2/imgproc.hpp>

#include <chrono>
#include <cstdio>
#include <cstdlib>

int main(int argc, char** argv) {
    if (argc < 3) return 2;
    const int w = std::atoi(argv[1]), h = std::atoi(argv[2]);
    cv::setNumThreads(1);
    cv::Mat frame(h, w, CV_8UC1);
    motion::Tracker tracker;
    double ms = 0;
    int n = 0;
    std::puts("i,dx,dy,turn,growth,blocks,together,spread,ok");
    while (std::fread(frame.data, 1, static_cast<size_t>(w) * h, stdin) == static_cast<size_t>(w) * h) {
        motion::Shift s;
        const auto begin = std::chrono::steady_clock::now();
        const bool ok = tracker.next(frame, s);
        ms += std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - begin).count();
        std::printf("%d,%.5f,%.5f,%.7f,%.7f,%d,%d,%.4f,%d\n", n++, s.dx, s.dy, s.turn, s.growth, s.blocks, s.together, s.spread, ok);
    }
    std::fprintf(stderr, "%d frames, %.2f ms each\n", n, n ? ms / n : 0);
}
