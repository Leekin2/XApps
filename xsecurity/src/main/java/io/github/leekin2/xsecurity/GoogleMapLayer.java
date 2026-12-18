package io.github.leekin2.xsecurity;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Draws Google's map under Find Device's pins. The app's map engine, pins and gestures stay; Baidu's
 * map, labels and logo are turned off. Tiles for the neighbouring zoom levels are prepared ahead, so
 * a zoom finds its picture ready instead of an empty screen. Baidu's grid does not match Google's, so each Baidu tile
 * is composed from the Google tiles it covers. If Google never answers (blocked), Baidu's map comes
 * back rather than an empty screen. Logs never hold coordinates or tile positions.
 *
 * The engine's run loop asks for every missing tile thousands of times a second, so that path stays
 * cheap and everything else happens on background threads.
 */
final class GoogleMapLayer {
    private static final String MAP = "com.baidu.mapapi.map.";
    private static final int SIZE = 256;
    private static final int BANDS = 4;
    private static final int MAX_QUEUE = 24;
    private static final int MAX_SHARPEN = 200;
    private static final int MAX_ZOOM = 21;
    private static final int WORKERS = 4;
    private static final int FETCHERS = 3;
    private static final int WORKER_PRIORITY = 5;
    private static final int ENGINE_CACHE_BYTES = 64 * 1024 * 1024;
    private static final long DISK_BYTES = 100L * 1024 * 1024;
    private static final long DISK_AGE_MS = 60L * 24 * 60 * 60 * 1000;
    private static final int MAX_PLAN = 600;
    private static final int MISSES_PER_SLEEP = 16;
    private static final int MAX_TILE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ERR_DRAIN_BYTES = 64 * 1024;

