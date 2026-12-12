// gtav - detailed logging: the startup system report and the periodic performance log.

#include "perf_log.h"

#include <rex/cvar.h>
#include <rex/logging.h>

#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <psapi.h>
#else
#include <sys/utsname.h>
#include <unistd.h>
#endif
#ifdef __ANDROID__
#include <dlfcn.h>
#include <sys/system_properties.h>
#endif
#ifdef __APPLE__
#include <sys/sysctl.h>
#include <mach/mach.h>
#endif

#ifndef GTAV_BUILD_VERSION
#define GTAV_BUILD_VERSION "unknown"
#endif

REXCVAR_DEFINE_INT32(gtav_perf_log_seconds, 30, "GTAV",
                     "Log FPS, frame-time percentiles, stutters, memory and thermal state every N seconds of "
                     "play (0 = off)");

namespace gtav::native::perf {
namespace {

using Clock = std::chrono::steady_clock;

#ifdef __ANDROID__
std::string Prop(const char* name) {
  char value[PROP_VALUE_MAX] = {};
  __system_property_get(name, value);
  return value;
}

// AThermal (API 30, libandroid): looked up at run time so the library loads on any device.
int ThermalStatus() {
  using Acquire = void* (*)();
  using Status = int (*)(void*);
  static void* manager = [] {
    void* lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    auto acquire = lib ? reinterpret_cast<Acquire>(dlsym(lib, "AThermal_acquireManager")) : nullptr;
    return acquire ? acquire() : nullptr;
  }();
  static auto status = [] {
    void* lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    return lib ? reinterpret_cast<Status>(dlsym(lib, "AThermal_getCurrentThermalStatus")) : nullptr;
  }();
  return manager && status ? status(manager) : -1;
}

const char* ThermalName(int s) {
  switch (s) {
    case 0: return "none";
    case 1: return "light";
    case 2: return "moderate";
    case 3: return "severe";
    case 4: return "critical";
    case 5: return "emergency";
    case 6: return "shutdown";
    default: return "unknown";
  }
}
#endif

#if defined(__linux__)
// "Key:   value" from a /proc file.
std::string ProcField(const char* file, const char* key) {
  std::ifstream in(file);
  std::string line;
  size_t n = std::strlen(key);
  while (std::getline(in, line)) {
    if (line.compare(0, n, key) == 0) {
      size_t colon = line.find(':');
      if (colon == std::string::npos) continue;
      size_t start = line.find_first_not_of(" \t", colon + 1);
      return start == std::string::npos ? "" : line.substr(start);
    }
  }
  return "";
}
#endif

// Resident memory of this process in MB (0 when unknown).
uint64_t ResidentMB() {
#if defined(__linux__)
  std::ifstream in("/proc/self/statm");
  uint64_t size = 0, resident = 0;
  if (in >> size >> resident) return resident * uint64_t(sysconf(_SC_PAGESIZE)) >> 20;
  return 0;
#elif defined(_WIN32)
  PROCESS_MEMORY_COUNTERS pmc = {};
  if (K32GetProcessMemoryInfo(GetCurrentProcess(), &pmc, sizeof(pmc))) return pmc.WorkingSetSize >> 20;
  return 0;
#elif defined(__APPLE__)
  mach_task_basic_info info = {};
  mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
  if (task_info(mach_task_self(), MACH_TASK_BASIC_INFO, reinterpret_cast<task_info_t>(&info), &count) == KERN_SUCCESS)
    return info.resident_size >> 20;
  return 0;
#else
  return 0;
#endif
}

struct Window {
  Clock::time_point start{}, last{};
  std::vector<float> frame_ms;
};
Window g_window;  // render thread only

double Percentile(std::vector<float>& sorted, double p) {
  if (sorted.empty()) return 0.0;
  size_t i = std::min(sorted.size() - 1, size_t(p * double(sorted.size() - 1) + 0.5));
  return sorted[i];
}

}  // namespace

void LogSystemReport() {
  REXLOG_INFO("[system] ---- system report ----");
  REXLOG_INFO("[system] build: gtav-recomp {} (compiled {} {})", GTAV_BUILD_VERSION, __DATE__, __TIME__);
#ifdef _WIN32
  {
    // RtlGetVersion reports the real version (GetVersionEx is capped by the manifest).
    using RtlGetVersionFn = LONG(WINAPI*)(OSVERSIONINFOW*);
    OSVERSIONINFOW v = {sizeof(v)};
    if (auto fn = reinterpret_cast<RtlGetVersionFn>(GetProcAddress(GetModuleHandleW(L"ntdll.dll"), "RtlGetVersion")))
      fn(&v);
    REXLOG_INFO("[system] OS: Windows {}.{} build {}", v.dwMajorVersion, v.dwMinorVersion, v.dwBuildNumber);
    MEMORYSTATUSEX mem = {sizeof(mem)};
    if (GlobalMemoryStatusEx(&mem))
      REXLOG_INFO("[system] memory: {} MB total, {} MB available", mem.ullTotalPhys >> 20, mem.ullAvailPhys >> 20);
  }
#else
  {
    utsname u = {};
    if (uname(&u) == 0) REXLOG_INFO("[system] kernel: {} {} {} ({})", u.sysname, u.release, u.machine, u.version);
  }
#endif
#ifdef __ANDROID__
  REXLOG_INFO("[system] device: {} {} ({}), Android {} (SDK {}), security patch {}", Prop("ro.product.manufacturer"),
              Prop("ro.product.model"), Prop("ro.product.device"), Prop("ro.build.version.release"),
              Prop("ro.build.version.sdk"), Prop("ro.build.version.security_patch"));
  REXLOG_INFO("[system] SoC: {} {} (hardware {}, board {})", Prop("ro.soc.manufacturer"), Prop("ro.soc.model"),
              Prop("ro.hardware"), Prop("ro.product.board"));
  REXLOG_INFO("[system] build fingerprint: {}", Prop("ro.build.fingerprint"));
  REXLOG_INFO("[system] Vulkan HAL: {} / EGL {}", Prop("ro.hardware.vulkan"), Prop("ro.hardware.egl"));
  {
    int t = ThermalStatus();
    REXLOG_INFO("[system] thermal status at start: {} ({})", ThermalName(t), t);
  }
#endif
#if defined(__linux__)
  {
    std::string cpu = ProcField("/proc/cpuinfo", "model name");
    if (cpu.empty()) cpu = ProcField("/proc/cpuinfo", "Hardware");
    REXLOG_INFO("[system] CPU: {} ({} hardware threads)", cpu.empty() ? "unknown" : cpu,
                std::thread::hardware_concurrency());
    REXLOG_INFO("[system] memory: {} total, {} available", ProcField("/proc/meminfo", "MemTotal"),
                ProcField("/proc/meminfo", "MemAvailable"));
    // Per-core maximum clocks: big.LITTLE layouts explain a lot of phone performance reports.
    std::string clocks;
    for (unsigned i = 0; i < std::thread::hardware_concurrency(); i++) {
      std::ifstream f("/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpufreq/cpuinfo_max_freq");
      uint64_t khz = 0;
      if (f >> khz) clocks += fmt::format(" {}", khz / 1000);
    }
    if (!clocks.empty()) REXLOG_INFO("[system] CPU max clocks (MHz):{}", clocks);
  }
#elif defined(__APPLE__)
  {
    char model[256] = {};
    size_t size = sizeof(model);
    sysctlbyname("hw.model", model, &size, nullptr, 0);
    char brand[256] = {};
    size = sizeof(brand);
    sysctlbyname("machdep.cpu.brand_string", brand, &size, nullptr, 0);
    uint64_t mem = 0;
    size = sizeof(mem);
    sysctlbyname("hw.memsize", &mem, &size, nullptr, 0);
    REXLOG_INFO("[system] device: {}, CPU {} ({} threads), {} MB memory", model, brand,
                std::thread::hardware_concurrency(), mem >> 20);
  }
#elif defined(_WIN32)
  REXLOG_INFO("[system] CPU: {} hardware threads", std::thread::hardware_concurrency());
#endif
  REXLOG_INFO("[system] process memory at start: {} MB", ResidentMB());
  REXLOG_INFO("[system] ---- end of system report ----");
}

void PerfFrame(Clock::time_point now) {
  const int32_t seconds = REXCVAR_GET(gtav_perf_log_seconds);
  auto& w = g_window;
  if (seconds <= 0) {
    w = Window{};
    return;
  }
  if (w.start == Clock::time_point{}) {
    w.start = w.last = now;
    w.frame_ms.reserve(size_t(seconds) * 128);
    return;
  }
  w.frame_ms.push_back(std::chrono::duration<float, std::milli>(now - w.last).count());
  w.last = now;
  double elapsed = std::chrono::duration<double>(now - w.start).count();
  if (elapsed < double(seconds)) return;

  std::vector<float> sorted = w.frame_ms;
  std::sort(sorted.begin(), sorted.end());
  double total = 0.0;
  for (float ms : sorted) total += ms;
  size_t n = sorted.size();
  size_t over33 = size_t(sorted.end() - std::upper_bound(sorted.begin(), sorted.end(), 33.4f));
  size_t over50 = size_t(sorted.end() - std::upper_bound(sorted.begin(), sorted.end(), 50.0f));
  size_t over100 = size_t(sorted.end() - std::upper_bound(sorted.begin(), sorted.end(), 100.0f));
  // "1% low": the average FPS of the slowest 1% of frames (as common benchmark tools report it).
  auto low = [&](double fraction) {
    size_t k = std::max<size_t>(1, size_t(double(n) * fraction));
    double sum = 0.0;
    for (size_t i = n - k; i < n; i++) sum += sorted[i];
    return sum > 0.0 ? 1000.0 * double(k) / sum : 0.0;
  };
  std::string thermal;
#ifdef __ANDROID__
  thermal = fmt::format(", thermal {}", ThermalName(ThermalStatus()));
#endif
  REXLOG_INFO("[perf] {:.0f}s: {} frames, {:.1f} fps avg (1% low {:.1f}, 0.1% low {:.1f}); frame ms median "
              "{:.2f}, p95 {:.2f}, p99 {:.2f}, max {:.2f}; slow frames >33ms {}, >50ms {}, >100ms {}; "
              "memory {} MB{}",
              elapsed, n, total > 0.0 ? 1000.0 * double(n) / total : 0.0, low(0.01), low(0.001),
              Percentile(sorted, 0.5), Percentile(sorted, 0.95), Percentile(sorted, 0.99), sorted.back(), over33,
              over50, over100, ResidentMB(), thermal);
  w.frame_ms.clear();
  w.start = now;
}

}  // namespace gtav::native::perf
