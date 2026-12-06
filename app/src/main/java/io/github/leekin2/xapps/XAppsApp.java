package io.github.leekin2.xapps;

import android.app.Application;
import android.util.Log;

/** Starts every part's LSPosed connection once, through the shared ServiceHub. */
public final class XAppsApp extends Application {
    private static final String TAG = "XApps";

    @Override
    public void onCreate() {
        super.onCreate();
        startPart("XGoogle", () -> io.github.leekin2.xgoogle.XGoogleApp.start(this));
        startPart("XSecurity", () -> io.github.leekin2.xsecurity.XSecurityApp.start(this));
        startPart("XNotify", () -> io.github.leekin2.xnotify.ScopeApp.start(this));
    }

    private static void startPart(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            Log.e(TAG, name + " startup failed", failure);
        }
    }
}
