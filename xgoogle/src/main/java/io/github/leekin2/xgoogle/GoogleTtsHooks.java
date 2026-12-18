package io.github.leekin2.xgoogle;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Routes third-party text-to-speech sessions to Google Text-to-Speech on China ROMs where HyperOS
 * forces Xiaomi's speech engine via TtsEnginesInjector and resets tts_default_synth on updates:
 * - system_server: rewrites TextToSpeechManagerServiceStub.createSession() off-lock before mLock,
 *   skips com.android.settings so the TTS picker and preview still test the selected engine,
 *   verifies com.google.android.tts has an enabled TTS_SERVICE for the caller's userId, hooks
 *   TtsEnginesInjector.getRecommendEngineForLocale, and heals OTA resets of tts_default_synth
 *   without overriding explicit third-party TTS engines;
 * - com.android.settings: hooks TtsEnginesInjector.getRecommendEngineForLocale so Settings and
 *   accessibility flows never fall back to Xiaomi's speech engine when Google TTS is installed.
 */
final class GoogleTtsHooks {
    static final String GOOGLE_TTS_PACKAGE = "com.google.android.tts";
    static final String SETTINGS_PACKAGE = "com.android.settings";
    static final String XIAOMI_TTS_PACKAGE = "com.xiaomi.mibrain.speech";
    static final String BAIDU_TTS_PACKAGE = "com.baidu.duersdk.opensdk";
    static final String TTS_SERVICE_ACTION = "android.intent.action.TTS_SERVICE";
    static final String TTS_DEFAULT_SYNTH = "tts_default_synth";

    static final int PER_USER_RANGE = 100_000;
    static final long AVAILABILITY_CACHE_TTL_MS = 5_000L;
    static final long RESTORE_CHECK_INTERVAL_MS = 60_000L;
    private static final long BOOT_RESTORE_DELAY_MS = 15_000L;

    private static final String TTS_MANAGER_SERVICE = "com.android.server.texttospeech.TextToSpeechManagerService";
    private static final String TTS_MANAGER_STUB = TTS_MANAGER_SERVICE + "$TextToSpeechManagerServiceStub";
    private static final String TTS_ENGINES = "android.speech.tts.TtsEngines";
    private static final String TTS_ENGINES_INJECTOR = "android.speech.tts.TtsEnginesInjector";
    private static final String BACKGROUND_THREAD = "com.android.internal.os.BackgroundThread";

    private static final ConcurrentHashMap<Integer, AvailabilityEntry> AVAILABILITY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Long> LAST_RESTORE_CHECK_MS = new ConcurrentHashMap<>();

    private static volatile Context sServiceContext;
    private static volatile Field sStubOuterField;
    private static volatile Method sServiceGetContextMethod;
    private static volatile Method sQueryIntentServicesAsUserFlagsMethod;
    private static volatile Method sQueryIntentServicesAsUserMethod;
    private static volatile Method sGetStringForUserMethod;
    private static volatile Method sPutStringForUserMethod;
    private static volatile boolean sReflectInitialized;

    private static final class AvailabilityEntry {
        final boolean available;
        final long checkedAtMs;

        AvailabilityEntry(boolean available, long checkedAtMs) {
            this.available = available;
            this.checkedAtMs = checkedAtMs;
        }
    }

    static void installSystemServer(HookInstaller hooks, ClassLoader loader) {
        initReflection();
        int sessionHooks = 0;
        try {
            sessionHooks = installSessionHooks(hooks, loader);
        } catch (Throwable error) {
            hooks.error("GOOGLE_TTS: failed to hook TextToSpeechManagerService", error);
        }
        int engineHooks = 0;
        try {
            engineHooks = installTtsEnginesHooks(hooks, loader, "SYSTEM");
        } catch (Throwable error) {
            hooks.error("GOOGLE_TTS: failed to hook TtsEngines in system_server", error);
        }
        hooks.info("GOOGLE_TTS: system_server ready (" + sessionHooks + " session hook(s), "
                + engineHooks + " recommender hook(s))");
    }

