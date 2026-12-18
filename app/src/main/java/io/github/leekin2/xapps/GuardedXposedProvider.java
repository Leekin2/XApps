package io.github.leekin2.xapps;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import io.github.libxposed.service.XposedProvider;

/**
 * Wraps libxposed's final {@link XposedProvider} so {@link #call} enforces caller UID checks.
 * Allows LSPosed / system_server / SystemUI (UID 0 or SYSTEM_UID) and self, blocking untrusted
 * third-party apps from injecting a spoofed {@code IXposedService} binder.
 */
public final class GuardedXposedProvider extends ContentProvider {
    private static final String TAG = "XApps";
    private static final int ROOT_UID = 0;
    private static final int PER_USER_RANGE = 100_000;

    private static final String METHOD_SEND_BINDER = "SendBinder";
    private static final String METHOD_WAKE = "wake";

    private final XposedProvider delegate = new XposedProvider();

    @Override
    public void attachInfo(Context context, ProviderInfo info) {
        delegate.attachInfo(context, info);
        super.attachInfo(context, info);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        enforcePrivilegedCaller("query");
        return delegate.query(uri, projection, selection, selectionArgs, sortOrder);
    }

    @Override
    public String getType(Uri uri) {
        enforcePrivilegedCaller("getType");
        return delegate.getType(uri);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        enforcePrivilegedCaller("insert");
        return delegate.insert(uri, values);
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        enforcePrivilegedCaller("delete");
        return delegate.delete(uri, selection, selectionArgs);
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        enforcePrivilegedCaller("update");
        return delegate.update(uri, values, selection, selectionArgs);
    }

    @Override
    public Bundle call(String authority, String method, String arg, Bundle extras) {
        return call(method, arg, extras);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int callingUid = Binder.getCallingUid();
        if (callingUid < 0) {
            Log.w(TAG, "Rejected negative callingUid=" + callingUid + " method=" + method);
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }
        boolean privileged = isPrivilegedUid(callingUid, Process.myUid());
        if (METHOD_WAKE.equals(method)) {
            if (!privileged && !isTrustedSystemWakeCaller(callingUid)) {
                Log.w(TAG, "Rejected wake call uid=" + callingUid);
                throw new SecurityException("Unauthorized wake caller uid=" + callingUid);
            }
            return new Bundle();
        }
        if (!privileged) {
            Log.w(TAG, "Rejected XposedProvider call method=" + method + " uid=" + callingUid);
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }
        if (METHOD_SEND_BINDER.equals(method)) {
            return delegate.call(method, arg, extras);
        }
        return delegate.call(method, arg, extras);
    }

    /** True for root (0), SYSTEM_UID (1000 in any user), or this process's own UID. */
    static boolean isPrivilegedUid(int callingUid, int myUid) {
        if (callingUid < 0) return false;
        if (callingUid == ROOT_UID || callingUid == myUid) return true;
        int appId = callingUid % PER_USER_RANGE;
        return appId == Process.SYSTEM_UID;
    }

    /** True if {@code pkg} is one of the system components allowed to wake XApps via "wake". */
    static boolean isTrustedWakePackageName(String pkg) {
        return "com.android.systemui".equals(pkg)
                || "com.milink.crossdeviceservice".equals(pkg)
                || "com.milink.service".equals(pkg);
    }

    private void enforcePrivilegedCaller(String op) {
        int callingUid = Binder.getCallingUid();
        if (!isPrivilegedUid(callingUid, Process.myUid())) {
            Log.w(TAG, "Rejected XposedProvider " + op + " uid=" + callingUid);
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }
    }

    private boolean isTrustedSystemWakeCaller(int callingUid) {
        Context ctx = getContext();
        if (ctx == null) return false;
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;
        long token = Binder.clearCallingIdentity();
        try {
            String[] pkgs = pm.getPackagesForUid(callingUid);
            if (pkgs == null) return false;
            for (String pkg : pkgs) {
                if (isTrustedWakePackageName(pkg)) {
                    try {
                        ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                        int sysFlags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
                        if ((ai.flags & sysFlags) != 0) return true;
                    } catch (PackageManager.NameNotFoundException ignored) {
                    }
                }
            }
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }
}
