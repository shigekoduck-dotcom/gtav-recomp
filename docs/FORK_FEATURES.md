# Fork features: custom GPU drivers, detailed logging, graphics settings, in-app updates

This fork of [andrewnakas/gtav-recomp](https://github.com/andrewnakas/gtav-recomp) (v0.5.0) adds
the features below. Everything here is our own code, AMD's FSR 1 headers (MIT) or libadrenotools
(BSD-2-Clause, fetched at build time). Nothing from the game is added, and the upstream
[Keeping it clean](../README.md#keeping-it-clean-rules-for-forks-and-downstream-releases) rules
still apply to every build and release of this fork.

## Custom GPU drivers

`--gtav_vulkan_driver=<path>` runs the native renderer on a Vulkan driver of your choice instead
of the system's (`gtav/src/native/vulkan_driver.cpp`, `plume-gtav.patch`:
`plume::SetVulkanGetInstanceProcAddr`).

| Platform | What the path can be | How it is loaded |
|---|---|---|
| Android | a driver `.so` in the app's private storage (Mesa Turnip for Adreno, AdrenoTools packages) | through libadrenotools when the APK was built with it, which gives the driver Android's loader and swap chain; otherwise opened directly (works only for drivers with their own `VK_KHR_android_surface` / swap chain) |
| Linux, macOS | an ICD manifest `.json`, or a Vulkan library | `.json`: `VK_DRIVER_FILES` for the Khronos loader. Library: `SDL_Vulkan_LoadLibrary`, so SDL's window surface comes from the same library |
| Windows | an ICD manifest `.json`, or a Vulkan library (`.dll`) | `.json`: `VK_DRIVER_FILES`. Library: its `vkGetInstanceProcAddr` / `vk_icdGetInstanceProcAddr` |

A driver that fails to load is logged and the system driver is used, so a bad driver never stops
the game from starting. `GTAV_VULKAN_DRIVER=<path>` (environment) works too.

**Android app:** *Settings & updates* (long-press the app icon, or the button on the setup
screen) > **GPU driver**:
- **Install from file...**: an AdrenoTools driver package (`.zip` with `meta.json`) or a bare `.so`.
  It is checked (64-bit ARM ELF) and unpacked to `files/gpu_drivers/<name>/`.
- **Download drivers...**: lists the `.zip` packages in a GitHub repository's releases (default
  `K11MCH1/AdrenoToolsDrivers`, changeable), downloads and installs the one you pick. Newer driver
  versions are installed the same way.
