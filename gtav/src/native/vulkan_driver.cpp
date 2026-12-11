// gtav - native renderer: custom Vulkan driver loading and the Vulkan startup report.
// See vulkan_driver.h for what --gtav_vulkan_driver accepts on each platform.

#include "vulkan_driver.h"

// Plume's volk: VK_NO_PROTOTYPES, every entry point is a global pointer volk fills in.
#include <volk.h>

#include <rex/cvar.h>
#include <rex/logging.h>

#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <string>
#include <vector>

#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#endif
#if !defined(_WIN32) && !defined(__ANDROID__)
#include <SDL3/SDL.h>
#include <SDL3/SDL_vulkan.h>
#endif
#if defined(__ANDROID__) && defined(GTAV_ADRENOTOOLS)
#include <adrenotools/driver.h>
#endif

namespace plume {
void SetVulkanGetInstanceProcAddr(PFN_vkGetInstanceProcAddr getInstanceProcAddr);  // plume-gtav.patch
}

REXCVAR_DEFINE_STRING(gtav_vulkan_driver, "", "GTAV",
                      "Native renderer: custom Vulkan driver (read at start). Android: a driver .so in the "
                      "app's private storage (Turnip / AdrenoTools packages). Desktop: an ICD manifest .json "
                      "or a Vulkan library. Empty = the system driver");
REXCVAR_DEFINE_STRING(gtav_android_native_lib_dir, "", "GTAV",
                      "Android: the APK's native library folder (set by GameActivity; AdrenoTools' hooks live there)");
REXCVAR_DEFINE_BOOL(gtav_adreno_turbo, false, "GTAV",
                    "Android, AdrenoTools builds: ask the Adreno kernel driver for its highest GPU clocks "
                    "(thermal limits still apply; more heat and battery)");
REXCVAR_DEFINE_BOOL(gtav_log_vulkan_report, true, "GTAV",
                    "Log the Vulkan devices, driver versions, memory heaps and key features at start");

namespace gtav::native::vulkan_driver {
namespace {

std::string g_description = "system driver";
bool g_loaded = false;

#ifdef _WIN32
void* OpenLibrary(const std::string& path) {
  std::wstring wide = std::filesystem::path(path).wstring();
  return reinterpret_cast<void*>(LoadLibraryW(wide.c_str()));
}
void* Symbol(void* lib, const char* name) {
  return reinterpret_cast<void*>(GetProcAddress(static_cast<HMODULE>(lib), name));
}
std::string LastError() { return fmt::format("error {}", GetLastError()); }
[[maybe_unused]] void SetEnv(const char* name, const std::string& value) { _putenv_s(name, value.c_str()); }
#else
void* OpenLibrary(const std::string& path) { return dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL); }
void* Symbol(void* lib, const char* name) { return dlsym(lib, name); }
std::string LastError() {
  const char* e = dlerror();
  return e ? e : "unknown error";
}
[[maybe_unused]] void SetEnv(const char* name, const std::string& value) { setenv(name, value.c_str(), 1); }
#endif

// A loader exports vkGetInstanceProcAddr; a bare driver (ICD) exports vk_icdGetInstanceProcAddr
// and wants the loader interface negotiated first.
PFN_vkGetInstanceProcAddr FromLibrary(void* lib, const char** kind) {
  if (auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(Symbol(lib, "vkGetInstanceProcAddr"))) {
    *kind = "loader";
    return gipa;
  }
  auto icd = reinterpret_cast<PFN_vkGetInstanceProcAddr>(Symbol(lib, "vk_icdGetInstanceProcAddr"));
  if (!icd) return nullptr;
  using Negotiate = VkResult(VKAPI_PTR*)(uint32_t*);
  if (auto negotiate = reinterpret_cast<Negotiate>(Symbol(lib, "vk_icdNegotiateLoaderICDInterfaceVersion"))) {
    // Version 5 (current loader): the driver owns its surfaces (VkIcdSurface* is not used).
    uint32_t version = 5;
    VkResult r = negotiate(&version);
    REXLOG_INFO("[vulkan] driver ICD interface negotiated: version {} (result {})", version, int(r));
  }
  *kind = "ICD";
  return icd;
}

#if defined(__ANDROID__) && defined(GTAV_ADRENOTOOLS)
PFN_vkGetInstanceProcAddr LoadAdrenoTools(const std::filesystem::path& driver) {
  std::string hooks = REXCVAR_GET(gtav_android_native_lib_dir);
  if (hooks.empty()) {
    REXLOG_WARN("[vulkan] adrenotools: --gtav_android_native_lib_dir is not set (GameActivity sets it)");
    return nullptr;
  }
  if (hooks.back() != '/') hooks += '/';
  std::string dir = driver.parent_path().string() + "/";
  std::string name = driver.filename().string();
  std::string tmp = driver.parent_path().parent_path().string() + "/adrenotools_tmp/";
  std::filesystem::create_directories(tmp);
  REXLOG_INFO("[vulkan] adrenotools: driver dir {}, library {}, hooks {}", dir, name, hooks);
  void* vulkan = adrenotools_open_libvulkan(RTLD_NOW | RTLD_LOCAL, ADRENOTOOLS_DRIVER_CUSTOM, tmp.c_str(),
                                            hooks.c_str(), dir.c_str(), name.c_str(), nullptr, nullptr);
  if (!vulkan) {
    REXLOG_ERROR("[vulkan] adrenotools_open_libvulkan failed: {}", LastError());
    return nullptr;
  }
  auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vulkan, "vkGetInstanceProcAddr"));
  if (!gipa) REXLOG_ERROR("[vulkan] adrenotools: the hooked libvulkan has no vkGetInstanceProcAddr");
  return gipa;
}
#endif

