package io.github.leekin2.xsecurity;

import android.app.Application;
import android.content.Context;
import android.util.Log;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Holds the LSPosed service for the whole process. XposedServiceHelper hands a service that came
 * before the listener only once and then forgets it, so the listener is registered here, once,
 * and every screen (also a recreated one) reads the kept service.
 */
public final class XSecurityApp {
    private static final AtomicBoolean started = new AtomicBoolean();
    private static final List<Consumer<XposedService>> watchers = new CopyOnWriteArrayList<>();
    private static volatile XposedService service;
    private static volatile boolean answered;

    /** Called once from XApps' Application. */
    public static void start(Application app) {
        if (!started.compareAndSet(false, true)) return;
        Context appContext = app == null ? null : app.getApplicationContext();
        final Context ctx = appContext != null ? appContext : app;
        io.github.leekin2.xapps.common.ServiceHub.register(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService value) {
                Log.i(Hooks.TAG, "LSPosed service bound: API " + safeApi(value));
                GppOptInSync.attachService(ctx, value);
                update(value);
            }
            @Override public void onServiceDied(XposedService value) {
                Log.w(Hooks.TAG, "LSPosed service died");
                GppOptInSync.detachService(value);
                if (service == value) update(null);
            }
        });
    }

    private static int safeApi(XposedService value) {
        try { return value.getApiVersion(); } catch (Throwable unavailable) { return -1; }
    }

    private static void update(XposedService value) {
        synchronized (XSecurityApp.class) {
            service = value;
            answered = true;
        }
        for (Consumer<XposedService> target : watchers) {
            try { target.accept(value); } catch (Throwable ignored) { }
        }
    }

    /** The current service (or null) now, and every later change, until {@link #unwatch}. */
    static void watch(Consumer<XposedService> value) {
        if (value == null) return;
        boolean deliver;
        XposedService current;
        synchronized (XSecurityApp.class) {
            if (!watchers.contains(value)) watchers.add(value);
            deliver = answered || service != null;
            current = service;
        }
        if (deliver) value.accept(current);
    }

    static void unwatch(Consumer<XposedService> value) {
        if (value != null) watchers.remove(value);
    }

    static XposedService current() { return service; }
}