- **Use** / **Delete** per driver, **Use system driver**, and **Max GPU clocks**
  (`--gtav_adreno_turbo`, AdrenoTools' `adrenotools_set_turbo`).

**Building the APK with AdrenoTools:**

```sh
tools/android/build_adrenotools.sh     # clones bylaws/libadrenotools at a pinned commit into thirdparty/
tools/android/build_game.sh            # picks it up (GTAV_ADRENOTOOLS_DIR); ADRENOTOOLS= builds without
RELEASE=1 tools/android/build_apk.sh   # packs AdrenoTools' hook libraries (libmain_hook.so, ...)
```

The manifest keeps `android:extractNativeLibs="true"`, which AdrenoTools needs.

## Detailed logging

All of this goes to the normal log (`logs/gtav.log` on Android, `data/logs` on PCs):

- **System report** at start (`[system]`): this build (`git describe`), OS and kernel, device
  maker/model, SoC, Android version and security patch, build fingerprint, CPU and per-core max
  clocks, memory, process memory, thermal status (Android).
- **Vulkan report** (`[vulkan]`, `--gtav_log_vulkan_report`, on by default): which driver is in use
  (system or custom, and how it was loaded), instance version and extensions, then for every GPU its
  name, type, vendor/device IDs, API and driver versions (decoded per vendor), driver name/info
  and conformance version, limits, key features, memory heaps and the relevant device extensions
  (the full list at `--log_level=debug`).
- **Settings in effect** (`[native] settings in effect:`), after `gtav_settings.ini` is applied.
- **Performance log** (`[perf]`, `--gtav_perf_log_seconds`, default every 30 s, 0 = off): FPS,
  1% and 0.1% lows, frame-time median / p95 / p99 / max, slow frames over 33 / 50 / 100 ms, process
  memory and Android's thermal status. Also in the in-game menu under *Diagnostics*.
- Running out of sampler slots (from changing texture settings very often) is logged once.

**Android app:** *Settings & updates* > **Logging**: log detail (info / debug / trace), performance
log interval, Vulkan report on/off, and **Export diagnostics**: a ZIP in `Download/` with the text
logs, install logs, settings, `args.txt`, device details and the app's own logcat. It never includes
game files, saves, shaders or memory dumps. Every game start also writes `logs/device.txt` (device,
Android, app version, GPU driver, the game's arguments).

## Graphics settings (from 5Pocket-enhanced)

[XHYN-PH/5Pocket-enhanced](https://github.com/XHYN-PH/5Pocket-enhanced) runs on a different runtime
(FivePocket) built for a different version of the game's executable, so its code cannot be merged
here. Its picture options that do not depend on the game's code were reimplemented for this
renderer and are in the in-game menu (Esc / Back) under **Graphics**, saved to `gtav_settings.ini`:

| Setting | Flag | 5Pocket-enhanced equivalent |
|---|---|---|
| Scaler: Bilinear / AMD FSR 1 / Sharpened / Nearest | `--gtav_native_scaler=bilinear\|fsr\|sharp\|nearest` | Scaler (FSR 1, Bicubic, Nearest) |
| Sharpness (Sharpened scaler) | `--gtav_native_sharpness=0..1` | FSR sharpness |
| Texture filtering: game / 2x-16x anisotropic | `--gtav_native_force_anisotropy` | Texture filtering |
| Texture detail: full / half / quarter | `--gtav_native_texture_min_lod` (existing) | Mip detail |
| Mip detail (LOD bias) -1..+1 | `--gtav_native_lod_bias` | Mip detail |
| Render resolution 50-100% | `--gtav_native_render_scale` (existing, next start) | Render resolution |
| Coarse shading off / 2x1 / 2x2 | `--gtav_native_coarse_shading` (existing) | (performance) |
| Frame-rate limit 24 / 30 / 40 / 60 / uncapped | `--gtav_fps_limit` (existing) | Frame rate cap |

AMD FSR 1 here is EASU (edge-adaptive upscaling) in a single pass from AMD's unmodified
`ffx_a.h` / `ffx_fsr1.h` (`gtav/src/native/shaders/native_present.hlsl`). RCAS, FSR's separate
sharpening pass, would need an extra render target and is not included; the *Sharpened* scaler
is a single-pass contrast-adaptive sharpen instead.

**Not ported**, and why:
- Draw distance, traffic, pedestrian and parked-car density: they patch game memory at addresses
  from 5Pocket's own executable build; this project's TU27 addresses would have to be found by
  analysing the game again.
- Frame generation, Snapdragon GSR, the top-left minimap, gyro aiming, per-controller dead zones,
  My Music: tied to 5Pocket's presenter, input layer or UI; possible follow-ups.

## In-app updates (Android)

*Settings & updates* > **Updates** checks this fork's GitHub releases
(`shigekoduck-dotcom/gtav-recomp`, changeable) for a release whose tag is a newer version than the
installed APK's `versionName` and that has an `.apk` asset, downloads it and installs it with
Android's package installer (Android asks you to confirm, and the first time to allow installs from
this app). **Check when the app opens** (on by default) does this at most once a day before the
game starts; **Include test builds** also offers pre-releases.

For releases:
1. Bump `versionName` / `versionCode` (or `VERSION_NAME=0.5.1 VERSION_CODE=7` for
   `tools/android/build_apk.sh`) and tag the release with that version (`v0.5.1`).
2. Sign every published APK with the **same keystore** (`APK_KEYSTORE`, `APK_KEYSTORE_PASS`,
   `APK_KEY_ALIAS`): Android refuses an update signed with a different key.
3. Attach the APK as `GTAV.apk` (or any `.apk`), together with the PC downloads of the same
   build, after the release scan (`tools/release/scan_release.*`).

The game pack from *Build for Android* is tied to the APK it was made for. After an update, the
app asks for a new pack if the native code changed: run *Build for Android* with the PC download of
the same release.

## Credits and licenses

- gtav-recomp: GPL-3.0-or-later (this fork too).
- 5Pocket-enhanced / FivePocket: GPL-3.0-or-later; the feature set of the graphics settings,
  diagnostics export and performance log follows theirs; no code was copied besides AMD's
  FSR 1 headers, which come from AMD.
- AMD FidelityFX FSR 1 (`ffx_a.h`, `ffx_fsr1.h`): MIT, `gtav/src/native/shaders/fsr1/license.txt`.
- libadrenotools and linkernsbypass (Billy Laws): BSD-2-Clause, fetched by
  `tools/android/build_adrenotools.sh`; their licenses go into the release's `LICENSES/`.
