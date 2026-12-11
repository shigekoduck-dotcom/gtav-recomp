// gtav - native renderer: custom Vulkan driver loading and the Vulkan startup report.
//
// --gtav_vulkan_driver=<path> picks the Vulkan driver the native renderer runs on instead of the
// system's:
//   Android  a driver .so in the app's private storage (for example Mesa Turnip for Adreno, the
//            AdrenoTools driver packages). Loaded through libadrenotools when the APK was built
//            with it (GTAV_ADRENOTOOLS_DIR, tools/android/build_adrenotools.sh), which gives the
//            driver the system's Vulkan loader and its Android swap chain; otherwise the library
//            is opened directly (works only for drivers that implement VK_KHR_android_surface and
//            VK_KHR_swapchain themselves).
//   desktop  an ICD manifest (.json): handed to the Khronos loader (VK_DRIVER_FILES), or a Vulkan
//            library (a loader or a driver exporting vkGetInstanceProcAddr / vk_icdGetInstanceProcAddr).
// Empty (the default) = the system driver, as before.
#pragma once

#include <string>

namespace gtav::native::vulkan_driver {

// Call once on the thread that creates the native window, before SDL_CreateWindow (SDL3 builds
// load their Vulkan library there) and before plume::CreateVulkanInterface, which then runs on the
// chosen driver. Never fails hard: a driver that does not load is logged and the system driver is
// used. True when a custom driver is active.
bool Load();

// What Load() did, for logs and the settings menu ("system driver", "custom: <file> (adrenotools)").
const std::string& Description();

// After plume::CreateVulkanInterface: logs every physical device as the active driver reports it
// (name, type, IDs, API / driver versions, driver name and info, memory heaps, key features and
// extensions). --gtav_log_vulkan_report=false turns it off.
void LogReport();

}  // namespace gtav::native::vulkan_driver
