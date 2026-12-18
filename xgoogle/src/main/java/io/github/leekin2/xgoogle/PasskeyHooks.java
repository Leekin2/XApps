package io.github.leekin2.xgoogle;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.view.View;
import android.widget.CompoundButton;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.wrap.DexMethod;

/**
 * Passkeys and password managers on the China ROM, through Google Play services:
 * - system: credential requests get Google's hybrid (phone-as-key) service and Google's
 *   account chooser, which the China ROM leaves unset;
 * - Settings: the password manager pickers behave as on the global ROM (IS_INTERNATIONAL_BUILD
 *   while they run), and the provider switches work again on Android 17;
 * - Security: it no longer resets the autofill and credential services to Xiaomi's defaults;
 * - Scanner: FIDO QR codes go to the system instead of Xiaomi's own handler.
 * Ported from Howard20181/HyperPasskey (GPL-3.0) for XGoogle. Google Play services must be enabled.
 */
final class PasskeyHooks {
    static final String SETTINGS = "com.android.settings", SECURITY = "com.miui.securitycenter", SCANNER = "com.xiaomi.scanner";
    private static final String HYBRID = "com.google.android.gms/.auth.api.credentials.credman.service.RemoteService";
    private static final String CHOOSER = "com.google.android.gms/.identitycredentials.ui.CredentialChooserActivity";
    private static volatile ComponentName cachedChooserComponent;
    private static final String CREDENTIALS = "com.android.settings.applications.credentials";

    private static ComponentName chooserComponent() {
        ComponentName component = cachedChooserComponent;
        if (component == null) {
            component = ComponentName.unflattenFromString(CHOOSER);
            cachedChooserComponent = component;
        }
        return component;
    }
    private static final ReentrantLock GLOBAL = new ReentrantLock();

    static boolean handles(String packageName) {
        return SETTINGS.equals(packageName) || SECURITY.equals(packageName) || SCANNER.equals(packageName);
    }

    static void hookSystem(HookInstaller hooks, ClassLoader loader) {
        try {
            Field hybrid = Class.forName("com.android.server.credentials.RequestSession", false, loader).getDeclaredField("mHybridService");
            Class<?> session = hybrid.getDeclaringClass();
            for (String provider : new String[]{"ProviderGetSession", "ProviderCreateSession"}) {
                try { hooks.deoptimizeCallers(Class.forName("com.android.server.credentials." + provider, false, loader), "createNewSession"); }
                catch (ClassNotFoundException ignored) { }
            }
            for (Constructor<?> constructor : session.getDeclaredConstructors()) {
                hooks.install(constructor, chain -> {
                    Object result = chain.proceed();
                    if (FeatureConfig.enabled(FeaturePolicy.PASSKEY)) {
                        try {
                            Object target = chain.getThisObject();
                            if (target != null) FinalFields.set(hybrid, target, HYBRID);
                        } catch (Throwable error) {
                            hooks.error("PASSKEY: failed to set hybrid service on session", error);
                        }
                    }
                    return result;
                });
            }
            hooks.info("PASSKEY: Google hybrid service set for credential requests");
        } catch (Throwable error) {
            hooks.error("PASSKEY: hybrid service left unset", error);
        }
        try {
            hookChooser(hooks);
        } catch (Throwable error) {
            hooks.error("PASSKEY: Google account chooser not offered", error);
        }
    }