std::string VersionString(uint32_t v) {
  return fmt::format("{}.{}.{}", VK_API_VERSION_MAJOR(v), VK_API_VERSION_MINOR(v), VK_API_VERSION_PATCH(v));
}

// Vendors encode driverVersion their own way.
std::string DriverVersionString(uint32_t vendor, uint32_t v) {
  switch (vendor) {
    case 0x10DE:  // NVIDIA: 10.8.8.6
      return fmt::format("{}.{}.{}.{}", (v >> 22) & 0x3FF, (v >> 14) & 0xFF, (v >> 6) & 0xFF, v & 0x3F);
#ifdef _WIN32
    case 0x8086:  // Intel on Windows: 18.14
      return fmt::format("{}.{}", v >> 14, v & 0x3FFF);
#endif
    default:
      return fmt::format("{} (0x{:08X})", VersionString(v), v);
  }
}

const char* TypeName(VkPhysicalDeviceType t) {
  switch (t) {
    case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "integrated";
    case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return "discrete";
    case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return "virtual";
    case VK_PHYSICAL_DEVICE_TYPE_CPU: return "cpu";
    default: return "other";
  }
}

}  // namespace

bool Load() {
  if (g_loaded) return g_description.rfind("custom", 0) == 0;
  g_loaded = true;
  std::string path = REXCVAR_GET(gtav_vulkan_driver);
  if (const char* env = std::getenv("GTAV_VULKAN_DRIVER"); path.empty() && env && *env) path = env;
  if (path.empty()) {
    REXLOG_INFO("[vulkan] driver: system (no --gtav_vulkan_driver)");
    return false;
  }
  std::error_code ec;
  if (!std::filesystem::exists(path, ec)) {
    REXLOG_ERROR("[vulkan] custom driver {} does not exist: using the system driver", path);
    g_description = "system driver (custom driver missing)";
    return false;
  }
  REXLOG_INFO("[vulkan] custom driver requested: {} ({} bytes)", path, std::filesystem::file_size(path, ec));

#if !defined(__ANDROID__)
  // Desktop ICD manifest: the Khronos loader loads exactly these drivers (VK_ICD_FILENAMES is the
  // name older loaders read).
  if (std::filesystem::path(path).extension() == ".json") {
    SetEnv("VK_DRIVER_FILES", path);
    SetEnv("VK_ICD_FILENAMES", path);
    g_description = "custom: " + std::filesystem::path(path).filename().string() + " (ICD manifest)";
    REXLOG_INFO("[vulkan] VK_DRIVER_FILES={} (the system loader loads only this driver)", path);
    return true;
  }
#endif

  PFN_vkGetInstanceProcAddr gipa = nullptr;
  const char* kind = "";
#if defined(__ANDROID__) && defined(GTAV_ADRENOTOOLS)
  gipa = LoadAdrenoTools(path);
  if (gipa) {
    kind = "adrenotools";
    if (REXCVAR_GET(gtav_adreno_turbo)) {
      adrenotools_set_turbo(true);
      REXLOG_INFO("[vulkan] adrenotools: GPU turbo clocks requested");
    }
  } else {
    REXLOG_WARN("[vulkan] adrenotools could not load the driver: trying it directly");
  }
#elif defined(__ANDROID__)
  REXLOG_WARN("[vulkan] this APK was built without AdrenoTools: opening the driver directly. Drivers "
              "that rely on Android's loader for the swap chain (Turnip, most AdrenoTools packages) "
              "will fail to present; rebuild the APK with tools/android/build_adrenotools.sh");
#endif
#if !defined(_WIN32) && !defined(__ANDROID__)
  // SDL3 builds: SDL creates the window's Vulkan surface with its own library, so load the custom
  // one into SDL (before any SDL_WINDOW_VULKAN window) and use SDL's entry point for Plume too.
  if (!gipa) {
    if (SDL_Vulkan_LoadLibrary(path.c_str())) {
      gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(SDL_Vulkan_GetVkGetInstanceProcAddr());
      kind = "SDL";
    } else {
      // SDL already has a Vulkan library (an earlier Vulkan window): the window surface would come
      // from that one, so the custom library cannot be used with it. An ICD manifest can.
      REXLOG_ERROR("[vulkan] SDL_Vulkan_LoadLibrary({}) failed: {}. Use an ICD manifest (.json) for "
                   "--gtav_vulkan_driver instead", path, SDL_GetError());
      g_description = "system driver (custom driver failed to load)";
      return false;
    }
  }
#endif
  if (!gipa) {
    if (void* lib = OpenLibrary(path)) {
      gipa = FromLibrary(lib, &kind);
      if (!gipa) REXLOG_ERROR("[vulkan] {} exports neither vkGetInstanceProcAddr nor vk_icdGetInstanceProcAddr", path);
    } else {
      REXLOG_ERROR("[vulkan] could not open {}: {}", path, LastError());
    }
  }
  if (!gipa) {
    g_description = "system driver (custom driver failed to load)";
    REXLOG_ERROR("[vulkan] custom driver not loaded: using the system driver");
    return false;
  }
  g_description = fmt::format("custom: {} ({})", std::filesystem::path(path).filename().string(), kind);
  REXLOG_INFO("[vulkan] driver: {}", g_description);
  plume::SetVulkanGetInstanceProcAddr(gipa);
  return true;
}

