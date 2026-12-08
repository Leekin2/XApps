package io.github.leekin2.xapps;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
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
 * Args: database apkPath userId installedPackagesFile [oldModulePackage...] [--disable keptPkg...]
 */
public final class ScopeWriter {
    private static final String MODULE = "io.github.leekin2.xapps";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9._]+");
    /** Recommended for optional XGoogle features only; asked for when the feature is switched on. */
    private static final Set<String> OPTIONAL = Set.of("com.google.android.apps.photos", "com.google.android.apps.maps",
            "com.xiaomi.scanner");
    /** Apps that never go into XApps' scope, even when an old module had them ticked (GMS/GSF hurt Play Integrity unless Timeline explicitly requests them). */
    private static final String SKIPPED = "'com.miui.home', 'com.android.launcher', 'com.oplus.wallpapers', 'com.google.android.gms', 'com.google.android.gsf'";

    public static void main(String[] args) {
        try {
            if (args.length < 4) {
                throw new IllegalArgumentException("Expected at least 4 args: db apk userId installedFile");
            }
            List<String> old = new ArrayList<>();
            List<String> disable = new ArrayList<>();
            boolean off = false;
            for (int i = 4; i < args.length; i++) {
                if ("--disable".equals(args[i])) off = true;
                else (off ? disable : old).add(args[i]);
            }
            int[] counts = write(args[0], args[1], Integer.parseInt(args[2]), installed(args[3]), old, disable);
            System.out.println("ok " + counts[0] + " " + counts[1]);
        } catch (Throwable t) {
            System.out.println("fail " + t);
            System.exit(1);
        }
    }

    private static int[] write(String path, String apk, int user, Set<String> installed, List<String> old,
            List<String> disable) throws Exception {
        List<String> scope = new ArrayList<>();
        for (String app : scopeList()) {
            if (!OPTIONAL.contains(app) && (app.equals("system") || installed.contains(app))) {
                scope.add(app);
            }
        }
        SQLiteDatabase db = SQLiteDatabase.openDatabase(path, null,
                SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        try {
            try (Cursor ignored = db.rawQuery("PRAGMA busy_timeout = 5000", null)) {
                ignored.moveToFirst();
            }
            int added = 0;
            db.beginTransaction();
            try {
                boolean byId = columns(db, "modules").contains("mid");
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
                added += copyScopes(db, old, user, byId);
                int copied = copyConfigs(db, old);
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
                return new int[]{added, copied};
            } finally {
                if (db.inTransaction()) db.endTransaction();
            }
        } finally {
            db.close();
        }
    }

    /** Copies the old modules' ticked apps (for this user) to XApps. */
    private static int copyScopes(SQLiteDatabase db, List<String> old, int user, boolean byId) {
        String sql = byId
                ? "INSERT OR IGNORE INTO scope (mid, app_pkg_name, user_id) "
                    + "SELECT (SELECT mid FROM modules WHERE module_pkg_name = ?), s.app_pkg_name, s.user_id "
                    + "FROM scope s JOIN modules m ON s.mid = m.mid "
                    + "WHERE m.module_pkg_name = ? AND s.user_id = ? AND s.app_pkg_name NOT IN (" + SKIPPED + ")"
                : "INSERT OR IGNORE INTO scope (module_pkg_name, app_pkg_name, user_id) "
                    + "SELECT ?, app_pkg_name, user_id FROM scope "
                    + "WHERE module_pkg_name = ? AND user_id = ? AND app_pkg_name NOT IN (" + SKIPPED + ")";
        int copied = 0;
        try (SQLiteStatement stmt = db.compileStatement(sql)) {
            for (String module : old) {
                if (!SAFE_NAME.matcher(module).matches()) continue;
                stmt.clearBindings();
                stmt.bindString(1, MODULE);
                stmt.bindString(2, module);
                stmt.bindLong(3, user);
                copied += stmt.executeUpdateDelete();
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
        return names;
    }

    private ScopeWriter() { }
}
