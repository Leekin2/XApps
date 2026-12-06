package io.github.leekin2.xsecurity;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import io.github.libxposed.service.XposedService;
import java.util.ArrayList;
import java.util.List;

/**
 * Saves the kits chosen in the lock screen editor. The editor (com.miui.aod) cannot write XApps'
 * settings, and HyperOS holds back broadcasts to an app that is not running, so the editor calls
 * this provider, which starts XApps when needed. Only the system (the editor runs as it) and XApps
 * itself may call it.
 */
public final class KitsProvider extends ContentProvider {
    static final String AUTHORITY = "io.github.leekin2.xapps.kits";
    static final String SAVE = "save";
    static final String LOAD = "load";

    private static final int PER_USER_RANGE = 100_000;
    private static final int MAX_ORDER_LENGTH = 1024;
    private static final int MAX_Y = 900;
    private static final Object LOCK = new Object();

    @Override public boolean onCreate() { return true; }

    private static boolean isAllowedCaller() {
        int uid = Binder.getCallingUid();
        int myUid = Process.myUid();
        if (uid == myUid) return true;
        return (uid % PER_USER_RANGE) == Process.SYSTEM_UID
                && (uid / PER_USER_RANGE) == (myUid / PER_USER_RANGE);
    }

    private static void enforceCaller() {
        if (!isAllowedCaller()) {
            throw new SecurityException("Unauthorized KitsProvider caller UID=" + Binder.getCallingUid());
        }
    }

    private static LockKits.Grid parseKnownGrid(String name) {
        if (name == null) return null;
        for (LockKits.Grid g : LockKits.Grid.values()) {
            if (g.name().equals(name)) return g;
        }
        return null;
    }

    @Override
    public Bundle call(String authority, String method, String arg, Bundle extras) {
        enforceCaller();
        if (!AUTHORITY.equals(authority)) return null;
        return call(method, arg, extras);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        boolean load = LOAD.equals(method);
        if (!load && (!SAVE.equals(method) || extras == null)) return null;

        String orderText = null;
        int y = -1;
        boolean hasGrid = false;
        String gridName = null;
        List<String> order = new ArrayList<>();

        if (!load) {
            try {
                orderText = extras.getString("order");
                if (orderText != null) {
                    if (orderText.length() > MAX_ORDER_LENGTH) {
                        Bundle fail = new Bundle();
                        fail.putBoolean("saved", false);
                        return fail;
                    }
                    for (String raw : orderText.split(",")) {
                        String id = raw.trim();
                        if (LockKits.known(id) && !order.contains(id)) order.add(id);
                    }
                }
                int rawY = extras.getInt("y", -1);
                if (rawY >= 0) y = Math.min(MAX_Y, rawY);
                hasGrid = extras.containsKey("grid");
                if (hasGrid) {
                    gridName = extras.getString("grid");
                    if (parseKnownGrid(gridName) == null) {
                        Bundle fail = new Bundle();
                        fail.putBoolean("saved", false);
                        return fail;
                    }
                }
            } catch (RuntimeException malformed) {
                Bundle fail = new Bundle();
                fail.putBoolean("saved", false);
                return fail;
            }
        }

        long token = Binder.clearCallingIdentity();
        try {
            // The process may have just started for this call: LSPosed binds shortly after.
            SharedPreferences prefs = waitForPreferences();
            Bundle out = new Bundle();
            if (prefs == null) {
                out.putBoolean(load ? "loaded" : "saved", false);
                return out;
            }
            synchronized (LOCK) {
                if (load) {
                    // What is stored now (the editor's own copy dates from when its process started).
                    try {
                        out.putBoolean("loaded", true);
                        out.putString("order", String.join(",", LockKits.stored(prefs)));
                        out.putInt("y", Math.max(0, Math.min(MAX_Y, prefs.getInt(Features.AOD_KITS_Y, 0))));
                        out.putString("grid", LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null)).name());
                        out.putBoolean("square", prefs.getBoolean(Features.AOD_KITS_SQUARE, false));
                    } catch (Throwable t) {
                        out.clear();
                        out.putBoolean("loaded", false);
                    }
                    return out;
                }
                try {
                    LockKits.Grid layout = hasGrid
                            ? parseKnownGrid(gridName)
                            : LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null));
                    if (layout == null || !LockKits.fitsGrid(orderText != null ? order : LockKits.stored(prefs), layout)) {
                        out.putBoolean("saved", false);
                        return out;
                    }
                    SharedPreferences.Editor edit = prefs.edit();
                    if (hasGrid) edit.putString(Features.AOD_KITS_GRID, layout.name());
                    if (orderText != null) edit.putStringSet(Features.AOD_KIT_LIST, LockKits.encode(order));
                    if (y >= 0) edit.putInt(Features.AOD_KITS_Y, y);
                    if (!edit.commit()) {
                        out.putBoolean("saved", false);
                        return out;
                    }
                    out.putBoolean("saved", true);
                    out.putBoolean("on_aod", prefs.getBoolean(Features.AOD_KITS_ON_AOD, false));
                    out.putBoolean("hide_notif", prefs.getBoolean(Features.AOD_KITS_HIDE_NOTIF, false));
                } catch (Throwable t) {
                    out.clear();
                    out.putBoolean("saved", false);
                }
                return out;
            }
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static SharedPreferences waitForPreferences() {
        for (int i = 0; i < 30; i++) {
            XposedService service = XSecurityApp.current();
            if (service != null) {
                try {
                    SharedPreferences prefs = service.getRemotePreferences(Features.GROUP);
                    if (prefs != null) return prefs;
                } catch (Throwable ignored) { }
            }
            if (i < 29) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return null;
    }

    @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { enforceCaller(); return null; }
    @Override public String getType(Uri uri) { enforceCaller(); return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { enforceCaller(); return null; }
    @Override public int delete(Uri uri, String s, String[] a) { enforceCaller(); return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { enforceCaller(); return 0; }
}