    private final Hooks hooks;
    private final ClassLoader loader;
    private final Map<Object, Boolean> attached = Collections.synchronizedMap(new WeakHashMap<>());
    /**
     * Finished tiles waiting for the engine, which keeps them itself once delivered: the screen's own
     * plus those prepared for the next gesture. A full screen is about 100 tiles of 256 KB.
     */
    private final Map<Long, Bundle> tiles = Collections.synchronizedMap(new LinkedHashMap<Long, Bundle>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Bundle> eldest) { return size() > 256; }
    });
    /** What the engine already holds (its cache is about this many tiles): no need to prepare those again. */
    private final Map<Long, Boolean> deliveredTiles = Collections.synchronizedMap(new LinkedHashMap<Long, Boolean>(256, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) { return size() > 240; }
    });
    private final ArrayDeque<Job> preload = new ArrayDeque<>();
    private final ArrayDeque<Job> sharpen = new ArrayDeque<>();
    /** Tiles that are still an enlarged coarse picture, and those of them the engine has already drawn. */
    private final Set<Long> blurred = ConcurrentHashMap.newKeySet();
    private final Set<Long> blurredShown = ConcurrentHashMap.newKeySet();
    private final Map<Object, Object> layers = Collections.synchronizedMap(new WeakHashMap<>());
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean refreshPosted;
    private volatile long refreshWanted;
    private volatile long lastTouchAt;
    private final Set<ViewGroup> mapViews = Collections.newSetFromMap(new WeakHashMap<>());
    private final java.util.ArrayList<View> covers = new java.util.ArrayList<>();
    private Method clearLayer;
    private final Map<String, Bitmap> sources = Collections.synchronizedMap(new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) { return size() > 48; }
    });
    private final Set<Long> pending = ConcurrentHashMap.newKeySet();
    private final ArrayDeque<Job> queue = new ArrayDeque<>();
    private final Set<View> logos = Collections.newSetFromMap(new WeakHashMap<>());
    private final ThreadLocal<Bitmap> canvasBitmap = new ThreadLocal<>();
    private volatile long failedUntil;
    private volatile boolean satellite;
    private volatile boolean fallback;
    private volatile boolean delivered;
    private int failures;
    private boolean workersStarted;
    private int misses;
    private int viewZoom;
    private int viewMinX, viewMaxX, viewMinY, viewMaxY;
    private long lastMissAt;
    private final Object viewLock = new Object();
    private final ArrayDeque<int[]> fetchQueue = new ArrayDeque<>();
    private File diskCache;
    private Method setMapType;
    private Constructor<?> geoPoint;
    private Method mc2ll;
    private Field latitude;
    private Field longitude;
    private volatile Field baiduEngineField;
    private volatile Field baiduBaseMapField;
    private volatile Field baiduTileLayerField;
    private volatile Class<?> baiduBaseMapClass;
    private volatile Method baiduShowLayers;
    private volatile Method baiduLayerIdByTag;
    private volatile Method baiduUpdateLayers;
    private static volatile Method cachedCurrentApplication;

    private static final class Job {
        final long key;
        final int x, y, zoom;
        final boolean photo;
        final boolean prepared;

        Job(long key, int x, int y, int zoom, boolean photo, boolean prepared) {
            this.prepared = prepared;
            this.key = key;
            this.x = x;
            this.y = y;
            this.zoom = zoom;
            this.photo = photo;
        }
    }

    GoogleMapLayer(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    static boolean hasBaiduSdk(ClassLoader loader) {
        if (loader == null) return false;
        try {
            loader.loadClass("com.baidu.platform.comapi.basestruct.GeoPoint");
            return true;
        } catch (ClassNotFoundException absent) {
            return false;
        }
    }

    void install() throws Throwable {
        // XApps and XMap carry this same layer; in one process only the first to load may draw.
        if (System.getProperty("leekin2.googlemap.layer") != null) {
            hooks.info("Find Device: Google map already provided by another module");
            return;
        }
        Class<?> geoPointClass;
        try {
            geoPointClass = loader.loadClass("com.baidu.platform.comapi.basestruct.GeoPoint");
        } catch (ClassNotFoundException noBaidu) {
            hooks.info("Find Device: Baidu map SDK absent (Global build); Google map layer skipped");
            return;
        }
        geoPoint = geoPointClass.getConstructor(double.class, double.class);
        Class<?> latLng = loader.loadClass("com.baidu.mapapi.model.LatLng");
        latitude = latLng.getField("latitude");
        longitude = latLng.getField("longitude");
        mc2ll = loader.loadClass("com.baidu.mapapi.model.CoordUtil").getMethod("mc2ll", geoPoint.getDeclaringClass());
        Class<?> options = loader.loadClass(MAP + "TileOverlayOptions");
        Class<?> baiduMap = loader.loadClass(MAP + "BaiduMap");
        Method add = baiduMap.getMethod("addTileLayer", options);
        Method clear = loader.loadClass(MAP + "TileOverlay").getMethod("clearTileCache");
        Method remove = loader.loadClass(MAP + "TileOverlay").getMethod("removeTileOverlay");
        Method limits = baiduMap.getMethod("setMaxAndMinZoomLevel", float.class, float.class);
        Method tileCache = options.getMethod("setMaxTileTmp", int.class);
        Method range = findZoomRangeMethod(options);
        clearLayer = clear;
        setMapType = baiduMap.getMethod("setMapType", int.class);
        // The engine's tile callback: answering here skips the SDK's lock and its log line per request.
        Method callback = null;
        // Found by shape: the SDK's inner classes have one-letter names and dex drops their listing.
        for (char letter = 'a'; letter <= 'z'; letter++) {
            Class<?> inner;
            try { inner = loader.loadClass(MAP + "BaiduMap$" + letter); }
            catch (ClassNotFoundException absent) { continue; }
            for (Method method : inner.getDeclaredMethods()) {
                if (method.getReturnType() == Bundle.class && Arrays.equals(method.getParameterTypes(),
                        new Class<?>[] {int.class, int.class, int.class, Context.class})) callback = method;
            }
        }
        if (callback == null) throw new NoSuchMethodException("Tile callback unavailable");
        hooks.install(callback, chain -> request((int) chain.getArg(0), (int) chain.getArg(1), (int) chain.getArg(2)));
        for (Constructor<?> view : loader.loadClass(MAP + "TextureMapView").getDeclaredConstructors()) {
            hooks.install(view, chain -> {
                Object result = chain.proceed();
                ViewGroup mapView = (ViewGroup) chain.getThisObject();
                hideLogo(mapView);
                boolean added;
                synchronized (mapViews) { added = mapViews.add(mapView); }
                if (added) {
                    mapView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                        @Override public void onViewAttachedToWindow(View v) { wakePlanner(); }
                        @Override public void onViewDetachedFromWindow(View v) { }
                    });
                }
                wakePlanner();
                return result;
            });
        }
        // Knowing about touches only times the swap better; the map must not depend on finding these.
        int touchHooks = 0;
        String[][] touchTargets = {
                {"com.baidu.mapsdkplatform.comapi.map.MapTextureView", "onTouchEvent"},
                {"com.xiaomi.finddevice.ui.v2map.V2MapView", "dispatchTouchEvent"},
                {"com.xiaomi.finddevice.ui.map.MapView", "dispatchTouchEvent"}};
        for (String[] target : touchTargets) {
            try {
                hooks.install(loader.loadClass(target[0]).getDeclaredMethod(target[1], android.view.MotionEvent.class), chain -> {
                    lastTouchAt = SystemClock.elapsedRealtime();
                    removeCovers();
                    return chain.proceed();
                });
                touchHooks++;
            } catch (ReflectiveOperationException absent) {
                // Another version of the app.
            }
        }
        hooks.info("Find Device: Google map touch hooks: " + touchHooks);
        hooks.install(baiduMap.getMethod("getMapType"), chain ->
                fallback ? chain.proceed() : Integer.valueOf(satellite ? 2 : 1));
        // Both map screens set the map type once while they start, and again from the type button.
        hooks.install(setMapType, chain -> {
            if (fallback) return chain.proceed();
            // MAP_TYPE_NONE would also stop the picture layer, so the type stays normal and Baidu's labels go.
            Object result = chain.proceed(new Object[] {1});
            Object map = chain.getThisObject();
            boolean wanted = Integer.valueOf(2).equals(chain.getArg(0));
            if (wanted != satellite) {
                satellite = wanted;
                tiles.clear();
                deliveredTiles.clear();
                blurred.clear();
                blurredShown.clear();
                synchronized (queue) { preload.clear(); sharpen.clear(); }
                Object layer = layers.get(map);
                // Clearing alone leaves the old picture on screen: the layer is rebuilt just below.
                if (layer != null) {
                    attached.remove(map);
                    layers.remove(map);
                    try {
                        clear.invoke(layer);
                        remove.invoke(layer);
                    } catch (Throwable failure) {
                        hooks.info("Find Device: old Google layer not removed: " + failure.getClass().getSimpleName());
                    }
                }
            }
            if (attached.get(map) == null) try {
                // The layer stops at level 20 by default while the map zooms to 22: closer was an empty screen.
                Object settings = options.getConstructor().newInstance();
                range.invoke(settings, MAX_ZOOM, 3);
                tileCache.invoke(settings, ENGINE_CACHE_BYTES);
                Object layer = add.invoke(map, settings);
                if (layer != null) {
                    limits.invoke(map, (float) MAX_ZOOM, 4f);
                    attached.put(map, Boolean.TRUE);
                    layers.put(map, layer);
                    startWorkers();
                    hooks.info("Find Device: Google map layer added");
                } else {
                    hooks.info("Find Device: Google map layer refused");
                }
            } catch (Throwable failure) {
                hooks.info("Find Device: Google map layer unavailable: " + failure.getClass().getSimpleName());
            }
            // Baidu's own map is hidden only while the Google layer is in place: never an empty map.
            // Without the layer Baidu comes back whole: its logo and the map type the user chose.
            if (attached.get(map) == null) fallBack();
            else showBaidu(map, false);
            return result;
        });
        // Mark the layer active only after every class, callback, and hook has succeeded.
        System.setProperty("leekin2.googlemap.layer", "on");
    }

    private void showBaidu(Object map, boolean visible) {
        try {
            Object engine = resolveBaiduEngine(map);
            Object base = resolveBaseMap(engine);
            Method show = baiduShowLayers;
            Method id = baiduLayerIdByTag;
            if (show == null || id == null) {
                show = base.getClass().getMethod("ShowLayers", long.class, boolean.class);
                id = base.getClass().getMethod("getLayerIDByTag", String.class);
                baiduShowLayers = show;
                baiduLayerIdByTag = id;
            }
            for (String tag : new String[] {"basemap", "basepoi", "poiindoormarklayer"}) show.invoke(base, id.invoke(base, tag), visible);
        } catch (Throwable failure) {
            hooks.info("Find Device: Baidu layers unavailable: " + failure.getClass().getSimpleName());
        }
    }

    private Class<?> baseMapClass() throws ClassNotFoundException {
        Class<?> baseCls = baiduBaseMapClass;
        if (baseCls == null) {
            baseCls = loader.loadClass("com.baidu.platform.comjni.map.basemap.AppBaseMap");
            baiduBaseMapClass = baseCls;
        }
        return baseCls;
    }

    private Object resolveBaiduEngine(Object map) throws ReflectiveOperationException {
        Field engineField = baiduEngineField;
        if (engineField == null || !engineField.getDeclaringClass().isInstance(map)) {
            engineField = findEngineField(map.getClass(), baseMapClass());
            baiduEngineField = engineField;
        }
        Object engine = engineField.get(map);
        if (engine == null) throw new NoSuchFieldException("Baidu engine null");
        return engine;
    }

    private Object resolveBaseMap(Object engine) throws ReflectiveOperationException {
        Field baseField = baiduBaseMapField;
        if (baseField == null || !baseField.getDeclaringClass().isInstance(engine)) {
            baseField = findDeclaredFieldOfType(engine.getClass(), baseMapClass());
            if (baseField == null) throw new NoSuchFieldException("AppBaseMap");
            baiduBaseMapField = baseField;
        }
        Object base = baseField.get(engine);
        if (base == null) throw new NoSuchFieldException("AppBaseMap null");
        return base;
    }

    private Object resolveTileLayer(Object engine) throws ReflectiveOperationException {
        Field tileField = baiduTileLayerField;
        if (tileField == null || !tileField.getDeclaringClass().isInstance(engine)) {
            tileField = findTileLayerField(engine);
            baiduTileLayerField = tileField;
        }
        Object layer = tileField.get(engine);
        if (layer == null) {
            tileField = findTileLayerField(engine);
            baiduTileLayerField = tileField;
            layer = tileField.get(engine);
        }
        if (layer == null) throw new NoSuchFieldException("Baidu sdktile layer null");
        return layer;
    }

    /** Finds TileOverlayOptions's unique (int, int) -> TileOverlayOptions zoom-range setter without R8 method names. */
    static Method findZoomRangeMethod(Class<?> optionsClass) throws NoSuchMethodException {
        Method found = null;
        for (Method method : optionsClass.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 2 && params[0] == int.class && params[1] == int.class
                    && method.getReturnType() == optionsClass) {
                if (found != null) throw new NoSuchMethodException("Ambiguous TileOverlayOptions zoom range method");
                found = method;
            }
        }
        if (found == null) throw new NoSuchMethodException("TileOverlayOptions zoom range method unavailable");
        found.setAccessible(true);
        return found;
    }

    /** Finds BaiduMap's internal engine field by type graph (the unique field whose type owns an AppBaseMap field). */
    static Field findEngineField(Class<?> mapClass, Class<?> baseMapClass) throws NoSuchFieldException {
        Field found = null;
        for (Class<?> cur = mapClass; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                Class<?> type = field.getType();
                if (type.isPrimitive() || type == String.class) continue;
                if (findDeclaredFieldOfType(type, baseMapClass) != null) {
                    if (found != null) throw new NoSuchFieldException("Ambiguous Baidu engine field");
                    found = field;
                }
            }
        }
        if (found == null) throw new NoSuchFieldException("Baidu engine field unavailable");
        found.setAccessible(true);
        return found;
    }

    static Field findDeclaredFieldOfType(Class<?> owner, Class<?> type) {
        for (Class<?> cur = owner; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers()) && field.getType() == type) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        return null;
    }

    /** Finds the engine's SDK tile overlay layer field by its runtime "sdktile" tag + long layerId (no R8 names). */
    static Field findTileLayerField(Object engine) throws IllegalAccessException, NoSuchFieldException {
        Field found = null;
        for (Class<?> cur = engine.getClass(); cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) continue;
                field.setAccessible(true);
                Object candidate = field.get(engine);
                if (candidate != null && hasLayerTag(candidate, "sdktile") && hasLongLayerId(candidate)) {
                    if (found != null) throw new NoSuchFieldException("Ambiguous Baidu tile layer field");
                    found = field;
                }
            }
        }
        if (found == null) throw new NoSuchFieldException("Baidu sdktile layer field unavailable");
        return found;
    }

    private static boolean hasLayerTag(Object layer, String expectedTag) throws IllegalAccessException {
        for (Class<?> cur = layer.getClass(); cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers()) || field.getType() != String.class) continue;
                field.setAccessible(true);
                if (expectedTag.equals(field.get(layer))) return true;
            }
        }
        return false;
    }

    private static boolean hasLongLayerId(Object layer) {
        for (Class<?> cur = layer.getClass(); cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Field field : cur.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers()) && field.getType() == long.class) {
                    return true;
                }
            }
        }
        return false;
    }

    private void hideLogo(ViewGroup view) {
        for (int i = 0; i < view.getChildCount(); i++) {
            View child = view.getChildAt(i);
            if (child instanceof ImageView) {
                child.setVisibility(View.GONE);
                synchronized (logos) { logos.add(child); }
            }
        }
    }

    /** Google is unreachable: an empty map would be useless, so Baidu's comes back. */
    private void fallBack() {
        fallback = true;
        synchronized (fetchQueue) { fetchQueue.clear(); fetchQueue.notifyAll(); }
        synchronized (queue) { queue.clear(); sharpen.clear(); preload.clear(); queue.notifyAll(); }
        wakePlanner();
        hooks.info("Find Device: Google map unreachable, using Baidu");
        mainHandler.post(() -> {
            synchronized (logos) {
                for (View logo : logos) logo.setVisibility(View.VISIBLE);
            }
            synchronized (attached) {
                for (Object map : attached.keySet()) {
                    showBaidu(map, true);
                    try { setMapType.invoke(map, satellite ? 2 : 1); } catch (ReflectiveOperationException ignored) { }
                }
            }
        });
    }

    /** Runs on the engine's run loop, very often: no logging, no waiting on the network. */
    private Bundle request(int x, int y, int zoom) throws InterruptedException {
        if (fallback) return null;
        boolean photo = satellite;
        long key = key(x, y, zoom, photo);
        noteView(x, y, zoom);
        Bundle ready = tiles.get(key);
        if (ready != null) {
            if (blurred.contains(key)) blurredShown.add(key);
            else deliveredTiles.put(key, Boolean.TRUE);
            return ready;
        }
        if (SystemClock.elapsedRealtime() >= failedUntil && pending.add(key)) {
            synchronized (queue) {
                queue.addFirst(new Job(key, x, y, zoom, photo, false));
                if (queue.size() > MAX_QUEUE) pending.remove(queue.removeLast().key);
                queue.notifyAll();
            }
        }
        // Without any pause the loop spins at full speed on one core. Sleeping on every miss made a
        // pass over a full screen take 100 ms and the map stutter, so it is a short pause per batch.
        if (++misses % MISSES_PER_SLEEP == 0) Thread.sleep(1);
        return null;
    }

    private static long key(int x, int y, int zoom, boolean photo) {
        return ((long) zoom << 56) | (photo ? 1L << 55 : 0) | ((x & 0x7FFFFFFL) << 27) | (y & 0x7FFFFFFL);
    }

    /** What the screen is showing, learned from the tiles it asks for. Never logged. */
    private void noteView(int x, int y, int zoom) {
        long now = SystemClock.elapsedRealtime();
        synchronized (viewLock) {
            if (zoom != viewZoom || now - lastMissAt > 500) {
                viewZoom = zoom;
                viewMinX = viewMaxX = x;
                viewMinY = viewMaxY = y;
            } else {
                viewMinX = Math.min(viewMinX, x);
                viewMaxX = Math.max(viewMaxX, x);
                viewMinY = Math.min(viewMinY, y);
                viewMaxY = Math.max(viewMaxY, y);
            }
            lastMissAt = now;
            viewLock.notifyAll();
        }
    }

    private void wakePlanner() {
        synchronized (viewLock) {
            viewLock.notifyAll();
        }
    }

    private boolean hasActiveMapView() {
        synchronized (mapViews) {
            for (ViewGroup mv : mapViews) {
                if (mv != null && mv.isAttachedToWindow()) return true;
            }
        }
        return false;
    }

    private synchronized void startWorkers() {
        if (workersStarted) return;
        workersStarted = true;
        for (int i = 0; i < WORKERS; i++) start(this::work);
        for (int i = 0; i < FETCHERS; i++) start(this::fetch);
        start(this::plan);
    }

    private static void start(Runnable task) {
        Thread thread = new Thread(task, "XAppsGoogleMap");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Downloads what the next gesture will need before it happens: the area around the screen and
     * the same place one and two zoom levels in and out. On mobile data only the nearest levels.
     */
    private void plan() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        int plannedZoom = 0, plannedX = 0, plannedY = 0;
        while (!fallback) {
            try {
                // Sleep with zero CPU wakeups while no map view is attached and idle.
                synchronized (viewLock) {
                    while (!fallback && !hasActiveMapView()
                            && (lastMissAt == 0L || SystemClock.elapsedRealtime() - lastMissAt > 3000L)) {
                        viewLock.wait();
                    }
                    if (fallback) return;
                }
                Thread.sleep(700);
                if (fallback) return;
                int zoom, minX, maxX, minY, maxY;
                synchronized (viewLock) {
                    zoom = viewZoom;
                    minX = viewMinX;
                    maxX = viewMaxX;
                    minY = viewMinY;
                    maxY = viewMaxY;
                }
                int centerX = (minX + maxX) / 2;
                int centerY = (minY + maxY) / 2;
                if (zoom == 0 || (zoom == plannedZoom && Math.abs(centerX - plannedX) <= (maxX - minX) / 3
                        && Math.abs(centerY - plannedY) <= (maxY - minY) / 3)) continue;
                plannedZoom = zoom;
                plannedX = centerX;
                plannedY = centerY;
                double span = SIZE * Math.pow(2, 18 - zoom);
                double[] southWest = point(minX * span, minY * span);
                double[] northEast = point((maxX + 1) * span, (maxY + 1) * span);
                boolean metered = metered();
                boolean photo = satellite;
                ArrayDeque<int[]> wanted = new ArrayDeque<>();
                // {level change, share of the screen's size}: closer levels cover the middle, wider ones more.
                double[][] steps = metered ? new double[][] {{0, 1}, {1, 0.5}, {-1, 1}}
                        : new double[][] {{0, 2}, {1, 0.75}, {-1, 2}, {2, 0.4}, {-2, 2}};
                for (double[] step : steps) {
                    addLevel(wanted, southWest, northEast, zoom - 1 + (int) step[0], step[1], photo);
                }
                synchronized (fetchQueue) {
                    fetchQueue.clear();
                    fetchQueue.addAll(wanted);
                    fetchQueue.notifyAll();
                }
                prepare(zoom, minX, maxX, minY, maxY, photo);
            } catch (InterruptedException stopped) {
                return;
            } catch (Throwable failure) {
                hooks.info("Find Device: Google map plan failed: " + failure.getClass().getSimpleName());
            }
        }
    }

    /** Readies the tiles a zoom in, a zoom out or a short pan will ask for; the screen's own requests go first. */
    private void prepare(int zoom, int minX, int maxX, int minY, int maxY, boolean photo) {
        ArrayDeque<Job> jobs = new ArrayDeque<>();
        // {level change, share of the screen's size}
        double[][] steps = {{1, 0.6}, {-1, 1.3}, {0, 1.2}, {-2, 1.5}, {2, 0.3}};
        for (double[] step : steps) {
            int level = zoom + (int) step[0];
            if (level < 4 || level > MAX_ZOOM) continue;
            double scale = Math.pow(2, step[0]);
            double middleX = (minX + maxX + 1) / 2.0 * scale;
            double middleY = (minY + maxY + 1) / 2.0 * scale;
            double halfX = (maxX - minX + 1) / 2.0 * scale * step[1];
            double halfY = (maxY - minY + 1) / 2.0 * scale * step[1];
            for (int y = (int) Math.floor(middleY - halfY); y <= (int) Math.floor(middleY + halfY); y++) {
                for (int x = (int) Math.floor(middleX - halfX); x <= (int) Math.floor(middleX + halfX); x++) {
                    long key = key(x, y, level, photo);
                    if (jobs.size() < 240 && !tiles.containsKey(key) && !deliveredTiles.containsKey(key)) {
                        jobs.add(new Job(key, x, y, level, photo, true));
                    }
                }
            }
        }
        synchronized (queue) {
            preload.clear();
            preload.addAll(jobs);
            queue.notifyAll();
        }
    }

    private void addLevel(ArrayDeque<int[]> wanted, double[] southWest, double[] northEast, int level, double share, boolean photo)
            throws ReflectiveOperationException, IOException {
        if (level < 1 || level > 19) return;
        double world = SIZE * Math.pow(2, level);
        double left = worldX(southWest[1], world) / SIZE;
        double right = worldX(northEast[1], world) / SIZE;
        double top = worldY(northEast[0], world) / SIZE;
        double bottom = worldY(southWest[0], world) / SIZE;
        double middleX = (left + right) / 2;
        double middleY = (top + bottom) / 2;
        double halfX = (right - left) / 2 * share;
        double halfY = (bottom - top) / 2 * share;
        int count = 1 << level;
        for (long y = (long) Math.floor(middleY - halfY); y <= (long) Math.floor(middleY + halfY); y++) {
            if (y < 0 || y >= count) continue;
            for (long x = (long) Math.floor(middleX - halfX); x <= (long) Math.floor(middleX + halfX); x++) {
                if (wanted.size() >= MAX_PLAN) return;
                int wrapped = (int) ((x % count + count) % count);
                if (!new File(disk(), fileName(wrapped, (int) y, level, photo)).isFile()) {
                    wanted.add(new int[] {wrapped, (int) y, level, photo ? 1 : 0});
                }
            }
        }
    }

    private void fetch() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        while (!fallback) {
            try {
                int[] job;
                synchronized (fetchQueue) {
                    while (fetchQueue.isEmpty() && !fallback) fetchQueue.wait();
                    if (fallback) return;
                    job = fetchQueue.removeFirst();
                }
                File file = new File(disk(), fileName(job[0], job[1], job[2], job[3] == 1));
                if (!file.isFile()) store(file, download(job[0], job[1], job[2], job[3] == 1));
            } catch (InterruptedException stopped) {
                return;
            } catch (Throwable failure) {
                // Offline or refused: the screen's own requests decide what happens next.
                try { Thread.sleep(3000); } catch (InterruptedException stopped) { return; }
            }
        }
    }

    private static Context currentApplication() throws ReflectiveOperationException {
        Method m = cachedCurrentApplication;
        if (m == null) {
            m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
            cachedCurrentApplication = m;
        }
        return (Context) m.invoke(null);
    }

    private static boolean metered() {
        try {
            Context context = currentApplication();
            android.net.ConnectivityManager cm = context == null ? null
                    : (android.net.ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm == null || cm.isActiveNetworkMetered();
        } catch (Throwable unknown) {
            return true;
        }
    }

    private void work() {
        Process.setThreadPriority(WORKER_PRIORITY);
        while (!fallback) {
            Job job;
            try {
                synchronized (queue) {
                    while (queue.isEmpty() && sharpen.isEmpty() && preload.isEmpty() && !fallback) queue.wait();
                    if (fallback) return;
                    job = !queue.isEmpty() ? queue.removeFirst() : !sharpen.isEmpty() ? sharpen.removeFirst() : preload.removeFirst();
                }
            } catch (InterruptedException stopped) {
                return;
            }
            if (job.prepared && !pending.add(job.key)) continue;
            boolean handedOff = false;
            try {
                // Not filtered by zoom: the engine asks for several levels at once, and dropping them starved the screen.
                if (job.photo != satellite || fallback) continue;
                int level = Math.max(1, Math.min(19, job.zoom - 1));
                byte[] pixels = compose(job.x, job.y, job.zoom, job.photo, level, false);
                if (pixels == null && !job.prepared) {
                    // The sharp picture needs the network: show what the phone already has, enlarged, meanwhile.
                    byte[] preview = null;
                    for (int coarse = level - 1; preview == null && coarse >= Math.max(1, level - 4); coarse--) {
                        preview = compose(job.x, job.y, job.zoom, job.photo, coarse, false);
                    }
                    // A place never seen: one coarse picture covers dozens of tiles, so it is worth fetching first.
                    if (preview == null) {
                        try { preview = compose(job.x, job.y, job.zoom, job.photo, Math.max(1, level - 3), true); }
                        catch (IOException offline) { preview = null; }
                    }
                    if (preview != null) {
                        // The sharp picture waits its turn: every tile on screen gets its preview first.
                        blurred.add(job.key);
                        tiles.put(job.key, bundle(preview));
                        synchronized (queue) {
                            // Atomic handoff: clear pending before enqueuing sharpen and waking peers
                            // so another worker never observes a stale pending entry and drops sharpen.
                            pending.remove(job.key);
                            handedOff = true;
                            sharpen.addFirst(new Job(job.key, job.x, job.y, job.zoom, job.photo, true));
                            if (sharpen.size() > MAX_SHARPEN) {
                                // Long since off screen: forgetting it makes the engine ask again if it comes back.
                                long forgotten = sharpen.removeLast().key;
                                tiles.remove(forgotten);
                                blurred.remove(forgotten);
                                blurredShown.remove(forgotten);
                            }
                            queue.notifyAll();
                        }
                        continue;
                    }
                }
                if (pixels == null) pixels = compose(job.x, job.y, job.zoom, job.photo, level, true);
                tiles.put(job.key, bundle(pixels));
                blurred.remove(job.key);
                if (blurredShown.remove(job.key)) refreshSoon();
                delivered = true;
            } catch (Throwable failure) {
                failedUntil = SystemClock.elapsedRealtime() + (delivered ? 1500 : 5000);
                hooks.info("Find Device: Google map tile failed: " + failure.getClass().getSimpleName());
                synchronized (this) {
                    if (!delivered && ++failures >= 3 && !fallback) fallBack();
                }
            } finally {
                if (!handedOff) pending.remove(job.key);
            }
        }
    }

    private static Bundle bundle(byte[] pixels) {
        Bundle tile = new Bundle(3);
        tile.putInt("image_width", SIZE);
        tile.putInt("image_height", SIZE);
        tile.putByteArray("image_data", pixels);
        return tile;
    }

    /**
     * The engine keeps what it was given, so sharp tiles replace previews by making it ask for all of
     * them again. That blanks the map for a moment, so it waits until the map is still and the tiles
     * are finished, and a picture of the map covers the swap.
     */
    private void refreshSoon() {
        if (refreshPosted) return;
        refreshPosted = true;
        refreshWanted = SystemClock.elapsedRealtime();
        mainHandler.postDelayed(this::refreshWhenStill, 400);
    }

    private void refreshWhenStill() {
        long now = SystemClock.elapsedRealtime();
        boolean busy;
        synchronized (queue) { busy = !sharpen.isEmpty() || !queue.isEmpty(); }
        if (now - lastTouchAt < 700 || (busy && now - refreshWanted < 3000)) {
            mainHandler.postDelayed(this::refreshWhenStill, 250);
            return;
        }
        refreshPosted = false;
        View cover = coverMaps();
        synchronized (attached) {
            for (Object map : attached.keySet()) {
                try {
                    Object layer = layers.get(map);
                    if (layer != null) clearLayer.invoke(layer);
                    Object engine = resolveBaiduEngine(map);
                    Object base = resolveBaseMap(engine);
                    Method updateLayers = baiduUpdateLayers;
                    if (updateLayers == null) {
                        updateLayers = base.getClass().getMethod("UpdateLayers", long.class);
                        baiduUpdateLayers = updateLayers;
                    }
                    long tileId;
                    try {
                        tileId = layerId(resolveTileLayer(engine));
                    } catch (ReflectiveOperationException fallbackLookup) {
                        Method id = baiduLayerIdByTag;
                        if (id == null) {
                            id = base.getClass().getMethod("getLayerIDByTag", String.class);
                            baiduLayerIdByTag = id;
                        }
                        tileId = (Long) id.invoke(base, "sdktile");
                        if (tileId <= 0) throw fallbackLookup;
                    }
                    updateLayers.invoke(base, tileId);
                } catch (Throwable failure) {
                    hooks.info("Find Device: Google map refresh failed: " + failure.getClass().getSimpleName());
                }
            }
        }
        if (cover != null) mainHandler.postDelayed(this::removeCovers, 350);
    }

    /** Lays a still picture of each visible map over it. The last one is returned, or null if none could be made. */
    private View coverMaps() {
        View made = null;
        synchronized (mapViews) {
            for (ViewGroup map : mapViews) {
                try {
                    if (!map.isShown() || map.getWidth() < 2 || map.getHeight() < 2 || !(map.getParent() instanceof ViewGroup)) continue;
                    android.view.TextureView texture = null;
                    for (int i = 0; i < map.getChildCount(); i++) {
                        if (map.getChildAt(i) instanceof android.view.TextureView) texture = (android.view.TextureView) map.getChildAt(i);
                    }
                    Bitmap still = texture == null ? null : texture.getBitmap(map.getWidth() / 2, map.getHeight() / 2);
                    if (still == null) continue;
                    ImageView cover = new ImageView(map.getContext());
                    cover.setScaleType(ImageView.ScaleType.FIT_XY);
                    cover.setImageBitmap(still);
                    ViewGroup parent = (ViewGroup) map.getParent();
                    parent.addView(cover, parent.indexOfChild(map) + 1, new ViewGroup.LayoutParams(map.getWidth(), map.getHeight()));
                    cover.setX(map.getX());
                    cover.setY(map.getY());
                    synchronized (covers) { covers.add(cover); }
                    made = cover;
                } catch (Throwable failure) {
                    hooks.info("Find Device: Google map cover failed: " + failure.getClass().getSimpleName());
                }
            }
        }
        return made;
    }

    private void removeCovers() {
        java.util.List<View> toRemove;
        synchronized (covers) {
            if (covers.isEmpty()) return;
            toRemove = new java.util.ArrayList<>(covers);
            covers.clear();
        }
        for (View cover : toRemove) {
            if (cover.getParent() instanceof ViewGroup) ((ViewGroup) cover.getParent()).removeView(cover);
            if (cover instanceof ImageView iv) iv.setImageDrawable(null);
        }
    }

    private static long layerId(Object layer) throws IllegalAccessException, NoSuchFieldException {
        for (Class<?> type = layer.getClass(); type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() == long.class && !java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    return field.getLong(layer);
                }
            }
        }
        throw new NoSuchFieldException("layer id");
    }

    /** Null when {@code network} is false and a needed picture is not on the phone. */
    private byte[] compose(int x, int y, int zoom, boolean photo, int level, boolean network) throws Exception {
        double span = SIZE * Math.pow(2, 18 - zoom);
        double west = x * span;
        double south = y * span;
        // One Baidu tile covers about 0.84 Google tiles one zoom level lower; those are 512 px.
        // Level 19 exists everywhere; closer views enlarge it instead of failing in rural areas.
        double world = SIZE * Math.pow(2, level);
        Bitmap out = canvasBitmap.get();
        if (out == null) {
            out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
            canvasBitmap.set(out);
        }
        Canvas canvas = new Canvas(out);
        canvas.drawColor(0, PorterDuff.Mode.CLEAR);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        Rect from = new Rect();
        RectF to = new RectF();
        double[] bottomLeft = point(west, south);
        double[] topRight = point(west + span, south + span);
        double left = worldX(bottomLeft[1], world);
        double right = worldX(topRight[1], world);
        // Each band is straight; the two projections differ slowly enough inside one.
        for (int band = 0; band < BANDS; band++) {
            double top = worldY(point(west, south + span * (BANDS - band) / BANDS)[0], world);
            double bottom = worldY(point(west, south + span * (BANDS - band - 1) / BANDS)[0], world);
            float bandTop = SIZE * band / (float) BANDS;
            float bandBottom = SIZE * (band + 1) / (float) BANDS;
            int count = 1 << level;
            for (long gy = (long) Math.floor(top / SIZE); gy <= (long) Math.floor((bottom - 1e-6) / SIZE); gy++) {
                if (gy < 0 || gy >= count) continue;
                for (long gx = (long) Math.floor(left / SIZE); gx <= (long) Math.floor((right - 1e-6) / SIZE); gx++) {
                    Bitmap source = source((int) ((gx % count + count) % count), (int) gy, level, photo, network);
                    if (source == null) return null;
                    double sourceScale = source.getWidth() / (double) SIZE;
                    double fromX = Math.max(left, gx * SIZE);
                    double toX = Math.min(right, (gx + 1) * SIZE);
                    double fromY = Math.max(top, gy * SIZE);
                    double toY = Math.min(bottom, (gy + 1) * SIZE);
                    from.set((int) Math.round((fromX - gx * SIZE) * sourceScale),
                            (int) Math.round((fromY - gy * SIZE) * sourceScale),
                            (int) Math.round((toX - gx * SIZE) * sourceScale),
                            (int) Math.round((toY - gy * SIZE) * sourceScale));
                    to.set((float) ((fromX - left) / (right - left) * SIZE),
                            (float) (bandTop + (fromY - top) / (bottom - top) * (bandBottom - bandTop)),
                            (float) ((toX - left) / (right - left) * SIZE),
                            (float) (bandTop + (toY - top) / (bottom - top) * (bandBottom - bandTop)));
                    canvas.drawBitmap(source, from, to, paint);
                }
            }
        }
        ByteBuffer pixels = ByteBuffer.allocate(SIZE * SIZE * 4);
        out.copyPixelsToBuffer(pixels);
        return pixels.array();
    }

    /**
     * Latitude and longitude of a point on Baidu's map plane, in the system Google's tiles use:
     * Baidu's own offset inside mainland China, where Google's tiles carry the national one.
     */
    private double[] point(double mapX, double mapY) throws ReflectiveOperationException {
        Object value = mc2ll.invoke(null, geoPoint.newInstance(mapY, mapX));
        double y = latitude.getDouble(value);
        double x = longitude.getDouble(value);
        if (!FindDeviceHooks.inMainland(y, x)) return new double[] {y, x};
        double shift = Math.PI * 3000 / 180;
        double east = x - 0.0065;
        double north = y - 0.006;
        double radius = Math.sqrt(east * east + north * north) - 0.00002 * Math.sin(north * shift);
        double angle = Math.atan2(north, east) - 0.000003 * Math.cos(east * shift);
        return new double[] {radius * Math.sin(angle), radius * Math.cos(angle)};
    }

    private static double worldX(double lng, double world) {
        return (lng + 180) / 360 * world;
    }

    private static double worldY(double lat, double world) {
        double limited = Math.max(-85.05112878, Math.min(85.05112878, lat));
        double sin = Math.sin(Math.toRadians(limited));
        return (0.5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI)) * world;
    }

    private Bitmap source(int x, int y, int level, boolean photo, boolean network) throws Exception {
        String key = fileName(x, y, level, photo);
        Bitmap cached = sources.get(key);
        if (cached != null) return cached;
        File file = new File(disk(), key);
        byte[] data = null;
        if (file.isFile() && System.currentTimeMillis() - file.lastModified() < DISK_AGE_MS) {
            try { data = Files.readAllBytes(file.toPath()); } catch (IOException ignored) { }
        }
        Bitmap image = data == null ? null : decode(data);
        if (image == null) {
            if (!network) return null;
            data = download(x, y, level, photo);
            image = decode(data);
            if (image == null) throw new IOException("Bad image");
            store(file, data);
        }
        sources.put(key, image);
        return image;
    }

    private static String fileName(int x, int y, int level, boolean photo) {
        return level + "_" + x + "_" + y + (photo ? "_s" : "") + "_" + Locale.getDefault().getLanguage();
    }

    /** The map has no transparency: half the memory per tile. */
    private static Bitmap decode(byte[] data) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(data, 0, data.length, options);
    }

    /** The connection is not closed by hand: keeping it alive makes the next tile much faster. */
    private static byte[] download(int x, int y, int level, boolean photo) throws IOException {
        String address = "https://mt" + ((x + y) & 3) + ".google.com/vt/lyrs=" + (photo ? "y" : "m")
                + "&hl=" + Locale.getDefault().getLanguage() + "&scale=2&x=" + x + "&y=" + y + "&z=" + level;
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        int code = connection.getResponseCode();
        if (code != 200) {
            try (InputStream err = connection.getErrorStream()) {
                if (err != null) {
                    byte[] sink = new byte[512];
                    int drained = 0;
                    for (int n; drained < MAX_ERR_DRAIN_BYTES && (n = err.read(sink)) > 0; ) drained += n;
                }
            } catch (IOException ignored) { }
            connection.disconnect();
            throw new IOException("HTTP " + code);
        }
        long contentLength = connection.getContentLengthLong();
        if (contentLength > MAX_TILE_BYTES) {
            connection.disconnect();
            throw new IOException("Tile too large: " + contentLength);
        }
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream data = new ByteArrayOutputStream(32768);
            byte[] buffer = new byte[16384];
            int total = 0;
            for (int read; (read = in.read(buffer)) > 0; ) {
                total += read;
                if (total > MAX_TILE_BYTES) {
                    connection.disconnect();
                    throw new IOException("Tile response exceeds size limit");
                }
                data.write(buffer, 0, read);
            }
            return data.toByteArray();
        }
    }

    private synchronized File disk() throws ReflectiveOperationException, IOException {
        if (diskCache != null) return diskCache;
        Context context = currentApplication();
        if (context == null) throw new IOException("Application context unavailable");
        File folder = new File(context.getCacheDir(), "xapps_google_map");
        folder.mkdirs();
        File[] files = folder.listFiles();
        if (files != null) {
            long total = 0;
            for (File file : files) total += file.length();
            if (total > DISK_BYTES) {
                Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                for (File file : files) {
                    if (total <= DISK_BYTES * 3 / 4) break;
                    total -= file.length();
                    file.delete();
                }
            }
        }
        diskCache = folder;
        return folder;
    }

    /** A full disk only costs the cache. */
    private static void store(File file, byte[] data) {
        File partial = new File(file.getPath() + "." + Thread.currentThread().getId() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(partial)) {
            out.write(data);
        } catch (IOException failed) {
            partial.delete();
            return;
        }
        if (!partial.renameTo(file)) partial.delete();
    }
}