    static void installSettings(HookInstaller hooks, ClassLoader loader) {
        try {
            int hooked = installTtsEnginesHooks(hooks, loader, "SETTINGS");
            hooks.info("GOOGLE_TTS: Settings ready (" + hooked + " recommender hook(s))");
        } catch (Throwable error) {
            hooks.error("GOOGLE_TTS: failed to hook TtsEngines in Settings", error);
        }
    }

    private static int installSessionHooks(HookInstaller hooks, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> serviceClass = Class.forName(TTS_MANAGER_SERVICE, false, loader);
        Class<?> stubClass = Class.forName(TTS_MANAGER_STUB, false, loader);
        resolveOuterContextAccessors(serviceClass, stubClass);

        for (Constructor<?> ctor : serviceClass.getDeclaredConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length >= 1 && Context.class.isAssignableFrom(params[0])) {
                hooks.install(ctor, chain -> {
                    Object result = chain.proceed();
                    Object arg0 = chain.getArg(0);
                    if (arg0 instanceof Context ctx) {
                        sServiceContext = ctx;
                    }
                    return result;
                });
            }
        }

        try {
            Method onStart = serviceClass.getDeclaredMethod("onStart");
            hooks.install(onStart, chain -> {
                Object result = chain.proceed();
                Context ctx = extractContextFromService(chain.getThisObject());
                if (ctx != null) {
                    sServiceContext = ctx;
                    scheduleBootRestore(hooks, ctx);
                }
                return result;
            });
        } catch (NoSuchMethodException ignored) {
            // Constructor and stub outer-reference fallback still supply Context.
        }

