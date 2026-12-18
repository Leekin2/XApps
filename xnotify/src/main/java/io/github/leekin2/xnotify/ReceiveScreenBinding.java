package io.github.leekin2.xnotify;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves MiLink's obfuscated Receive/Sync notification screen symbols structurally from the
 * target APK's DEX bytecode and caches them under an APK fingerprint
 * ({@code path + lastModified + length}). Never guesses hardcoded single-letter R8 names.
 */
final class ReceiveScreenBinding {
    private static final String CACHE_VERSION = "v1";
    private static final String CACHE_FILE = "xnotify_milink_receive.cache";
    private static final String UI_PKG = "com.miui.circulate.world.ui.connectivitysettings.";
    private static final String NOTIF_PKG = UI_PKG + "Notification.";
    private static final String STRATEGY_NAME = NOTIF_PKG + "DeviceReceiveStrategy";
    private static final String HELPER_NAME = UI_PKG + "ConnectivityHelper";
    private static final String SEARCH_PROVIDER_NAME = "com.milink.data.SettingSearchProvider";
    private static final String NOTIFI_DEVICE_NAME = "com.xiaomi.dist.notification.discover.NotifiDevice";
    private static final String DEVICE_LISTENER_NAME =
            "com.xiaomi.dist.notification.discover.NotificationTransDeviceManager$IDeviceListener";
    private static final String FEATURE_NOTIF_ACTIVITY = NOTIF_PKG + "FeatureNotificationActivity";
    private static final String SHARE_NOTIF_EXTRA = "extra_pref_key:text_pref_key_share_notification";
    private static final String SUPPORT_NOTIF_PKG_MARKER = "com.xiaomi.mi_connect_service";

    /** Dalvik instruction length in 16-bit code units indexed by opcode (0x00..0xff); 0 = unused. */
    private static final byte[] OP_WIDTH = new byte[256];
    static {
        // 10x, 12x, 11n, 11x, 10t
        setWidth(1, 0x00, 0x01, 0x04, 0x07, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f,
                0x10, 0x11, 0x12, 0x1d, 0x1e, 0x21, 0x27, 0x28);
        setRange(1, 0x7b, 0x8f); // unop 12x
        setRange(1, 0xb0, 0xcf); // binop/2addr 12x
        // 22x, 21t, 21s, 21h, 21c, 23x, 22b, 22t, 22s, 22c, 20t
        setWidth(2, 0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f,
                0x20, 0x22, 0x23, 0x29);
        setRange(2, 0x2d, 0x3d); // cmpkind / if-test / if-testz
        setRange(2, 0x44, 0x6d); // aget/aput/iget/iput/sget/sput
        setRange(2, 0x90, 0xaf); // binop 23x
        setRange(2, 0xd0, 0xe2); // binop/lit16 & binop/lit8
        // 32x, 31i, 31t, 31c, 35c, 3rc, 30t
        setWidth(3, 0x03, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c);
        setRange(3, 0x6e, 0x72); // invoke-kind 35c
        setRange(3, 0x74, 0x78); // invoke-kind/range 3rc
        setWidth(3, 0xfa, 0xfb, 0xfc, 0xfd); // invoke-polymorphic/custom (fa/fb are 4, adjusted below)
        OP_WIDTH[0xfa] = 4; // 45cc invoke-polymorphic
        OP_WIDTH[0xfb] = 4; // 4rcc invoke-polymorphic/range
        OP_WIDTH[0xfe] = 2; // 21c const-method-handle
        OP_WIDTH[0xff] = 2; // 21c const-method-type
        // 51l
        OP_WIDTH[0x18] = 5; // const-wide
    }

    private static void setWidth(int width, int... opcodes) {
        for (int op : opcodes) OP_WIDTH[op] = (byte) width;
    }

    private static void setRange(int width, int from, int to) {
        for (int op = from; op <= to; op++) OP_WIDTH[op] = (byte) width;
    }

    /** Resolved symbol names (all discovered structurally from DEX; never hardcoded R8 names). */
    static final class Symbols {
        final String listenerClass;
        final String managerClass;
        final String registerMethod;
        final String cachedMethod;
        final String foundMethod;
        final String onFoundMethod;
        final String routeMethod;

        Symbols(String listenerClass, String managerClass, String registerMethod, String cachedMethod,
                String foundMethod, String onFoundMethod, String routeMethod) {
            this.listenerClass = listenerClass;
            this.managerClass = managerClass;
            this.registerMethod = registerMethod;
            this.cachedMethod = cachedMethod;
            this.foundMethod = foundMethod;
            this.onFoundMethod = onFoundMethod;
            this.routeMethod = routeMethod;
        }

        boolean hasDeviceListBinding() {
            return isNonEmpty(listenerClass) && isNonEmpty(managerClass)
                    && isNonEmpty(registerMethod) && isNonEmpty(cachedMethod)
                    && isNonEmpty(foundMethod) && isNonEmpty(onFoundMethod);
        }

