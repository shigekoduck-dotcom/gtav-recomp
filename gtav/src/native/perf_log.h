// gtav - detailed logging: the startup system report and the periodic performance log.
//
// LogSystemReport() writes, once at renderer start, what a bug report needs about the machine:
// this build, OS and device (Android: manufacturer, model, SoC, Android version), CPU, memory.
// PerfFrame() is called for every presented frame; every --gtav_perf_log_seconds it logs FPS,
// frame-time percentiles (median, 95th, 99th, 1% and 0.1% lows), stutters, process memory and the
// device's thermal state (Android). Ported in spirit from 5Pocket-enhanced's performance HUD /
// benchmark export (FPS, frame-time percentiles, slow frames, thermal status).
#pragma once

#include <chrono>

namespace gtav::native::perf {

void LogSystemReport();
void PerfFrame(std::chrono::steady_clock::time_point now);

}  // namespace gtav::native::perf
