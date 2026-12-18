package io.github.leekin2.xapps;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Run as root by the XApps KernelSU/Magisk module through app_process:
 * enables XApps in LSPosed and ticks its scope.list, so nobody has to do it by hand.
 * Only adds rows; scope apps the user ticked themselves stay. Settings of the separate XGoogle,
 * XSecurity, XNotify and XAod modules are copied over (their groups do not collide), never
 * replacing a setting XApps already has, and so are the apps their users ticked themselves
 * (optional features such as Maps or Photos). LSPosed reads all of it on the next boot.
 *
 * Args: database apkPath userId installedPackagesFile [oldModulePackage...] [--disable keptPkg...] [--prune prunedPkg...]
 */
public final class ScopeWriter {
    private static final String MODULE = "io.github.leekin2.xapps";
    private static final String PKG_PHONE = "com.android.phone";
    private static final String PKG_MMS = "com.android.mms";
    private static final String PKG_AOD = "com.miui.aod";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._]+");
    /** Recommended for optional XGoogle features only; asked for when the feature is switched on. */
    private static final Set<String> OPTIONAL = Set.of("com.google.android.apps.photos", "com.google.android.apps.maps",
            "com.xiaomi.scanner");
    /** Apps that never go into XApps' scope, even when an old module had them ticked (GMS/GSF hurt Play Integrity unless Timeline explicitly requests them). */
    private static final Set<String> SKIPPED_SET = Set.of(
            "com.miui.home", "com.android.launcher", "com.oplus.wallpapers",
            "com.google.android.gms", "com.google.android.gsf");

    static final class ParsedFlags {
        final List<String> oldModules;
        final List<String> disableModules;
        final List<String> prunePackages;

        ParsedFlags(List<String> oldModules, List<String> disableModules, List<String> prunePackages) {
            this.oldModules = oldModules;
            this.disableModules = disableModules;
            this.prunePackages = prunePackages;
        }
    }

    static ParsedFlags parseOptionalFlags(String[] args, int startIndex) {
        List<String> old = new ArrayList<>();
        List<String> disable = new ArrayList<>();
        List<String> prune = new ArrayList<>();
        int mode = 0; // 0 = old, 1 = --disable, 2 = --prune
        for (int i = startIndex; i < args.length; i++) {
            String token = args[i];
            if ("--disable".equals(token)) mode = 1;
            else if ("--prune".equals(token)) mode = 2;
            else if (mode == 1) disable.add(token);
            else if (mode == 2) prune.add(token);
            else old.add(token);
        }
        return new ParsedFlags(old, disable, prune);
    }

    /**
     * Resolves validated package names eligible for scope pruning on upgrade.
     * Always empty on phones ({@code !isTablet()}) and never includes {@code "system"}.
     */
    static Set<String> resolvePruneTargets(Collection<String> pruneArgs) {
        if (!DeviceCapabilities.isTablet() || pruneArgs == null || pruneArgs.isEmpty()) {
            return Set.of();
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String pkg : pruneArgs) {
            if (pkg == null || "system".equals(pkg)) continue;
            if (SAFE_NAME.matcher(pkg).matches()) {
                targets.add(pkg);
            }
        }
        return targets;
    }

    public static void main(String[] args) {
        try {
            if (args.length < 4) {
                throw new IllegalArgumentException("Expected at least 4 args: db apk userId installedFile");
            }
            ParsedFlags flags = parseOptionalFlags(args, 4);
            int[] counts = write(args[0], args[1], Integer.parseInt(args[2]), installed(args[3]),
                    flags.oldModules, flags.disableModules, flags.prunePackages);
            System.out.println("ok " + counts[0] + " " + counts[1]);
        } catch (Throwable t) {
            System.out.println("fail " + t);
            System.exit(1);
        }
    }

    /** Testable lookup for ApplicationInfo without needing full Android PackageManager stubs. */
    @FunctionalInterface
    interface AppInfoLookup {
        ApplicationInfo find(String pkg) throws PackageManager.NameNotFoundException;
    }

    /**
     * True if this device has the hardware/runtime capability for XApps to hook {@code pkg},
     * using {@link Parts#defaultEnabled(String)} for the XAod part state.
     */
    public static boolean hasCapabilityForPackage(Context context, String pkg) {
        return hasCapabilityForPackage(context, pkg, Parts.defaultEnabled(Parts.AOD));
    }

    /**
     * True if this device has the hardware/runtime capability for XApps to hook {@code pkg}.
     * Skips stub {@code com.android.phone} without telephony, {@code com.android.mms} without MMS,
     * pure Flutter/no-DEX packages ({@code FLAG_HAS_CODE == 0}), and {@code com.miui.aod} on
     * non-AOD displays when XAod is disabled.
     */
    public static boolean hasCapabilityForPackage(Context context, String pkg, boolean aodPartEnabled) {
        AppInfoLookup lookup = context == null ? null : p -> {
            PackageManager pm = context.getPackageManager();
            return pm == null ? null : pm.getApplicationInfo(p, 0);
        };
        return hasCapabilityForPackage(context, pkg, aodPartEnabled, lookup);
    }

    static boolean hasCapabilityForPackage(Context context, String pkg, boolean aodPartEnabled,
            AppInfoLookup lookup) {
        if (pkg == null || pkg.isEmpty()) return false;
        if ("system".equals(pkg)) return true;
        if (!DeviceCapabilities.isTablet()) return true;
        if (PKG_PHONE.equals(pkg)) {
            return DeviceCapabilities.hasTelephony(context);
        }
        if (PKG_MMS.equals(pkg)) {
            return DeviceCapabilities.hasMmsApp(context);
        }
        if (PKG_AOD.equals(pkg)) {
            if (!aodPartEnabled && !DeviceCapabilities.hasAodHardware()) {
                return false;
            }
            if (context != null && !DeviceCapabilities.hasAodEditorApp(context)) {
                return false;
            }
        }
        if (lookup != null && !hasDexCode(lookup, pkg)) {
            return false;
        }
        return true;
    }

    static boolean hasDexCode(ApplicationInfo ai) {
        return ai == null || (ai.flags & ApplicationInfo.FLAG_HAS_CODE) != 0;
    }

    /** Filters default scope.list candidates by optional status, installation, and device capability. */
    static List<String> filterDefaultScopes(Collection<String> candidates, Set<String> installed,
            Context context, boolean aodPartEnabled) {
        List<String> result = new ArrayList<>();
        for (String app : candidates) {
            if (OPTIONAL.contains(app)) continue;
            if (!"system".equals(app) && (installed == null || !installed.contains(app))) continue;
            if (!hasCapabilityForPackage(context, app, aodPartEnabled)) continue;
            result.add(app);
        }
        return result;
    }

    /** Filters scope rows migrated from old modules by skipped blocklist, installation, and capability. */
    static List<String> filterCopiedScopes(Collection<String> candidates, Set<String> installed,
            Context context, boolean aodPartEnabled) {
        Set<String> unique = new LinkedHashSet<>();
        for (String app : candidates) {
            if (app == null || !SAFE_NAME.matcher(app).matches()) continue;
            if (SKIPPED_SET.contains(app)) continue;
            if (!"system".equals(app) && (installed == null || !installed.contains(app))) continue;
            if (!hasCapabilityForPackage(context, app, aodPartEnabled)) continue;
            unique.add(app);
        }
        return new ArrayList<>(unique);
    }

    private static boolean hasDexCode(AppInfoLookup lookup, String pkg) {
        try {
            ApplicationInfo ai = lookup.find(pkg);
            return hasDexCode(ai);
        } catch (PackageManager.NameNotFoundException notFound) {
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isAodScopeRequested(int user) {
        if (Parts.defaultEnabled(Parts.AOD)) return true;
        String[] prefixes = {
                "/data/user/" + user + "/" + MODULE + "/shared_prefs/",
                "/data/data/" + MODULE + "/shared_prefs/"
        };
        for (String prefix : prefixes) {
            if (readSharedPrefBoolean(new File(prefix + "xapps_hub_switches.xml"), Parts.AOD)
                    || readSharedPrefBoolean(new File(prefix + "xgoogle_ui.xml"), "feature_quick_entries")) {
                return true;
            }
        }
        return false;
    }

    static boolean isAodScopeRequested(File hubPrefs, File xgooglePrefs) {
        if (Parts.defaultEnabled(Parts.AOD)) return true;
        return readSharedPrefBoolean(hubPrefs, Parts.AOD)
                || readSharedPrefBoolean(xgooglePrefs, "feature_quick_entries");
    }

    static boolean readSharedPrefBoolean(File file, String key) {
        if (file == null || key == null || key.isEmpty()) return false;
        try {
            java.nio.file.Path path = file.toPath();
            if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) return false;
            String content = Files.readString(path, StandardCharsets.UTF_8);
            String quoted = Pattern.quote(key);
            Pattern nameFirst = Pattern.compile("<boolean\\s+name=\"" + quoted + "\"\\s+value=\"true\"\\s*/>");
            Pattern valueFirst = Pattern.compile("<boolean\\s+value=\"true\"\\s+name=\"" + quoted + "\"\\s*/>");
            return nameFirst.matcher(content).find() || valueFirst.matcher(content).find();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasWalHeader(String path) {
        try (InputStream in = Files.newInputStream(new File(path).toPath())) {
            byte[] header = new byte[20];
            int total = 0;
            while (total < header.length) {
                int n = in.read(header, total, header.length - total);
                if (n < 0) break;
                total += n;
            }
            return total >= 20 && header[18] == 2 && header[19] == 2;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int[] write(String path, String apk, int user, Set<String> installed, List<String> old,
            List<String> disable, List<String> pruneArgs) throws Exception {
        boolean aodPartEnabled = isAodScopeRequested(user);
        Set<String> pruneTargets = resolvePruneTargets(pruneArgs);
        if (aodPartEnabled && !pruneTargets.isEmpty()) {
            pruneTargets = new LinkedHashSet<>(pruneTargets);
            pruneTargets.remove(PKG_AOD);
        }
        List<String> scope = filterDefaultScopes(scopeList(), installed, null, aodPartEnabled);
        if (!pruneTargets.isEmpty()) {
            scope.removeAll(pruneTargets);
        }
        boolean walHint = new File(path + "-wal").exists()
                || new File(path + "-shm").exists()
                || hasWalHeader(path);
        int openFlags = SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS
                | (walHint ? SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING : 0);
        SQLiteDatabase db = SQLiteDatabase.openDatabase(path, null, openFlags);
        try {
            try (Cursor ignored = db.rawQuery("PRAGMA busy_timeout = 5000", null)) {
                ignored.moveToFirst();
            }
            boolean walActive = walHint;
            try (Cursor jm = db.rawQuery("PRAGMA journal_mode", null)) {
                if (jm.moveToFirst() && "wal".equalsIgnoreCase(jm.getString(0))) {
                    walActive = true;
                }
            } catch (Throwable ignored) {
                // Keep walHint.
            }
            int added = 0;
            int copied = 0;
            boolean byId;
            if (walActive) db.beginTransactionNonExclusive();
            else db.beginTransaction();
            try {
                byId = columns(db, "modules").contains("mid");
                if (byId) {
                    // LSPosed 1.9: scope rows point at the module's numeric id.
                    db.execSQL("INSERT OR IGNORE INTO modules (module_pkg_name, apk_path, enabled) VALUES (?, ?, 1)",
                            new Object[]{MODULE, apk});
                    db.execSQL("UPDATE modules SET apk_path = ?, enabled = 1 WHERE module_pkg_name = ?",
                            new Object[]{apk, MODULE});
                    long mid;
                    try (Cursor c = db.rawQuery("SELECT mid FROM modules WHERE module_pkg_name = ?",
                            new String[]{MODULE})) {
                        if (!c.moveToFirst()) throw new IllegalStateException("Module row missing after insert");
                        mid = c.getLong(0);
                    }
                    try (SQLiteStatement stmt = db.compileStatement(
                            "INSERT OR IGNORE INTO scope (mid, app_pkg_name, user_id) VALUES (?, ?, ?)")) {
                        for (String app : scope) {
                            stmt.clearBindings();
                            stmt.bindLong(1, mid);
                            stmt.bindString(2, app);
                            stmt.bindLong(3, user);
                            if (stmt.executeInsert() != -1) added++;
                        }
                    }
                } else {
                    // Newer LSPosed forks: per-user state table, scope keyed by package name.
                    db.execSQL("INSERT OR IGNORE INTO modules (module_pkg_name, apk_path) VALUES (?, ?)",
                            new Object[]{MODULE, apk});
                    db.execSQL("UPDATE modules SET apk_path = ? WHERE module_pkg_name = ?",
                            new Object[]{apk, MODULE});
                    db.execSQL("INSERT OR IGNORE INTO modules_state (module_pkg_name, user_id, enabled) VALUES (?, ?, 1)",
                            new Object[]{MODULE, user});
                    db.execSQL("UPDATE modules_state SET enabled = 1 WHERE module_pkg_name = ? AND user_id = ?",
                            new Object[]{MODULE, user});
                    try (SQLiteStatement stmt = db.compileStatement(
                            "INSERT OR IGNORE INTO scope (module_pkg_name, app_pkg_name, user_id) VALUES (?, ?, ?)")) {
                        for (String app : scope) {
                            stmt.clearBindings();
                            stmt.bindString(1, MODULE);
                            stmt.bindString(2, app);
                            stmt.bindLong(3, user);
                            if (stmt.executeInsert() != -1) added++;
                        }
                    }
                }
                added += copyScopes(db, old, user, byId, installed, aodPartEnabled, pruneTargets);
                pruneScopes(db, pruneTargets, user, byId);
                copied = copyConfigs(db, old);
                // Old modules that stay installed must not hook next to XApps.
                for (String module : disable) {
                    if (!SAFE_NAME.matcher(module).matches()) continue;
                    if (!byId) {
                        db.execSQL("UPDATE modules_state SET enabled = 0 WHERE module_pkg_name = ?",
                                new Object[]{module});
                    } else {
                        db.execSQL("UPDATE modules SET enabled = 0 WHERE module_pkg_name = ?",
                                new Object[]{module});
                    }
                }
                db.setTransactionSuccessful();
            } finally {
                if (db.inTransaction()) db.endTransaction();
            }
            if (walActive) {
                try (Cursor cp = db.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null)) {
                    cp.moveToFirst();
                } catch (Throwable checkpointError) {
                    System.err.println("ScopeWriter warning: wal_checkpoint(PASSIVE) failed: " + checkpointError);
                }
            }
            verifyCommittedScope(db, scope, user, byId);
            return new int[]{added, copied};
        } finally {
            db.close();
        }
    }

    /** Deletes stale unsupported scope rows for XApps on tablet upgrades (never called with targets on phones). */
    private static int pruneScopes(SQLiteDatabase db, Set<String> pruneTargets, int user, boolean byId) {
        if (pruneTargets == null || pruneTargets.isEmpty()) return 0;
        int deleted = 0;
        if (byId) {
            long mid;
            try (Cursor c = db.rawQuery("SELECT mid FROM modules WHERE module_pkg_name = ?",
                    new String[]{MODULE})) {
                if (!c.moveToFirst()) return 0;
                mid = c.getLong(0);
            }
            try (SQLiteStatement stmt = db.compileStatement(
                    "DELETE FROM scope WHERE mid = ? AND app_pkg_name = ? AND user_id = ?")) {
                for (String app : pruneTargets) {
                    stmt.clearBindings();
                    stmt.bindLong(1, mid);
                    stmt.bindString(2, app);
                    stmt.bindLong(3, user);
                    deleted += stmt.executeUpdateDelete();
                }
            }
        } else {
            try (SQLiteStatement stmt = db.compileStatement(
                    "DELETE FROM scope WHERE module_pkg_name = ? AND app_pkg_name = ? AND user_id = ?")) {
                for (String app : pruneTargets) {
                    stmt.clearBindings();
                    stmt.bindString(1, MODULE);
                    stmt.bindString(2, app);
                    stmt.bindLong(3, user);
                    deleted += stmt.executeUpdateDelete();
                }
            }
        }
        return deleted;
    }

    /** Logs a diagnostic warning to stderr if any expected scope row is missing after commit. */
    private static void verifyCommittedScope(SQLiteDatabase db, List<String> expected, int user, boolean byId) {
        try {
            Set<String> present = new HashSet<>();
            String sql = byId
                    ? "SELECT s.app_pkg_name FROM scope s JOIN modules m ON s.mid = m.mid "
                        + "WHERE m.module_pkg_name = ? AND s.user_id = ?"
                    : "SELECT app_pkg_name FROM scope WHERE module_pkg_name = ? AND user_id = ?";
            try (Cursor c = db.rawQuery(sql, new String[]{MODULE, String.valueOf(user)})) {
                while (c.moveToNext()) present.add(c.getString(0));
            }
            List<String> missing = new ArrayList<>();
            for (String app : expected) {
                if (!present.contains(app)) missing.add(app);
            }
            if (!missing.isEmpty()) {
                System.err.println("ScopeWriter warning: committed scope missing " + missing.size()
                        + " app(s) (total=" + present.size() + "): " + missing);
            }
        } catch (Throwable ignored) {
            // Diagnostic only; do not fail a committed write.
        }
    }

    /** Copies the old modules' ticked apps (for this user) to XApps, filtering uninstalled and unsupported apps. */
    private static int copyScopes(SQLiteDatabase db, List<String> old, int user, boolean byId,
            Set<String> installed, boolean aodPartEnabled, Set<String> pruneTargets) {
        if (old == null || old.isEmpty()) return 0;
        String selectSql = byId
                ? "SELECT DISTINCT s.app_pkg_name FROM scope s JOIN modules m ON s.mid = m.mid "
                    + "WHERE m.module_pkg_name = ? AND s.user_id = ?"
                : "SELECT DISTINCT app_pkg_name FROM scope WHERE module_pkg_name = ? AND user_id = ?";
        Set<String> rawCandidates = new LinkedHashSet<>();
        for (String module : old) {
            if (!SAFE_NAME.matcher(module).matches()) continue;
            try (Cursor c = db.rawQuery(selectSql, new String[]{module, String.valueOf(user)})) {
                while (c.moveToNext()) {
                    String appPkg = c.getString(0);
                    if (appPkg != null) rawCandidates.add(appPkg);
                }
            }
        }
        List<String> eligible = filterCopiedScopes(rawCandidates, installed, null, aodPartEnabled);
        if (pruneTargets != null && !pruneTargets.isEmpty()) {
            eligible.removeAll(pruneTargets);
        }
        if (eligible.isEmpty()) return 0;

        int copied = 0;
        if (byId) {
            long mid;
            try (Cursor c = db.rawQuery("SELECT mid FROM modules WHERE module_pkg_name = ?",
                    new String[]{MODULE})) {
                if (!c.moveToFirst()) return 0;
                mid = c.getLong(0);
            }
            try (SQLiteStatement stmt = db.compileStatement(
                    "INSERT OR IGNORE INTO scope (mid, app_pkg_name, user_id) VALUES (?, ?, ?)")) {
                for (String app : eligible) {
                    stmt.clearBindings();
                    stmt.bindLong(1, mid);
                    stmt.bindString(2, app);
                    stmt.bindLong(3, user);
                    if (stmt.executeInsert() != -1) copied++;
                }
            }
        } else {
            try (SQLiteStatement stmt = db.compileStatement(
                    "INSERT OR IGNORE INTO scope (module_pkg_name, app_pkg_name, user_id) VALUES (?, ?, ?)")) {
                for (String app : eligible) {
                    stmt.clearBindings();
                    stmt.bindString(1, MODULE);
                    stmt.bindString(2, app);
                    stmt.bindLong(3, user);
                    if (stmt.executeInsert() != -1) copied++;
                }
            }
        }
        return copied;
    }

    /** Copies the old modules' remote preferences to XApps; keys XApps already has win. */
    private static int copyConfigs(SQLiteDatabase db, List<String> old) {
        String table = null, group = null, key = null;
        Set<String> moduleConfigs = columns(db, "module_configs");
        if (moduleConfigs.contains("group_name") && moduleConfigs.contains("key_name")
                && moduleConfigs.contains("module_pkg_name") && moduleConfigs.contains("user_id")
                && moduleConfigs.contains("data")) {
            table = "module_configs";
            group = "group_name";
            key = "key_name";
        } else {
            Set<String> legacyConfigs = columns(db, "configs");
            if (legacyConfigs.contains("group") && legacyConfigs.contains("key")
                    && legacyConfigs.contains("module_pkg_name") && legacyConfigs.contains("user_id")
                    && legacyConfigs.contains("data")) {
                table = "configs";
                group = "`group`";
                key = "`key`";
            }
        }
        if (table == null) return 0;
        int copied = 0;
        String copySql = "INSERT OR IGNORE INTO " + table
                + " (module_pkg_name, user_id, " + group + ", " + key + ", data) "
                + "SELECT ?, user_id, " + group + ", " + key + ", data FROM " + table
                + " WHERE module_pkg_name = ?";
        try (SQLiteStatement copy = db.compileStatement(copySql)) {
            for (String module : old) {
                if (!SAFE_NAME.matcher(module).matches()) continue;
                copy.clearBindings();
                copy.bindString(1, MODULE);
                copy.bindString(2, module);
                copied += copy.executeUpdateDelete();
            }
        }
        // XGoogle's settings group was called "coogle" before XApps; XGoogle reads "xgoogle" now.
        db.execSQL("INSERT OR IGNORE INTO " + table + " (module_pkg_name, user_id, " + group + ", " + key + ", data) "
                + "SELECT module_pkg_name, user_id, ?, " + key + ", data FROM " + table
                + " WHERE module_pkg_name = ? AND " + group + " = ?",
                new Object[]{"xgoogle", MODULE, "coogle"});
        db.execSQL("DELETE FROM " + table + " WHERE module_pkg_name = ? AND " + group + " = ?",
                new Object[]{MODULE, "coogle"});
        return copied;
    }

    private static Set<String> columns(SQLiteDatabase db, String table) {
        Set<String> names = new HashSet<>();
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) names.add(c.getString(1));
        }
        return names;
    }

    /** The scope list LSPosed shows as recommended, read from this APK. */
    private static List<String> scopeList() throws Exception {
        List<String> apps = new ArrayList<>();
        InputStream in = ScopeWriter.class.getResourceAsStream("/META-INF/xposed/scope.list");
        if (in == null) throw new IllegalStateException("Missing /META-INF/xposed/scope.list");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                line = line.trim();
                if (SAFE_NAME.matcher(line).matches()) apps.add(line);
            }
        }
        return apps;
    }

    /** Lines of `pm list packages` output. */
    private static Set<String> installed(String file) throws Exception {
        Set<String> names = new HashSet<>();
        for (String line : Files.readAllLines(new File(file).toPath(), StandardCharsets.UTF_8)) {
            line = line.trim();
            if (line.startsWith("package:")) names.add(line.substring(8));
        }
        if (names.isEmpty()) {
            throw new IllegalStateException("Empty installed package list");
        }
        return names;
    }

    private ScopeWriter() { }
}