        boolean hasRouteMethod() {
            return isNonEmpty(routeMethod);
        }
    }

    /** Runtime-validated reflection handles ready for hooking. */
    static final class Resolved {
        final Class<?> listenerType;
        final Class<?> managerType;
        final Field listenerField;
        final Method registerMethod;
        final Method cachedMethod;
        final Method foundMethod;
        final Method onFoundMethod;
        final Method onCachedMethod;
        final Method routeMethod;

        Resolved(Class<?> listenerType, Class<?> managerType, Field listenerField,
                Method registerMethod, Method cachedMethod, Method foundMethod,
                Method onFoundMethod, Method onCachedMethod, Method routeMethod) {
            this.listenerType = listenerType;
            this.managerType = managerType;
            this.listenerField = listenerField;
            this.registerMethod = registerMethod;
            this.cachedMethod = cachedMethod;
            this.foundMethod = foundMethod;
            this.onFoundMethod = onFoundMethod;
            this.onCachedMethod = onCachedMethod;
            this.routeMethod = routeMethod;
        }

        boolean hasDeviceListBinding() {
            return listenerType != null && managerType != null && listenerField != null
                    && registerMethod != null && cachedMethod != null && foundMethod != null
                    && onFoundMethod != null && onCachedMethod != null;
        }
    }

    static Resolved resolve(ClassLoader loader, String apkPath, String dataDir, Context cacheContext) {
        if (loader == null || !isNonEmpty(apkPath)) return null;
        File apkFile = new File(apkPath);
        if (!apkFile.isFile()) return null;
        File cacheFile = cacheFileFor(dataDir, cacheContext);
        String fp = fingerprint(apkFile);
        boolean cacheWasPreExisting = false;
        Symbols symbols = null;
        if (cacheFile != null) {
            symbols = loadCache(cacheFile, fp);
            cacheWasPreExisting = symbols != null;
        }
        if (symbols == null) {
            symbols = scanApk(apkFile);
            if (symbols != null && cacheFile != null) {
                saveCache(cacheFile, fp, symbols);
            }
        }
        if (symbols == null) return null;
        Resolved resolved = bind(loader, symbols);
        if (resolved == null && cacheWasPreExisting) {
            // Only re-scan when previously cached symbols failed runtime validation; avoid a
            // duplicate full multi-DEX scan when symbols were just scanned on a cache miss.
            cacheFile.delete();
            symbols = scanApk(apkFile);
            if (symbols != null) {
                saveCache(cacheFile, fp, symbols);
                resolved = bind(loader, symbols);
            }
        }
        return resolved;
    }

    static Resolved resolve(ClassLoader loader, String apkPath, Context cacheContext) {
        String dataDir = null;
        if (cacheContext != null && cacheContext.getApplicationInfo() != null) {
            dataDir = cacheContext.getApplicationInfo().dataDir;
        }
        return resolve(loader, apkPath, dataDir, cacheContext);
    }

    static Symbols resolveSymbols(File apkFile, File cacheFile) {
        if (apkFile == null || !apkFile.isFile()) return null;
        String fp = fingerprint(apkFile);
        if (cacheFile != null) {
            Symbols cached = loadCache(cacheFile, fp);
            if (cached != null) return cached;
        }
        Symbols scanned = scanApk(apkFile);
        if (scanned != null && cacheFile != null) {
            saveCache(cacheFile, fp, scanned);
        }
        return scanned;
    }

    static String fingerprint(File apkFile) {
        return CACHE_VERSION + "|" + apkFile.getAbsolutePath() + "|" + apkFile.lastModified() + "|" + apkFile.length();
    }

    /** Validates that a candidate listener registration method is a non-static void(listener) method. */
    static Method validateRegisterMethod(Class<?> model, String methodName, Class<?> listener)
            throws NoSuchMethodException {
        if (model == null || listener == null || !isNonEmpty(methodName)) {
            throw new NoSuchMethodException("Invalid notification listener register method");
        }
        Method method = model.getDeclaredMethod(methodName, listener);
        if (Modifier.isStatic(method.getModifiers())
                || Modifier.isAbstract(method.getModifiers())
                || method.isSynthetic()
                || method.isBridge()
                || method.getReturnType() != void.class) {
            throw new NoSuchMethodException("Invalid notification listener register method");
        }
        method.setAccessible(true);
        return method;
    }

    /** Structurally locates DeviceReceiveStrategy's inner listener interface without hardcoding "$b". */
    static Class<?> findListenerInterface(Class<?> strategy, Class<?> notifiDeviceType) {
        if (strategy == null || notifiDeviceType == null) return null;
        Class<?> match = null;
        for (Class<?> inner : strategy.getDeclaredClasses()) {
            if (!inner.isInterface()) continue;
            try {
                Method onCache = inner.getMethod("onCacheDeviceFound", notifiDeviceType);
                Method onLost = inner.getMethod("onDeviceLost", notifiDeviceType);
                if (onCache.getReturnType() == void.class && onLost.getReturnType() == void.class) {
                    if (match != null) return null;
                    match = inner;
                }
            } catch (NoSuchMethodException ignored) { }
        }
        return match;
    }

