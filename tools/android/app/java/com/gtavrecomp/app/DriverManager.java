package com.gtavrecomp.app;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Custom GPU drivers (for example Mesa Turnip for Adreno) for the native renderer
 * (--gtav_vulkan_driver, gtav/src/native/vulkan_driver.cpp).
 *
 * Accepted: an AdrenoTools driver package (.zip with meta.json naming "libraryName" and that .so,
 * the format the community driver releases use) or a bare driver .so. Each driver is unpacked into
 * files/gpu_drivers/NAME/ in the app's private storage: the loader refuses libraries on shared
 * storage, and the library is made read-only as Android's linker expects for app-written code.
 */
final class DriverManager {
    private static final String TAG = "GtavDrivers";

    /** One installed driver. */
    static final class Driver {
        final String id;          // folder name
        final String name;        // from meta.json, or the file name
        final String description; // vendor / version / author when known
        final File library;

        Driver(String id, String name, String description, File library) {
            this.id = id;
            this.name = name;
            this.description = description;
            this.library = library;
        }
    }

    private DriverManager() {}

    static File root(Context c) {
        return new File(c.getFilesDir(), "gpu_drivers");
    }

    static List<Driver> installed(Context c) {
        List<Driver> out = new ArrayList<>();
        File[] dirs = root(c).listFiles();
        if (dirs == null) return out;
        java.util.Arrays.sort(dirs);
        for (File d : dirs) {
            Driver drv = read(d);
            if (drv != null) out.add(drv);
        }
        return out;
    }

    /** The active driver's library, or null for the system driver. */
    static File activeLibrary(Context c) {
        String id = AppSettings.prefs(c).getString(AppSettings.DRIVER, "");
        if (id.isEmpty()) return null;
        Driver d = read(new File(root(c), id));
        return d != null && d.library.exists() ? d.library : null;
    }

    static String activeName(Context c) {
        String id = AppSettings.prefs(c).getString(AppSettings.DRIVER, "");
        if (id.isEmpty()) return "System driver";
        Driver d = read(new File(root(c), id));
        return d != null ? d.name : "System driver (the chosen driver is missing)";
    }

    static void setActive(Context c, String id) {
        AppSettings.prefs(c).edit().putString(AppSettings.DRIVER, id == null ? "" : id).apply();
    }

    static void delete(Context c, String id) {
        if (id.equals(AppSettings.prefs(c).getString(AppSettings.DRIVER, ""))) setActive(c, null);
        deleteTree(new File(root(c), id));
    }

    private static Driver read(File dir) {
        if (!dir.isDirectory()) return null;
        File meta = new File(dir, "meta.json");
        String name = dir.getName(), desc = "", lib = null;
        if (meta.exists()) {
            try {
                JSONObject o = new JSONObject(readText(meta));
                name = o.optString("name", name);
                lib = o.optString("libraryName", null);
                StringBuilder sb = new StringBuilder();
                for (String k : new String[] {"vendor", "driverVersion", "packageVersion", "author"}) {
                    String v = o.optString(k, "");
                    if (!v.isEmpty()) sb.append(sb.length() > 0 ? " · " : "").append(v);
                }
                desc = sb.toString();
            } catch (Exception e) {
                Log.w(TAG, "meta.json in " + dir + ": " + e);
            }
        }
        File library = lib != null ? new File(dir, lib) : null;
        if (library == null || !library.exists()) {
            File[] sos = dir.listFiles((d, n) -> n.endsWith(".so"));
            if (sos == null || sos.length == 0) return null;
            library = sos[0];
        }
        return new Driver(dir.getName(), name, desc, library);
    }

    /**
     * Installs a driver from a .zip package or a .so (content Uri or stream). Returns the new
     * driver's id; throws with a readable message when it is not a driver.
     */
    static String install(Context c, InputStream in, String fileName) throws Exception {
        String base = fileName == null ? "driver" : fileName.replaceAll("\\.(zip|so)$", "");
        String id = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (id.isEmpty()) id = "driver";
        File dir = new File(root(c), id);
        for (int i = 2; dir.exists(); i++) dir = new File(root(c), id + "_" + i);
        File stage = new File(root(c), ".stage");
        deleteTree(stage);
        if (!stage.mkdirs()) throw new Exception("Could not create " + stage);
        boolean zip = fileName == null || !fileName.endsWith(".so");
        try {
            if (zip) {
                int files = 0;
                byte[] buf = new byte[1 << 16];
                try (ZipInputStream z = new ZipInputStream(in)) {
                    ZipEntry e;
                    while ((e = z.getNextEntry()) != null) {
                        String n = e.getName();
                        if (e.isDirectory() || n.contains("..") || n.startsWith("/")) continue;
                        // Packages sometimes nest everything in one folder: keep file names only.
                        n = n.substring(n.lastIndexOf('/') + 1);
                        if (!n.endsWith(".so") && !n.equals("meta.json")) continue;
                        try (OutputStream o = new FileOutputStream(new File(stage, n))) {
                            for (int r; (r = z.read(buf)) > 0;) o.write(buf, 0, r);
                        }
                        files++;
                    }
                }
                if (files == 0) throw new Exception("No driver (.so) in this file. Choose an AdrenoTools driver "
                    + "package (.zip with meta.json) or a driver .so.");
            } else {
                try (OutputStream o = new FileOutputStream(new File(stage, fileName))) {
                    byte[] buf = new byte[1 << 16];
                    for (int r; (r = in.read(buf)) > 0;) o.write(buf, 0, r);
                }
            }
            Driver d = read(stage);
            if (d == null) throw new Exception("No driver library (.so) found in this package.");
            if (!isArm64Elf(d.library)) throw new Exception(d.library.getName() + " is not a 64-bit ARM library.");
            File[] all = stage.listFiles();
            if (all != null) for (File f : all) if (f.getName().endsWith(".so")) f.setReadOnly();
            if (!stage.renameTo(dir)) throw new Exception("Could not move the driver into place.");
            return dir.getName();
        } finally {
            deleteTree(stage);
        }
    }

    static String install(Context c, Uri uri, String fileName) throws Exception {
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new Exception("Could not open " + fileName);
            return install(c, in, fileName);
        }
    }

    /** ELF, 64-bit, little-endian, e_machine EM_AARCH64 (183). */
    private static boolean isArm64Elf(File f) {
        byte[] h = new byte[20];
        try (InputStream in = new FileInputStream(f)) {
            if (in.read(h) != h.length) return false;
        } catch (Exception e) {
            return false;
        }
        return h[0] == 0x7F && h[1] == 'E' && h[2] == 'L' && h[3] == 'F' && h[4] == 2 && h[5] == 1
            && (h[18] & 0xFF) == 183 && h[19] == 0;
    }

    static String readText(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0;) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.setWritable(true);
        f.delete();
    }
}
