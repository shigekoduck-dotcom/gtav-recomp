package com.gtavrecomp.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * App updates from the fork's GitHub releases (AppSettings.updateRepo): the newest release whose
 * tag is a higher version than this APK's versionName and that has an .apk asset. The APK is
 * downloaded into the app's cache and installed with PackageInstaller (Android asks the player to
 * confirm, and the first time to allow installs from this app).
 *
 * Android installs the update only when it is signed with the same key as the installed app, so
 * every published APK must come from one keystore (tools/android/build_apk.sh APK_KEYSTORE).
 *
 * The game pack made by "Build for Android" on the PC is tied to the APK it was made for
 * (pack.txt names the shell's hash): after an update that changes the native code, run Build for
 * Android again with the PC download of the same release.
 */
final class Updater {
    private static final String TAG = "GtavUpdater";
    private static final String ACTION_INSTALLED = "com.gtavrecomp.app.UPDATE_INSTALLED";
    private static final long DAY_MS = 24L * 60 * 60 * 1000;

    /** A newer release found by check(). */
    static final class Update {
        final GitHubReleases.Release release;
        final GitHubReleases.Asset apk;

        Update(GitHubReleases.Release release, GitHubReleases.Asset apk) {
            this.release = release;
            this.apk = apk;
        }
    }

    private Updater() {}

    static String currentVersion(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** Background thread. null = up to date. */
    static Update check(Context c) throws Exception {
        boolean pre = AppSettings.prefs(c).getBoolean(AppSettings.UPDATE_PRERELEASES, false);
        List<GitHubReleases.Release> releases = GitHubReleases.list(AppSettings.updateRepo(c), pre, 10);
        AppSettings.prefs(c).edit().putLong(AppSettings.UPDATE_LAST, System.currentTimeMillis()).apply();
        String mine = currentVersion(c);
        for (GitHubReleases.Release r : releases) {
            GitHubReleases.Asset apk = pickApk(r);
            if (apk == null) continue;
            return GitHubReleases.compareVersions(r.tag, mine) > 0 ? new Update(r, apk) : null;
        }
        return null;
    }

    /** "GTAV.apk" or a name with "release" first, else the first .apk. */
    private static GitHubReleases.Asset pickApk(GitHubReleases.Release r) {
        GitHubReleases.Asset any = null;
        for (GitHubReleases.Asset a : r.assets) {
            String n = a.name.toLowerCase(Locale.ROOT);
            if (!n.endsWith(".apk")) continue;
            if (n.equals("gtav.apk") || n.contains("release")) return a;
            if (any == null) any = a;
        }
        return any;
    }

    /** Opening the app: at most once a day, when automatic checks are on. */
    static boolean autoCheckDue(Context c) {
        android.content.SharedPreferences p = AppSettings.prefs(c);
        return p.getBoolean(AppSettings.UPDATE_AUTO, true)
            && System.currentTimeMillis() - p.getLong(AppSettings.UPDATE_LAST, 0) > DAY_MS;
    }

    /** Asks whether to install `u`; `after` runs when the player says not now (UI thread). */
    static void offer(Activity a, Update u, Runnable after) {
        String notes = u.release.notes == null ? "" : u.release.notes.trim();
        if (notes.length() > 1200) notes = notes.substring(0, 1200) + "...";
        String msg = "Installed: " + currentVersion(a) + "\nNew: " + u.release.tag
            + (u.release.prerelease ? " (test build)" : "") + "  ·  " + (u.apk.size >> 20) + " MB\n\n" + notes
            + "\n\nAfter updating, make the game pack again (Build for Android on your PC, with the PC download "
            + "of the same release) if the app says the pack is for another version.";
        new AlertDialog.Builder(a)
            .setTitle("Update available")
            .setMessage(msg)
            .setPositiveButton("Update", (d, w) -> downloadAndInstall(a, u, after))
            .setNegativeButton("Not now", (d, w) -> { if (after != null) after.run(); })
            .setOnCancelListener(d -> { if (after != null) after.run(); })
            .show();
    }

    static void downloadAndInstall(Activity a, Update u, Runnable after) {
        if (!a.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(a)
                .setTitle("Allow updates")
                .setMessage("Android needs your permission for this app to install its own updates. Allow it on the "
                    + "next screen, come back and press Update again.")
                .setPositiveButton("Open settings", (d, w) -> a.startActivity(
                    new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName()))))
                .setNegativeButton("Cancel", (d, w) -> { if (after != null) after.run(); })
                .show();
            return;
        }
        android.widget.ProgressBar bar = new android.widget.ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        int pad = (int) (16 * a.getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad, pad, pad);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AlertDialog dialog = new AlertDialog.Builder(a)
            .setTitle("Downloading " + u.release.tag)
            .setView(bar)
            .setCancelable(false)
            .setNegativeButton("Cancel", (d, w) -> cancelled.set(true))
            .show();
        new Thread(() -> {
            File dir = new File(a.getCacheDir(), "updates");
            dir.mkdirs();
            File apk = new File(dir, "update.apk");
            try {
                GitHubReleases.download(u.apk.url, apk, (done, total) -> {
                    if (total > 0) a.runOnUiThread(() -> bar.setProgress((int) (done * 1000 / total)));
                }, cancelled);
                a.runOnUiThread(dialog::dismiss);
                install(a, apk);
            } catch (Exception e) {
                Log.w(TAG, "update", e);
                a.runOnUiThread(() -> {
                    dialog.dismiss();
                    if (!cancelled.get()) message(a, "Update failed", e.getMessage());
                    if (after != null) after.run();
                });
            }
        }, "gtav-update").start();
    }

    /** PackageInstaller session; Android shows its own confirmation (STATUS_PENDING_USER_ACTION). */
    private static void install(Activity a, File apk) throws Exception {
        Context app = a.getApplicationContext();
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
            new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("update.apk", 0, apk.length())) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0;) out.write(buf, 0, n);
                session.fsync(out);
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                        if (confirm != null) {
                            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            ctx.startActivity(confirm);
                        }
                        return;
                    }
                    ctx.unregisterReceiver(this);
                    if (status != PackageInstaller.STATUS_SUCCESS) {
                        String why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                        String hint = status == PackageInstaller.STATUS_FAILURE_CONFLICT
                            || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                            ? "\n\nThe update is signed with a different key than this app: uninstall the app first "
                              + "(your game files are removed with it) or use an APK from the same source."
                            : "";
                        a.runOnUiThread(() -> message(a, "Update not installed", (why != null ? why : "status " + status) + hint));
                    }
                    apk.delete();
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_INSTALLED);
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else app.registerReceiver(receiver, filter);
            Intent done = new Intent(ACTION_INSTALLED).setPackage(app.getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(app, id, done,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            session.commit(pi.getIntentSender());
        }
    }

    static void message(Activity a, String title, String text) {
        new AlertDialog.Builder(a).setTitle(title).setMessage(text).setPositiveButton("OK", null).show();
    }
}
