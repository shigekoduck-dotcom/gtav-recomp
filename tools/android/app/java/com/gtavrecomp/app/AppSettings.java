package com.gtavrecomp.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Launcher-side settings (SettingsActivity): the ones that must be known before the game starts
 * (GPU driver, log detail) and the updater's. They become runtime flags in GameActivity, after the
 * release defaults and before files/args.txt (which still wins, for developers). Settings the game
 * can change while running (scaler, filtering, frame-rate cap...) live in its own menu (Back / Esc)
 * and its gtav_settings.ini.
 */
final class AppSettings {
    static final String PREFS = "app_settings";

    static final String DRIVER = "driver";                 // folder name under files/gpu_drivers, "" = system
    static final String ADRENO_TURBO = "adreno_turbo";     // AdrenoTools: max GPU clocks
    static final String LOG_LEVEL = "log_level";           // info | debug | trace
    static final String PERF_LOG = "perf_log_seconds";     // 0 = off
    static final String VULKAN_REPORT = "vulkan_report";   // the Vulkan device report at start
    static final String UPDATE_REPO = "update_repo";       // owner/name on GitHub
    static final String UPDATE_PRERELEASES = "update_prereleases";
    static final String UPDATE_AUTO = "update_auto";       // check when the app opens (once a day)
    static final String UPDATE_LAST = "update_last_check"; // ms
    static final String DRIVER_REPO = "driver_repo";       // where "Download drivers" looks

    /** The fork this APK is built from: its GitHub releases carry the updates. */
    static final String DEFAULT_UPDATE_REPO = "shigekoduck-dotcom/gtav-recomp";
    /** Community Adreno driver packages in the AdrenoTools format (Turnip and Qualcomm builds). */
    static final String DEFAULT_DRIVER_REPO = "K11MCH1/AdrenoToolsDrivers";

    private AppSettings() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String updateRepo(Context c) {
        String r = prefs(c).getString(UPDATE_REPO, DEFAULT_UPDATE_REPO).trim();
        return r.isEmpty() ? DEFAULT_UPDATE_REPO : r;
    }

    static String driverRepo(Context c) {
        String r = prefs(c).getString(DRIVER_REPO, DEFAULT_DRIVER_REPO).trim();
        return r.isEmpty() ? DEFAULT_DRIVER_REPO : r;
    }

    /** Runtime flags for these settings. */
    static List<String> gameArgs(Context c) {
        SharedPreferences p = prefs(c);
        List<String> args = new ArrayList<>();
        // AdrenoTools needs the folder its hook libraries were extracted to.
        args.add("--gtav_android_native_lib_dir=" + c.getApplicationInfo().nativeLibraryDir);
        File driver = DriverManager.activeLibrary(c);
        if (driver != null) {
            args.add("--gtav_vulkan_driver=" + driver.getAbsolutePath());
            args.add("--gtav_adreno_turbo=" + p.getBoolean(ADRENO_TURBO, false));
        }
        String level = p.getString(LOG_LEVEL, "info");
        args.add("--log_level=" + level);
        args.add("--gtav_perf_log_seconds=" + p.getInt(PERF_LOG, 30));
        args.add("--gtav_log_vulkan_report=" + p.getBoolean(VULKAN_REPORT, true));
        return args;
    }
}
