package io.github.leekin2.xsecurity;

import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hooks in Joyose (com.xiaomi.joyose), Xiaomi's game tuning service:
 * - GPU tuner switch, cloud sync off, frame-rate cap off
 * - Universal Qualcomm GPP hardware Super Resolution (AIS 1.5x) & Frame Interpolation (G-FRC+ 2x)
 *   for all games, with calibrated maxw/maxh input bounds and half-refresh dynamic FPS pacing
 *   to prevent VPP bypass/reconfig micro-stutters, plus automatic whitelist syncing on install.
 */
final class JoyoseHooks {
    private static final String GPP_PROD_LIST = "/product/etc/displayconfig/gpp_app_list";
    private static final String GPP_SYSEXT_LIST = "/system_ext/etc/gpp_app_list";
    private static final String MCD_DF_FILE = "/data/system/mcd/df";
    private static final String XAPPS_PKG = "io.github.leekin2.xapps";
    private static final String XAPPS_RECEIVER = "io.github.leekin2.xapps.GameInstallReceiver";
    private static final String ACTION_SYNC_GPP = "io.github.leekin2.xapps.SYNC_GPP_GAMES";
    private static final String PREFS_NAME = "xapps_gpp_enhance_state";

    private static final int STATUS_OFF = 0;
    private static final int STATUS_FI = 1;
    private static final int STATUS_SR = 2;
    private static final int STATUS_FISR = 4;
    private static final long GAME_CACHE_TTL_MS = 60_000L;
    private static final java.util.regex.Pattern VALID_PKG =
            java.util.regex.Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$");

    private static final class GameCacheEntry {
        final boolean isGame;
        final long cachedAtMs;
        GameCacheEntry(boolean isGame, long cachedAtMs) {
            this.isGame = isGame;
            this.cachedAtMs = cachedAtMs;
        }
    }

    private static volatile Method sysPropGet;
    private static volatile Method sysPropSet;
    private static volatile Method currentAppMethod;
    private static volatile boolean reflectionInit;
    private static volatile String cachedPlatform;

    private final Hooks hooks;
    private final ClassLoader loader;
    private final Object gppListLock = new Object();

    private volatile Context appContext;
    private volatile boolean pkgReceiverRegistered;
    private volatile String currentForegroundPkg;
    private volatile String activeGppPkg;
    private volatile int activeGppStatus = STATUS_OFF;
    private volatile boolean activeFpsCapped;
    private final Set<String> stockSupportedPkgs = ConcurrentHashMap.newKeySet();
    private final Set<String> syncedPkgsThisSession = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, GameCacheEntry> installedGameCache = new ConcurrentHashMap<>();
    private volatile Set<String> cachedGppList = Set.of();
    private volatile String cachedGppListStamp = "";

    JoyoseHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install(String apkPath, String dataDir) {
        boolean gpu = Features.enabled(Features.JOYOSE_GPU);
        boolean cloud = Features.enabled(Features.JOYOSE_CLOUD_OFF);
        boolean frameControl = Features.enabled(Features.JOYOSE_NO_FC);
        boolean gameEnhance = Features.enabled(Features.GT_SUPER_RES) || gpu;
        if (!gpu && !cloud && !frameControl && !gameEnhance) return;
        if (gameEnhance && isGppHardwareSupported()) {
            run("universal GPP SR & frame interpolation", this::installUniversalGppEnhance);
        }
        if (!gpu && !cloud && !frameControl) return;
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            if (gpu) run("GPU tuner", () -> {
                List<Method> methods = targets.usingStrings("gpu_tuner", "boolean", "GPUTUNER_SWITCH");
                if (methods.isEmpty()) throw new NoSuchMethodException("GPU tuner switch not found");
                for (Method method : methods) hooks.constant(method, true);
            });
            if (cloud) run("Joyose cloud sync off", () -> {
                List<Method> methods = targets.usingStrings("joyose_sync", "void", "job exist, sync local...");
                if (methods.isEmpty()) throw new NoSuchMethodException("Joyose cloud sync not found");
                for (Method method : methods) hooks.install(method, chain -> null);
            });
            // Joyose caps a game's frame rate through SurfaceFlinger ("FC"); from kashi's FPS patcher.
            if (frameControl) run("Joyose frame cap off", () -> {
                List<Method> methods = targets.usingStrings("joyose_fc", "void", "start FC");
                if (methods.isEmpty()) throw new NoSuchMethodException("Joyose frame control not found");
                for (Method method : methods) hooks.install(method, chain -> null);
            });
        } catch (Throwable failure) {
            hooks.error("Joyose scan unavailable", failure);
        }
    }

    private void installUniversalGppEnhance() throws Throwable {
        // Resolve every target method up front — including the foreground app-switch guard —
        // so we never partially hook GPUTunerService or enable GPP without an exit guard.
        Class<?> serviceClass = Class.forName("com.xiaomi.joyose.securitycenter.GPUTunerService", false, loader);
        Class<?> stubImplClass = Class.forName("com.xiaomi.joyose.securitycenter.GPUTunerService$1", false, loader);
        Field outerField = findOuterServiceField(stubImplClass, serviceClass);
        Method onBindMethod = serviceClass.getDeclaredMethod("onBind", Intent.class);
        Method mIsSupport = stubImplClass.getDeclaredMethod("isSupportGameEnhancePkg", String.class);
        Method mGetSupportType = stubImplClass.getDeclaredMethod("getPictureEnhanceSupportType", String.class);
        Method mIsSupportSrFi = stubImplClass.getDeclaredMethod("isSupportSuperResolutionWithFrameInsert", String.class);
        Method mEnableSrFi = stubImplClass.getDeclaredMethod("enableSuperResolutionWithFrameInsert", String.class);
        Method mGetEnhance = stubImplClass.getDeclaredMethod("getPictureEnhancement", String.class);
        Method mGetType = stubImplClass.getDeclaredMethod("getFrameInsertingOrSuperResolution", String.class);
        Method mSetType = stubImplClass.getDeclaredMethod("setFrameInsertingOrSuperResolution", String.class, int.class);
        Method mSetEnhance = stubImplClass.getDeclaredMethod("setPictureEnhancement", String.class, boolean.class);
        Method fgGuardMethod = resolvePackageChangeGuard();
        if (fgGuardMethod == null) {
            throw new NoSuchMethodException("GPP foreground guard not found; refusing to enable universal GPP");
        }

        // Foreground app switch safety: always disable hardware GPP & release FPS cap when leaving a game,
        // and re-engage if returning to a game whose switch is saved ON.
        hooks.install(fgGuardMethod, chain -> {
            String forePkg = (String) chain.getArg(0);
            onForegroundChanged(forePkg);
            return chain.proceed();
        });
        hooks.info("GPP foreground guard hooked: " + fgGuardMethod.getDeclaringClass().getName() + "." + fgGuardMethod.getName());

        // Capture Context & register dynamic PACKAGE_ADDED listener as soon as GPUTunerService binds.
        hooks.install(onBindMethod, chain -> {
            Context ctx = (Context) chain.getThisObject();
            captureContext(ctx);
            return chain.proceed();
        });

        hooks.install(mIsSupport, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            int stock = (Integer) chain.proceed();
            if (stock > 0) {
                if (pkg != null) stockSupportedPkgs.add(pkg);
                return stock;
            }
            if (isGameTarget(ctx, pkg)) {
                if (ctx != null && isInstalledGameCached(ctx, pkg)) {
                    ensureInGppWhitelist(ctx, pkg);
                }
                return getPanelMaxRefreshRate(ctx);
            }
            return 0;
        });

        hooks.install(mGetSupportType, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            int[] stock = (int[]) chain.proceed();
            if (stock != null && stock.length >= 2 && (stock[0] != 0 || stock[1] != 0)) {
                if (pkg != null) stockSupportedPkgs.add(pkg);
                return stock;
            }
            if (isGameTarget(ctx, pkg)) {
                return new int[]{STATUS_FI, STATUS_SR};
            }
            return stock != null ? stock : new int[2];
        });

        hooks.install(mIsSupportSrFi, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            boolean stock = (Boolean) chain.proceed();
            if (stock) return true;
            return isGameTarget(ctx, pkg) && !stockSupportedPkgs.contains(pkg);
        });

        hooks.install(mEnableSrFi, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            boolean stock = (Boolean) chain.proceed();
            if (stock) return true;
            return isGameTarget(ctx, pkg) && !stockSupportedPkgs.contains(pkg);
        });

        hooks.install(mGetEnhance, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            if (pkg == null || stockSupportedPkgs.contains(pkg)) return chain.proceed();
            return isSavedOn(ctx, pkg);
        });

        hooks.install(mGetType, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            if (pkg == null || stockSupportedPkgs.contains(pkg)) return chain.proceed();
            return savedType(ctx, pkg);
        });

        hooks.install(mSetType, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            int type = (Integer) chain.getArg(1);
            if (pkg == null || stockSupportedPkgs.contains(pkg)) return chain.proceed();
            if (!isValidGamePkg(pkg)) return null;
            saveType(ctx, pkg, type);
            if (type == STATUS_OFF) {
                saveOn(ctx, pkg, false);
                if (pkg.equals(activeGppPkg)) {
                    applyHardwareGpp(ctx, null, STATUS_OFF);
                }
            } else if (isSavedOn(ctx, pkg)) {
                ensureInGppWhitelist(ctx, pkg);
                if (isForegroundOrActiveGame(ctx, pkg)) {
                    applyHardwareGpp(ctx, pkg, type);
                }
            }
            hooks.info("GPP setType pkg=" + pkg + " type=" + type + " on=" + isSavedOn(ctx, pkg));
            return null;
        });

        hooks.install(mSetEnhance, chain -> {
            Context ctx = contextFromStub(chain.getThisObject(), outerField);
            String pkg = (String) chain.getArg(0);
            boolean enable = (Boolean) chain.getArg(1);
            if (pkg == null || stockSupportedPkgs.contains(pkg)) return chain.proceed();
            if (!isValidGamePkg(pkg)) return null;
            saveOn(ctx, pkg, enable);
            if (enable) {
                ensureInGppWhitelist(ctx, pkg);
                int type = savedType(ctx, pkg);
                if (type != STATUS_OFF && isForegroundOrActiveGame(ctx, pkg)) {
                    applyHardwareGpp(ctx, pkg, type);
                }
            } else {
                if (pkg.equals(activeGppPkg)) {
                    applyHardwareGpp(ctx, null, STATUS_OFF);
                }
            }
            hooks.info("GPP setEnable pkg=" + pkg + " enable=" + enable + " type=" + savedType(ctx, pkg));
            return null;
        });

        // Try capturing Application context immediately so boot-time game launches restore GPP
        // and newly installed games sync even before GPUTunerService.onBind is called.
        resolveContext();
    }

    private Method resolvePackageChangeGuard() {
        try {
            Class<?> dispatcher = Class.forName("com.xiaomi.joyose.enhance.a", false, loader);
            Class<?> iface = Class.forName("com.xiaomi.joyose.enhance.f", false, loader);
            Method notifyInIface = iface.getDeclaredMethod("notifyPackageChange", String.class, String.class);
            for (Method m : dispatcher.getDeclaredMethods()) {
                Class<?>[] params = m.getParameterTypes();
                if (m.getReturnType() == void.class && params.length == 2
                        && params[0] == String.class && params[1] == String.class) {
                    if ("X".equals(m.getName()) || "notifyPackageChange".equals(m.getName())) {
                        return m;
                    }
                }
            }
            try {
                Class<?> fisr = Class.forName("r.i", false, loader);
                return fisr.getDeclaredMethod(notifyInIface.getName(), String.class, String.class);
            } catch (Throwable fallbackFailure) {
                hooks.error("GPP foreground guard fallback r.i unavailable", fallbackFailure);
            }
        } catch (Throwable failure) {
            hooks.error("GPP foreground guard unavailable", failure);
        }
        return null;
    }

    private boolean isForegroundOrActiveGame(Context ctx, String pkg) {
        if (!isValidGamePkg(pkg)) return false;
        String fore = currentForegroundPkg;
        if (pkg.equals(activeGppPkg)) return true;
        if (fore != null) return pkg.equals(fore);
        return isGameTarget(ctx, pkg);
    }

    private synchronized void onForegroundChanged(String forePkg) {
        currentForegroundPkg = forePkg;
        Context ctx = resolveContext();
        String active = activeGppPkg;
        boolean wantRestore = forePkg != null && !stockSupportedPkgs.contains(forePkg)
                && ctx != null && isSavedOn(ctx, forePkg);
        int restoreType = wantRestore ? savedType(ctx, forePkg) : STATUS_OFF;
        if (wantRestore && restoreType != STATUS_OFF) {
            ensureInGppWhitelist(ctx, forePkg);
            if (!forePkg.equals(active) || restoreType != activeGppStatus) {
                applyHardwareGpp(ctx, forePkg, restoreType);
                hooks.info("GPP restored on foreground: pkg=" + forePkg + " type=" + restoreType);
            }
            return;
        }
        if (active != null && !active.equals(forePkg)) {
            applyHardwareGpp(ctx, null, STATUS_OFF);
            hooks.info("GPP stopped on leave: prev=" + active + " fore=" + forePkg);
        }
    }

    private synchronized void applyHardwareGpp(Context ctx, String pkg, int status) {
        // Idempotent guard: avoid rewriting vendor.gpp.* if state is unchanged, because every write
        // triggers a VPP session reconfiguration stall (~200ms) inside gppservice.
        if (status == activeGppStatus && ((pkg == null && activeGppPkg == null)
                || (pkg != null && pkg.equals(activeGppPkg)))) {
            return;
        }

        String platform = cachedPlatform;
        if (platform == null) {
            platform = getProp("ro.board.platform", "");
            cachedPlatform = platform;
        }
        boolean newerQcom = "canoe".equals(platform) || "art".equals(platform);
        String interpProp = newerQcom ? "vendor.gpp.gfrc.interp.rate" : "vendor.gpp.frc.interp.factor";
        String upscaleProp = newerQcom ? "vendor.gpp.gfrc.upscale.ratio" : "vendor.gpp.frc.upscale.ratio";

        if (pkg == null || status == STATUS_OFF) {
            if (activeFpsCapped) {
                setDynamicRenderFps(ctx, null, -1);
                activeFpsCapped = false;
            }
            setProp(interpProp, "0");
            setProp(upscaleProp, "0");
            setProp("vendor.gpp.maxw", "");
            setProp("vendor.gpp.maxh", "");
            setProp("vendor.gpp.frc.enable", "0x21");
            activeGppPkg = null;
            activeGppStatus = STATUS_OFF;
            return;
        }

        boolean wantFi = (status == STATUS_FI || status == STATUS_FISR);
        boolean wantSr = (status == STATUS_SR || status == STATUS_FISR);

        // 1. Frame Interpolation (2x G-FRC+): pace native game rendering to half of the panel refresh rate
        // (e.g. 60 FPS on 120 Hz) via Xiaomi's MiDFUtils (/data/system/mcd/df). Without this cap, a game
        // already rendering at 90-120 FPS repeatedly trips VPP high-FPS bypass and causes micro-stutters.
        if (wantFi) {
            int panelHz = getPanelMaxRefreshRate(ctx);
            int halfFps = Math.max(30, panelHz / 2);
            setDynamicRenderFps(ctx, pkg, halfFps);
            activeFpsCapped = true;
        } else if (activeFpsCapped) {
            setDynamicRenderFps(ctx, null, -1);
            activeFpsCapped = false;
        }

        // 2. Super Resolution (AIS 1.5x): set calibrated 16px-aligned maxw/maxh input bounds so Hexagon DSP
        // never overflows its per-frame resolution budget on WQHD (3200x1440) panels (matching Xiaomi's
        // own 1920x864 profile on WQHD and 1600x720 on FHD+).
        if (wantSr) {
            int[] bounds = computeSafeSrBounds(ctx);
            setProp("vendor.gpp.maxw", String.valueOf(bounds[0]));
            setProp("vendor.gpp.maxh", String.valueOf(bounds[1]));
            setProp(upscaleProp, "1.5");
        } else {
            setProp("vendor.gpp.maxw", "");
            setProp("vendor.gpp.maxh", "");
            setProp(upscaleProp, "0");
        }

        setProp(interpProp, wantFi ? "1" : "0");
        setProp("vendor.gpp.frc.enable", "0x22");
        activeGppPkg = pkg;
        activeGppStatus = status;
        hooks.info("GPP applied: pkg=" + pkg + " fi=" + wantFi + " sr=" + wantSr
                + " maxw=" + getProp("vendor.gpp.maxw", "") + " maxh=" + getProp("vendor.gpp.maxh", ""));
    }

    /**
     * Computes safe 16-pixel-aligned landscape input bounds (maxw x maxh) for 1.5x AI Super Resolution.
     * On 3200x1440 (WQHD+) -> 1920x864 (exact match to Xiaomi's xuanyuan profile).
     * On 2712x1220 (1.5K)  -> 1808x800.
     * On 2400x1080 (FHD+)  -> 1600x720.
     */
    @SuppressWarnings("deprecation")
    private static int[] computeSafeSrBounds(Context ctx) {
        int longSide = 2400;
        int shortSide = 1080;
        try {
            if (ctx != null) {
                int w = 0, h = 0;
                DisplayManager dm = ctx.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    Display.Mode mode = display.getMode();
                    if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                        w = mode.getPhysicalWidth();
                        h = mode.getPhysicalHeight();
                    }
                }
                if (w <= 0 || h <= 0) {
                    WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                    if (wm != null) {
                        if (Build.VERSION.SDK_INT >= 30) {
                            Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                            w = bounds.width();
                            h = bounds.height();
                        } else {
                            Display d = wm.getDefaultDisplay();
                            if (d != null) {
                                Point p = new Point();
                                d.getRealSize(p);
                                w = p.x;
                                h = p.y;
                            }
                        }
                    }
                }
                if (w > 0 && h > 0) {
                    longSide = Math.max(w, h);
                    shortSide = Math.min(w, h);
                }
            }
        } catch (Throwable ignored) { }
        int targetW = ((int) (longSide / 1.5f)) & ~15;
        int targetH = ((int) (shortSide / 1.5f)) & ~15;
        if (targetW > 1920) {
            targetH = ((int) (targetH * (1920.0f / targetW))) & ~15;
            targetW = 1920;
        }
        return new int[]{Math.max(1280, targetW), Math.max(576, targetH)};
    }

    private static int getPanelMaxRefreshRate(Context ctx) {
        try {
            if (ctx != null) {
                int rate = Settings.Secure.getInt(ctx.getContentResolver(), "user_refresh_rate", 0);
                if (rate >= 60 && rate <= 165) return rate;
                // HyperOS "Default / Dynamic" refresh rate stores 0: query the active panel's max mode.
                DisplayManager dm = ctx.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    float maxHz = 0f;
                    for (Display.Mode mode : display.getSupportedModes()) {
                        if (mode.getRefreshRate() > maxHz) maxHz = mode.getRefreshRate();
                    }
                    int rounded = Math.round(maxHz);
                    if (rounded >= 60 && rounded <= 165) return rounded;
                }
            }
        } catch (Throwable ignored) { }
        return 120;
    }

    /**
     * Sets or clears the per-game native render FPS target using Joyose's MiDFUtils (com.xiaomi.joyose.utils.w.i),
     * falling back to direct /data/system/mcd/df write if the helper method name changes.
     */
    private void setDynamicRenderFps(Context ctx, String pkg, int fps) {
        if (pkg != null && !isValidPkgName(pkg)) return;
        int safeFps = (pkg != null && fps > 0) ? Math.min(fps, 240) : -1;
        try {
            if (ctx != null) {
                Class<?> dfUtils = Class.forName("com.xiaomi.joyose.utils.w", false, loader);
                Method write = dfUtils.getDeclaredMethod("i", Context.class, String.class, int.class, int.class);
                write.setAccessible(true);
                int reason = (pkg != null && safeFps > 0) ? 2 : 3;
                write.invoke(null, ctx, pkg, safeFps, reason);
                return;
            }
        } catch (Throwable ignored) { }
        // Direct fallback for /data/system/mcd/df (system-writable node used by MCD/SurfaceFlinger).
        try (OutputStreamWriter out = new OutputStreamWriter(new FileOutputStream(MCD_DF_FILE, false), StandardCharsets.UTF_8)) {
            if (pkg != null && safeFps > 0) {
                out.write(pkg + " " + safeFps);
            } else {
                out.write("");
            }
            out.flush();
        } catch (Throwable ignored) { }
    }

    private void captureContext(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (app == null) app = ctx;
        appContext = app;
        registerGameInstallWatcher(app);
    }

    private Context resolveContext() {
        Context ctx = appContext;
        if (ctx != null) return ctx;
        try {
            initReflection();
            Method m = currentAppMethod;
            Object app = m == null ? null : m.invoke(null);
            if (app instanceof Context) {
                captureContext((Context) app);
                return appContext;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private Context contextFromStub(Object stub, Field outerField) {
        Context ctx = appContext;
        if (ctx != null) return ctx;
        if (stub != null && outerField != null) {
            try {
                Object outer = outerField.get(stub);
                if (outer instanceof Context) {
                    captureContext((Context) outer);
                    return appContext;
                }
            } catch (Throwable ignored) { }
        }
        return resolveContext();
    }

    private static Field findOuterServiceField(Class<?> stubImplClass, Class<?> serviceClass) {
        for (Field f : stubImplClass.getDeclaredFields()) {
            if (serviceClass.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    /**
     * Watches for newly installed games directly inside the persistent Joyose process.
     * As soon as a game is installed, signals XApps to append it to gpp_app_list and reload gppservice.
     */
    private void registerGameInstallWatcher(Context ctx) {
        if (pkgReceiverRegistered) return;
        synchronized (this) {
            if (pkgReceiverRegistered) return;
            try {
                IntentFilter filter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
                filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
                filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
                filter.addDataScheme("package");
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent intent) {
                        if (intent == null || intent.getData() == null) return;
                        String pkg = intent.getData().getSchemeSpecificPart();
                        if (pkg != null) installedGameCache.remove(pkg);
                        if (Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())) return;
                        if (!isValidGamePkg(pkg)) return;
                        if (isInstalledGame(c, pkg)) {
                            installedGameCache.put(pkg, new GameCacheEntry(true, android.os.SystemClock.elapsedRealtime()));
                            hooks.info("New game installed, syncing GPP whitelist: " + pkg);
                            if (requestGppWhitelistSync(c, pkg)) {
                                syncedPkgsThisSession.add(pkg);
                            }
                        }
                    }
                };
                if (Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    ctx.registerReceiver(receiver, filter);
                }
                pkgReceiverRegistered = true;
                hooks.info("GPP auto-sync watcher registered for newly installed games");
            } catch (Throwable failure) {
                hooks.error("GPP install watcher unavailable", failure);
            }
        }
    }

    private boolean isGameTarget(Context ctx, String pkg) {
        if (!isValidGamePkg(pkg)) return false;
        if (isPkgInGppList(pkg)) return true;
        Context resolved = ctx != null ? ctx : resolveContext();
        return resolved != null && isInstalledGameCached(resolved, pkg);
    }

    private boolean isInstalledGameCached(Context ctx, String pkg) {
        long now = android.os.SystemClock.elapsedRealtime();
        GameCacheEntry cached = installedGameCache.get(pkg);
        if (cached != null && now - cached.cachedAtMs < GAME_CACHE_TTL_MS) {
            return cached.isGame;
        }
        boolean result = isInstalledGame(ctx, pkg);
        if (installedGameCache.size() >= 256) {
            installedGameCache.entrySet().removeIf(e -> now - e.getValue().cachedAtMs >= GAME_CACHE_TTL_MS);
            if (installedGameCache.size() >= 256) installedGameCache.clear();
        }
        installedGameCache.put(pkg, new GameCacheEntry(result, now));
        return result;
    }

    private static boolean isInstalledGame(Context ctx, String pkg) {
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            if (Build.VERSION.SDK_INT >= 26 && ai.category == ApplicationInfo.CATEGORY_GAME) return true;
            return (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    private void ensureInGppWhitelist(Context ctx, String pkg) {
        if (ctx == null || pkg == null) return;
        if (syncedPkgsThisSession.contains(pkg) || isPkgInGppList(pkg)) return;
        if (requestGppWhitelistSync(ctx, pkg)) {
            syncedPkgsThisSession.add(pkg);
        }
    }

    private boolean requestGppWhitelistSync(Context ctx, String pkg) {
        try {
            Intent intent = new Intent(ACTION_SYNC_GPP);
            intent.setClassName(XAPPS_PKG, XAPPS_RECEIVER);
            if (pkg != null) intent.putExtra("pkg", pkg);
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            if (Build.VERSION.SDK_INT >= 34) {
                Bundle opts = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
                ctx.sendBroadcast(intent, null, opts);
            } else {
                ctx.sendBroadcast(intent);
            }
            return true;
        } catch (Throwable failure) {
            hooks.error("GPP whitelist sync broadcast failed", failure);
            return false;
        }
    }

    private boolean isPkgInGppList(String pkg) {
        File file = new File(GPP_PROD_LIST);
        if (!file.exists()) file = new File(GPP_SYSEXT_LIST);
        if (!file.exists()) return false;
        String stamp = file.getPath() + ":" + file.lastModified() + ":" + file.length();
        Set<String> set = cachedGppList;
        if (!stamp.equals(cachedGppListStamp)) {
            synchronized (gppListLock) {
                if (!stamp.equals(cachedGppListStamp)) {
                    Set<String> parsed = new HashSet<>();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            String trimmed = line.trim();
                            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) parsed.add(trimmed);
                        }
                        cachedGppList = Collections.unmodifiableSet(parsed);
                        cachedGppListStamp = stamp;
                    } catch (Throwable ignored) { }
                }
                set = cachedGppList;
            }
        }
        return set.contains(pkg);
    }

    private static boolean isGppHardwareSupported() {
        return "true".equals(getProp("ro.vendor.display.gppservice.support", ""))
                || "true".equals(getProp("ro.vendor.gpp.frc.support", ""))
                || new File("/system_ext/bin/gppservice").exists()
                || new File(GPP_PROD_LIST).exists()
                || new File(GPP_SYSEXT_LIST).exists();
    }

    private static boolean isValidPkgName(String pkg) {
        return pkg != null && pkg.length() <= 255 && VALID_PKG.matcher(pkg).matches();
    }

    private static boolean isValidGamePkg(String pkg) {
        return isValidPkgName(pkg) && !pkg.startsWith("com.miui.") && !pkg.equals("android");
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx == null ? null : ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static boolean isSavedOn(Context ctx, String pkg) {
        SharedPreferences p = prefs(ctx);
        return p != null && p.getBoolean("on_" + pkg, false);
    }

    private static void saveOn(Context ctx, String pkg, boolean on) {
        SharedPreferences p = prefs(ctx);
        if (p != null) p.edit().putBoolean("on_" + pkg, on).apply();
    }

    private static int savedType(Context ctx, String pkg) {
        SharedPreferences p = prefs(ctx);
        return p == null ? STATUS_OFF : p.getInt("type_" + pkg, STATUS_OFF);
    }

    private static void saveType(Context ctx, String pkg, int type) {
        SharedPreferences p = prefs(ctx);
        if (p != null) p.edit().putInt("type_" + pkg, type).apply();
    }

    private static void initReflection() {
        if (reflectionInit) return;
        synchronized (JoyoseHooks.class) {
            if (reflectionInit) return;
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                sysPropGet = sp.getMethod("get", String.class, String.class);
                sysPropSet = sp.getMethod("set", String.class, String.class);
            } catch (Throwable ignored) { }
            try {
                currentAppMethod = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
            } catch (Throwable ignored) { }
            reflectionInit = true;
        }
    }

    private static String getProp(String key, String fallback) {
        try {
            initReflection();
            Method get = sysPropGet;
            if (get == null) return fallback;
            Object val = get.invoke(null, key, fallback);
            return val instanceof String ? (String) val : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void setProp(String key, String value) {
        try {
            initReflection();
            Method set = sysPropSet;
            if (set != null) set.invoke(null, key, value);
        } catch (Throwable ignored) { }
    }

    private interface Step { void run() throws Throwable; }

    private void run(String name, Step step) {
        try {
            step.run();
            hooks.info(name + " ready");
        } catch (Throwable failure) {
            hooks.error(name + " unavailable; stock behaviour kept", failure);
        }
    }
}
