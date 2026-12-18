package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Settings (com.android.settings): removes Xiaomi's LinkTurbo / Network acceleration app
 * whitelist restriction so every launchable app with internet permission can be toggled in
 * Settings -> WLAN -> Network acceleration, while keeping 600+ app lists smooth and searchable.
 */
final class NetworkAccelerationHooks {
    private static final String LINK_TURBO_CLIENT = "com.android.settings.wifi.linkturbo.LinkTurboClient";
    private static final String LINK_TURBO_TASK =
            "com.android.settings.wifi.linkturbo.LinkTurboAppDataTrafficTaskWithProgress";
    private static final String LINK_TURBO_SETTINGS =
            "com.android.settings.wifi.linkturbo.WifiLinkTurboSettings";
    private static final String LINK_TURBO_ADAPTER =
            "com.android.settings.wifi.linkturbo.WifiLinkTurboSettings$AppAdapter";
    private static final String LINK_TURBO_APP_LIST_PREF =
            "com.android.settings.wifi.linkturbo.LinkTurboAppListPreference";
    private static final String ON_ITEM_TOUCH_LISTENER =
            "androidx.recyclerview.widget.RecyclerView$OnItemTouchListener";
    private static final long CACHE_TTL_MS = 30_000L;
    static final long WHITELIST_CACHE_TTL_MS = 8_000L;
    static final long RESUME_SKIP_TTL_MS = 60_000L;
    private static final int MAX_AUTOFILL_DEPTH = 12;
    private static final int MAX_ROW_AUTOFILL_NODES = 256;
    private static final int MAX_DECOR_AUTOFILL_NODES = 1024;
    private static final int TOUCH_LISTENER_TAG = 0x58534E01;
    private static final int SEARCH_HOLDER_TAG = 0x58534E02;

    private final Hooks hooks;
    private final ClassLoader loader;
    private volatile Context appContext;
    private volatile List<String> cachedPackages;
    private volatile long cachedAtMs;
    private volatile long lastLoadAtMs;
    private volatile int lastLoadedFlag = Integer.MIN_VALUE;
    private volatile boolean lastLoadExpanded;
    private volatile WeakReference<Object> lastLoadedActivity = new WeakReference<>(null);
    private volatile WeakReference<View> constrainedRecycler = new WeakReference<>(null);
    private volatile WeakReference<Object> activeAdapter = new WeakReference<>(null);
    private volatile boolean inSettingsResume;

    // Short-TTL cache for LinkTurboClient.getLinkTurboWhiteList() (cuts 600 Binder IPCs to 1).
    private final Object whitelistLock = new Object();
    private String cachedWhitelistRaw;
    private Set<Integer> cachedWhitelistUids = Collections.emptySet();
    private long cachedWhitelistAtMs;
    private boolean whitelistCached;
    private long whitelistGeneration;
    private volatile Method clientGetWhiteListMethod;

    // Non-destructive master list and search query per AppAdapter instance.
    private final Object searchLock = new Object();
    private final WeakHashMap<Object, List<Object>> masterItemsByAdapter = new WeakHashMap<>();
    private final WeakHashMap<Object, String> queryByAdapter = new WeakHashMap<>();
    private final ThreadLocal<Boolean> applyingSearchFilter = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private volatile Method adapterSetItemsMethod;
    private volatile Field appItemLabelField;
    private volatile Method appItemLabelMethod;
    private volatile Method appItemGetPkgMethod;
    private volatile Field appItemPkgField;
    private volatile Field appItemAppInfoField;

    NetworkAccelerationHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        if (!Features.enabled(Features.NET_ACCEL_ALL_APPS)) return;
        try {
            Class<?> clientCls = Class.forName(LINK_TURBO_CLIENT, false, loader);
            Method getDefaultPn = clientCls.getDeclaredMethod("getLinkTurboDefaultPn");
            if (!List.class.isAssignableFrom(getDefaultPn.getReturnType())) {
                throw new IllegalStateException("Unexpected getLinkTurboDefaultPn return type");
            }
            try {
                Constructor<?> ctor = clientCls.getDeclaredConstructor(Context.class);
                hooks.install(ctor, chain -> {
                    Object arg = chain.getArg(0);
                    if (arg instanceof Context c) {
                        Context app = c.getApplicationContext();
                        appContext = app != null ? app : c;
                    }
                    return chain.proceed();
                });
            } catch (Throwable ignored) { }

            hooks.install(getDefaultPn, chain -> {
                Object orig = chain.proceed();
                if (!Features.enabled(Features.NET_ACCEL_ALL_APPS)) return orig;
                return expandedPackages(orig);
            });
            hooks.deoptimize(getDefaultPn);

            hookWhitelistCache(clientCls);

            try {
                Class<?> taskCls = Class.forName(LINK_TURBO_TASK, false, loader);
                for (Method m : taskCls.getDeclaredMethods()) {
                    if ("doInBackground".equals(m.getName()) && !Modifier.isAbstract(m.getModifiers())
                            && !m.isBridge() && !m.isSynthetic()) {
                        hooks.deoptimize(m);
                    }
                }
            } catch (Throwable ignored) { }

            hookAutofillAnrGuard();

            hooks.info("settings: network acceleration app restriction removed");
        } catch (Throwable failure) {
            hooks.error("settings: network acceleration target unavailable; stock list kept", failure);
        }
    }

    private void hookWhitelistCache(Class<?> clientCls) {
        try {
            Method getWhiteList = clientCls.getDeclaredMethod("getLinkTurboWhiteList");
            if (getWhiteList.getReturnType() == String.class) {
                getWhiteList.setAccessible(true);
                clientGetWhiteListMethod = getWhiteList;
                hooks.install(getWhiteList, chain -> {
                    if (!Features.enabled(Features.NET_ACCEL_ALL_APPS)) return chain.proceed();
                    long now = SystemClock.elapsedRealtime();
                    long gen;
                    synchronized (whitelistLock) {
                        if (isWhitelistCacheFreshLocked(now)) {
                            return cachedWhitelistRaw;
                        }
                        gen = whitelistGeneration;
                    }
                    Object orig = chain.proceed();
                    if (orig instanceof String raw) {
                        storeWhitelistCacheIfGenerationMatches(raw, SystemClock.elapsedRealtime(), gen);
                    }
                    return orig;
                });
                hooks.deoptimize(getWhiteList);
            }
        } catch (Throwable ignored) { }

        try {
            Method isUidIn = clientCls.getDeclaredMethod("isUidInLinkTurboWhiteList", int.class);
            if (isUidIn.getReturnType() == boolean.class) {
                hooks.install(isUidIn, chain -> {
                    if (!Features.enabled(Features.NET_ACCEL_ALL_APPS)) return chain.proceed();
                    Object arg = chain.getArg(0);
                    if (!(arg instanceof Integer uid)) return chain.proceed();
                    long now = SystemClock.elapsedRealtime();
                    Set<Integer> uids = getCachedWhitelistUids(now);
                    if (uids == null) {
                        Object self = chain.getThisObject();
                        Method getter = clientGetWhiteListMethod;
                        if (self != null && getter != null) {
                            try {
                                long gen = currentWhitelistGeneration();
                                Object rawObj = getter.invoke(self);
                                // getter is hooked above and already populated cache on non-null String.
                                uids = getCachedWhitelistUids(SystemClock.elapsedRealtime());
                                if (uids == null && rawObj instanceof String raw) {
                                    uids = storeWhitelistCacheIfGenerationMatches(
                                            raw, SystemClock.elapsedRealtime(), gen);
                                }
                            } catch (Throwable ignored) { }
                        }
                    }
                    if (uids != null) {
                        return uids.contains(uid);
                    }
                    return chain.proceed();
                });
                hooks.deoptimize(isUidIn);
            }
        } catch (Throwable ignored) { }

        for (String mutatorName : new String[]{
                "addUidToLinkTurboWhiteList", "removeUidInLinkTurboWhiteList"}) {
            try {
                Method mutator = clientCls.getDeclaredMethod(mutatorName, int.class);
                hooks.install(mutator, chain -> {
                    if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                        invalidateWhitelistCache();
                    }
                    try {
                        return chain.proceed();
                    } finally {
                        if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                            invalidateWhitelistCache();
                        }
                    }
                });
                hooks.deoptimize(mutator);
            } catch (Throwable ignored) { }
        }
    }

    static Set<Integer> parseUidWhitelistCsv(String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptySet();
        HashSet<Integer> out = new HashSet<>();
        int len = raw.length();
        int start = 0;
        for (int i = 0; i <= len; i++) {
            char c = i < len ? raw.charAt(i) : ',';
            if (c == ',' || c == ';' || c == ':' || Character.isWhitespace(c)) {
                if (i > start) {
                    parseNonNegativeIntInto(raw, start, i, out);
                }
                start = i + 1;
            }
        }
        return out.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(out);
    }

    private static void parseNonNegativeIntInto(String raw, int start, int end, Set<Integer> out) {
        long acc = 0L;
        for (int i = start; i < end; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') return;
            acc = acc * 10L + (c - '0');
            if (acc > Integer.MAX_VALUE) return;
        }
        out.add((int) acc);
    }

    private boolean isWhitelistCacheFreshLocked(long nowMs) {
        return whitelistCached && nowMs >= cachedWhitelistAtMs
                && (nowMs - cachedWhitelistAtMs) < WHITELIST_CACHE_TTL_MS;
    }

    long currentWhitelistGeneration() {
        synchronized (whitelistLock) {
            return whitelistGeneration;
        }
    }

    void invalidateWhitelistCache() {
        synchronized (whitelistLock) {
            whitelistGeneration++;
            whitelistCached = false;
            cachedWhitelistRaw = null;
            cachedWhitelistUids = Collections.emptySet();
            cachedWhitelistAtMs = 0L;
        }
    }

    Set<Integer> storeWhitelistCacheIfGenerationMatches(String raw, long nowMs, long expectedGen) {
        Set<Integer> parsed = parseUidWhitelistCsv(raw);
        synchronized (whitelistLock) {
            if (whitelistGeneration == expectedGen) {
                cachedWhitelistRaw = raw;
                cachedWhitelistUids = parsed;
                cachedWhitelistAtMs = nowMs;
                whitelistCached = true;
            }
        }
        return parsed;
    }

    Set<Integer> getCachedWhitelistUids(long nowMs) {
        synchronized (whitelistLock) {
            return isWhitelistCacheFreshLocked(nowMs) ? cachedWhitelistUids : null;
        }
    }

    static boolean shouldCacheExpandedList(boolean hasContext, int queriedCount) {
        return hasContext && queriedCount > 0;
    }

    static boolean shouldSkipResumeReloadState(boolean sameActivity, long elapsedMs,
                                               boolean sameFlag, int adapterCount,
                                               boolean lastLoadExpanded) {
        return sameActivity
                && elapsedMs >= 0L
                && elapsedMs < RESUME_SKIP_TTL_MS
                && sameFlag
                && adapterCount > 0
                && lastLoadExpanded;
    }

    private List<String> expandedPackages(Object orig) {
        long now = SystemClock.elapsedRealtime();
        List<String> cached = cachedPackages;
        if (cached != null && now >= cachedAtMs && now - cachedAtMs < CACHE_TTL_MS) {
            lastLoadExpanded = true;
            return new ArrayList<>(cached);
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (orig instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof String s && !s.isEmpty()) result.add(s);
            }
        }
        Context ctx = resolveContext();
        int queriedCount = 0;
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                Intent launcher = new Intent(Intent.ACTION_MAIN);
                launcher.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> infos = pm.queryIntentActivities(launcher, 0);
                if (infos != null) {
                    for (ResolveInfo info : infos) {
                        if (info != null && info.activityInfo != null
                                && info.activityInfo.packageName != null
                                && !info.activityInfo.packageName.isEmpty()) {
                            result.add(info.activityInfo.packageName);
                            queriedCount++;
                        }
                    }
                }
            } catch (Throwable failure) {
                hooks.error("settings: network acceleration package query failed", failure);
            }
        }
        List<String> list = new ArrayList<>(result);
        if (shouldCacheExpandedList(ctx != null, queriedCount)) {
            cachedPackages = list;
            cachedAtMs = now;
            lastLoadExpanded = true;
        } else {
            lastLoadExpanded = false;
        }
        return new ArrayList<>(list);
    }

    /**
     * WifiLinkTurboSettings embeds LinkTurboAppListPreference's RecyclerView inside a
     * PreferenceFragment's FrameLayout with WRAP_CONTENT height and nestedScrollingEnabled=false.
     * With 200-600+ unlocked apps, the outer RecyclerView lays out ALL 600+ rows in a single pass
     * (spiking native memory to ~840 MB and CPU to 117%), triggers Android 17's O(N^2) DeliQueue
     * autofill visibility scan on child TextViews, and repeats the entire rebuild on every
     * onResume(). Constraining the inner RecyclerView height, using OnItemTouchListener so parent
     * PreferenceFragment/SpringBackLayout does not steal swipes over clickable rows, adding a
     * native search bar, disabling autofill on the subtree, and skipping redundant onResume reloads
     * keeps 600+ apps completely smooth.
     */
    private void hookAutofillAnrGuard() {
        try {
            Class<?> settingsCls = Class.forName(LINK_TURBO_SETTINGS, false, loader);
            Method onCreate = settingsCls.getDeclaredMethod("onCreate", Bundle.class);
            hooks.install(onCreate, chain -> {
                Object result = chain.proceed();
                if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                    Activity act = resolveActivityFromHost(chain.getThisObject());
                    if (act != null) {
                        Window w = act.getWindow();
                        View decor = w != null ? w.getDecorView() : null;
                        if (decor != null) {
                            excludeFromAutofill(decor, MAX_DECOR_AUTOFILL_NODES);
                        }
                    }
                }
                return result;
            });
            try {
                Method onConfigChanged = settingsCls.getDeclaredMethod("onConfigurationChanged", Configuration.class);
                hooks.install(onConfigChanged, chain -> {
                    Object res = chain.proceed();
                    if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                        View rv = constrainedRecycler.get();
                        if (rv != null) {
                            rv.post(() -> updateInnerRecyclerHeight(rv));
                        }
                    }
                    return res;
                });
            } catch (Throwable ignored) { }
            try {
                Method onDestroy = settingsCls.getDeclaredMethod("onDestroy");
                hooks.install(onDestroy, chain -> {
                    try {
                        return chain.proceed();
                    } finally {
                        Object self = chain.getThisObject();
                        if (self != null && self == lastLoadedActivity.get()) {
                            lastLoadedActivity = new WeakReference<>(null);
                            lastLoadAtMs = 0L;
                            lastLoadedFlag = Integer.MIN_VALUE;
                            lastLoadExpanded = false;
                        }
                        invalidateWhitelistCache();
                    }
                });
            } catch (Throwable ignored) { }
            try {
                Method onResume = settingsCls.getDeclaredMethod("onResume");
                hooks.install(onResume, chain -> {
                    if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                        invalidateWhitelistCache();
                    }
                    inSettingsResume = true;
                    try {
                        return chain.proceed();
                    } finally {
                        inSettingsResume = false;
                    }
                });
            } catch (Throwable ignored) { }
            try {
                Method loadPackages = settingsCls.getDeclaredMethod("loadPackages");
                hooks.install(loadPackages, chain -> {
                    if (Features.enabled(Features.NET_ACCEL_ALL_APPS) && inSettingsResume) {
                        Object self = chain.getThisObject();
                        if (shouldSkipResumeReload(self)) {
                            return null;
                        }
                    }
                    if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                        invalidateWhitelistCache();
                        lastLoadExpanded = false;
                    }
                    Object res = chain.proceed();
                    Object self = chain.getThisObject();
                    if (self != null) {
                        lastLoadedActivity = new WeakReference<>(self);
                        lastLoadAtMs = SystemClock.elapsedRealtime();
                        lastLoadedFlag = readIntField(self, "mFlag", Integer.MIN_VALUE);
                    }
                    return res;
                });
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }

        try {
            Class<?> prefCls = Class.forName(LINK_TURBO_APP_LIST_PREF, false, loader);
            for (Method m : prefCls.getDeclaredMethods()) {
                if (!"onBindViewHolder".equals(m.getName()) || Modifier.isAbstract(m.getModifiers())
                        || m.getParameterCount() != 1) continue;
                hooks.install(m, chain -> {
                    Object res = chain.proceed();
                    if (Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                        constrainInnerRecyclerView(chain.getThisObject(), chain.getArg(0));
                    }
                    return res;
                });
            }
        } catch (Throwable ignored) { }

        try {
            Class<?> adapterCls = Class.forName(LINK_TURBO_ADAPTER, false, loader);
            Method namedSetter = null;
            Method structuralSetter = null;
            int structuralCount = 0;
            for (Method m : adapterCls.getDeclaredMethods()) {
                if ("onCreateViewHolder".equals(m.getName()) && !Modifier.isAbstract(m.getModifiers())
                        && !m.isBridge() && !m.isSynthetic()
                        && m.getParameterCount() == 2 && m.getParameterTypes()[0] == ViewGroup.class
                        && m.getParameterTypes()[1] == int.class) {
                    hooks.install(m, chain -> {
                        Object holder = chain.proceed();
                        if (holder != null && Features.enabled(Features.NET_ACCEL_ALL_APPS)) {
                            try {
                                Field f = findFieldInHierarchy(holder.getClass(), "itemView");
                                Object v = f != null ? f.get(holder) : null;
                                if (v instanceof View view) {
                                    excludeFromAutofill(view, MAX_ROW_AUTOFILL_NODES);
                                }
                            } catch (Throwable ignored) { }
                        }
                        return holder;
                    });
                } else if (!Modifier.isStatic(m.getModifiers())
                        && !Modifier.isAbstract(m.getModifiers())
                        && !m.isBridge() && !m.isSynthetic()
                        && m.getReturnType() == void.class
                        && m.getParameterCount() == 1
                        && List.class.isAssignableFrom(m.getParameterTypes()[0])) {
                    if ("setItems".equals(m.getName()) || "setData".equals(m.getName())
                            || "submitList".equals(m.getName())) {
                        namedSetter = m;
                    } else {
                        structuralSetter = m;
                        structuralCount++;
                    }
                }
            }
            Method setter = namedSetter != null ? namedSetter : (structuralCount == 1 ? structuralSetter : null);
            if (setter != null) {
                setter.setAccessible(true);
                adapterSetItemsMethod = setter;
                hooks.install(setter, chain -> {
                    if (!Features.enabled(Features.NET_ACCEL_ALL_APPS)
                            || Boolean.TRUE.equals(applyingSearchFilter.get())) {
                        return chain.proceed();
                    }
                    Object adapter = chain.getThisObject();
                    if (adapter == null) return chain.proceed();
                    activeAdapter = new WeakReference<>(adapter);
                    Object arg = chain.getArg(0);
                    List<Object> master = arg instanceof List<?> rawList
                            ? new ArrayList<>(rawList)
                            : new ArrayList<>();
                    String activeQuery;
                    synchronized (searchLock) {
                        masterItemsByAdapter.put(adapter, master);
                        activeQuery = queryByAdapter.get(adapter);
                    }
                    if (activeQuery != null && !activeQuery.trim().isEmpty()) {
                        List<Object> filtered = filterAppItems(master, activeQuery);
                        return chain.proceed(new Object[]{filtered});
                    }
                    return chain.proceed();
                });
                hooks.deoptimize(setter);
            } else {
                hooks.info("settings: LinkTurbo AppAdapter list setter not found; search bar skipped");
            }
        } catch (Throwable failure) {
            hooks.error("settings: LinkTurbo AppAdapter hook failed", failure);
        }
    }

    private static Activity resolveActivityFromHost(Object host) {
        if (host instanceof Activity act) return act;
        if (host == null) return null;
        try {
            Object a = host.getClass().getMethod("getActivity").invoke(host);
            if (a instanceof Activity act) return act;
        } catch (Throwable ignored) { }
        return null;
    }

    private boolean shouldSkipResumeReload(Object settingsObj) {
        if (settingsObj == null) return false;
        boolean sameActivity = settingsObj == lastLoadedActivity.get();
        long elapsed = lastLoadAtMs > 0L ? (SystemClock.elapsedRealtime() - lastLoadAtMs) : -1L;
        int flag = readIntField(settingsObj, "mFlag", Integer.MIN_VALUE);
        boolean sameFlag = flag == lastLoadedFlag;
        int count = 0;
        try {
            Field adapterField = findFieldInHierarchy(settingsObj.getClass(), "mAdapter");
            Object adapter = adapterField != null ? adapterField.get(settingsObj) : null;
            if (adapter != null) {
                Method countMethod = adapter.getClass().getMethod("getItemCount");
                Object countObj = countMethod.invoke(adapter);
                if (countObj instanceof Integer n) {
                    count = n;
                }
                int masterCount = masterItemCount(adapter);
                if (masterCount > count) {
                    count = masterCount;
                }
            }
        } catch (Throwable ignored) { }
        return shouldSkipResumeReloadState(sameActivity, elapsed, sameFlag, count, lastLoadExpanded);
    }

    int masterItemCount(Object adapter) {
        if (adapter == null) return 0;
        synchronized (searchLock) {
            List<Object> master = masterItemsByAdapter.get(adapter);
            return master != null ? master.size() : 0;
        }
    }

    private static int readIntField(Object obj, String name, int fallback) {
        if (obj == null) return fallback;
        try {
            Field f = findFieldInHierarchy(obj.getClass(), name);
            return f != null ? f.getInt(obj) : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    private static Method findZeroArgMethodInHierarchy(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    static int computeInnerListHeight(int screenHeightPx, float density) {
        if (screenHeightPx <= 0) return Math.max(1, Math.round(420f * Math.max(1f, density)));
        float d = density > 0f ? density : 1f;
        int preferred = Math.round(screenHeightPx * 0.72f);
        int floor = Math.min(Math.round(420f * d), Math.round(screenHeightPx * 0.72f));
        int ceil = Math.max(1, Math.round(screenHeightPx * 0.78f));
        return Math.max(1, Math.min(ceil, Math.max(floor, preferred)));
    }

    /**
     * Decides whether the inner RecyclerView should disallow its parent PreferenceFragment from
     * intercepting touch events. Hands vertical drags seamlessly back to the parent when the inner
     * list hits its very top (dragging down, dy > 0, !canScrollUp) or bottom (dragging up, dy < 0,
     * !canScrollDown).
     */
    static boolean shouldDisallowParentIntercept(int actionMasked, float dy,
                                                 boolean canScrollUp, boolean canScrollDown) {
        if (actionMasked == MotionEvent.ACTION_UP
                || actionMasked == MotionEvent.ACTION_CANCEL) {
            return false;
        }
        if (actionMasked == MotionEvent.ACTION_DOWN) {
            return canScrollUp || canScrollDown;
        }
        if (actionMasked == MotionEvent.ACTION_MOVE) {
            if (dy > 0f) return canScrollUp;
            if (dy < 0f) return canScrollDown;
            return canScrollUp || canScrollDown;
        }
        return canScrollUp || canScrollDown;
    }

    private static void updateInnerRecyclerHeight(View rv) {
        if (rv == null) return;
        try {
            android.util.DisplayMetrics dm = rv.getResources().getDisplayMetrics();
            int targetHeight = computeInnerListHeight(dm.heightPixels, dm.density);
            ViewGroup.LayoutParams lp = rv.getLayoutParams();
            if (lp == null) {
                lp = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, targetHeight);
                rv.setLayoutParams(lp);
            } else if (lp.height != targetHeight || lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                lp.height = targetHeight;
                rv.setLayoutParams(lp);
            }
        } catch (Throwable ignored) { }
    }

    private void constrainInnerRecyclerView(Object prefObj, Object holderObj) {
        if (prefObj == null) return;
        try {
            if (holderObj != null) {
                try {
                    Field itemViewField = holderObj.getClass().getField("itemView");
                    Object itemView = itemViewField.get(holderObj);
                    if (itemView instanceof View v) {
                        excludeFromAutofill(v, MAX_ROW_AUTOFILL_NODES);
                    }
                } catch (Throwable ignored) { }
            }
            Field rvField = prefObj.getClass().getDeclaredField("mRecyclerView");
            rvField.setAccessible(true);
            Object rvObj = rvField.get(prefObj);
            if (!(rvObj instanceof View rv)) return;
            constrainedRecycler = new WeakReference<>(rv);
            excludeFromAutofill(rv, MAX_ROW_AUTOFILL_NODES);
            attachSearchBarContainer(rv);
            updateInnerRecyclerHeight(rv);
            try {
                rv.getClass().getMethod("setHasFixedSize", boolean.class).invoke(rv, true);
            } catch (Throwable ignored) { }
            try {
                // Keep nested scrolling off so MIUIX SpringBackLayout does not hijack inner flings.
                rv.setNestedScrollingEnabled(false);
            } catch (Throwable ignored) { }
            try {
                rv.setVerticalScrollBarEnabled(true);
                rv.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
            } catch (Throwable ignored) { }
            rv.setOnTouchListener(null);
            installItemTouchListener(rv);
        } catch (Throwable ignored) { }
    }

    /**
     * Registers a single deduplicated RecyclerView.OnItemTouchListener on the inner RecyclerView.
     * Unlike View.setOnTouchListener (which is bypassed on ACTION_DOWN whenever child rows have
     * OnClickListeners), OnItemTouchListener.onInterceptTouchEvent runs BEFORE child dispatch so
     * parent PreferenceFragment / SpringBackLayout is reliably disarmed before it can steal swipes.
     */
    private void installItemTouchListener(View rv) {
        if (rv.getTag(TOUCH_LISTENER_TAG) != null) return;
        try {
            ClassLoader rvLoader = rv.getClass().getClassLoader();
            Class<?> listenerCls = Class.forName(ON_ITEM_TOUCH_LISTENER, false, rvLoader);
            Method addListener = rv.getClass().getMethod("addOnItemTouchListener", listenerCls);
            Context ctx = rv.getContext();
            int rawSlop = ctx != null ? ViewConfiguration.get(ctx).getScaledTouchSlop() : 24;
            final TouchTrackState touchState = new TouchTrackState(Math.max(8, rawSlop));
            Object proxy = Proxy.newProxyInstance(
                    listenerCls.getClassLoader(),
                    new Class<?>[]{listenerCls},
                    (pObj, method, args) -> {
                        String name = method.getName();
                        if ("onInterceptTouchEvent".equals(name)) {
                            if (args != null && args.length >= 2
                                    && args[0] instanceof View target
                                    && args[1] instanceof MotionEvent event) {
                                handleItemTouchEvent(target, event, touchState);
                            }
                            return Boolean.FALSE;
                        }
                        if ("hashCode".equals(name)) return System.identityHashCode(pObj);
                        if ("equals".equals(name)) return args != null && args.length == 1 && pObj == args[0];
                        if ("toString".equals(name)) return "XSecurityLinkTurboItemTouchListener";
                        return null;
                    });
            addListener.invoke(rv, proxy);
            rv.setTag(TOUCH_LISTENER_TAG, proxy);
        } catch (Throwable ignored) { }
    }

    private static final class TouchTrackState {
        final int touchSlop;
        int activePointerId = MotionEvent.INVALID_POINTER_ID;
        float downRawY = Float.NaN;
        float lastRawY = Float.NaN;
        boolean dragging;

        TouchTrackState(int touchSlop) {
            this.touchSlop = touchSlop;
        }

        void reset() {
            activePointerId = MotionEvent.INVALID_POINTER_ID;
            downRawY = Float.NaN;
            lastRawY = Float.NaN;
            dragging = false;
        }
    }

    private static float readRawYForPointer(MotionEvent event, int pointerIndex) {
        if (pointerIndex < 0 || pointerIndex >= event.getPointerCount()) {
            return event.getRawY();
        }
        if (pointerIndex == 0 || Build.VERSION.SDK_INT < 29) {
            return event.getRawY();
        }
        return event.getRawY(pointerIndex);
    }

    private static void handleItemTouchEvent(View rv, MotionEvent event, TouchTrackState state) {
        ViewParent parent = rv.getParent();
        if (parent == null) return;
        int action = event.getActionMasked();
        boolean canScrollUp = rv.canScrollVertically(-1);
        boolean canScrollDown = rv.canScrollVertically(1);
        if (action == MotionEvent.ACTION_DOWN) {
            state.activePointerId = event.getPointerId(0);
            float rawY = readRawYForPointer(event, 0);
            state.downRawY = rawY;
            state.lastRawY = rawY;
            state.dragging = false;
            boolean disallow = shouldDisallowParentIntercept(action, 0f, canScrollUp, canScrollDown);
            parent.requestDisallowInterceptTouchEvent(disallow);
            return;
        }
        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            int idx = event.getActionIndex();
            state.activePointerId = event.getPointerId(idx);
            float rawY = readRawYForPointer(event, idx);
            state.downRawY = rawY;
            state.lastRawY = rawY;
            return;
        }
        if (action == MotionEvent.ACTION_POINTER_UP) {
            int upIdx = event.getActionIndex();
            if (event.getPointerId(upIdx) == state.activePointerId) {
                int newIdx = upIdx == 0 ? 1 : 0;
                if (newIdx < event.getPointerCount()) {
                    state.activePointerId = event.getPointerId(newIdx);
                    float rawY = readRawYForPointer(event, newIdx);
                    state.downRawY = rawY;
                    state.lastRawY = rawY;
                } else {
                    state.reset();
                }
            }
            return;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            state.reset();
            parent.requestDisallowInterceptTouchEvent(false);
            return;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            int idx = state.activePointerId != MotionEvent.INVALID_POINTER_ID
                    ? event.findPointerIndex(state.activePointerId) : 0;
            if (idx < 0) {
                idx = 0;
                state.activePointerId = event.getPointerId(0);
                float rawY = readRawYForPointer(event, 0);
                state.downRawY = rawY;
                state.lastRawY = rawY;
            }
            float rawY = readRawYForPointer(event, idx);
            float totalDy = Float.isNaN(state.downRawY) ? 0f : (rawY - state.downRawY);
            float stepDy = Float.isNaN(state.lastRawY) ? 0f : (rawY - state.lastRawY);
            state.lastRawY = rawY;
            if (!state.dragging) {
                if (Math.abs(totalDy) < state.touchSlop) {
                    // Sub-slop finger jitter must not surrender touch to outer SpringBackLayout.
                    parent.requestDisallowInterceptTouchEvent(canScrollUp || canScrollDown);
                    return;
                }
                state.dragging = true;
                stepDy = totalDy;
            }
            boolean disallow = shouldDisallowParentIntercept(action, stepDy, canScrollUp, canScrollDown);
            parent.requestDisallowInterceptTouchEvent(disallow);
        }
    }

    private void attachSearchBarContainer(View rv) {
        if (adapterSetItemsMethod == null) return;
        ViewParent rawParent = rv.getParent();
        if (!(rawParent instanceof ViewGroup host)) return;
        Object existingTag = rv.getTag(SEARCH_HOLDER_TAG);
        SearchHolder holder = existingTag instanceof SearchHolder sh ? sh : null;
        if (holder != null && host == holder.container) {
            return;
        }
        Context ctx = rv.getContext();
        if (ctx == null) return;
        if (holder == null) {
            holder = buildSearchHolder(ctx, rv);
            rv.setTag(SEARCH_HOLDER_TAG, holder);
        }
        int originalIndex = host.indexOfChild(rv);
        ViewGroup.LayoutParams originalLp = rv.getLayoutParams();
        host.removeView(rv);
        if (rv.getParent() instanceof ViewGroup oldRvParent) {
            oldRvParent.removeView(rv);
        }
        if (holder.container.indexOfChild(rv) < 0) {
            holder.container.addView(rv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    computeInnerListHeight(
                            ctx.getResources().getDisplayMetrics().heightPixels,
                            ctx.getResources().getDisplayMetrics().density)));
        }
        if (holder.container.getParent() instanceof ViewGroup oldContainerParent
                && oldContainerParent != host) {
            oldContainerParent.removeView(holder.container);
        }
        if (holder.container.getParent() == null) {
            // Preserve rv's original LayoutParams subclass (RelativeLayout/ConstraintLayout rules,
            // margins, etc.) and child index inside host.
            ViewGroup.LayoutParams containerLp;
            if (originalLp != null) {
                originalLp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                originalLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                containerLp = originalLp;
            } else {
                containerLp = new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            if (originalIndex >= 0 && originalIndex <= host.getChildCount()) {
                host.addView(holder.container, originalIndex, containerLp);
            } else {
                host.addView(holder.container, containerLp);
            }
        }
        excludeFromAutofill(holder.container, MAX_ROW_AUTOFILL_NODES);
    }

    private SearchHolder buildSearchHolder(Context ctx, View rv) {
        float density = Math.max(1f, ctx.getResources().getDisplayMetrics().density);
        boolean dark = (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int textColor = resolveThemeColor(ctx, android.R.attr.textColorPrimary,
                dark ? 0xFFEBEBEB : 0xFF1C1C1E);
        int hintColor = resolveThemeColor(ctx, android.R.attr.textColorHint,
                dark ? 0x99FFFFFF : 0x80000000);
        String[] labels = searchLabels(ctx);

        LinearLayout container = new LinearLayout(ctx);
        container.setOrientation(LinearLayout.VERTICAL);

        LinearLayout searchRow = new LinearLayout(ctx);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setMinimumHeight(Math.round(40f * density));
        int rowPadH = Math.round(14f * density);
        int rowPadV = Math.round(6f * density);
        searchRow.setPadding(rowPadH, rowPadV, rowPadH, rowPadV);

        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(18f * density);
        pill.setColor(dark ? 0x1EFFFFFF : 0x10000000);
        pill.setStroke(Math.max(1, Math.round(density * 0.75f)),
                dark ? 0x24FFFFFF : 0x16000000);
        searchRow.setBackground(pill);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        int marginH = Math.round(16f * density);
        int marginV = Math.round(8f * density);
        rowLp.setMargins(marginH, marginV, marginH, marginV);

        EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setMaxLines(1);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        input.setHint(labels[0]);
        input.setTextColor(textColor);
        input.setHintTextColor(hintColor);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        input.setBackground(null);
        input.setFocusable(true);
        input.setFocusableInTouchMode(true);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        int inputPadV = Math.round(6f * density);
        input.setPadding(0, inputPadV, Math.round(8f * density), inputPadV);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView clearBtn = new TextView(ctx);
        clearBtn.setText(labels[1]);
        clearBtn.setTextColor(hintColor);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        clearBtn.setPadding(Math.round(8f * density), inputPadV, 0, inputPadV);
        clearBtn.setVisibility(View.GONE);
        clearBtn.setClickable(true);
        clearBtn.setFocusable(true);
        clearBtn.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        clearBtn.setOnClickListener(v -> input.setText(""));

        WeakReference<View> rvRef = new WeakReference<>(rv);
        final Runnable[] pendingFilter = new Runnable[1];
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override
            public void afterTextChanged(Editable s) {
                String query = s != null ? s.toString() : "";
                clearBtn.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
                if (pendingFilter[0] != null) {
                    input.removeCallbacks(pendingFilter[0]);
                    pendingFilter[0] = null;
                }
                if (query.isEmpty()) {
                    applySearchQuery(rvRef.get(), "");
                } else {
                    Runnable task = () -> applySearchQuery(rvRef.get(), query);
                    pendingFilter[0] = task;
                    input.postDelayed(task, 60L);
                }
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            try {
                InputMethodManager imm = (InputMethodManager) v.getContext()
                        .getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
            } catch (Throwable ignored) { }
            return true;
        });

        searchRow.addView(input, inputLp);
        searchRow.addView(clearBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        container.addView(searchRow, rowLp);
        return new SearchHolder(container);
    }

    private void applySearchQuery(View rv, String query) {
        Method setItems = adapterSetItemsMethod;
        if (setItems == null) return;
        Object adapter = resolveAdapter(rv);
        if (adapter == null) return;
        List<Object> master;
        synchronized (searchLock) {
            queryByAdapter.put(adapter, query != null ? query : "");
            master = masterItemsByAdapter.get(adapter);
            if (master == null) {
                master = readAdapterItemsFallback(adapter);
                if (master != null) {
                    masterItemsByAdapter.put(adapter, master);
                }
            }
        }
        if (master == null) return;
        List<Object> filtered = filterAppItems(master, query);
        applyingSearchFilter.set(Boolean.TRUE);
        try {
            setItems.invoke(adapter, filtered);
        } catch (Throwable ignored) {
        } finally {
            applyingSearchFilter.set(Boolean.FALSE);
        }
    }

    private Object resolveAdapter(View rv) {
        if (rv != null) {
            try {
                Object a = rv.getClass().getMethod("getAdapter").invoke(rv);
                if (a != null) {
                    activeAdapter = new WeakReference<>(a);
                    return a;
                }
            } catch (Throwable ignored) { }
        }
        return activeAdapter.get();
    }

    private static List<Object> readAdapterItemsFallback(Object adapter) {
        try {
            Field f = adapter.getClass().getDeclaredField("mItems");
            f.setAccessible(true);
            Object v = f.get(adapter);
            if (v instanceof List<?> list) {
                return new ArrayList<>(list);
            }
        } catch (Throwable ignored) { }
        return null;
    }

    List<Object> filterAppItems(List<Object> master, String query) {
        if (master == null || master.isEmpty()) return new ArrayList<>();
        if (query == null || query.trim().isEmpty()) return new ArrayList<>(master);
        ArrayList<Object> out = new ArrayList<>();
        for (Object item : master) {
            if (item == null) continue;
            if (matchesAppItem(item, query)) {
                out.add(item);
            }
        }
        return out;
    }

    private boolean matchesAppItem(Object item, String query) {
        String label = readAppItemLabel(item);
        String pkg = readAppItemPackage(item);
        return AppSearch.matches(label, pkg, query);
    }

    private String readAppItemLabel(Object item) {
        if (item == null) return null;
        try {
            Field f = appItemLabelField;
            if (f != null && f.getDeclaringClass().isInstance(item)) {
                Object v = f.get(item);
                return v != null ? v.toString() : null;
            }
            Method m = appItemLabelMethod;
            if (m != null && m.getDeclaringClass().isInstance(item)) {
                Object v = m.invoke(item);
                return v != null ? v.toString() : null;
            }
            Class<?> cls = item.getClass();
            for (String fieldName : new String[]{"mLabel", "label", "mAppName", "appName", "mName", "name"}) {
                Field cand = findFieldInHierarchy(cls, fieldName);
                if (cand != null && CharSequence.class.isAssignableFrom(cand.getType())) {
                    appItemLabelField = cand;
                    Object v = cand.get(item);
                    return v != null ? v.toString() : null;
                }
            }
            for (String methodName : new String[]{"getLabel", "getAppName", "getName"}) {
                Method cand = findZeroArgMethodInHierarchy(cls, methodName);
                if (cand != null && CharSequence.class.isAssignableFrom(cand.getReturnType())) {
                    appItemLabelMethod = cand;
                    Object v = cand.invoke(item);
                    return v != null ? v.toString() : null;
                }
            }
            // Last-resort structural fallback: first non-package CharSequence field on item.
            for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
                for (Field cand : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(cand.getModifiers())) continue;
                    if (!CharSequence.class.isAssignableFrom(cand.getType())) continue;
                    String fn = cand.getName().toLowerCase(Locale.ROOT);
                    if (fn.contains("pkg") || fn.contains("package")) continue;
                    cand.setAccessible(true);
                    appItemLabelField = cand;
                    Object v = cand.get(item);
                    return v != null ? v.toString() : null;
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String readAppItemPackage(Object item) {
        if (item == null) return null;
        try {
            Method m = appItemGetPkgMethod;
            if (m != null && m.getDeclaringClass().isInstance(item)) {
                Object v = m.invoke(item);
                return v instanceof String s ? s : null;
            }
            Field f = appItemPkgField;
            if (f != null && f.getDeclaringClass().isInstance(item)) {
                Object v = f.get(item);
                return v instanceof String s ? s : null;
            }
            Field aiField = appItemAppInfoField;
            if (aiField != null && aiField.getDeclaringClass().isInstance(item)) {
                Object v = aiField.get(item);
                if (v instanceof android.content.pm.ApplicationInfo ai) return ai.packageName;
            }
            Class<?> cls = item.getClass();
            for (String methodName : new String[]{"getPkg", "getPackageName", "getPkgName"}) {
                Method cand = findZeroArgMethodInHierarchy(cls, methodName);
                if (cand != null && cand.getReturnType() == String.class) {
                    appItemGetPkgMethod = cand;
                    Object v = cand.invoke(item);
                    return v instanceof String s ? s : null;
                }
            }
            for (String fieldName : new String[]{"mPkg", "mPackageName", "pkg", "packageName", "mPkgName"}) {
                Field cand = findFieldInHierarchy(cls, fieldName);
                if (cand != null && cand.getType() == String.class) {
                    appItemPkgField = cand;
                    Object v = cand.get(item);
                    return v instanceof String s ? s : null;
                }
            }
            for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
                for (Field cand : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(cand.getModifiers())) continue;
                    if (android.content.pm.ApplicationInfo.class.isAssignableFrom(cand.getType())) {
                        cand.setAccessible(true);
                        appItemAppInfoField = cand;
                        Object v = cand.get(item);
                        return v instanceof android.content.pm.ApplicationInfo ai ? ai.packageName : null;
                    }
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int resolveThemeColor(Context ctx, int attr, int fallback) {
        try {
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(attr, tv, true)) {
                if (tv.resourceId != 0) {
                    return ctx.getColor(tv.resourceId);
                }
                return tv.data;
            }
        } catch (Throwable ignored) { }
        return fallback;
    }

    static String[] searchLabelsForLanguage(String language) {
        if (language == null) return new String[]{"Search apps", "Clear"};
        return switch (language.toLowerCase(Locale.ROOT)) {
            case "tr" -> new String[]{"Uygulama ara", "Temizle"};
            case "ru" -> new String[]{"Поиск приложений", "Очистить"};
            case "es" -> new String[]{"Buscar aplicaciones", "Borrar"};
            case "zh" -> new String[]{"搜索应用", "清除"};
            default -> new String[]{"Search apps", "Clear"};
        };
    }

    private static String[] searchLabels(Context ctx) {
        try {
            Locale locale = ctx.getResources().getConfiguration().getLocales().get(0);
            if (locale != null) return searchLabelsForLanguage(locale.getLanguage());
        } catch (Throwable ignored) { }
        return searchLabelsForLanguage("en");
    }

    private static final class SearchHolder {
        final LinearLayout container;

        SearchHolder(LinearLayout container) {
            this.container = container;
        }
    }

    private static void excludeFromAutofill(View view, int maxNodes) {
        if (view == null || maxNodes <= 0) return;
        excludeFromAutofillRecursive(view, 0, new int[]{maxNodes});
    }

    private static void excludeFromAutofillRecursive(View view, int depth, int[] remaining) {
        if (view == null || depth > MAX_AUTOFILL_DEPTH || remaining[0] <= 0) return;
        remaining[0]--;
        try {
            view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            if (view instanceof ViewGroup group && depth < MAX_AUTOFILL_DEPTH) {
                int count = group.getChildCount();
                for (int i = 0; i < count && remaining[0] > 0; i++) {
                    View child = group.getChildAt(i);
                    if (child != null) {
                        excludeFromAutofillRecursive(child, depth + 1, remaining);
                    }
                }
            }
        } catch (Throwable ignored) { }
    }

    private Context resolveContext() {
        Context ctx = appContext;
        if (ctx != null) return ctx;
        try {
            Object app = Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app instanceof Context c) {
                appContext = c;
                return c;
            }
        } catch (Throwable ignored) { }
        return null;
    }
}
