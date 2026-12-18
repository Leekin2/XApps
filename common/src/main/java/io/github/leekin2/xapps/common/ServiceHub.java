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
    private static long serviceGeneration;
    private static boolean registered;

    public static void register(XposedServiceHelper.OnServiceListener listener) {
        if (listener == null) return;
        XposedService current = null;
        long currentGen = 0L;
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
                currentGen = serviceGeneration;
            }
        }
        if (needHelperRegister) {
            try {
                XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                    @Override
                    public void onServiceBind(XposedService value) {
                        dispatchServiceBind(value);
                    }

                    @Override
                    public void onServiceDied(XposedService value) {
                        dispatchServiceDied(value);
                    }
                });
            } catch (Throwable failure) {
                synchronized (LOCK) {
                    registered = false;
                }
                Log.e(TAG, "Failed to register XposedServiceHelper listener", failure);
            }
        } else if (current != null) {
            notifyBindIfCurrent(listener, current, currentGen);
        }
    }

    static void dispatchServiceBind(XposedService value) {
        if (value == null) return;
        List<XposedServiceHelper.OnServiceListener> snapshot;
        long gen;
        synchronized (LOCK) {
            service = value;
            gen = ++serviceGeneration;
            snapshot = new ArrayList<>(listeners);
        }
        for (XposedServiceHelper.OnServiceListener target : snapshot) {
            notifyBindIfCurrent(target, value, gen);
        }
    }

    static void dispatchServiceDied(XposedService value) {
        if (value == null) return;
        List<XposedServiceHelper.OnServiceListener> snapshot;
        long diedGen;
        synchronized (LOCK) {
            if (service != value) {
                return;
            }
            service = null;
            diedGen = ++serviceGeneration;
            snapshot = new ArrayList<>(listeners);
        }
        for (XposedServiceHelper.OnServiceListener target : snapshot) {
            notifyDiedIfCurrent(target, value, diedGen);
        }
    }

    static void resetForTest() {
        synchronized (LOCK) {
            listeners.clear();
            service = null;
            serviceGeneration = 0L;
            registered = false;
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

    private static void notifyBindIfCurrent(XposedServiceHelper.OnServiceListener target,
            XposedService initialValue, long initialGen) {
        XposedService pending = initialValue;
        long pendingGen = initialGen;
        XposedService delivered = null;
        for (int step = 0; step < 8; step++) {
            XposedService toBind = null;
            XposedService toDie = null;
            synchronized (LOCK) {
                if (!listeners.contains(target)) {
                    return;
                }
                if (service == pending && serviceGeneration == pendingGen && pending != null) {
                    toBind = pending;
                } else if (delivered != null) {
                    if (service == null) {
                        toDie = delivered;
                    } else if (service != delivered) {
                        pending = service;
                        pendingGen = serviceGeneration;
                        continue;
                    } else {
                        return;
                    }
                } else {
                    return;
                }
            }
            if (toDie != null) {
                notifyDied(target, toDie);
                return;
            }
            notifyBind(target, toBind);
            delivered = toBind;
            synchronized (LOCK) {
                if (service == delivered && serviceGeneration == pendingGen) {
                    return;
                }
                if (!listeners.contains(target)) {
                    return;
                }
                if (service == null) {
                    toDie = delivered;
                } else {
                    pending = service;
                    pendingGen = serviceGeneration;
                }
            }
            if (toDie != null) {
                notifyDied(target, toDie);
                return;
            }
        }
    }

    private static void notifyDiedIfCurrent(XposedServiceHelper.OnServiceListener target,
            XposedService value, long diedGen) {
        synchronized (LOCK) {
            if (service != null || serviceGeneration != diedGen || !listeners.contains(target)) {
                return;
            }
        }
        notifyDied(target, value);
    }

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
