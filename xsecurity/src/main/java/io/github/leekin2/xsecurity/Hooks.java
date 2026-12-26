package io.github.leekin2.xsecurity;

import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/** Installs hooks in protective mode and logs to both logcat and the LSPosed log. */
final class Hooks {
    static final String TAG = "XSecurity";
    private final XposedModule module;

    Hooks(XposedModule module) { this.module = module; }

    void install(Executable method, XposedInterface.Hooker hooker) {
        method.setAccessible(true);
        module.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(guarded(method, hooker));
    }

    /**
     * Some targets are matched by name only, and another HyperOS version may return a boolean where
     * this one returns nothing. A null answer would crash the app while it is unboxed; a failing hook
     * keeps the stock result instead (PROTECTIVE).
     */
    static XposedInterface.Hooker guarded(Executable method, XposedInterface.Hooker hooker) {
        Class<?> type = method instanceof Method ? ((Method) method).getReturnType() : void.class;
        if (!type.isPrimitive() || type == void.class) return hooker;
        return chain -> {
            Object result = hooker.intercept(chain);
            if (result == null) throw new IllegalStateException("No " + type + " result for " + method);
            return result;
        };
    }

    /** The method no longer runs and always answers {@code value} (a "supported" check turned on). */
    void constant(Method method, Object value) {
        if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
            Class<?> owner = method.getDeclaringClass();
            AtomicBoolean initialized = new AtomicBoolean();
            install(method, chain -> {
                // On Android 17 ART/LSPosed, intercepting a static method without calling proceed()
                // can skip <clinit>, leaving static final fields (such as gamebooster.utils.t's
                // display-style Map) null and crashing callers with NPE. Initialize lazily once
                // when the app itself first invokes the method; set the flag only after <clinit>
                // completes so concurrent callers block on the JVM class-init lock instead of
                // racing ahead with uninitialized static fields.
                if (!initialized.get()) {
                    try { Class.forName(owner.getName(), true, owner.getClassLoader()); }
                    catch (Throwable ignored) { }
                    finally { initialized.set(true); }
                }
                return value;
            });
            return;
        }
        install(method, chain -> value);
    }

    /** Forces the method to be interpreted so a hook on it is not skipped by inlining. */
    void deoptimize(Executable method) {
        try { module.deoptimize(method); } catch (Throwable ignored) { }
    }

    /** Reports whether ART accepted deoptimization; hook registration alone does not prove this. */
    void deoptimizeReported(Executable method) {
        try {
            boolean accepted = module.deoptimize(method);
            info("Deoptimization accepted=" + accepted + ": " + method.toGenericString());
        } catch (Throwable failure) {
            error("Deoptimization unavailable: " + method.toGenericString(), failure);
        }
    }

    /** Runs {@code base} (a superclass constructor) on a new {@code type}, for subclasses whose own constructor R8 removed. */
    Object newInstanceSpecial(Constructor<?> base, Class<?> type, Object... args) throws Throwable {
        try { return module.getInvoker(base).newInstanceSpecial(type, args); }
        catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            throw cause != null ? cause : failure;
        }
    }

    void info(String message) {
        Log.i(TAG, message);
        module.log(Log.INFO, TAG, message);
    }

    void error(String message, Throwable error) {
        Log.e(TAG, message, error);
        module.log(Log.ERROR, TAG, message, error);
    }
}