        int hooked = 0;
        for (Method method : stubClass.getDeclaredMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (!"createSession".equals(method.getName())
                    || Modifier.isAbstract(method.getModifiers())
                    || Modifier.isNative(method.getModifiers())
                    || params.length < 2
                    || params[0] != String.class) {
                continue;
            }
            hooks.deoptimize(method);
            hooks.install(method, chain -> {
                if (!FeatureConfig.enabled(FeaturePolicy.GOOGLE_TTS)) {
                    return chain.proceed();
                }
                Object rawEngine = chain.getArg(0);
                if (!(rawEngine instanceof String requestedEngine) || requestedEngine.isEmpty()) {
                    return chain.proceed();
                }
                Context ctx = resolveServiceContext(chain.getThisObject());
                if (ctx == null) {
                    return chain.proceed();
                }
                int callingUid = Binder.getCallingUid();
                int userId = userIdForUid(callingUid);
                String[] callerPackages = packagesForUid(ctx, callingUid);
                if (isSettingsCaller(callerPackages)) {
                    return chain.proceed();
                }
                boolean googleAvailable = isGoogleTtsAvailable(ctx, userId);
                if (googleAvailable) {
                    maybeRestoreDefaultSynth(hooks, ctx, userId, true);
                }
                String effectiveEngine = resolveSessionEngine(requestedEngine, true, callerPackages, googleAvailable);
                if (effectiveEngine == null || effectiveEngine.equals(requestedEngine)) {
                    return chain.proceed();
                }
                Object[] args = chain.getArgs().toArray();
                args[0] = effectiveEngine;
                return chain.proceed(args);
            });
            hooked++;
        }
        if (hooked == 0) {
            throw new NoSuchMethodException(TTS_MANAGER_STUB + ".createSession(String, ...)");
        }
        return hooked;
    }

    private static int installTtsEnginesHooks(HookInstaller hooks, ClassLoader loader, String scopeTag)
            throws ReflectiveOperationException {
        Class<?> ttsEnginesClass = Class.forName(TTS_ENGINES, false, loader);
        Method isEngineInstalled = ttsEnginesClass.getMethod("isEngineInstalled", String.class);
        isEngineInstalled.setAccessible(true);
        hooks.deoptimizeCallers(ttsEnginesClass, "getHighestRankedEngineName", "getDefaultEngine");

        int hooked = 0;
        try {
            Class<?> injectorClass = Class.forName(TTS_ENGINES_INJECTOR, false, loader);
            for (Method method : injectorClass.getDeclaredMethods()) {
                Class<?>[] params = method.getParameterTypes();
                if (!"getRecommendEngineForLocale".equals(method.getName())
                        || method.getReturnType() != String.class
                        || Modifier.isAbstract(method.getModifiers())
                        || Modifier.isNative(method.getModifiers())
                        || params.length < 1
                        || !ttsEnginesClass.isAssignableFrom(params[0])) {
                    continue;
                }
                hooks.deoptimize(method);
                hooks.install(method, chain -> {
                    if (!FeatureConfig.enabled(FeaturePolicy.GOOGLE_TTS)) {
                        return chain.proceed();
                    }
                    Object enginesObj = chain.getArg(0);
                    boolean googleInstalled = isEngineInstalledSafe(isEngineInstalled, enginesObj);
                    if (googleInstalled) {
                        return GOOGLE_TTS_PACKAGE;
                    }
                    Object stock = chain.proceed();
                    return resolveRecommendedEngine(true, false, stock instanceof String s ? s : null);
                });
                hooked++;
            }
        } catch (ClassNotFoundException absent) {
            hooks.info("GOOGLE_TTS[" + scopeTag + "]: TtsEnginesInjector absent, using TtsEngines fallback");
        }

        if (hooked == 0) {
            Method highest = ttsEnginesClass.getDeclaredMethod("getHighestRankedEngineName");
            hooks.deoptimize(highest);
            hooks.install(highest, chain -> {
                if (!FeatureConfig.enabled(FeaturePolicy.GOOGLE_TTS)) {
                    return chain.proceed();
                }
                if (isEngineInstalledSafe(isEngineInstalled, chain.getThisObject())) {
                    return GOOGLE_TTS_PACKAGE;
                }
                return chain.proceed();
            });
            hooked++;
        }
        return hooked;
    }

    private static void scheduleBootRestore(HookInstaller hooks, Context ctx) {
        try {
            Class<?> bgClass = Class.forName(BACKGROUND_THREAD);
            Method getHandler = bgClass.getDeclaredMethod("getHandler");
            getHandler.setAccessible(true);
            Object handlerObj = getHandler.invoke(null);
            if (handlerObj instanceof Handler handler) {
                handler.postDelayed(() -> {
                    try {
                        if (FeatureConfig.enabled(FeaturePolicy.GOOGLE_TTS)) {
                            maybeRestoreDefaultSynth(hooks, ctx, 0, false);
                        }
                    } catch (Throwable ignored) { }
                }, BOOT_RESTORE_DELAY_MS);
            }
        } catch (Throwable ignored) {
            // createSession() will still perform the throttled restore check after unlock.
        }
    }

    private static void maybeRestoreDefaultSynth(HookInstaller hooks, Context ctx, int userId, boolean knownGoogleAvailable) {
        long nowMs = SystemClock.elapsedRealtime();
        if (!shouldRunRestoreCheck(LAST_RESTORE_CHECK_MS.get(userId), nowMs)) {
            return;
        }
        if (!knownGoogleAvailable && !isGoogleTtsAvailable(ctx, userId)) {
            return;
        }
        long token = Binder.clearCallingIdentity();
        try {
            ContentResolver resolver = ctx.getContentResolver();
            if (resolver == null) return;
            String current = readSecureSettingForUser(resolver, TTS_DEFAULT_SYNTH, userId);
            if (shouldRestoreDefaultSynth(current)) {
                if (writeSecureSettingForUser(resolver, TTS_DEFAULT_SYNTH, GOOGLE_TTS_PACKAGE, userId)) {
                    hooks.info("GOOGLE_TTS: restored tts_default_synth to " + GOOGLE_TTS_PACKAGE
                            + " for user " + userId + " (was " + current + ")");
                }
            }
            LAST_RESTORE_CHECK_MS.put(userId, nowMs);
        } catch (Throwable error) {
            hooks.error("GOOGLE_TTS: failed to check/restore tts_default_synth for user " + userId, error);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static boolean isGoogleTtsAvailable(Context ctx, int userId) {
        long nowMs = SystemClock.elapsedRealtime();
        AvailabilityEntry cached = AVAILABILITY_CACHE.get(userId);
        if (cached != null && isAvailabilityCacheFresh(cached.checkedAtMs, nowMs)) {
            return cached.available;
        }
        boolean available = queryGoogleTtsService(ctx, userId);
        AVAILABILITY_CACHE.put(userId, new AvailabilityEntry(available, nowMs));
        return available;
    }

    @SuppressWarnings("unchecked")
    private static boolean queryGoogleTtsService(Context ctx, int userId) {
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;
        Intent intent = new Intent(TTS_SERVICE_ACTION).setPackage(GOOGLE_TTS_PACKAGE);
        long token = Binder.clearCallingIdentity();
        try {
            List<ResolveInfo> resolved = null;
            Method asUserFlags = sQueryIntentServicesAsUserFlagsMethod;
            Method asUser = sQueryIntentServicesAsUserMethod;
            if (asUserFlags != null) {
                Object result = asUserFlags.invoke(pm, intent, PackageManager.ResolveInfoFlags.of(0L), userId);
                if (result instanceof List<?>) {
                    resolved = (List<ResolveInfo>) result;
                }
            } else if (asUser != null) {
                Object result = asUser.invoke(pm, intent, 0, userId);
                if (result instanceof List<?>) {
                    resolved = (List<ResolveInfo>) result;
                }
            } else if (userId == 0) {
                resolved = pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L));
            }
            if (resolved == null || resolved.isEmpty()) return false;
            for (ResolveInfo ri : resolved) {
                if (ri == null || ri.serviceInfo == null) continue;
                ServiceInfo si = ri.serviceInfo;
                if (GOOGLE_TTS_PACKAGE.equals(si.packageName)
                        && si.isEnabled()
                        && (si.applicationInfo == null || si.applicationInfo.enabled)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static String[] packagesForUid(Context ctx, int uid) {
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return null;
        long token = Binder.clearCallingIdentity();
        try {
            return pm.getPackagesForUid(uid);
        } catch (Throwable ignored) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static boolean isEngineInstalledSafe(Method isEngineInstalled, Object enginesObj) {
        if (enginesObj == null) return false;
        try {
            return Boolean.TRUE.equals(isEngineInstalled.invoke(enginesObj, GOOGLE_TTS_PACKAGE));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void initReflection() {
        if (sReflectInitialized) return;
        sReflectInitialized = true;
        try {
            Method m = PackageManager.class.getMethod(
                    "queryIntentServicesAsUser", Intent.class, PackageManager.ResolveInfoFlags.class, int.class);
            m.setAccessible(true);
            sQueryIntentServicesAsUserFlagsMethod = m;
        } catch (Throwable ignored) { }
        try {
            Method m = PackageManager.class.getMethod("queryIntentServicesAsUser", Intent.class, int.class, int.class);
            m.setAccessible(true);
            sQueryIntentServicesAsUserMethod = m;
        } catch (Throwable ignored) { }
        try {
            Method m = Settings.Secure.class.getMethod("getStringForUser", ContentResolver.class, String.class, int.class);
            m.setAccessible(true);
            sGetStringForUserMethod = m;
        } catch (Throwable ignored) { }
        try {
            Method m = Settings.Secure.class.getMethod("putStringForUser", ContentResolver.class, String.class, String.class, int.class);
            m.setAccessible(true);
            sPutStringForUserMethod = m;
        } catch (Throwable ignored) { }
    }

    private static void resolveOuterContextAccessors(Class<?> serviceClass, Class<?> stubClass) {
        try {
            Method getCtx = serviceClass.getMethod("getContext");
            getCtx.setAccessible(true);
            sServiceGetContextMethod = getCtx;
        } catch (Throwable ignored) { }
        for (Field f : stubClass.getDeclaredFields()) {
            if (serviceClass.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                sStubOuterField = f;
                break;
            }
        }
    }

    private static Context resolveServiceContext(Object stubInstance) {
        Context ctx = sServiceContext;
        if (ctx != null) return ctx;
        if (stubInstance != null) {
            Field outerField = sStubOuterField;
            if (outerField != null) {
                try {
                    Object outer = outerField.get(stubInstance);
                    ctx = extractContextFromService(outer);
                    if (ctx != null) {
                        sServiceContext = ctx;
                        return ctx;
                    }
                } catch (Throwable ignored) { }
            }
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread != null) {
                Object sysCtx = at.getMethod("getSystemContext").invoke(thread);
                if (sysCtx instanceof Context fallback) {
                    sServiceContext = fallback;
                    return fallback;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static Context extractContextFromService(Object serviceInstance) {
        if (serviceInstance == null) return null;
        Method getCtx = sServiceGetContextMethod;
        if (getCtx == null) return null;
        try {
            Object ctx = getCtx.invoke(serviceInstance);
            return ctx instanceof Context c ? c : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readSecureSettingForUser(ContentResolver resolver, String key, int userId) throws Exception {
        Method getter = sGetStringForUserMethod;
        if (getter != null) {
            Object value = getter.invoke(null, resolver, key, userId);
            return value instanceof String s ? s : null;
        }
        if (userId == 0) {
            return Settings.Secure.getString(resolver, key);
        }
        return null;
    }

    private static boolean writeSecureSettingForUser(ContentResolver resolver, String key, String value, int userId)
            throws Exception {
        Method setter = sPutStringForUserMethod;
        if (setter != null) {
            Object ok = setter.invoke(null, resolver, key, value, userId);
            return Boolean.TRUE.equals(ok);
        }
        if (userId == 0) {
            return Settings.Secure.putString(resolver, key, value);
        }
        return false;
    }

    // --- Pure policy helpers (unit-tested in GoogleTtsAuditTest) ---

    static int userIdForUid(int uid) {
        return uid < 0 ? 0 : uid / PER_USER_RANGE;
    }

    static boolean isSettingsCaller(String[] callerPackages) {
        if (callerPackages == null) return false;
        for (String pkg : callerPackages) {
            if (SETTINGS_PACKAGE.equals(pkg)) return true;
        }
        return false;
    }

    static boolean isRomDefaultEngine(String engine) {
        return XIAOMI_TTS_PACKAGE.equals(engine) || BAIDU_TTS_PACKAGE.equals(engine);
    }

    static boolean shouldRestoreDefaultSynth(String currentSynth) {
        if (currentSynth == null) return true;
        String trimmed = currentSynth.trim();
        return trimmed.isEmpty() || isRomDefaultEngine(trimmed);
    }

    static String resolveSessionEngine(
            String requestedEngine,
            boolean featureEnabled,
            String[] callerPackages,
            boolean googleTtsAvailable) {
        if (!featureEnabled) return requestedEngine;
        if (requestedEngine == null || requestedEngine.isEmpty()) return requestedEngine;
        if (isSettingsCaller(callerPackages)) return requestedEngine;
        if (!googleTtsAvailable) return requestedEngine;
        if (GOOGLE_TTS_PACKAGE.equals(requestedEngine)) return requestedEngine;
        if (!isRomDefaultEngine(requestedEngine)) return requestedEngine;
        return GOOGLE_TTS_PACKAGE;
    }

    static String resolveRecommendedEngine(
            boolean featureEnabled,
            boolean googleTtsAvailable,
            String stockRecommendation) {
        if (!featureEnabled) return stockRecommendation;
        if (googleTtsAvailable) return GOOGLE_TTS_PACKAGE;
        if (isRomDefaultEngine(stockRecommendation)) return null;
        return stockRecommendation;
    }

    static boolean isAvailabilityCacheFresh(long cachedAtMs, long nowMs) {
        return nowMs >= cachedAtMs && (nowMs - cachedAtMs) < AVAILABILITY_CACHE_TTL_MS;
    }

    static boolean shouldRunRestoreCheck(Long lastCheckMs, long nowMs) {
        return lastCheckMs == null || nowMs < lastCheckMs || (nowMs - lastCheckMs) >= RESTORE_CHECK_INTERVAL_MS;
    }

    private GoogleTtsHooks() {}
}