    /** IntentFactory.getOemOverrideComponentName(Context, IntentCreationResult.Builder[, int]): offer Google's chooser. */
    private static void hookChooser(HookInstaller hooks) throws ReflectiveOperationException {
        Class<?> factory = Class.forName("android.credentials.selection.IntentFactory");
        Class<?> builder = Class.forName("android.credentials.selection.IntentCreationResult$Builder");
        Class<?> status = Class.forName("android.credentials.selection.IntentCreationResult$OemUiUsageStatus");
        Method setPackage = builder.getMethod("setOemUiPackageName", String.class);
        Method setStatus = builder.getMethod("setOemUiUsageStatus", status);
        setPackage.setAccessible(true);
        setStatus.setAccessible(true);
        @SuppressWarnings({"unchecked", "rawtypes"}) Object success = Enum.valueOf((Class<Enum>) status, "SUCCESS");
        int count = 0;
        for (Method method : factory.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!method.getName().equals("getOemOverrideComponentName") || types.length < 2
                    || types[0] != Context.class || types[1] != builder) continue;
            hooks.install(method, chain -> {
                Object resultBuilder = chain.getArg(1);
                ComponentName chooser = chooserComponent();
                if (!FeatureConfig.enabled(FeaturePolicy.PASSKEY) || !(chain.getArg(0) instanceof Context context)
                        || resultBuilder == null || chooser == null) return chain.proceed();
                if (!usable(context.getPackageManager(), chooser)) return chain.proceed();
                try {
                    setPackage.invoke(resultBuilder, chooser.getPackageName());
                    setStatus.invoke(resultBuilder, success);
                    return chooser;
                } catch (Throwable error) {
                    hooks.error("PASSKEY: failed to set Google account chooser", error);
                    return chain.proceed();
                }
            });
            count++;
        }
        hooks.info("PASSKEY: Google account chooser offered through " + count + " method(s)");
    }

    /** A system-app activity that is exported, enabled, and permitted to run as credential selector. */
    private static boolean usable(PackageManager pm, ComponentName component) {
        if (pm == null || component == null) return false;
        long token = Binder.clearCallingIdentity();
        try {
            ActivityInfo info = pm.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(PackageManager.MATCH_SYSTEM_ONLY));
            int state = pm.getComponentEnabledSetting(component);
            boolean enabled = state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    || (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && info.enabled);
            if (!enabled || !info.exported || info.applicationInfo == null || !info.applicationInfo.enabled) return false;
            // On Android 15 / HyperOS 2, forcing GMS CredentialChooserActivity without the selector
            // permission causes CredentialManagerService to silently drop the Passkey prompt.
            if (android.os.Build.VERSION.SDK_INT < 36) {
                int perm = pm.checkPermission("android.permission.LAUNCH_CREDENTIAL_SELECTOR", component.getPackageName());
                if (perm != PackageManager.PERMISSION_GRANTED) return false;
            }
            return true;
        } catch (Throwable missing) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    static final String CACHE_PREFIX = "v1:";
    private static final String SETTINGS_CACHE = "xgoogle_passkey_settings.cache";
    private static final String SECURITY_CACHE = "xgoogle_passkey_security.cache";

    static void install(HookInstaller hooks, ClassLoader loader, String packageName, String apkPath, String dataDir) {
        try {
            switch (packageName) {
                case SETTINGS -> hookSettings(hooks, loader, apkPath, dataDir);
                case SECURITY -> hookSecurity(hooks, loader, apkPath, dataDir);
                case SCANNER -> hookScanner(hooks, loader);
                default -> { }
            }
        } catch (Throwable error) {
            hooks.error("PASSKEY: " + packageName + " not adjusted", error);
        }
    }

    /** Resolves CN MiuiScanner's FIDO handler method; returns null on Global/EEA builds without MiFiDoBean. */
    static Method resolveScannerFidoOwner(ClassLoader loader) throws NoSuchMethodException {
        if (loader == null) return null;
        try {
            Method method = Class.forName("com.xiaomi.scanner.module.code.utils.bean.MiFiDoBean", false, loader)
                    .getDeclaredMethod("getAppPackageName");
            return method.getReturnType() == String.class ? method : null;
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    private static void hookScanner(HookInstaller hooks, ClassLoader loader) throws Throwable {
        Method owner = resolveScannerFidoOwner(loader);
        if (owner == null) {
            hooks.info("PASSKEY: Scanner has no FIDO handler on this build; stock behavior kept");
            return;
        }
        hooks.deoptimize(owner);
        hooks.install(owner, chain -> FeatureConfig.enabled(FeaturePolicy.PASSKEY) ? "" : chain.proceed());
        hooks.info("PASSKEY: Scanner hands FIDO codes to the system");
    }

    static String cacheKey(String apkPath, long lastModified, long length) {
        return CACHE_PREFIX + BuildConfig.VERSION_NAME + ":" + apkPath + ":" + lastModified + ":" + length;
    }

    static String formatTaggedCache(String key, List<String> entries) {
        StringBuilder sb = new StringBuilder(key);
        for (String entry : entries) sb.append('\n').append(entry);
        return sb.toString();
    }

    /** Returns tagged entries (lines 1..N) if the file starts with expectedKey, else null. */
    static List<String> parseTaggedCache(String content, String expectedKey) {
        if (content == null || expectedKey == null) return null;
        String[] lines = content.split("\n", -1);
        if (lines.length < 1 || !lines[0].equals(expectedKey)) return null;
        List<String> entries = new ArrayList<>(lines.length - 1);
        for (int i = 1; i < lines.length; i++) {
            if (!lines[i].isEmpty()) entries.add(lines[i]);
        }
        return entries;
    }

    private static List<String> readCache(String apkPath, String dataDir, String fileName) {
        if (apkPath == null || apkPath.isEmpty() || dataDir == null || dataDir.isEmpty()) return null;
        File cache = new File(dataDir, fileName);
        if (!cache.isFile() || cache.length() >= 65536) return null;
        File apk = new File(apkPath);
        String key = cacheKey(apkPath, apk.lastModified(), apk.length());
        try {
            String content = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
            return parseTaggedCache(content, key);
        } catch (IOException | RuntimeException stale) {
            return null;
        }
    }

    private static void writeCache(HookInstaller hooks, String apkPath, String dataDir, String fileName, List<String> entries) {
        if (apkPath == null || apkPath.isEmpty() || dataDir == null || dataDir.isEmpty()) return;
        File cache = new File(dataDir, fileName);
        File parent = cache.getParentFile();
        if (parent == null || !parent.isDirectory()) return;
        File apk = new File(apkPath);
        String key = cacheKey(apkPath, apk.lastModified(), apk.length());
        File temporary = null;
        try {
            temporary = File.createTempFile("xgoogle_passkey", ".tmp", parent);
            Files.write(temporary.toPath(), formatTaggedCache(key, entries).getBytes(StandardCharsets.UTF_8));
            Files.move(temporary.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException unwritable) {
            hooks.info("PASSKEY cache not written: " + unwritable);
        } finally {
            if (temporary != null) temporary.delete();
        }
    }

    private static void hookSettings(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) throws Exception {
        Field international = Class.forName("miui.os.Build", false, loader).getDeclaredField("IS_INTERNATIONAL_BUILD");
        international.setAccessible(true);
        List<Method> global = new ArrayList<>();
        addMethod(global, loader, CREDENTIALS + ".DefaultCombinedPicker", "setDefaultKey", String.class);
        addMethod(global, loader, CREDENTIALS + ".DefaultCombinedPreferenceController", "getCombinedProviderInfos",
                Class.forName("android.credentials.CredentialManager"), int.class);
        int switches = 0;
        if (apkPath != null && !apkPath.isEmpty()) {
            List<Method> cachedLeft = null;
            Method cachedCheckChanged = null;
            boolean cacheHit = false;
            List<String> cached = readCache(apkPath, dataDir, SETTINGS_CACHE);
            if (cached != null) {
                try {
                    cachedLeft = new ArrayList<>();
                    for (String entry : cached) {
                        if (entry.startsWith("L:")) {
                            cachedLeft.add(new DexMethod(entry.substring(2)).getMethodInstance(loader));
                        } else if (entry.startsWith("C:")) {
                            cachedCheckChanged = new DexMethod(entry.substring(2)).getMethodInstance(loader);
                        }
                    }
                    cacheHit = true;
                } catch (ReflectiveOperationException | RuntimeException | LinkageError stale) {
                    cachedLeft = null;
                    cachedCheckChanged = null;
                }
            }
            if (cacheHit) {
                global.addAll(cachedLeft);
                if (cachedCheckChanged != null) {
                    try {
                        switches = installProviderSwitchHook(hooks, loader, cachedCheckChanged);
                    } catch (Throwable error) {
                        hooks.error("PASSKEY: cached Settings provider switch hook failed; pickers still adjusted", error);
                    }
                }
            } else {
                try (DexKitBridge bridge = dexKit(apkPath)) {
                    List<String> toCache = new ArrayList<>();
                    String launch = "L" + CREDENTIALS.replace('.', '/') + "/CombinedProviderInfo;->launchSettingsActivityIntent(Landroid/content/Context;Ljava/lang/CharSequence;Ljava/lang/CharSequence;I)";
                    for (MethodData data : bridge.findMethod(FindMethod.create().searchPackages(CREDENTIALS).matcher(MethodMatcher.create()
                            .name("onLeftSideClicked").paramCount(0)
                            .anyOf(MethodMatcher.create().addInvoke(launch + "Z"), MethodMatcher.create().addInvoke(launch + "V"))))) {
                        Method m = data.getMethodInstance(loader);
                        global.add(m);
                        toCache.add("L:" + new DexMethod(m).serialize());
                    }
                    Method onCheckChanged = findProviderSwitchCallback(loader, bridge);
                    if (onCheckChanged != null) {
                        toCache.add("C:" + new DexMethod(onCheckChanged).serialize());
                        try {
                            switches = installProviderSwitchHook(hooks, loader, onCheckChanged);
                        } catch (Throwable error) {
                            hooks.error("PASSKEY: Settings provider switch hook failed; pickers still adjusted", error);
                        }
                    }
                    if (!toCache.isEmpty()) {
                        writeCache(hooks, apkPath, dataDir, SETTINGS_CACHE, toCache);
                    }
                } catch (Throwable error) {
                    hooks.error("PASSKEY: Settings provider list search failed; the pickers are still adjusted", error);
                }
            }
        }
        for (Method method : global) {
            hooks.deoptimize(method);
            hooks.install(method, chain -> {
                if (!FeatureConfig.enabled(FeaturePolicy.PASSKEY)) return chain.proceed();
                return asGlobal(international, chain);
            });
        }
        hooks.info("PASSKEY: Settings pickers as on the global ROM (" + global.size() + " methods), " + switches + " switch fix(es)");
    }

    /** Runs the call with IS_INTERNATIONAL_BUILD true; nested and parallel calls share one change. */
    private static Object asGlobal(Field international, io.github.libxposed.api.XposedInterface.Chain chain) throws Throwable {
        GLOBAL.lock();
        try {
            boolean outer = GLOBAL.getHoldCount() == 1, changed = false;
            // If the flag cannot be written the picker still runs, only as on the China ROM.
            if (outer && !international.getBoolean(null)) {
                try { FinalFields.set(international, null, true); changed = true; }
                catch (ReflectiveOperationException | RuntimeException refused) { }
            }
            try {
                return chain.proceed();
            } finally {
                if (changed) {
                    try { FinalFields.set(international, null, false); }
                    catch (ReflectiveOperationException | RuntimeException ignored) { }
                }
            }
        } finally {
            GLOBAL.unlock();
        }
    }

    /**
     * Android 17 Settings: HyperOS's layout leaves CombiPreference without its switch view, so the
     * provider switches neither show their state nor react. Bind the switch and send its clicks to
     * the controller's onCheckChanged.
     */
    private static Method findProviderSwitchCallback(ClassLoader loader, DexKitBridge bridge) throws Exception {
        Class<?> combi;
        try {
            combi = Class.forName(CREDENTIALS + ".CredentialManagerPreferenceController$CombiPreference", false, loader);
        } catch (ClassNotFoundException olderSettings) {
            return null;
        }
        String controller = "L" + CREDENTIALS.replace('.', '/') + "/CredentialManagerPreferenceController;->";
        List<MethodData> found = bridge.findMethod(FindMethod.create().searchPackages(CREDENTIALS).matcher(MethodMatcher.create()
                .name("onCheckChanged").paramTypes(combi.getName(), "boolean")
                .anyOf(MethodMatcher.create().addInvoke(controller + "togglePackageNameEnabled(Ljava/lang/String;)Z"),
                        MethodMatcher.create().addInvoke(controller + "togglePackageNameDisabled(Ljava/lang/String;)V"))));
        if (found.isEmpty()) return null;
        return found.get(0).getMethodInstance(loader);
    }

    private static int installProviderSwitchHook(HookInstaller hooks, ClassLoader loader, Method onCheckChanged) throws Exception {
        Class<?> combi;
        try {
            combi = Class.forName(CREDENTIALS + ".CredentialManagerPreferenceController$CombiPreference", false, loader);
        } catch (ClassNotFoundException olderSettings) {
            return 0;
        }
        onCheckChanged.setAccessible(true);
        Field checked = field(combi, "mChecked"), listener = field(combi, "mOnClickListener"), switchView = field(combi, "mSwitch");
        Method describe = combi.getDeclaredMethod("maybeUpdateContentDescription");
        describe.setAccessible(true);
        Field itemView = field(Class.forName("androidx.recyclerview.widget.RecyclerView$ViewHolder", false, loader), "itemView");
        int widgetId = Class.forName("com.android.settingslib.R$id", false, loader).getDeclaredField("switchWidget").getInt(null);
        Method bind = combi.getDeclaredMethod("onBindViewHolder", Class.forName("androidx.preference.PreferenceViewHolder", false, loader));
        hooks.install(bind, chain -> {
            Object result = chain.proceed();
            try {
                Object preference = chain.getThisObject();
                Object holder = chain.getArg(0);
                if (!FeatureConfig.enabled(FeaturePolicy.PASSKEY) || preference == null || holder == null
                        || !(itemView.get(holder) instanceof View row)
                        || !(row.findViewById(widgetId) instanceof CompoundButton button)) return result;
                // Always rebind state and listener on every onBindViewHolder because RecyclerView
                // recycles CompoundButton instances across different CombiPreference items.
                button.setChecked(checked.getBoolean(preference));
                button.setOnClickListener(view -> {
                    try {
                        Object click = listener.get(preference);
                        if (click == null) return;
                        if (!Boolean.TRUE.equals(onCheckChanged.invoke(click, preference, button.isChecked()))) {
                            checked.setBoolean(preference, false);
                            button.setChecked(false);
                        }
                    } catch (Throwable error) {
                        hooks.error("PASSKEY: provider switch failed", error);
                    }
                });
                switchView.set(preference, button);
                describe.invoke(preference);
            } catch (Throwable error) {
                hooks.error("PASSKEY: provider switch bind failed", error);
            }
            return result;
        });
        return 1;
    }

    /**
     * Security sets autofill_service, credential_service and credential_service_primary to
     * Xiaomi's defaults at start; skip those two setters so the user's choice stays.
     */
    private static void hookSecurity(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) throws Exception {
        if (apkPath == null || apkPath.isEmpty()) return;
        List<Method> helpers = null;
        List<Method> targets = null;
        List<String> cached = readCache(apkPath, dataDir, SECURITY_CACHE);
        if (cached != null) {
            try {
                helpers = new ArrayList<>();
                targets = new ArrayList<>();
                for (String entry : cached) {
                    if (entry.startsWith("H:")) {
                        helpers.add(new DexMethod(entry.substring(2)).getMethodInstance(loader));
                    } else if (entry.startsWith("T:")) {
                        targets.add(new DexMethod(entry.substring(2)).getMethodInstance(loader));
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError stale) {
                helpers = null;
                targets = null;
            }
        }
        if (helpers == null || targets == null) {
            helpers = new ArrayList<>();
            targets = new ArrayList<>();
            List<String> toCache = new ArrayList<>();
            try (DexKitBridge bridge = dexKit(apkPath)) {
                List<ClassData> classes = new ArrayList<>();
                for (String name : new String[]{"Lcom/miui/securitycenter/Application;", "Lcom/miui/securitycenter/service/CacheService;"}) {
                    ClassData data = bridge.getClassData(name);
                    if (data != null) classes.add(data);
                }
                if (classes.isEmpty()) return;
                String put = "Landroid/provider/Settings$Secure;->putString(Landroid/content/ContentResolver;Ljava/lang/String;Ljava/lang/String;)Z";
                String[][] setters = {
                        {"Landroid/content/res/Resources;->getString(I)Ljava/lang/String;", "autofill_service"},
                        {"Landroid/content/res/Resources;->getStringArray(I)[Ljava/lang/String;", "credential_service", "credential_service_primary"}};
                for (String[] setter : setters) {
                    List<MethodData> helper = bridge.findMethod(FindMethod.create().searchInClass(classes).matcher(MethodMatcher.create()
                            .anyOf(MethodMatcher.create().paramTypes(Context.class, String.class, int.class),
                                    MethodMatcher.create().paramTypes(String.class, int.class))
                            .addInvoke(setter[0]).addInvoke(put)));
                    if (helper.size() != 1) continue;
                    Method helperMethod = helper.get(0).getMethodInstance(loader);
                    helpers.add(helperMethod);
                    toCache.add("H:" + new DexMethod(helperMethod).serialize());
                    MethodMatcher caller = MethodMatcher.create().addInvoke(helper.get(0).getDescriptor());
                    if (setter.length == 2) caller.addEqString(setter[1]); else caller.usingEqStrings(setter[1], setter[2]);
                    for (MethodData data : bridge.findMethod(FindMethod.create().searchInClass(classes).matcher(caller))) {
                        Method target = data.getMethodInstance(loader);
                        targets.add(target);
                        toCache.add("T:" + new DexMethod(target).serialize());
                    }
                }
            }
            if (!toCache.isEmpty()) {
                writeCache(hooks, apkPath, dataDir, SECURITY_CACHE, toCache);
            }
        }
        for (Method helper : helpers) {
            hooks.deoptimize(helper);
        }
        int skipped = 0;
        for (Method target : targets) {
            Object skippedValue = defaultReturn(target.getReturnType());
            boolean isStatic = Modifier.isStatic(target.getModifiers());
            Class<?> owner = target.getDeclaringClass();
            hooks.install(target, chain -> {
                if (!FeatureConfig.enabled(FeaturePolicy.PASSKEY)) return chain.proceed();
                if (isStatic) {
                    try { Class.forName(owner.getName(), true, owner.getClassLoader()); }
                    catch (Throwable ignored) { }
                }
                return skippedValue;
            });
            skipped++;
        }
        hooks.info("PASSKEY: Security keeps the chosen password manager (" + skipped + " setter(s) skipped)");
    }

    private static Object defaultReturn(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == char.class) return '\0';
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    private static DexKitBridge dexKit(String apkPath) {
        if (apkPath == null || apkPath.isEmpty()) throw new IllegalArgumentException("APK path unavailable");
        AppDexTargets.loadNative();
        return DexKitBridge.create(apkPath);
    }

    private static void addMethod(List<Method> into, ClassLoader loader, String type, String name, Class<?>... parameters) {
        try { into.add(Class.forName(type, false, loader).getDeclaredMethod(name, parameters)); }
        catch (ReflectiveOperationException absent) { }
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private PasskeyHooks() { }
}
