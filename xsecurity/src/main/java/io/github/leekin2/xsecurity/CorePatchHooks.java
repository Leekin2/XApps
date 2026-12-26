package io.github.leekin2.xsecurity;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Optional PackageManager installation policies. Target names were cross-checked
 * against AOSP and Core Patch N-1.0; this is an independent libxposed-102 adapter.
 * Never changes MessageDigest/TLS checks outside package-install verification.
 */
final class CorePatchHooks {
    static final String[] FEATURES = Features.CORE_PATCH;
    static final int INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK = 0x01000000;
    private static final String INSTALL_PACKAGE_HELPER = "com.android.server.pm.InstallPackageHelper";
    private static final String INSTALL_REQUEST = "com.android.server.pm.InstallRequest";
    private static final StackWalker STACK_WALKER = StackWalker.getInstance();
    private final Hooks hooks;
    private final ClassLoader loader;
    private final Set<Method> hookedMethods = new HashSet<>();
    private static final ThreadLocal<Boolean> ORIGINAL_SIGNING = new ThreadLocal<>();
    private interface Step { void run() throws Throwable; }
    private interface OptionalStep { boolean run() throws Throwable; }
    interface OriginalStep { Object run() throws Throwable; }

    CorePatchHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        if (Features.enabled(Features.CP_SYSTEM_UI_UID)) step("SystemUI existing UID", () ->
                new SystemUiUidHooks(hooks, loader).install());
        if (Features.enabled(Features.CP_PERSISTENT)) step("persistent app updates", () ->
                new PersistentUpdateHooks(hooks, loader).install());
        if (Features.enabled(Features.CP_VERIFY) || Features.enabled(Features.CP_PREVIOUS)) new ApkIntegrityHooks(hooks, loader).install();
        if (Features.enabled(Features.CP_DOWNGRADE)) {
            step("downgrade", () ->
                    constant("com.android.server.pm.PackageManagerServiceUtils", "checkDowngrade", void.class, null));
            optionalStep("low target SDK install", this::lowTargetSdkInstall);
        }
        if (Features.enabled(Features.CP_VERIFY)) {
            step("package signature verification", () -> constant("com.android.server.pm.PackageManagerServiceUtils", "verifySignatures", boolean.class, false));
            step("minimum signature scheme", () -> constant("com.android.server.pm.ScanPackageUtils", "assertMinSignatureSchemeIsValid", void.class, null));
            step("target SDK signature scheme", () -> constant("android.util.apk.ApkSignatureVerifier", "getMinimumSignatureSchemeVersionForTargetSdk", int.class, 0));
            step("JAR verification", this::jarVerification);
            step("APK verity verification", this::verityVerification);
            step("package-install digest equality", this::digestEquality);
        }
        if (Features.enabled(Features.CP_ARSC)) step("resources.arsc", () -> constant("android.content.res.AssetManager", "containsAllocatedTable", boolean.class, false));
        if (Features.enabled(Features.CP_DIGEST)) {
            step("signer capabilities", this::signingCapabilities);
            step("upgrade keysets", this::upgradeKeysets);
        }
        if (Features.enabled(Features.CP_EXACT)) step("exact signer matching", () -> {
            Class<?> details = loader.loadClass("android.content.pm.SigningDetails");
            Method exact = details.getDeclaredMethod("signaturesMatchExactly", details);
            installOnce(exact, chain -> {
                Object res = chain.proceed();
                return Boolean.TRUE.equals(res) ? res : (inSignatureVerifyFlow(false) ? true : res);
            });
        });
        if (Features.enabled(Features.CP_PREVIOUS)) step("previous-package permissions", this::previousPackage);
        if (Features.enabled(Features.CP_HIDDEN)) step("system hidden APIs", this::hiddenApis);
        if (Features.enabled(Features.CP_SHARED) && Features.enabled(Features.CP_DIGEST)) step("shared UID", this::sharedUid);
        else if (Features.enabled(Features.CP_SHARED)) hooks.info("Core Patch shared UID requires signer-capability option; stock behaviour kept");
        if (Features.enabled(Features.CP_SHARED) && Features.enabled(Features.CP_DIGEST)) step("shared UID member state", () -> new SharedUidStateHooks(hooks, loader).install());
        if (Features.enabled(Features.CP_AGENT)) step("verification agent", this::verificationAgent);
        // Nothing OS's blocklist only exists on Nothing phones; elsewhere there is nothing to do.
        if (Features.enabled(Features.CP_BLOCK) && classExists("com.nothing.server.ex.NtConfigListServiceImpl")) step("Nothing OS blocklist", () -> {
            constant("com.nothing.server.ex.NtConfigListServiceImpl", "isInstallingAppForbidden", boolean.class, false);
            constant("com.nothing.server.ex.NtConfigListServiceImpl", "isStartingAppForbidden", boolean.class, false);
        });
        if (Features.enabled(Features.CP_APK_PROTECTION_REMOVE)) {
            step("APK protection remove (verifier)", this::apkProtectionRemove);
        }
        if (Features.enabled(Features.CP_DISABLE_SIG_VERIFY)) {
            step("HyperOS & APK signature verification bypass", this::disableApkSignatureVerification);
        }
    }

    private void step(String name, Step step) {
        try { step.run(); hooks.info("Core Patch " + name + " ready"); }
        catch (Throwable t) { hooks.error("Core Patch " + name + " unavailable; stock behaviour kept for missing targets", t); }
    }

    private void optionalStep(String name, OptionalStep step) {
        try {
            if (step.run()) hooks.info("Core Patch " + name + " ready");
        } catch (Throwable t) {
            hooks.info("Core Patch " + name + " unavailable (" + t.getClass().getSimpleName() + "); stock behaviour kept");
        }
    }

    private boolean lowTargetSdkInstall() {
        Class<?> helper = loadClassIfPresent(INSTALL_PACKAGE_HELPER);
        Class<?> requestCls = loadClassIfPresent(INSTALL_REQUEST);
        if (helper == null || requestCls == null) {
            hooks.info("Core Patch low target SDK install: InstallPackageHelper or InstallRequest absent; stock behaviour kept");
            return false;
        }
        java.util.List<Method> targets = resolvePreparePackageMethods(helper, requestCls);
        if (targets.isEmpty()) {
            hooks.info("Core Patch low target SDK install: preparePackage/preparePackageLI absent; stock behaviour kept");
            return false;
        }
        Field installArgsField = findInstanceField(requestCls, "mInstallArgs");
        if (installArgsField == null) {
            hooks.info("Core Patch low target SDK install: InstallRequest.mInstallArgs absent; stock behaviour kept");
            return false;
        }
        Field installFlagsField = findIntInstanceField(installArgsField.getType(), "mInstallFlags");
        for (Method method : targets) {
            installOnce(method, chain -> {
                try {
                    if (!chain.getArgs().isEmpty()) {
                        addLowTargetSdkBypassFlag(chain.getArg(0), installArgsField, installFlagsField);
                    }
                } catch (Throwable ignored) { }
                return chain.proceed();
            });
        }
        return true;
    }

    static int withLowTargetSdkBypassFlag(int flags) {
        return flags | INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK;
    }

    static java.util.List<Method> resolvePreparePackageMethods(Class<?> helper, Class<?> requestCls) {
        if (helper == null || requestCls == null) return java.util.List.of();
        java.util.List<Method> found = new java.util.ArrayList<>(2);
        for (String name : new String[]{"preparePackageLI", "preparePackage"}) {
            for (Method m : helper.getDeclaredMethods()) {
                if (name.equals(m.getName())
                        && !java.lang.reflect.Modifier.isStatic(m.getModifiers())
                        && m.getParameterCount() == 1
                        && m.getParameterTypes()[0] == requestCls) {
                    found.add(m);
                }
            }
        }
        return found;
    }

    static Field findInstanceField(Class<?> owner, String name) {
        for (Class<?> cur = owner; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    static Field findIntInstanceField(Class<?> owner, String name) {
        Field f = findInstanceField(owner, name);
        return (f != null && f.getType() == int.class) ? f : null;
    }

    static boolean addLowTargetSdkBypassFlag(Object installRequest, Field installArgsField, Field installFlagsField)
            throws IllegalAccessException {
        if (installRequest == null || installArgsField == null) return false;
        Object installArgs = installArgsField.get(installRequest);
        if (installArgs == null) return false;
        Field flagsField = installFlagsField != null
                ? installFlagsField
                : findIntInstanceField(installArgs.getClass(), "mInstallFlags");
        if (flagsField == null) return false;
        int current = flagsField.getInt(installArgs);
        int updated = withLowTargetSdkBypassFlag(current);
        if (updated != current) {
            flagsField.setInt(installArgs, updated);
        }
        return true;
    }

    private Class<?> loadClassIfPresent(String name) {
        try { return loader.loadClass(name); } catch (Throwable t) { return null; }
    }

    private void constant(String owner, String name, Class<?> result, Object value) throws ReflectiveOperationException {
        int count = 0;
        for (Method method : loader.loadClass(owner).getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getReturnType() == result) {
                if (hookedMethods.add(method)) hooks.constant(method, value);
                count++;
            }
        }
        if (count == 0) throw new NoSuchMethodException(owner + "." + name + ":" + result.getName());
    }

    private void installOnce(Method method, XposedInterface.Hooker interceptor) {
        if (hookedMethods.add(method)) hooks.install(method, interceptor);
    }

    private void methods(String owner, String name, Class<?> result, XposedInterface.Hooker interceptor) throws ReflectiveOperationException {
        int count = 0;
        for (Method method : loader.loadClass(owner).getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getReturnType() == result) {
                installOnce(method, interceptor);
                count++;
            }
        }
        if (count == 0) throw new NoSuchMethodException(owner + "." + name + ":" + result.getName());
    }

    private void signingCapabilities() throws ReflectiveOperationException {
        Class<?> details = loader.loadClass("android.content.pm.SigningDetails");
        int count = 0;
        for (String name : new String[]{"checkCapability", "checkCapabilityRecover"}) {
            try {
                Method method = details.getDeclaredMethod(name, details, int.class);
                if (method.getReturnType() != boolean.class) continue;
                installOnce(method, chain -> {
                    int flags = (Integer) chain.getArg(1);
                    // Preserve permission and authentication capabilities, including combined flags.
                    if ((flags & (4 | 16)) != 0 || !inInstallFlow()) return chain.proceed();
                    return true;
                });
                count++;
            } catch (NoSuchMethodException missing) { hooks.info("Core Patch optional signer target missing: " + name); }
        }
        if (count == 0) throw new NoSuchMethodException("SigningDetails capability targets");
    }

    private void upgradeKeysets() throws ReflectiveOperationException {
        XposedInterface.Hooker allowDuringInstall = chain -> inInstallFlow() ? true : chain.proceed();
        methods("com.android.server.pm.KeySetManagerService", "shouldCheckUpgradeKeySetLocked", boolean.class, allowDuringInstall);
        methods("com.android.server.pm.KeySetManagerService", "checkUpgradeKeySetLocked", boolean.class, allowDuringInstall);
    }

    private void digestEquality() throws ReflectiveOperationException {
        Method method = java.security.MessageDigest.class.getDeclaredMethod("isEqual", byte[].class, byte[].class);
        installOnce(method, chain -> {
            Object res = chain.proceed();
            return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
        });
    }

    private void jarVerification() throws ReflectiveOperationException {
        XposedInterface.Hooker allowDuringInstall = chain -> {
            Object res = chain.proceed();
            return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
        };
        methods("android.util.jar.StrictJarVerifier", "verifyMessageDigest", boolean.class, allowDuringInstall);
        methods("android.util.jar.StrictJarVerifier", "verify", boolean.class, allowDuringInstall);
    }

    private void verityVerification() throws ReflectiveOperationException {
        methods("android.util.apk.ApkSigningBlockUtils", "parseVerityDigestAndVerifySourceLength", byte[].class, chain -> {
            Object value = chain.getArg(0);
            if (!(value instanceof byte[] bytes) || bytes.length < 32) return chain.proceed();
            return Arrays.copyOf(bytes, 32);
        });
        constant("android.util.apk.ApkSigningBlockUtils", "verifyIntegrityForVerityBasedAlgorithm", void.class, null);
    }

    private void previousPackage() throws ReflectiveOperationException {
        methods("com.android.server.pm.InstallPackageHelper", "doesSignatureMatchForPermissions", boolean.class, chain -> {
            Object original = chain.proceed();
            if (!Boolean.FALSE.equals(original) || !Features.enabled(Features.CP_DIGEST) || chain.getArgs().size() < 2) return original;
            Object name = chain.getArg(0), pkg = chain.getArg(1);
            if (!(name instanceof String) || pkg == null) return original;
            return name.equals(pkg.getClass().getMethod("getPackageName").invoke(pkg)) ? true : original;
        });
    }

    @android.annotation.SuppressLint("SoonBlockedPrivateApi") // Runs inside LSPosed's system_server, outside app hidden-API enforcement.
    private void hiddenApis() throws ReflectiveOperationException {
        Class<?> info = loader.loadClass("android.content.pm.ApplicationInfo");
        Field flags = info.getField("flags");
        Method method = info.getDeclaredMethod("isPackageWhitelistedForHiddenApis");
        if (method.getReturnType() != boolean.class) throw new NoSuchMethodException("ApplicationInfo hidden API check result");
        hooks.install(method, chain -> {
            Object self = chain.getThisObject();
            return self != null && (flags.getInt(self) & (1 | 128)) != 0 ? true : chain.proceed();
        });
    }

    private void sharedUid() throws ReflectiveOperationException {
        if (!Features.enabled(Features.CP_DIGEST)) {
            hooks.info("Core Patch shared UID requires signer-capability option; stock behaviour kept");
            return;
        }
        Class<?> details = loader.loadClass("android.content.pm.SigningDetails");
        Method ancestor = details.getDeclaredMethod("hasCommonAncestor", details);
        installOnce(ancestor, chain -> {
            Object res = chain.proceed();
            return Boolean.TRUE.equals(res) ? res : (inSignatureVerifyFlow(true) ? true : res);
        });
        constant("com.android.server.pm.PackageManagerServiceUtils", "canJoinSharedUserId", boolean.class, true);
        Class<?> reconcile = loader.loadClass("com.android.server.pm.ReconcilePackageUtils");
        try {
            Field allow = reconcile.getDeclaredField("ALLOW_NON_PRELOADS_SYSTEM_SHAREDUIDS");
            allow.setAccessible(true);
            if (java.lang.reflect.Modifier.isFinal(allow.getModifiers())) {
                hooks.info("Core Patch shared UID: immutable preload policy retained; signer/member hooks remain active");
            } else {
                allow.setBoolean(null, true);
            }
        } catch (NoSuchFieldException absent) { hooks.info("Core Patch shared UID preload flag not present on this ROM"); }
        for (Method method : reconcile.getDeclaredMethods()) {
            if (method.getName().equals("reconcilePackages")) hooks.deoptimize(method);
        }
    }

    private void verificationAgent() throws ReflectiveOperationException {
        Class<?> session = loader.loadClass("com.android.server.pm.VerifyingSession");
        Field flags = session.getDeclaredField("mInstallFlags");
        flags.setAccessible(true);
        methods(session.getName(), "handleStartVerify", void.class, chain -> {
            Object self = chain.getThisObject();
            flags.setInt(self, flags.getInt(self) | 0x00080000);
            return chain.proceed();
        });
        constant(session.getName(), "isAdbVerificationEnabled", boolean.class, false);
    }

    /**
     * ApkProtectionRemove (vc54) equivalent as runtime system_server hooks:
     * skips full APK v2/v3/v4 signature verification during install and relaxes scheme/compat checks.
     */
    private void apkProtectionRemove() throws ReflectiveOperationException {
        Class<?> verifier = loader.loadClass("android.util.apk.ApkSignatureVerifier");
        int count = 0;
        for (Method m : verifier.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("verifySignaturesInternal".equals(m.getName()) && p.length >= 4 && p[3] == boolean.class) {
                installOnce(m, chain -> {
                    Object[] args = chain.getArgs().toArray();
                    args[3] = false;
                    return chain.proceed(args);
                });
                count++;
            } else if ("getMinimumSignatureSchemeVersionForTargetSdk".equals(m.getName()) && m.getReturnType() == int.class) {
                installOnce(m, chain -> 1);
                count++;
            }
        }
        try { constant("com.android.server.pm.ScanPackageUtils", "assertMinSignatureSchemeIsValid", void.class, null); count++; }
        catch (Throwable ignored) { }
        for (String name : new String[]{"matchSignaturesCompat", "matchSignaturesRecover"}) {
            try { constant("com.android.server.pm.PackageManagerServiceUtils", name, boolean.class, true); count++; }
            catch (Throwable ignored) { }
        }
        if (count == 0) throw new NoSuchMethodException("ApkProtectionRemove targets");
    }

    /**
     * DisableApkSignatureVerification (vc16) equivalent as runtime system_server hooks:
     * covers HyperOS miui-services PackageManagerServiceImpl (verifyIsolationViolation / canBeUpdate),
     * StrictJarVerifier rollback enforcement, install-scoped Signature.verify / SigningDetails, and
     * PackageManagerServiceUtils / VerifyingSession / KeySetManagerService checks.
     */
    private void disableApkSignatureVerification() throws ReflectiveOperationException {
        int count = 0;
        // HyperOS miui-services.jar system-app update / isolation checks
        if (classExists("com.android.server.pm.PackageManagerServiceImpl")) {
            for (String name : new String[]{"verifyIsolationViolation", "canBeUpdate"}) {
                try { constant("com.android.server.pm.PackageManagerServiceImpl", name, void.class, null); count++; }
                catch (Throwable ignored) { }
            }
        }
        // PackageManagerServiceUtils & VerifyingSession & KeySetManagerService
        try { constant("com.android.server.pm.PackageManagerServiceUtils", "checkDowngrade", void.class, null); count++; }
        catch (Throwable ignored) { }
        for (String name : new String[]{"matchSignaturesCompat", "matchSignaturesRecover", "matchSignatureInSystem"}) {
            try { constant("com.android.server.pm.PackageManagerServiceUtils", name, boolean.class, true); count++; }
            catch (Throwable ignored) { }
        }
        try { constant("com.android.server.pm.PackageManagerServiceUtils", "verifySignatures", boolean.class, false); count++; }
        catch (Throwable ignored) { }
        try {
            methods("com.android.server.pm.KeySetManagerService", "checkUpgradeKeySetLocked", boolean.class,
                    chain -> {
                        Object res = chain.proceed();
                        return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
                    });
            count++;
        } catch (Throwable ignored) { }
        try { constant("com.android.server.pm.VerifyingSession", "isVerificationEnabled", boolean.class, false); count++; }
        catch (Throwable ignored) { }
        try { constant("android.content.res.AssetManager", "containsAllocatedTable", boolean.class, false); count++; }
        catch (Throwable ignored) { }
        try { constant("android.util.apk.ApkSignatureVerifier", "getMinimumSignatureSchemeVersionForTargetSdk", int.class, 1); count++; }
        catch (Throwable ignored) { }
        // StrictJarVerifier rollback enforcement & digest check (install flow only)
        try {
            Class<?> sjv = loader.loadClass("android.util.jar.StrictJarVerifier");
            for (java.lang.reflect.Constructor<?> c : sjv.getDeclaredConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 4 && p[3] == boolean.class) {
                    hooks.install(c, chain -> {
                        if (!inInstallFlow()) return chain.proceed();
                        Object[] args = chain.getArgs().toArray();
                        args[3] = false;
                        return chain.proceed(args);
                    });
                    count++;
                }
            }
            methods(sjv.getName(), "verifyMessageDigest", boolean.class, chain -> {
                Object res = chain.proceed();
                return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
            });
            count++;
        } catch (Throwable ignored) { }
        // Install-flow-scoped crypto & SigningDetails bypass (never affects TLS/network outside install flow;
        // fast-paths valid checks before calling inInstallFlow() so normal system_server traffic pays zero stack-walk cost)
        try {
            Method sigVerify = java.security.Signature.class.getDeclaredMethod("verify", byte[].class);
            installOnce(sigVerify, chain -> {
                Object res = chain.proceed();
                return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
            });
            count++;
        } catch (Throwable ignored) { }
        try {
            Method digestEq = java.security.MessageDigest.class.getDeclaredMethod("isEqual", byte[].class, byte[].class);
            installOnce(digestEq, chain -> {
                Object res = chain.proceed();
                return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
            });
            count++;
        } catch (Throwable ignored) { }
        try {
            Class<?> details = loader.loadClass("android.content.pm.SigningDetails");
            for (Method m : details.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class) continue;
                String n = m.getName();
                if ("checkCapability".equals(n) || "checkCapabilityRecover".equals(n)) {
                    boolean hasFlags = m.getParameterCount() >= 2 && m.getParameterTypes()[1] == int.class;
                    installOnce(m, chain -> {
                        if (hasFlags) {
                            int flags = (Integer) chain.getArg(1);
                            // Preserve CertCapabilities.PERMISSION (4) and CertCapabilities.AUTH (16).
                            if ((flags & (4 | 16)) != 0) return chain.proceed();
                        }
                        Object res = chain.proceed();
                        return Boolean.TRUE.equals(res) ? res : (inInstallFlow() ? true : res);
                    });
                    count++;
                } else if ("hasCommonAncestor".equals(n) || "signaturesMatchExactly".equals(n)) {
                    boolean isAncestor = "hasCommonAncestor".equals(n);
                    installOnce(m, chain -> {
                        Object res = chain.proceed();
                        if (Boolean.TRUE.equals(res)) return res;
                        boolean allowShared = isAncestor && Features.enabled(Features.CP_SHARED) && Features.enabled(Features.CP_DIGEST);
                        return inSignatureVerifyFlow(allowShared) ? true : res;
                    });
                    count++;
                }
            }
        } catch (Throwable ignored) { }
        if (count == 0) throw new NoSuchMethodException("DisableApkSignatureVerification targets");
    }

    static boolean isInstallFrame(String className) {
        return className != null && (className.equals("com.android.server.pm.InstallPackageHelper")
                || className.equals("com.android.server.pm.PackageManagerServiceUtils")
                || className.equals("com.android.server.pm.ReconcilePackageUtils")
                || className.equals("com.android.server.pm.ScanPackageUtils")
                || className.equals("com.android.server.pm.PackageInstallerSession")
                || className.startsWith("android.util.apk."));
    }

    static boolean isSignatureVerifyAllowed(Iterable<String[]> classAndMethods, boolean allowSharedUid) {
        boolean matchedFlow = false;
        for (String[] frame : classAndMethods) {
            if (frame == null || frame.length < 2) continue;
            String cls = frame[0];
            String method = frame[1];
            if (cls == null) continue;
            if (cls.startsWith("com.android.server.pm.permission.")
                    || cls.startsWith("com.android.server.permission.")
                    || "doesSignatureMatchForPermissions".equals(method)
                    || "canGrantSignaturePermission".equals(method)) {
                return false;
            }
            if (!allowSharedUid && ("com.android.server.pm.SharedUserSetting".equals(cls)
                    || "canJoinSharedUserId".equals(method))) {
                return false;
            }
            if (cls.equals("com.android.server.pm.InstallPackageHelper")
                    || cls.equals("com.android.server.pm.PackageManagerServiceUtils")
                    || cls.equals("com.android.server.pm.ReconcilePackageUtils")
                    || cls.equals("com.android.server.pm.ScanPackageUtils")
                    || cls.startsWith("android.util.apk.")) {
                matchedFlow = true;
            }
        }
        return matchedFlow;
    }

    static boolean inInstallFlow() {
        if (Boolean.TRUE.equals(ORIGINAL_SIGNING.get())) return false;
        return STACK_WALKER.walk(frames -> frames.anyMatch(frame -> isInstallFrame(frame.getClassName())));
    }

    /**
     * Scopes SigningDetails ancestor/exact checks strictly to package-install signature
     * verification, never granting signature permissions or bypassing sharedUserId gates.
     */
    private static boolean inSignatureVerifyFlow(boolean allowSharedUid) {
        if (Boolean.TRUE.equals(ORIGINAL_SIGNING.get())) return false;
        return STACK_WALKER.walk(frames -> {
            boolean matchedFlow = false;
            for (StackWalker.StackFrame frame : (Iterable<StackWalker.StackFrame>) frames::iterator) {
                String cls = frame.getClassName();
                String method = frame.getMethodName();
                if (cls.startsWith("com.android.server.pm.permission.")
                        || cls.startsWith("com.android.server.permission.")
                        || "doesSignatureMatchForPermissions".equals(method)
                        || "canGrantSignaturePermission".equals(method)) {
                    return false;
                }
                if (!allowSharedUid && ("com.android.server.pm.SharedUserSetting".equals(cls)
                        || "canJoinSharedUserId".equals(method))) {
                    return false;
                }
                if (cls.equals("com.android.server.pm.InstallPackageHelper")
                        || cls.equals("com.android.server.pm.PackageManagerServiceUtils")
                        || cls.equals("com.android.server.pm.ReconcilePackageUtils")
                        || cls.equals("com.android.server.pm.ScanPackageUtils")
                        || cls.startsWith("android.util.apk.")) {
                    matchedFlow = true;
                }
            }
            return matchedFlow;
        });
    }

    static Object originalSigning(OriginalStep step) throws Throwable {
        Boolean previous = ORIGINAL_SIGNING.get();
        ORIGINAL_SIGNING.set(true);
        try { return step.run(); }
        finally {
            if (previous == null) ORIGINAL_SIGNING.remove();
            else ORIGINAL_SIGNING.set(previous);
        }
    }

    private boolean classExists(String name) {
        try { loader.loadClass(name); return true; } catch (Throwable t) { return false; }
    }
}
