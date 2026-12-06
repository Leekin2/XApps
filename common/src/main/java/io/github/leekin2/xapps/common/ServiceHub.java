package io.github.leekin2.xapps.common;

import android.util.Log;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.util.ArrayList;
import java.util.List;

/**
 * XposedServiceHelper keeps a single listener and hands an early service only once, so XApps
 * registers it here, once, and every module part (Google, Security, Notify) listens through this.
 * A listener added after the bind gets the current service straight away, outside any lock.
 */
public final class ServiceHub {
    private static final String TAG = "XApps";
    private static final Object LOCK = new Object();
    private static final List<XposedServiceHelper.OnServiceListener> listeners = new ArrayList<>();
    private static volatile XposedService service;
    private static boolean registered;

    public static void register(XposedServiceHelper.OnServiceListener listener) {
        if (listener == null) return;
        XposedService current = null;
        boolean needHelperRegister = false;
        synchronized (LOCK) {
            if (!listeners.contains(listener)) {
                listeners.add(listener);
            }
            if (!registered) {
                registered = true;
                needHelperRegister = true;
            } else {
                current = service;
            }
        }
        if (needHelperRegister) {
            try {
                XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                    @Override
                    public void onServiceBind(XposedService value) {
                        List<XposedServiceHelper.OnServiceListener> snapshot;
                        synchronized (LOCK) {
                            service = value;
                            snapshot = new ArrayList<>(listeners);
                        }
                        for (XposedServiceHelper.OnServiceListener target : snapshot) {
                            notifyBind(target, value);
                        }
                    }

                    @Override
                    public void onServiceDied(XposedService value) {
                        List<XposedServiceHelper.OnServiceListener> snapshot;
                        synchronized (LOCK) {
                            if (service == value) service = null;
                            snapshot = new ArrayList<>(listeners);
                        }
                        for (XposedServiceHelper.OnServiceListener target : snapshot) {
                            notifyDied(target, value);
                        }
                    }
                });
            } catch (Throwable failure) {
                synchronized (LOCK) {
                    registered = false;
                }
                Log.e(TAG, "Failed to register XposedServiceHelper listener", failure);
            }
        } else if (current != null) {
            notifyBind(listener, current);
        }
    }

    /** For screens: stop listening when they close. */
    public static void unregister(XposedServiceHelper.OnServiceListener listener) {
        if (listener == null) return;
        synchronized (LOCK) {
            listeners.remove(listener);
        }
    }

    /** The bound service, or null. */
    public static XposedService current() { return service; }

    private static void notifyBind(XposedServiceHelper.OnServiceListener target, XposedService value) {
        try {
            target.onServiceBind(value);
        } catch (Throwable failure) {
            Log.e(TAG, "Service bind listener failed", failure);
        }
    }

    private static void notifyDied(XposedServiceHelper.OnServiceListener target, XposedService value) {
        try {
            target.onServiceDied(value);
        } catch (Throwable failure) {
            Log.e(TAG, "Service died listener failed", failure);
        }
    }

    private ServiceHub() { }
}
