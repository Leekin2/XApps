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
import io.github.libxposed.service.XposedProvider;

/**
 * Wraps libxposed's final {@link XposedProvider} so {@link #call} enforces caller UID checks.
 * Allows LSPosed / system_server / SystemUI (UID 0 or SYSTEM_UID) and self, blocking untrusted
 * third-party apps from injecting a spoofed {@code IXposedService} binder.
 */
public final class GuardedXposedProvider extends ContentProvider {
    private static final int ROOT_UID = 0;
    private static final int PER_USER_RANGE = 100_000;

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
        return delegate.query(uri, projection, selection, selectionArgs, sortOrder);
    }

    @Override
    public String getType(Uri uri) {
        return delegate.getType(uri);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return delegate.insert(uri, values);
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return delegate.delete(uri, selection, selectionArgs);
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return delegate.update(uri, values, selection, selectionArgs);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int callingUid = Binder.getCallingUid();
        int appId = callingUid % PER_USER_RANGE;
        boolean isSystemOrRoot = callingUid == ROOT_UID || appId == Process.SYSTEM_UID;
        boolean isSelf = callingUid == Process.myUid();
        // Only primary system_server/root/self may deliver the IXposedService binder.
        if ("SendBinder".equals(method)) {
            if (callingUid != ROOT_UID && callingUid != Process.SYSTEM_UID && !isSelf) {
                throw new SecurityException("Unauthorized SendBinder caller uid=" + callingUid);
            }
            return delegate.call(method, arg, extras);
        }
        if (!isSystemOrRoot && !isSelf && !isTrustedSystemWakeCaller(callingUid)) {
            throw new SecurityException("Unauthorized caller uid=" + callingUid);
        }
        return delegate.call(method, arg, extras);
    }

    private boolean isTrustedSystemWakeCaller(int callingUid) {
        Context ctx = getContext();
        if (ctx == null) return false;
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;
        String[] pkgs = pm.getPackagesForUid(callingUid);
        if (pkgs == null) return false;
        for (String pkg : pkgs) {
            if ("com.android.systemui".equals(pkg)
                    || "com.milink.crossdeviceservice".equals(pkg)
                    || "com.milink.service".equals(pkg)) {
                try {
                    ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return true;
                } catch (PackageManager.NameNotFoundException ignored) {
                }
            }
        }
        return false;
    }
}