    /** Structurally locates the notification device manager field type implementing IDeviceListener. */
    static Class<?> findManagerClass(Class<?> strategy, Class<?> listenerType, Class<?> deviceListenerInterface) {
        if (strategy == null || listenerType == null || deviceListenerInterface == null) return null;
        Class<?> match = null;
        for (Field field : strategy.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            Class<?> candidate = field.getType();
            if (!candidate.getName().startsWith(NOTIF_PKG)) continue;
            if (!deviceListenerInterface.isAssignableFrom(candidate)) continue;
            if (findUniqueFieldOfType(candidate, listenerType) == null) continue;
            if (match != null && match != candidate) return null;
            match = candidate;
        }
        return match;
    }

    private static Field findUniqueFieldOfType(Class<?> owner, Class<?> fieldType) {
        Field match = null;
        for (Field f : owner.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType() != fieldType) continue;
            if (match != null) return null;
            match = f;
        }
        if (match != null) match.setAccessible(true);
        return match;
    }

    private static Resolved bind(ClassLoader loader, Symbols s) {
        Class<?> listenerType = null;
        Class<?> managerType = null;
        Field listenerField = null;
        Method registerMethod = null;
        Method cachedMethod = null;
        Method foundMethod = null;
        Method onFoundMethod = null;
        Method onCachedMethod = null;
        Method routeMethod = null;

        if (s.hasDeviceListBinding()) {
            try {
                Class<?> strategy = Class.forName(STRATEGY_NAME, false, loader);
                Class<?> notifiDevice = Class.forName(NOTIFI_DEVICE_NAME, false, loader);
                Class<?> iDeviceListener = Class.forName(DEVICE_LISTENER_NAME, false, loader);
                Class<?> reflectedListener = findListenerInterface(strategy, notifiDevice);
                Class<?> reflectedManager = findManagerClass(strategy, reflectedListener, iDeviceListener);
                if (reflectedListener != null && reflectedListener.getName().equals(s.listenerClass)
                        && reflectedManager != null && reflectedManager.getName().equals(s.managerClass)) {
                    Field slot = findUniqueFieldOfType(reflectedManager, reflectedListener);
                    Method reg = validateRegisterMethod(reflectedManager, s.registerMethod, reflectedListener);
                    Method cached = reflectedManager.getDeclaredMethod(s.cachedMethod);
                    Method found = reflectedManager.getDeclaredMethod(s.foundMethod);
                    Method onFound = reflectedListener.getMethod(s.onFoundMethod, notifiDevice);
                    Method onCached = reflectedListener.getMethod("onCacheDeviceFound", notifiDevice);
                    if (slot != null
                            && !Modifier.isStatic(cached.getModifiers()) && List.class.isAssignableFrom(cached.getReturnType())
                            && !Modifier.isStatic(found.getModifiers()) && List.class.isAssignableFrom(found.getReturnType())
                            && !cached.equals(found)
                            && onFound.getReturnType() == void.class
                            && !onFound.equals(onCached)) {
                        cached.setAccessible(true);
                        found.setAccessible(true);
                        listenerType = reflectedListener;
                        managerType = reflectedManager;
                        listenerField = slot;
                        registerMethod = reg;
                        cachedMethod = cached;
                        foundMethod = found;
                        onFoundMethod = onFound;
                        onCachedMethod = onCached;
                    }
                }
            } catch (Throwable ignored) { }
        }

        if (s.hasRouteMethod()) {
            try {
                // Initialize before hooking static routeMethod so ART <clinit>/FixupStaticTrampolines
                // completes first and does not overwrite our static method hook.
                Class<?> helper = Class.forName(HELPER_NAME, true, loader);
                Method route = helper.getDeclaredMethod(s.routeMethod, Context.class);
                if (Modifier.isStatic(route.getModifiers()) && route.getReturnType() == boolean.class) {
                    route.setAccessible(true);
                    routeMethod = route;
                }
            } catch (Throwable ignored) { }
        }

        if (registerMethod == null && routeMethod == null) return null;
        return new Resolved(listenerType, managerType, listenerField, registerMethod,
                cachedMethod, foundMethod, onFoundMethod, onCachedMethod, routeMethod);
    }

    // --- Pure-Java structural DEX scanner -------------------------------------------------------

    /**
     * Scans MiLink's DEX files structurally to resolve all 6 obfuscated Receive/Sync symbols.
     * Each target class is looked up independently across all {@code classes*.dex} entries so
     * future R8 multi-DEX splits never break resolution.
     * Package-private so unit tests can verify resolution directly against real MiLink APKs.
     */
    static Symbols scanApk(File apkFile) {
        if (apkFile == null || !apkFile.isFile()) return null;
        String strategyDesc = toDescriptor(STRATEGY_NAME);
        String strategyInnerPrefix = strategyDesc.substring(0, strategyDesc.length() - 1) + "$";
        String helperDesc = toDescriptor(HELPER_NAME);
        String searchDesc = toDescriptor(SEARCH_PROVIDER_NAME);
        String deviceDesc = toDescriptor(NOTIFI_DEVICE_NAME);
        String iDeviceListenerDesc = toDescriptor(DEVICE_LISTENER_NAME);
        String notifPrefix = "L" + NOTIF_PKG.replace('.', '/');

        DexFile strategyDex = null;
        int strategyIdx = -1;
        DexFile providerDex = null;
        int providerIdx = -1;
        DexFile helperDex = null;
        int helperIdx = -1;
        List<DexFile> strategyInnerDexes = new ArrayList<>();
        List<DexFile> notifPkgDexes = new ArrayList<>();

        try (ZipFile zip = new ZipFile(apkFile)) {
            List<ZipEntry> dexEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (name.startsWith("classes") && name.endsWith(".dex") && !name.contains("/")) {
                    dexEntries.add(e);
                }
            }
            dexEntries.sort((a, b) -> a.getName().compareTo(b.getName()));

            // Single pass over all classes*.dex: retain only DEXes that own at least one target class.
            for (ZipEntry entry : dexEntries) {
                DexFile dex = DexFile.parse(readEntry(zip, entry));
                if (dex == null) continue;
                int sIdx = dex.findClassDef(strategyDesc);
                if (sIdx >= 0 && strategyDex == null) {
                    strategyDex = dex;
                    strategyIdx = sIdx;
                }
                int pIdx = dex.findClassDef(searchDesc);
                if (pIdx >= 0 && providerDex == null) {
                    providerDex = dex;
                    providerIdx = pIdx;
                }
                int hIdx = dex.findClassDef(helperDesc);
                if (hIdx >= 0 && helperDex == null) {
                    helperDex = dex;
                    helperIdx = hIdx;
                }
                if (dex.hasClassWithPrefix(strategyInnerPrefix)) {
                    strategyInnerDexes.add(dex);
                }
                if (dex.hasClassWithPrefix(notifPrefix)) {
                    notifPkgDexes.add(dex);
                }
            }
        } catch (Throwable ignored) {
            return null;
        }

        // 1. Resolve ConnectivityHelper route gate independently across providerDex & helperDex.
        String routeMethod = providerDex == null
                ? null
                : findRouteMethod(providerDex, providerIdx, helperDex, helperIdx, helperDesc);

        // 2. Resolve DeviceReceiveStrategy$b, manager (Notification.*), prepare/run/onDeviceFound across all DEXes.
        String listenerDesc = findListenerDescriptor(strategyInnerDexes, strategyInnerPrefix, deviceDesc);
        DexFile managerDex = null;
        int managerIdx = -1;
        String managerDesc = null;
        boolean ambiguousManager = false;
        if (strategyDex != null && listenerDesc != null) {
            List<String> candidateTypes = strategyDex.instanceFieldTypes(strategyIdx);
            for (String fieldType : candidateTypes) {
                if (!fieldType.startsWith(notifPrefix)) continue;
                for (DexFile candidateDex : notifPkgDexes) {
                    int cIdx = candidateDex.findClassDef(fieldType);
                    if (cIdx < 0) continue;
                    if (!candidateDex.implementsInterface(cIdx, iDeviceListenerDesc)) break;
                    int listenerFields = 0;
                    for (String ft : candidateDex.instanceFieldTypes(cIdx)) {
                        if (listenerDesc.equals(ft)) listenerFields++;
                    }
                    if (listenerFields != 1) break;
                    if (managerDesc != null && !managerDesc.equals(fieldType)) {
                        ambiguousManager = true;
                        managerDesc = null;
                        managerDex = null;
                        managerIdx = -1;
                        break;
                    }
                    if (!ambiguousManager) {
                        managerDesc = fieldType;
                        managerDex = candidateDex;
                        managerIdx = cIdx;
                    }
                    break;
                }
                if (ambiguousManager) break;
            }
        }

        String registerMethod = null;
        String cachedMethod = null;
        String foundMethod = null;
        String onFoundMethod = null;
        if (strategyDex != null && listenerDesc != null && managerDesc != null && managerDex != null) {
            int prepareCode = strategyDex.findMethodCodeOffset(strategyIdx, "prepare", "()V");
            if (prepareCode > 0) {
                registerMethod = findUniqueCallee(strategyDex, prepareCode, managerDesc, "(" + listenerDesc + ")V", null);
                cachedMethod = findUniqueCallee(strategyDex, prepareCode, managerDesc, "()Ljava/util/List;", null);
            }
            if (cachedMethod != null) {
                foundMethod = findFoundListMethod(strategyInnerDexes, strategyInnerPrefix, managerDesc, cachedMethod);
            }
            int onFoundCode = managerDex.findMethodCodeOffset(managerIdx, "onDeviceFound", "(" + deviceDesc + ")V");
            if (onFoundCode > 0) {
                onFoundMethod = findUniqueCallee(managerDex, onFoundCode, listenerDesc,
                        "(" + deviceDesc + ")V", Set.of("onCacheDeviceFound", "onDeviceLost"));
            }
        }

        String listenerClass = listenerDesc == null ? null : fromDescriptor(listenerDesc);
        String managerClass = managerDesc == null ? null : fromDescriptor(managerDesc);
        Symbols result = new Symbols(listenerClass, managerClass, registerMethod, cachedMethod,
                foundMethod, onFoundMethod, routeMethod);
        return (result.hasDeviceListBinding() || result.hasRouteMethod()) ? result : null;
    }

    private static String findListenerDescriptor(List<DexFile> dexes, String innerPrefix, String deviceDesc) {
        String proto = "(" + deviceDesc + ")V";
        String match = null;
        for (DexFile dex : dexes) {
            for (int i = 0; i < dex.classDefsSize; i++) {
                String desc = dex.classDescriptor(i);
                if (!desc.startsWith(innerPrefix)) continue;
                if ((dex.classAccessFlags(i) & 0x0200) == 0) continue; // ACC_INTERFACE
                if (dex.hasDeclaredMethod(i, "onCacheDeviceFound", proto)
                        && dex.hasDeclaredMethod(i, "onDeviceLost", proto)) {
                    if (match != null && !match.equals(desc)) return null;
                    match = desc;
                }
            }
        }
        return match;
    }

    private static String findFoundListMethod(List<DexFile> dexes, String innerPrefix,
            String managerDesc, String cachedMethod) {
        String match = null;
        for (DexFile dex : dexes) {
            for (int i = 0; i < dex.classDefsSize; i++) {
                String desc = dex.classDescriptor(i);
                if (!desc.startsWith(innerPrefix)) continue;
                if (!dex.implementsInterface(i, "Ljava/lang/Runnable;")) continue;
                int runCode = dex.findMethodCodeOffset(i, "run", "()V");
                if (runCode <= 0) continue;
                Set<String> listCalls = dex.collectCallees(runCode, managerDesc, "()Ljava/util/List;");
                if (listCalls.size() == 2 && listCalls.contains(cachedMethod)) {
                    for (String name : listCalls) {
                        if (!name.equals(cachedMethod)) {
                            if (match != null && !match.equals(name)) return null;
                            match = name;
                        }
                    }
                }
            }
        }
        return match;
    }

    private static String findUniqueCallee(DexFile dex, int codeOffset, String ownerDesc,
            String expectedProto, Set<String> excludedNames) {
        Set<String> calls = dex.collectCallees(codeOffset, ownerDesc, expectedProto);
        String match = null;
        for (String name : calls) {
            if (excludedNames != null && excludedNames.contains(name)) continue;
            if (match != null && !match.equals(name)) return null;
            match = name;
        }
        return match;
    }

    /**
     * Locates the ConnectivityHelper.<m>(Context):boolean gate inside SettingSearchProvider that
     * branches between the send-only GeneralActivity entry ("extra_pref_key:text_pref_key_share_notification")
     * and the Receive/Sync FeatureNotificationActivity entry.
     */
    private static String findRouteMethod(DexFile providerDex, int providerIdx,
            DexFile helperDex, int helperIdx, String helperDesc) {
        String targetProto = "(Landroid/content/Context;)Z";
        String match = null;
        for (int codeOff : providerDex.allMethodCodeOffsets(providerIdx)) {
            if (codeOff <= 0) continue;
            int shareExtraPc = -1;
            int featureActivityPc = -1;
            List<int[]> helperCalls = new ArrayList<>(); // [pc, methodId]

            int insnsSize = providerDex.u32(codeOff + 12);
            int base = codeOff + 16;
            int pc = 0;
            while (pc < insnsSize) {
                int unit = providerDex.u16(base + pc * 2);
                int op = unit & 0xff;
                if (op == 0x00 && unit != 0) {
                    int skip = payloadUnits(providerDex, base, pc, unit);
                    if (skip <= 0) break;
                    pc += skip;
                    continue;
                }
                int width = OP_WIDTH[op];
                if (width <= 0 || pc + width > insnsSize) break;
                if (op == 0x1a) { // const-string
                    String s = providerDex.string(providerDex.u16(base + (pc + 1) * 2));
                    if (SHARE_NOTIF_EXTRA.equals(s)) shareExtraPc = pc;
                    else if (FEATURE_NOTIF_ACTIVITY.equals(s)) featureActivityPc = pc;
                } else if (op == 0x1b) { // const-string/jumbo
                    String s = providerDex.string(providerDex.u32(base + (pc + 1) * 2));
                    if (SHARE_NOTIF_EXTRA.equals(s)) shareExtraPc = pc;
                    else if (FEATURE_NOTIF_ACTIVITY.equals(s)) featureActivityPc = pc;
                } else if (op == 0x71 || op == 0x77) { // invoke-static / invoke-static/range
                    int mid = providerDex.u16(base + (pc + 1) * 2);
                    if (helperDesc.equals(providerDex.methodOwner(mid)) && targetProto.equals(providerDex.methodProto(mid))) {
                        helperCalls.add(new int[]{pc, mid});
                    }
                }
                pc += width;
            }

            if (shareExtraPc < 0 || featureActivityPc < 0) continue;
            int firstBranchPc = Math.min(shareExtraPc, featureActivityPc);
            int candidateMid = -1;
            for (int[] call : helperCalls) {
                if (call[0] < firstBranchPc) {
                    candidateMid = call[1];
                }
            }
            if (candidateMid < 0) continue;
            String candidateName = providerDex.methodName(candidateMid);
            // Cross-check across DEX boundaries: the routing gate must not be the outer
            // feature-visibility check (which queries com.xiaomi.mi_connect_service metadata).
            if (helperDex != null && helperIdx >= 0) {
                int candCode = helperDex.findMethodCodeOffset(helperIdx, candidateName, targetProto);
                if (candCode > 0 && helperDex.methodReferencesString(candCode, SUPPORT_NOTIF_PKG_MARKER)) {
                    continue;
                }
            }
            if (match != null && !match.equals(candidateName)) return null;
            match = candidateName;
        }
        return match;
    }

    private static int payloadUnits(DexFile dex, int base, int pc, int ident) {
        if (ident == 0x0100) { // packed-switch-payload
            int size = dex.u16(base + (pc + 1) * 2);
            return 4 + size * 2;
        }
        if (ident == 0x0200) { // sparse-switch-payload
            int size = dex.u16(base + (pc + 1) * 2);
            return 2 + size * 4;
        }
        if (ident == 0x0300) { // fill-array-data-payload
            int elemWidth = dex.u16(base + (pc + 1) * 2);
            int size = dex.u32(base + (pc + 2) * 2);
            long totalBytes = (long) elemWidth * (long) size;
            return (int) (4 + (totalBytes + 1) / 2);
        }
        return 1;
    }

    // --- Minimal read-only DEX parser -----------------------------------------------------------

    private static final class DexFile {
        final byte[] data;
        final int stringIdsSize, stringIdsOff;
        final int typeIdsSize, typeIdsOff;
        final int protoIdsSize, protoIdsOff;
        final int fieldIdsSize, fieldIdsOff;
        final int methodIdsSize, methodIdsOff;
        final int classDefsSize, classDefsOff;
        private final Map<Integer, String> stringCache = new HashMap<>();
        private final Map<String, Integer> classDefIndex = new HashMap<>();

        private DexFile(byte[] data) {
            this.data = data;
            this.stringIdsSize = u32(56);
            this.stringIdsOff = u32(60);
            this.typeIdsSize = u32(64);
            this.typeIdsOff = u32(68);
            this.protoIdsSize = u32(72);
            this.protoIdsOff = u32(76);
            this.fieldIdsSize = u32(80);
            this.fieldIdsOff = u32(84);
            this.methodIdsSize = u32(88);
            this.methodIdsOff = u32(92);
            this.classDefsSize = u32(96);
            this.classDefsOff = u32(100);
            for (int i = 0; i < classDefsSize; i++) {
                classDefIndex.put(classDescriptor(i), i);
            }
        }

        static DexFile parse(byte[] data) {
            if (data == null || data.length < 112) return null;
            if (data[0] != 'd' || data[1] != 'e' || data[2] != 'x' || data[3] != '\n') return null;
            return new DexFile(data);
        }

        int u16(int off) {
            return (data[off] & 0xff) | ((data[off + 1] & 0xff) << 8);
        }

        int u32(int off) {
            return (data[off] & 0xff)
                    | ((data[off + 1] & 0xff) << 8)
                    | ((data[off + 2] & 0xff) << 16)
                    | ((data[off + 3] & 0xff) << 24);
        }

        private int readUleb128(int[] pos) {
            int result = 0, shift = 0;
            int off = pos[0];
            while (true) {
                int b = data[off++] & 0xff;
                result |= (b & 0x7f) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            pos[0] = off;
            return result;
        }

        String string(int idx) {
            if (idx < 0 || idx >= stringIdsSize) return "";
            String cached = stringCache.get(idx);
            if (cached != null) return cached;
            int strOff = u32(stringIdsOff + idx * 4);
            int[] pos = {strOff};
            readUleb128(pos); // utf16_size
            int start = pos[0];
            int end = start;
            while (end < data.length && data[end] != 0) end++;
            String value = new String(data, start, end - start, StandardCharsets.UTF_8);
            stringCache.put(idx, value);
            return value;
        }

        String type(int idx) {
            if (idx < 0 || idx >= typeIdsSize) return "";
            return string(u32(typeIdsOff + idx * 4));
        }

        String proto(int idx) {
            if (idx < 0 || idx >= protoIdsSize) return "";
            int base = protoIdsOff + idx * 12;
            String ret = type(u32(base + 4));
            int paramsOff = u32(base + 8);
            StringBuilder sb = new StringBuilder();
            sb.append('(');
            if (paramsOff != 0) {
                int count = u32(paramsOff);
                for (int i = 0; i < count; i++) {
                    sb.append(type(u16(paramsOff + 4 + i * 2)));
                }
            }
            sb.append(')').append(ret);
            return sb.toString();
        }

        String fieldType(int fieldIdx) {
            return type(u16(fieldIdsOff + fieldIdx * 8 + 2));
        }

        String methodOwner(int methodIdx) {
            return type(u16(methodIdsOff + methodIdx * 8));
        }

        String methodProto(int methodIdx) {
            return proto(u16(methodIdsOff + methodIdx * 8 + 2));
        }

        String methodName(int methodIdx) {
            return string(u32(methodIdsOff + methodIdx * 8 + 4));
        }

        String classDescriptor(int classDefIdx) {
            return type(u32(classDefsOff + classDefIdx * 32));
        }

        int classAccessFlags(int classDefIdx) {
            return u32(classDefsOff + classDefIdx * 32 + 4);
        }

        int findClassDef(String descriptor) {
            Integer idx = classDefIndex.get(descriptor);
            return idx == null ? -1 : idx;
        }

        boolean hasClassWithPrefix(String prefix) {
            for (String desc : classDefIndex.keySet()) {
                if (desc.startsWith(prefix)) return true;
            }
            return false;
        }

        boolean implementsInterface(int classDefIdx, String ifaceDesc) {
            int ifacesOff = u32(classDefsOff + classDefIdx * 32 + 12);
            if (ifacesOff == 0) return false;
            int count = u32(ifacesOff);
            for (int i = 0; i < count; i++) {
                if (ifaceDesc.equals(type(u16(ifacesOff + 4 + i * 2)))) return true;
            }
            return false;
        }

        List<String> instanceFieldTypes(int classDefIdx) {
            List<String> out = new ArrayList<>();
            int classDataOff = u32(classDefsOff + classDefIdx * 32 + 24);
            if (classDataOff == 0) return out;
            int[] pos = {classDataOff};
            int staticFields = readUleb128(pos);
            int instanceFields = readUleb128(pos);
            readUleb128(pos); // directMethods
            readUleb128(pos); // virtualMethods
            for (int i = 0; i < staticFields; i++) {
                readUleb128(pos);
                readUleb128(pos);
            }
            int fidx = 0;
            for (int i = 0; i < instanceFields; i++) {
                fidx += readUleb128(pos);
                readUleb128(pos);
                out.add(fieldType(fidx));
            }
            return out;
        }

        boolean hasDeclaredMethod(int classDefIdx, String expectedName, String expectedProto) {
            return findMethodEntry(classDefIdx, expectedName, expectedProto, true) != Integer.MIN_VALUE;
        }

        int findMethodCodeOffset(int classDefIdx, String expectedName, String expectedProto) {
            int off = findMethodEntry(classDefIdx, expectedName, expectedProto, false);
            return off == Integer.MIN_VALUE ? 0 : off;
        }

        private int findMethodEntry(int classDefIdx, String expectedName, String expectedProto, boolean allowNoCode) {
            int classDataOff = u32(classDefsOff + classDefIdx * 32 + 24);
            if (classDataOff == 0) return Integer.MIN_VALUE;
            int[] pos = {classDataOff};
            int staticFields = readUleb128(pos);
            int instanceFields = readUleb128(pos);
            int directMethods = readUleb128(pos);
            int virtualMethods = readUleb128(pos);
            for (int i = 0; i < staticFields + instanceFields; i++) {
                readUleb128(pos);
                readUleb128(pos);
            }
            for (int group = 0; group < 2; group++) {
                int count = group == 0 ? directMethods : virtualMethods;
                int midx = 0;
                for (int i = 0; i < count; i++) {
                    midx += readUleb128(pos);
                    readUleb128(pos); // access
                    int codeOff = readUleb128(pos);
                    if (expectedName.equals(methodName(midx)) && expectedProto.equals(methodProto(midx))) {
                        if (allowNoCode || codeOff > 0) return codeOff;
                    }
                }
            }
            return Integer.MIN_VALUE;
        }

        List<Integer> allMethodCodeOffsets(int classDefIdx) {
            List<Integer> out = new ArrayList<>();
            int classDataOff = u32(classDefsOff + classDefIdx * 32 + 24);
            if (classDataOff == 0) return out;
            int[] pos = {classDataOff};
            int staticFields = readUleb128(pos);
            int instanceFields = readUleb128(pos);
            int directMethods = readUleb128(pos);
            int virtualMethods = readUleb128(pos);
            for (int i = 0; i < staticFields + instanceFields; i++) {
                readUleb128(pos);
                readUleb128(pos);
            }
            for (int group = 0; group < 2; group++) {
                int count = group == 0 ? directMethods : virtualMethods;
                for (int i = 0; i < count; i++) {
                    readUleb128(pos);
                    readUleb128(pos);
                    int codeOff = readUleb128(pos);
                    if (codeOff > 0) out.add(codeOff);
                }
            }
            return out;
        }

        Set<String> collectCallees(int codeOff, String ownerDesc, String expectedProto) {
            Set<String> calls = new LinkedHashSet<>();
            int insnsSize = u32(codeOff + 12);
            int base = codeOff + 16;
            int pc = 0;
            while (pc < insnsSize) {
                int unit = u16(base + pc * 2);
                int op = unit & 0xff;
                if (op == 0x00 && unit != 0) {
                    int skip = payloadUnits(this, base, pc, unit);
                    if (skip <= 0) break;
                    pc += skip;
                    continue;
                }
                int width = OP_WIDTH[op];
                if (width <= 0 || pc + width > insnsSize) break;
                if ((op >= 0x6e && op <= 0x72) || (op >= 0x74 && op <= 0x78)) {
                    int mid = u16(base + (pc + 1) * 2);
                    if (ownerDesc.equals(methodOwner(mid)) && expectedProto.equals(methodProto(mid))) {
                        calls.add(methodName(mid));
                    }
                }
                pc += width;
            }
            return calls;
        }

        boolean methodReferencesString(int codeOff, String needle) {
            int insnsSize = u32(codeOff + 12);
            int base = codeOff + 16;
            int pc = 0;
            while (pc < insnsSize) {
                int unit = u16(base + pc * 2);
                int op = unit & 0xff;
                if (op == 0x00 && unit != 0) {
                    int skip = payloadUnits(this, base, pc, unit);
                    if (skip <= 0) break;
                    pc += skip;
                    continue;
                }
                int width = OP_WIDTH[op];
                if (width <= 0 || pc + width > insnsSize) break;
                if (op == 0x1a && needle.equals(string(u16(base + (pc + 1) * 2)))) return true;
                if (op == 0x1b && needle.equals(string(u32(base + (pc + 1) * 2)))) return true;
                pc += width;
            }
            return false;
        }
    }

    // --- APK fingerprint cache ------------------------------------------------------------------

    /**
     * Resolves the on-disk cache path from {@code ApplicationInfo.dataDir} first so cold-start
     * {@code onPackageReady} works even before {@code ActivityThread.currentApplication()} exists.
     */
    static File cacheFileFor(String dataDir, Context context) {
        if (isNonEmpty(dataDir)) {
            File base = new File(dataDir);
            if (base.isDirectory() || base.mkdirs()) {
                File codeCache = new File(base, "code_cache");
                if (codeCache.isDirectory() || codeCache.mkdirs()) {
                    return new File(codeCache, CACHE_FILE);
                }
                File files = new File(base, "files");
                if (files.isDirectory() || files.mkdirs()) {
                    return new File(files, CACHE_FILE);
                }
            }
        }
        if (context == null) return null;
        try {
            File dir = context.getCodeCacheDir();
            if (dir == null) dir = context.getFilesDir();
            return dir == null ? null : new File(dir, CACHE_FILE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Symbols loadCache(File cacheFile, String expectedFingerprint) {
        if (cacheFile == null || !cacheFile.isFile() || !isNonEmpty(expectedFingerprint)) return null;
        try {
            if (cacheFile.length() > 4096) return null;
            String raw = new String(Files.readAllBytes(cacheFile.toPath()), StandardCharsets.UTF_8);
            String[] lines = raw.split("\n", -1);
            if (lines.length < 8) return null;
            if (!expectedFingerprint.equals(lines[0].trim())) return null;
            Symbols s = new Symbols(
                    emptyToNull(lines[1].trim()),
                    emptyToNull(lines[2].trim()),
                    emptyToNull(lines[3].trim()),
                    emptyToNull(lines[4].trim()),
                    emptyToNull(lines[5].trim()),
                    emptyToNull(lines[6].trim()),
                    emptyToNull(lines[7].trim()));
            return (s.hasDeviceListBinding() || s.hasRouteMethod()) ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void saveCache(File cacheFile, String fp, Symbols s) {
        if (cacheFile == null || !isNonEmpty(fp) || s == null) return;
        String body = fp + "\n"
                + nullToEmpty(s.listenerClass) + "\n"
                + nullToEmpty(s.managerClass) + "\n"
                + nullToEmpty(s.registerMethod) + "\n"
                + nullToEmpty(s.cachedMethod) + "\n"
                + nullToEmpty(s.foundMethod) + "\n"
                + nullToEmpty(s.onFoundMethod) + "\n"
                + nullToEmpty(s.routeMethod) + "\n";
        File parent = cacheFile.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, cacheFile.getName() + "." + System.nanoTime() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (Throwable ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(cacheFile)) {
            tmp.delete();
        }
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry entry) throws IOException {
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    entry.getSize() > 0 && entry.getSize() < 32 * 1024 * 1024 ? (int) entry.getSize() : 65536);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String toDescriptor(String className) {
        return "L" + className.replace('.', '/') + ";";
    }

    private static String fromDescriptor(String desc) {
        if (desc.startsWith("L") && desc.endsWith(";")) {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static boolean isNonEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private ReceiveScreenBinding() { }
}
