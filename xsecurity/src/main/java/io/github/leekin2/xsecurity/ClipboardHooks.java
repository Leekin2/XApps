package io.github.leekin2.xsecurity;

import java.lang.reflect.Method;
import java.util.Set;

/**
 * Background clipboard access for apps the user picked. Android only lets the focused app (or the
 * default keyboard) read the clipboard; this lets the packages on the user's own list read it too.
 * Every other app keeps the stock rule. The list is read on each check, so edits apply at once.
 *
 * Ported from HyperCeiler (AGPL-3.0) rule systemframework/others/ClipboardWhitelist, rewritten
 * against this module's hook API. See NOTICE.
 */
final class ClipboardHooks {
    private static final String MMS_PACKAGE = "com.android.mms";
    private final Hooks hooks;
    private final ClassLoader loader;

    ClipboardHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        try { hookAccess(); hooks.info("clipboard whitelist ready"); }
        catch (Throwable t) { hooks.error("clipboard whitelist unavailable; stock rule kept", t); }
    }

    private void hookAccess() throws ReflectiveOperationException {
        Class<?> service = loader.loadClass("com.android.server.clipboard.ClipboardService");
        int hooked = 0;
        for (Method method : service.getDeclaredMethods()) {
            if (!method.getName().equals("clipboardAccessAllowed") || method.getReturnType() != boolean.class) continue;
            int pkgIndex = -1;
            Class<?>[] params = method.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (params[i] == String.class) { pkgIndex = i; break; }
            }
            if (pkgIndex < 0) continue;
            final int callingPkgArg = pkgIndex;
            hooks.install(method, chain -> {
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(result)) return result;
                try {
                    // Arguments: (op, callingPackage, uid, userId, ...); callingPackage is the first String.
                    Object pkg = chain.getArg(callingPkgArg);
                    if (pkg instanceof String name) {
                        if (MMS_PACKAGE.equals(name) && Features.enabled(Features.MMS_COPY_CODE)) return Boolean.TRUE;
                        if (Features.enabled(Features.CLIPBOARD_WHITELIST)) {
                            Set<String> allowed = Features.stringSet(Features.CLIPBOARD_APPS);
                            if (allowed.contains(name)) return Boolean.TRUE;
                        }
                    }
                } catch (Throwable ignored) { }
                return result;
            });
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("ClipboardService.clipboardAccessAllowed");
    }
}