const std::string& Description() { return g_description; }

void LogReport() {
  if (!REXCVAR_GET(gtav_log_vulkan_report)) return;
  // volk's global entry point: whatever library Plume initialised volk with (custom or system).
  PFN_vkGetInstanceProcAddr gipa = vkGetInstanceProcAddr;
  if (!gipa) {
    REXLOG_WARN("[vulkan] report: Vulkan is not initialised");
    return;
  }
  // A separate, short-lived instance, looked up by hand: volkLoadInstance would repoint the global
  // functions Plume's instance uses.
  auto enumerate_instance_version =
      reinterpret_cast<PFN_vkEnumerateInstanceVersion>(gipa(nullptr, "vkEnumerateInstanceVersion"));
  auto enumerate_instance_extensions = reinterpret_cast<PFN_vkEnumerateInstanceExtensionProperties>(
      gipa(nullptr, "vkEnumerateInstanceExtensionProperties"));
  auto create_instance = reinterpret_cast<PFN_vkCreateInstance>(gipa(nullptr, "vkCreateInstance"));
  if (!create_instance) {
    REXLOG_WARN("[vulkan] report: no vkCreateInstance");
    return;
  }
  uint32_t instance_version = VK_API_VERSION_1_0;
  if (enumerate_instance_version) enumerate_instance_version(&instance_version);
  REXLOG_INFO("[vulkan] ---- Vulkan report ({}) ----", g_description);
  REXLOG_INFO("[vulkan] instance version {}", VersionString(instance_version));
  if (enumerate_instance_extensions) {
    uint32_t count = 0;
    enumerate_instance_extensions(nullptr, &count, nullptr);
    std::vector<VkExtensionProperties> exts(count);
    enumerate_instance_extensions(nullptr, &count, exts.data());
    std::string names;
    for (const auto& e : exts) names += fmt::format(" {}", e.extensionName);
    REXLOG_INFO("[vulkan] instance extensions ({}):{}", count, names);
  }

  VkApplicationInfo app = {};
  app.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
  app.pApplicationName = "gtav-vulkan-report";
  app.apiVersion = instance_version >= VK_API_VERSION_1_1 ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0;
  VkInstanceCreateInfo info = {};
  info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
  info.pApplicationInfo = &app;
#ifdef __APPLE__
  const char* portability[] = {"VK_KHR_portability_enumeration"};
  info.flags |= VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR;
  info.enabledExtensionCount = 1;
  info.ppEnabledExtensionNames = portability;
#endif
  VkInstance instance = VK_NULL_HANDLE;
  VkResult r = create_instance(&info, nullptr, &instance);
  if (r != VK_SUCCESS) {
    REXLOG_WARN("[vulkan] report: vkCreateInstance failed ({})", int(r));
    return;
  }
#define GTAV_VK(name) auto name = reinterpret_cast<PFN_##name>(gipa(instance, #name))
  GTAV_VK(vkDestroyInstance);
  GTAV_VK(vkEnumeratePhysicalDevices);
  GTAV_VK(vkGetPhysicalDeviceProperties);
  GTAV_VK(vkGetPhysicalDeviceProperties2);
  GTAV_VK(vkGetPhysicalDeviceFeatures);
  GTAV_VK(vkGetPhysicalDeviceMemoryProperties);
  GTAV_VK(vkEnumerateDeviceExtensionProperties);
#undef GTAV_VK
  if (!vkEnumeratePhysicalDevices || !vkGetPhysicalDeviceProperties) {
    if (vkDestroyInstance) vkDestroyInstance(instance, nullptr);
    return;
  }
  uint32_t count = 0;
  vkEnumeratePhysicalDevices(instance, &count, nullptr);
  std::vector<VkPhysicalDevice> devices(count);
  vkEnumeratePhysicalDevices(instance, &count, devices.data());
  REXLOG_INFO("[vulkan] {} physical device(s)", count);
  for (uint32_t i = 0; i < count; i++) {
    VkPhysicalDeviceProperties p;
    vkGetPhysicalDeviceProperties(devices[i], &p);
    REXLOG_INFO("[vulkan] device {}: {} ({}), vendor 0x{:04X} device 0x{:04X}, API {}, driver version {}", i,
                p.deviceName, TypeName(p.deviceType), p.vendorID, p.deviceID, VersionString(p.apiVersion),
                DriverVersionString(p.vendorID, p.driverVersion));
    if (vkGetPhysicalDeviceProperties2 && p.apiVersion >= VK_API_VERSION_1_2) {
      VkPhysicalDeviceDriverProperties driver = {};
      driver.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES;
      VkPhysicalDeviceProperties2 p2 = {};
      p2.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2;
      p2.pNext = &driver;
      vkGetPhysicalDeviceProperties2(devices[i], &p2);
      REXLOG_INFO("[vulkan]   driver: {} / {} (id {}), conformance {}.{}.{}.{}", driver.driverName,
                  driver.driverInfo, int(driver.driverID), driver.conformanceVersion.major,
                  driver.conformanceVersion.minor, driver.conformanceVersion.subminor,
                  driver.conformanceVersion.patch);
    }
    REXLOG_INFO("[vulkan]   limits: max image 2D {}, max sampler anisotropy {}, max push constants {} B, "
                "timestamp period {} ns",
                p.limits.maxImageDimension2D, p.limits.maxSamplerAnisotropy, p.limits.maxPushConstantsSize,
                p.limits.timestampPeriod);
    if (vkGetPhysicalDeviceFeatures) {
      VkPhysicalDeviceFeatures f;
      vkGetPhysicalDeviceFeatures(devices[i], &f);
      REXLOG_INFO("[vulkan]   features: geometryShader={} samplerAnisotropy={} textureCompressionBC={} "
                  "ETC2={} ASTC_LDR={} depthClamp={} independentBlend={} fillModeNonSolid={} "
                  "shaderInt64={} shaderFloat64={}",
                  f.geometryShader, f.samplerAnisotropy, f.textureCompressionBC, f.textureCompressionETC2,
                  f.textureCompressionASTC_LDR, f.depthClamp, f.independentBlend, f.fillModeNonSolid,
                  f.shaderInt64, f.shaderFloat64);
    }
    if (vkGetPhysicalDeviceMemoryProperties) {
      VkPhysicalDeviceMemoryProperties m;
      vkGetPhysicalDeviceMemoryProperties(devices[i], &m);
      for (uint32_t h = 0; h < m.memoryHeapCount; h++)
        REXLOG_INFO("[vulkan]   heap {}: {} MB{}", h, m.memoryHeaps[h].size >> 20,
                    (m.memoryHeaps[h].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) ? " device-local" : "");
    }
    if (vkEnumerateDeviceExtensionProperties) {
      uint32_t ext_count = 0;
      vkEnumerateDeviceExtensionProperties(devices[i], nullptr, &ext_count, nullptr);
      std::vector<VkExtensionProperties> exts(ext_count);
      vkEnumerateDeviceExtensionProperties(devices[i], nullptr, &ext_count, exts.data());
      // The ones the native renderer uses or cares about; the full list only at debug level.
      static const char* const kInteresting[] = {
          "VK_KHR_swapchain", "VK_KHR_present_wait", "VK_KHR_present_id", "VK_KHR_fragment_shading_rate",
          "VK_EXT_custom_border_color", "VK_KHR_buffer_device_address", "VK_EXT_descriptor_indexing",
          "VK_EXT_scalar_block_layout", "VK_EXT_rasterization_order_attachment_access",
          "VK_ARM_rasterization_order_attachment_access", "VK_KHR_dynamic_rendering",
          "VK_EXT_extended_dynamic_state", "VK_KHR_timeline_semaphore", "VK_EXT_memory_budget",
          "VK_ANDROID_native_buffer", "VK_KHR_portability_subset"};
      std::string have, all;
      for (const auto& e : exts) {
        all += fmt::format(" {}", e.extensionName);
        for (const char* want : kInteresting)
          if (std::strcmp(e.extensionName, want) == 0) have += fmt::format(" {}", want);
      }
      REXLOG_INFO("[vulkan]   {} device extensions; relevant:{}", ext_count, have.empty() ? " none" : have);
      REXLOG_DEBUG("[vulkan]   all device extensions:{}", all);
    }
  }
  REXLOG_INFO("[vulkan] ---- end of Vulkan report ----");
  if (vkDestroyInstance) vkDestroyInstance(instance, nullptr);
}

}  // namespace gtav::native::vulkan_driver
