package com.gtavrecomp.app;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Detailed logging, app side (after 5Pocket-enhanced's diagnostics export):
 *  - writeDeviceInfo(): logs/device.txt at every game start (device, Android, app version, GPU
 *    driver, the flags the game got), next to gtav.log;
 *  - export(): a ZIP in Download/ with the logs, settings, device info and this app's logcat, to
 *    attach to a bug report.
 * Only text logs go in: never saves, game files, shaders or memory dumps (LEGAL / README "Keeping
 * it clean": those are game-derived and must not be shared).
 */
final class Diagnostics {
    /** Largest part of one log file exported (the end of it). */
    private static final long MAX_LOG_BYTES = 16L << 20;

    private Diagnostics() {}

    static String deviceInfo(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append("time: ").append(new Date()).append('\n');
        sb.append("app: ").append(c.getPackageName()).append(' ').append(Updater.currentVersion(c)).append('\n');
        sb.append("device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (").append(Build.DEVICE).append(", board ").append(Build.BOARD).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) {
            sb.append("SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        }
        sb.append("hardware: ").append(Build.HARDWARE).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (SDK ").append(Build.VERSION.SDK_INT)
          .append("), patch ").append(Build.VERSION.SECURITY_PATCH).append('\n');
        sb.append("fingerprint: ").append(Build.FINGERPRINT).append('\n');
        sb.append("ABIs: ").append(String.join(",", Build.SUPPORTED_ABIS)).append('\n');
        android.app.ActivityManager am = (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            sb.append("memory: ").append(mi.totalMem >> 20).append(" MB total, ").append(mi.availMem >> 20)
              .append(" MB available").append(mi.lowMemory ? " (LOW)" : "").append('\n');
        }
        File drv = DriverManager.activeLibrary(c);
        sb.append("GPU driver: ").append(DriverManager.activeName(c))
          .append(drv != null ? " (" + drv.getName() + ", " + drv.length() + " bytes)" : "").append('\n');
        sb.append("AdrenoTools in this APK: ")
          .append(new File(c.getApplicationInfo().nativeLibraryDir, "libmain_hook.so").exists()).append('\n');
        return sb.toString();
    }

    /** logs/device.txt, with the game's arguments. */
    static void writeDeviceInfo(Context c, String args) {
        File logs = new File(c.getExternalFilesDir(null), "logs");
        logs.mkdirs();
        try (OutputStream o = new FileOutputStream(new File(logs, "device.txt"))) {
            o.write((deviceInfo(c) + "arguments: " + args + "\n").getBytes("UTF-8"));
        } catch (Exception ignored) {
            // logging must never stop the game
        }
    }

    /** Background thread. Returns where the ZIP went (for the message). */
    static String export(Context c) throws Exception {
        String name = "gtav-recomp-diagnostics-"
            + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()) + ".zip";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
        Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new Exception("Could not create " + name + " in Download.");
        File home = c.getExternalFilesDir(null);
        try (OutputStream raw = c.getContentResolver().openOutputStream(uri);
             ZipOutputStream zip = new ZipOutputStream(raw)) {
            put(zip, "device.txt", deviceInfo(c).getBytes("UTF-8"));
            addTextFiles(zip, new File(home, "logs"), "logs/");
            addTextFiles(zip, new File(home, "data/logs"), "install-logs/");
            addFile(zip, new File(home, "gtav_settings.ini"), "gtav_settings.ini");
            addFile(zip, new File(home, "args.txt"), "args.txt");
            put(zip, "logcat.txt", logcat());
        }
        return "Download/" + name;
    }

    private static boolean isTextLog(String n) {
        n = n.toLowerCase(Locale.ROOT);
        if (n.contains("dump") || n.contains("capture")) return false;
        return n.endsWith(".log") || n.endsWith(".txt") || n.endsWith(".ini") || n.matches(".*\\.log\\.\\d+");
    }

    private static void addTextFiles(ZipOutputStream zip, File dir, String prefix) throws Exception {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && isTextLog(f.getName())) addFile(zip, f, prefix + f.getName());
        }
    }

    private static void addFile(ZipOutputStream zip, File f, String name) throws Exception {
        if (!f.isFile()) return;
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream in = new FileInputStream(f)) {
            long skip = f.length() - MAX_LOG_BYTES;
            if (skip > 0) {
                in.skip(skip);
                zip.write(("[first " + skip + " bytes left out]\n").getBytes("UTF-8"));
            }
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0;) zip.write(buf, 0, n);
        }
        zip.closeEntry();
    }

    private static void put(ZipOutputStream zip, String name, byte[] data) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    /** This app's own log lines (apps can read only their own). */
    private static byte[] logcat() {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-t", "8000", "-v", "threadtime")
                .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                for (String line; (line = r.readLine()) != null;) sb.append(line).append('\n');
            }
            p.waitFor();
        } catch (Exception e) {
            sb.append("logcat: ").append(e);
        }
        return sb.toString().getBytes();
    }
}
