package com.gtavrecomp.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * "Settings & updates" (launcher shortcut, and a button on the setup screen): app updates from
 * GitHub releases, custom GPU drivers, logging detail and the diagnostics export. The in-game
 * settings (scaler, filtering, frame-rate cap...) are in the game's own menu (Back button).
 */
public class SettingsActivity extends Activity {
    private static final int PICK_DRIVER = 1;

    private SharedPreferences prefs;
    private LinearLayout box;
    private int pad;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = AppSettings.prefs(this);
        pad = (int) (16 * getResources().getDisplayMetrics().density);
        rebuild();
    }

    @Override
    protected void onResume() {
        super.onResume();
        rebuild();
    }

    private void rebuild() {
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);
        box.setBackgroundColor(Color.rgb(16, 20, 24));
        box.addView(text("Settings & updates", 24));

        LinearLayout top = row();
        top.addView(button("Play", v -> {
            startActivity(new Intent(this, GameActivity.class));
            finish();
        }));
        top.addView(button("Game setup...", v -> startActivity(new Intent(this, SetupActivity.class)
            .putExtra(SetupActivity.EXTRA_SETUP, true))));
        box.addView(top);

        // --- updates
        section("Updates");
        box.addView(text("Installed version: " + Updater.currentVersion(this), 14));
        box.addView(text("Releases from GitHub repository:", 13));
        EditText repo = new EditText(this);
        repo.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        repo.setTextColor(Color.WHITE);
        repo.setText(AppSettings.updateRepo(this));
        repo.setOnFocusChangeListener((v, has) -> {
            if (!has) prefs.edit().putString(AppSettings.UPDATE_REPO, repo.getText().toString().trim()).apply();
        });
        box.addView(repo);
        box.addView(check("Check when the app opens (once a day)", AppSettings.UPDATE_AUTO, true));
        box.addView(check("Include test builds (pre-releases)", AppSettings.UPDATE_PRERELEASES, false));
        box.addView(button("Check for updates", v -> {
            prefs.edit().putString(AppSettings.UPDATE_REPO, repo.getText().toString().trim()).apply();
            checkForUpdates();
        }));

        // --- GPU driver
        section("GPU driver");
        boolean adrenotools = new File(getApplicationInfo().nativeLibraryDir, "libmain_hook.so").exists();
        box.addView(text("In use: " + DriverManager.activeName(this), 15));
        box.addView(text(adrenotools
            ? "Custom drivers (Mesa Turnip, AdrenoTools packages) load through AdrenoTools. If the game fails "
              + "to start with a driver, switch back to the system driver here."
            : "This build has no AdrenoTools: only drivers that bring their own swap chain will work. Builds "
              + "made with tools/android/build_adrenotools.sh support Turnip and AdrenoTools packages.", 13));
        LinearLayout sys = row();
        sys.addView(button("Use system driver", v -> {
            DriverManager.setActive(this, null);
            rebuild();
        }));
        box.addView(sys);
        for (DriverManager.Driver d : DriverManager.installed(this)) {
            box.addView(text(d.name + (d.description.isEmpty() ? "" : "\n" + d.description)
                + "\n" + d.library.getName() + ", " + (d.library.length() >> 10) + " KB", 13));
            LinearLayout r = row();
            r.addView(button("Use", v -> {
                DriverManager.setActive(this, d.id);
                rebuild();
            }));
            r.addView(button("Delete", v -> new AlertDialog.Builder(this)
                .setMessage("Delete " + d.name + "?")
                .setPositiveButton("Delete", (dlg, w) -> {
                    DriverManager.delete(this, d.id);
                    rebuild();
                })
                .setNegativeButton("Cancel", null).show()));
            box.addView(r);
        }
        LinearLayout add = row();
        add.addView(button("Install from file...", v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, PICK_DRIVER);
        }));
        add.addView(button("Download drivers...", v -> browseDrivers()));
        box.addView(add);
        box.addView(check("Max GPU clocks (Adreno, AdrenoTools; more heat)", AppSettings.ADRENO_TURBO, false));

        // --- logging
        section("Logging");
        String level = prefs.getString(AppSettings.LOG_LEVEL, "info");
        box.addView(button("Log detail: " + level, v -> choose("Log detail",
            new String[] {"info", "debug", "trace"},
            new String[] {"Normal (info)", "Detailed (debug)", "Everything (trace, slow)"},
            level, s -> prefs.edit().putString(AppSettings.LOG_LEVEL, s).apply())));
        int perf = prefs.getInt(AppSettings.PERF_LOG, 30);
        box.addView(button("Performance log: " + (perf == 0 ? "off" : "every " + perf + " s"), v -> choose(
            "Performance log", new String[] {"0", "10", "30", "60"},
            new String[] {"Off", "Every 10 s", "Every 30 s", "Every 60 s"}, String.valueOf(perf),
            s -> prefs.edit().putInt(AppSettings.PERF_LOG, Integer.parseInt(s)).apply())));
        box.addView(check("Vulkan device report at start", AppSettings.VULKAN_REPORT, true));
        box.addView(button("Export diagnostics (ZIP to Download)", v -> exportDiagnostics()));
        box.addView(text("The ZIP holds text logs, settings and device details only: no game files.", 12));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        setContentView(scroll);
    }

    // --- actions --------------------------------------------------------------------------------

    private void checkForUpdates() {
        toastish("Checking " + AppSettings.updateRepo(this) + "...");
        new Thread(() -> {
            try {
                Updater.Update u = Updater.check(this);
                runOnUiThread(() -> {
                    if (u == null) Updater.message(this, "Up to date", "Version " + Updater.currentVersion(this)
                        + " is the newest release with an APK in " + AppSettings.updateRepo(this) + ".");
                    else Updater.offer(this, u, null);
                });
            } catch (Exception e) {
                runOnUiThread(() -> Updater.message(this, "Could not check for updates", e.getMessage()));
            }
        }, "gtav-update-check").start();
    }

    private void browseDrivers() {
        String repo = AppSettings.driverRepo(this);
        toastish("Reading " + repo + "...");
        new Thread(() -> {
            try {
                List<GitHubReleases.Release> rels = GitHubReleases.list(repo, true, 15);
                List<GitHubReleases.Asset> assets = new ArrayList<>();
                List<String> labels = new ArrayList<>();
                for (GitHubReleases.Release r : rels) {
                    for (GitHubReleases.Asset a : r.assets) {
                        if (!a.name.toLowerCase(Locale.ROOT).endsWith(".zip")) continue;
                        assets.add(a);
                        labels.add(a.name + "  (" + (a.size >> 10) + " KB, " + r.tag + ")");
                    }
                }
                runOnUiThread(() -> {
                    if (assets.isEmpty()) {
                        Updater.message(this, "No drivers", "No driver packages (.zip) in " + repo + "'s releases.");
                        return;
                    }
                    new AlertDialog.Builder(this)
                        .setTitle("Drivers from " + repo)
                        .setItems(labels.toArray(new String[0]), (d, i) -> downloadDriver(assets.get(i)))
                        .setNeutralButton("Change source...", (d, w) -> changeDriverRepo())
                        .setNegativeButton("Cancel", null)
                        .show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Updater.message(this, "Could not list drivers", e.getMessage()));
            }
        }, "gtav-drivers").start();
    }

    private void changeDriverRepo() {
        EditText e = new EditText(this);
        e.setText(AppSettings.driverRepo(this));
        new AlertDialog.Builder(this).setTitle("Driver releases from (owner/name)").setView(e)
            .setPositiveButton("OK", (d, w) -> {
                prefs.edit().putString(AppSettings.DRIVER_REPO, e.getText().toString().trim()).apply();
                browseDrivers();
            })
            .setNegativeButton("Cancel", null).show();
    }

    private void downloadDriver(GitHubReleases.Asset a) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AlertDialog dlg = new AlertDialog.Builder(this).setMessage("Downloading " + a.name + "...")
            .setCancelable(false).setNegativeButton("Cancel", (d, w) -> cancelled.set(true)).show();
        new Thread(() -> {
            File tmp = new File(getCacheDir(), "driver-download.zip");
            try {
                GitHubReleases.download(a.url, tmp, null, cancelled);
                String id;
                try (java.io.InputStream in = new java.io.FileInputStream(tmp)) {
                    id = DriverManager.install(this, in, a.name);
                }
                runOnUiThread(() -> {
                    dlg.dismiss();
                    askUse(id);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    dlg.dismiss();
                    if (!cancelled.get()) Updater.message(this, "Driver not installed", e.getMessage());
                });
            } finally {
                tmp.delete();
            }
        }, "gtav-driver-download").start();
    }

    private void askUse(String id) {
        new AlertDialog.Builder(this).setMessage("Driver installed. Use it from the next game start?")
            .setPositiveButton("Use it", (d, w) -> {
                DriverManager.setActive(this, id);
                rebuild();
            })
            .setNegativeButton("Not now", (d, w) -> rebuild()).show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_DRIVER || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String name = displayName(uri);
        new Thread(() -> {
            try {
                String id = DriverManager.install(this, uri, name);
                runOnUiThread(() -> askUse(id));
            } catch (Exception e) {
                runOnUiThread(() -> Updater.message(this, "Driver not installed", e.getMessage()));
            }
        }, "gtav-driver-install").start();
    }

    private void exportDiagnostics() {
        new Thread(() -> {
            try {
                String where = Diagnostics.export(this);
                runOnUiThread(() -> Updater.message(this, "Diagnostics saved", "Saved to " + where
                    + ".\nAttach it to your bug report with your phone model, the build and what you did."));
            } catch (Exception e) {
                runOnUiThread(() -> Updater.message(this, "Export failed", String.valueOf(e.getMessage())));
            }
        }, "gtav-diagnostics").start();
    }

    // --- small UI helpers -----------------------------------------------------------------------

    private interface Pick {
        void on(String value);
    }

    private void choose(String title, String[] values, String[] labels, String now, Pick pick) {
        int sel = 0;
        for (int i = 0; i < values.length; i++) if (values[i].equals(now)) sel = i;
        new AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels, sel, (d, i) -> {
                pick.on(values[i]);
                d.dismiss();
                rebuild();
            })
            .setNegativeButton("Cancel", null).show();
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {
            // fall through
        }
        return uri.getLastPathSegment();
    }

    private void section(String title) {
        TextView t = text(title, 18);
        t.setPadding(0, pad, 0, pad / 4);
        t.setTextColor(Color.rgb(120, 200, 255));
        box.addView(t);
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, 8, 0, 4);
        return t;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        return r;
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private CheckBox check(String label, String key, boolean def) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextColor(Color.WHITE);
        c.setChecked(prefs.getBoolean(key, def));
        c.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean(key, on).apply());
        return c;
    }

    private void toastish(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }
}
