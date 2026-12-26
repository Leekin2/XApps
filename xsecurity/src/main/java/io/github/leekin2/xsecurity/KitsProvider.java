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
import java.util.Collections;
import java.util.List;
import java.util.Map;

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
    private static final int MAX_CELLS_LENGTH = KitLayout.MAX_CELLS_LENGTH;
    private static final int MAX_STYLES_LENGTH = 4096;
    private static final int MAX_Y = KitLayout.MAX_Y;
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

    static final class LoadData {
        final String order;
        final int y;
        final String grid;
        final boolean square;
        final String cells;
        final String styles;

        LoadData(String order, int y, String grid, boolean square, String cells, String styles) {
            this.order = order;
            this.y = y;
            this.grid = grid;
            this.square = square;
            this.cells = cells;
            this.styles = styles;
        }
    }

    static final class SaveResult {
        final boolean saved;
        final boolean onAod;
        final boolean hideNotif;
        final String styles;

        SaveResult(boolean saved, boolean onAod, boolean hideNotif, String styles) {
            this.saved = saved;
            this.onAod = onAod;
            this.hideNotif = hideNotif;
            this.styles = styles;
        }

        static SaveResult failed() {
            return new SaveResult(false, false, false, null);
        }
    }

    static LoadData loadFromPrefs(SharedPreferences prefs) {
        String cells = prefs.getString(Features.AOD_KITS_CELLS, "");
        String styles = prefs.getString(Features.AOD_KITS_STYLES, "");
        return new LoadData(
                String.join(",", LockKits.stored(prefs)),
                Math.max(0, Math.min(MAX_Y, prefs.getInt(Features.AOD_KITS_Y, 0))),
                LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null)).name(),
                prefs.getBoolean(Features.AOD_KITS_SQUARE, false),
                cells == null ? "" : cells,
                styles == null ? "" : styles);
    }

    static SaveResult saveToPrefs(SharedPreferences prefs, String orderText, int rawY,
            boolean hasGrid, String gridName, boolean hasStyle, String styleKey,
            boolean hasCells, String cellsText) {
        List<String> order = new ArrayList<>();
        if (orderText != null) {
            if (orderText.length() > MAX_ORDER_LENGTH) return SaveResult.failed();
            for (String raw : orderText.split(",")) {
                String id = raw.trim();
                if (LockKits.known(id) && !order.contains(id)) order.add(id);
            }
        }
        int y = rawY >= 0 ? Math.min(MAX_Y, rawY) : -1;
        LockKits.Grid requestedGrid = null;
        if (hasGrid) {
            requestedGrid = KitLayout.parseGrid(gridName);
            if (requestedGrid == null) return SaveResult.failed();
        }
        if (hasStyle && !KitLayout.isValidStyleKey(styleKey)) {
            return SaveResult.failed();
        }
        if (hasCells && (cellsText == null || cellsText.length() > MAX_CELLS_LENGTH)) {
            return SaveResult.failed();
        }

        List<String> targetOrder = orderText != null ? order : LockKits.stored(prefs);
        if (hasStyle) {
            String curStyles = prefs.getString(Features.AOD_KITS_STYLES, "");
            if (curStyles == null) curStyles = "";
            KitLayout.StyleEntry existing = KitLayout.readStyles(curStyles).get(styleKey);
            LockKits.Grid layoutGrid = requestedGrid != null
                    ? requestedGrid
                    : (existing != null && existing.grid != null
                            ? existing.grid
                            : LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null)));
            if (layoutGrid == null || !LockKits.fitsGrid(targetOrder, layoutGrid)) {
                return SaveResult.failed();
            }
            Map<String, Integer> nextCells;
            if (hasCells) {
                nextCells = KitLayout.reconcile(targetOrder, layoutGrid, KitLayout.readCells(cellsText));
            } else if (existing != null && existing.grid != null) {
                nextCells = KitLayout.remap(existing.grid, layoutGrid, existing.cells);
            } else {
                nextCells = Collections.emptyMap();
            }
            LockKits.Grid writeGrid = (hasGrid || hasCells)
                    ? layoutGrid
                    : (existing != null ? existing.grid : null);
            Integer writeY = y >= 0 ? Integer.valueOf(y) : null;
            String updatedStyles = KitLayout.putStyle(curStyles, styleKey, writeGrid, writeY, nextCells);
            if (updatedStyles.length() > MAX_STYLES_LENGTH) return SaveResult.failed();

            SharedPreferences.Editor edit = prefs.edit();
            if (orderText != null) edit.putStringSet(Features.AOD_KIT_LIST, LockKits.encode(order));
            edit.putString(Features.AOD_KITS_STYLES, updatedStyles);
            // The list is shared: once it outgrows the general layout, that one takes the largest.
            if (!LockKits.fitsGrid(targetOrder, LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null)))) {
                edit.putString(Features.AOD_KITS_GRID, LockKits.Grid.WIDE.name());
            }
            if (!edit.commit()) return SaveResult.failed();
            return new SaveResult(true,
                    prefs.getBoolean(Features.AOD_KITS_ON_AOD, false),
                    prefs.getBoolean(Features.AOD_KITS_HIDE_NOTIF, false),
                    updatedStyles);
        }

        LockKits.Grid layout = requestedGrid != null
                ? requestedGrid
                : LockKits.Grid.read(prefs.getString(Features.AOD_KITS_GRID, null));
        if (layout == null || !LockKits.fitsGrid(targetOrder, layout)) {
            return SaveResult.failed();
        }
        SharedPreferences.Editor edit = prefs.edit();
        if (hasGrid) edit.putString(Features.AOD_KITS_GRID, layout.name());
        if (orderText != null) edit.putStringSet(Features.AOD_KIT_LIST, LockKits.encode(order));
        if (y >= 0) edit.putInt(Features.AOD_KITS_Y, y);
        if (hasCells) {
            String normalized = KitLayout.writeCells(
                    KitLayout.reconcile(targetOrder, layout, KitLayout.readCells(cellsText)));
            edit.putString(Features.AOD_KITS_CELLS, normalized);
        }
        if (!edit.commit()) return SaveResult.failed();
        return new SaveResult(true,
                prefs.getBoolean(Features.AOD_KITS_ON_AOD, false),
                prefs.getBoolean(Features.AOD_KITS_HIDE_NOTIF, false),
                null);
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
        int rawY = -1;
        boolean hasGrid = false;
        String gridName = null;
        boolean hasStyle = false;
        String styleKey = null;
        boolean hasCells = false;
        String cellsText = null;

        if (!load) {
            try {
                orderText = extras.getString("order");
                rawY = extras.getInt("y", -1);
                hasGrid = extras.containsKey("grid");
                if (hasGrid) gridName = extras.getString("grid");
                hasStyle = extras.containsKey("style");
                if (hasStyle) styleKey = extras.getString("style");
                hasCells = extras.containsKey("cells");
                if (hasCells) cellsText = extras.getString("cells");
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
                        LoadData data = loadFromPrefs(prefs);
                        out.putBoolean("loaded", true);
                        out.putString("order", data.order);
                        out.putInt("y", data.y);
                        out.putString("grid", data.grid);
                        out.putBoolean("square", data.square);
                        out.putString("cells", data.cells);
                        out.putString("styles", data.styles);
                    } catch (Throwable t) {
                        out.clear();
                        out.putBoolean("loaded", false);
                    }
                    return out;
                }
                try {
                    SaveResult res = saveToPrefs(prefs, orderText, rawY, hasGrid, gridName,
                            hasStyle, styleKey, hasCells, cellsText);
                    if (!res.saved) {
                        out.putBoolean("saved", false);
                        return out;
                    }
                    out.putBoolean("saved", true);
                    out.putBoolean("on_aod", res.onAod);
                    out.putBoolean("hide_notif", res.hideNotif);
                    if (res.styles != null) out.putString("styles", res.styles);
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
