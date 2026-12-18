package io.github.leekin2.xsecurity;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.widget.Toast;
import java.io.File;
import java.security.MessageDigest;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * More rows on the Security app's App info page, as in kashi's Security Center mod: install and
 * update dates, split APKs, signature, granted permissions, activities (tap to open) and an APK
 * backup to /sdcard/Security. Written anew.
 */
final class AppInfoMore {
    private static volatile android.os.Handler mainHandler;

    private static android.os.Handler mainHandler() {
        android.os.Handler h = mainHandler;
        if (h == null) {
            h = new android.os.Handler(android.os.Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    private AppInfoMore() { }

    static List<String[]> rows(Context context, PackageInfo pkg, boolean tr) {
        List<String[]> rows = new ArrayList<>();
        if (context == null || pkg == null) return rows;
        DateFormat date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        rows.add(new String[] {"xsecurity_installed", tr ? "Yüklenme" : "Installed", date.format(new Date(pkg.firstInstallTime))});
        rows.add(new String[] {"xsecurity_updated", tr ? "Son güncelleme" : "Last updated", date.format(new Date(pkg.lastUpdateTime))});
        rows.add(new String[] {"xsecurity_installer", tr ? "Yükleyen kaynak" : "Installed from", installerLabel(context, pkg.packageName, tr)});
        String[] splits = pkg.applicationInfo == null ? null : pkg.applicationInfo.splitSourceDirs;
        rows.add(new String[] {"xsecurity_splits", tr ? "Bölünmüş APK'lar" : "Split APKs", String.valueOf(splits == null ? 0 : splits.length)});
        PackageInfo detailed = full(context, pkg.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_PERMISSIONS | PackageManager.GET_ACTIVITIES);
        rows.add(new String[] {"xsecurity_cert", tr ? "İmza (SHA-256)" : "Signature (SHA-256)", signatureFrom(detailed)});
        int granted = 0;
        if (detailed != null && detailed.requestedPermissionsFlags != null) {
            for (int flag : detailed.requestedPermissionsFlags) if ((flag & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) granted++;
        }
        rows.add(new String[] {"xsecurity_perms", tr ? "Verilen izinler" : "Granted permissions", String.valueOf(granted)});
        rows.add(new String[] {"xsecurity_activities", tr ? "Aktiviteler" : "Activities",
                String.valueOf(detailed == null || detailed.activities == null ? 0 : detailed.activities.length)});
        rows.add(new String[] {"xsecurity_backup", tr ? "APK'yı yedekle" : "Back up APK", "/sdcard/Security"});
        if (Features.enabled(Features.DAILY_DATA_LIMIT)) {
            rows.add(new String[] {"xsecurity_data_limit", tr ? "Günlük mobil veri sınırı" : "Daily mobile data limit",
                    DailyDataLimit.summary(context, pkg.packageName, tr)});
        }
        return rows;
    }

    /** Handles a tap on one of our rows; false leaves it to the default (copy the value). */
    static boolean click(Context context, PackageInfo pkg, String key, boolean tr) {
        return click(context, pkg, key, tr, null);
    }

    /** Handles a tap on one of our rows, refreshing dynamic row summaries via {@code onDataLimitChanged}. */
    static boolean click(Context context, PackageInfo pkg, String key, boolean tr, Runnable onDataLimitChanged) {
        if (context == null || pkg == null || key == null) return false;
        switch (key) {
            case "xsecurity_perms": permissions(context, pkg.packageName, tr); return true;
            case "xsecurity_activities": activities(context, pkg.packageName, tr); return true;
            case "xsecurity_backup": backup(context, pkg, tr); return true;
            case "xsecurity_data_limit": DailyDataLimit.showDialog(context, pkg, tr, onDataLimitChanged); return true;
            default: return false;
        }
    }

    private static String installerLabel(Context context, String packageName, boolean tr) {
        try {
            PackageManager pm = context.getPackageManager();
            String installer = null;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.content.pm.InstallSourceInfo src = pm.getInstallSourceInfo(packageName);
                if (src != null) {
                    installer = src.getInstallingPackageName();
                    if (installer == null) installer = src.getInitiatingPackageName();
                }
            } else {
                @SuppressWarnings("deprecation")
                String legacy = pm.getInstallerPackageName(packageName);
                installer = legacy;
            }
            if (installer == null || installer.isEmpty()) return tr ? "Bilinmiyor / Sistem" : "Unknown / System";
            try {
                CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(installer, 0));
                if (label != null && label.length() > 0) return label + " (" + installer + ")";
            } catch (Throwable ignored) { }
            return installer;
        } catch (Throwable ignored) {
            return "-";
        }
    }

    private static PackageInfo full(Context context, String name, int flags) {
        try {
            return context.getPackageManager().getPackageInfo(name, flags);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String signatureFrom(PackageInfo info) {
        if (info == null || info.signingInfo == null) return "-";
        Signature[] signers = info.signingInfo.hasMultipleSigners()
                ? info.signingInfo.getApkContentsSigners() : info.signingInfo.getSigningCertificateHistory();
        if (signers == null || signers.length == 0) return "-";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signers[signers.length - 1].toByteArray());
            StringBuilder hex = new StringBuilder(digest.length * 3);
            for (int i = 0; i < digest.length; i++) {
                if (i > 0) hex.append(':');
                hex.append(String.format("%02X", digest[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return "-";
        }
    }

    private static boolean isContextDead(Context context) {
        return context == null
                || (context instanceof android.app.Activity act && (act.isFinishing() || act.isDestroyed()));
    }

    private static void permissions(Context context, String name, boolean tr) {
        if (isContextDead(context)) return;
        PackageInfo info = full(context, name, PackageManager.GET_PERMISSIONS);
        List<String> granted = new ArrayList<>();
        if (info != null && info.requestedPermissions != null && info.requestedPermissionsFlags != null) {
            int count = Math.min(info.requestedPermissions.length, info.requestedPermissionsFlags.length);
            for (int i = 0; i < count; i++) {
                if ((info.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) granted.add(info.requestedPermissions[i]);
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(tr ? "Verilen izinler" : "Granted permissions")
                .setPositiveButton(android.R.string.ok, null);
        if (granted.isEmpty()) {
            builder.setMessage(tr ? "Verilmiş izin yok" : "No granted permissions");
        } else {
            String[] items = granted.toArray(new String[0]);
            builder.setItems(items, (d, which) -> copy(context, items[which], tr));
        }
        try {
            builder.show();
        } catch (Throwable ignored) { }
    }

    private static void activities(Context context, String name, boolean tr) {
        if (isContextDead(context)) return;
        PackageInfo info = full(context, name, PackageManager.GET_ACTIVITIES);
        ActivityInfo[] all = info == null || info.activities == null ? new ActivityInfo[0] : info.activities;
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(tr ? "Aktiviteler ([+] açılabilir)" : "Activities ([+] exported)")
                .setPositiveButton(android.R.string.ok, null);
        if (all.length == 0) {
            builder.setMessage(tr ? "Aktivite bulunamadı" : "No activities found");
        } else {
            String[] items = new String[all.length];
            String pkgPrefix = name + ".";
            for (int i = 0; i < all.length; i++) {
                String actName = all[i].name == null ? "" : all[i].name;
                String short_ = actName.startsWith(pkgPrefix) ? actName.substring(name.length()) : actName;
                items[i] = (all[i].exported ? "[+] " : "") + short_;
            }
            builder.setItems(items, (d, which) -> {
                if (all[which].name == null || all[which].name.isEmpty()) return;
                try {
                    // Security runs as the system user, so non-exported pages open too.
                    context.startActivity(new Intent().setClassName(name, all[which].name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable t) {
                    Toast.makeText(context, tr ? "Açılamadı" : "Could not open", Toast.LENGTH_SHORT).show();
                }
            });
        }
        try {
            builder.show();
        } catch (Throwable ignored) { }
    }

    private static void backup(Context context, PackageInfo pkg, boolean tr) {
        Context app = context.getApplicationContext();
        Toast.makeText(app, tr ? "Yedekleniyor…" : "Backing up…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok;
            String where;
            try {
                if (pkg.applicationInfo == null || pkg.applicationInfo.sourceDir == null) {
                    throw new java.io.IOException("APK path unavailable");
                }
                CharSequence label = app.getPackageManager().getApplicationLabel(pkg.applicationInfo);
                String ver = pkg.versionName != null ? pkg.versionName : String.valueOf(pkg.getLongVersionCode());
                String base = (label + "_" + ver).replaceAll("[^\\p{L}\\p{N}._-]+", "_").replaceAll("^\\.+", "");
                if (base.isEmpty()) base = pkg.packageName;
                File dir = new File("/sdcard/Security");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("Cannot create " + dir);
                String[] splits = pkg.applicationInfo.splitSourceDirs;
                if (splits == null || splits.length == 0) {
                    File out = new File(dir, base + ".apk");
                    java.nio.file.Files.copy(new File(pkg.applicationInfo.sourceDir).toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    where = out.getPath();
                } else {
                    // Split apps go into one folder with every part, ready for a split installer.
                    File folder = new File(dir, base);
                    if (!folder.isDirectory() && !folder.mkdirs()) throw new java.io.IOException("Cannot create " + folder);
                    java.nio.file.Files.copy(new File(pkg.applicationInfo.sourceDir).toPath(), new File(folder, "base.apk").toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    for (String split : splits) {
                        if (split == null) continue;
                        File source = new File(split);
                        java.nio.file.Files.copy(source.toPath(), new File(folder, source.getName()).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    where = folder.getPath();
                }
                ok = true;
            } catch (Throwable t) {
                android.util.Log.w("XSecurity", "APK backup failed", t);
                ok = false;
                where = t.getMessage();
            }
            boolean done = ok;
            String path = where;
            mainHandler().post(() -> Toast.makeText(app,
                    done ? (tr ? "Kaydedildi: " : "Saved: ") + path : (tr ? "Yedeklenemedi: " : "Backup failed: ") + path,
                    Toast.LENGTH_LONG).show());
        }, "XSecurity-backup").start();
    }

    private static void copy(Context context, String text, boolean tr) {
        ClipboardManager clip = context.getSystemService(ClipboardManager.class);
        if (clip != null) {
            clip.setPrimaryClip(ClipData.newPlainText("text", text));
            Toast.makeText(context, tr ? "Kopyalandı" : "Copied", Toast.LENGTH_SHORT).show();
        }
    }
}
