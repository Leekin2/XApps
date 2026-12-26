package io.github.leekin2.xgoogle;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Structural, name-independent Lens Talk & Create eligibility target matcher across Google App versions. */
final class LensBinding {
    private static final String ACCOUNT_ID = "com.google.apps.tiktok.account.AccountId";

    /**
     * Returns the number of leading eligibility predicates (2 or 3) in a resolved/cached target list:
     * - [create, talk, gateSync, ...callers] -> 3 (e.g. Google 17.84+ where gate.c() and Talk controller coexist)
     * - [create, talk, ...callers] or [create, gateSync, ...callers] -> 2 (e.g. Google 17.67–17.75+)
     * Returns 0 if the leading elements do not match any valid structural layout.
     */
    static int predicateCount(List<Method> methods) {
        if (methods == null || methods.size() < 2) return 0;
        Method create = methods.get(0);
        if (!isPredicate(create)) return 0;
        Class<?> gate = extractGateFromCreate(create.getDeclaringClass());
        if (gate == null) return 0;
        Method second = methods.get(1);
        if (!isPredicate(second) || second.equals(create)) return 0;
        Method gateSync = findGateSyncPredicate(gate);
        boolean secondIsTalk = isTalkOwner(second.getDeclaringClass());
        boolean secondIsGateSync = gateSync != null && second.equals(gateSync);
        if (secondIsTalk && methods.size() >= 3) {
            Method third = methods.get(2);
            if (gateSync != null && third.equals(gateSync) && !third.equals(create) && !third.equals(second)) {
                return 3;
            }
        }
        return (secondIsTalk || secondIsGateSync) ? 2 : 0;
    }

    /**
     * Selects the structural eligibility predicates from callers of the gate's boolean(boolean) method
     * plus the gate class itself (zero hardcoded R8 class or method names).
     */
    static List<Method> selectTargets(Collection<Method> candidates, Class<?> gate) {
        if (candidates == null || gate == null) return List.of();
        Method create = null;
        Method talk = null;
        for (Method method : candidates) {
            if (!isPredicate(method)) continue;
            Class<?> owner = method.getDeclaringClass();
            if (hasCreateConstructor(owner, gate)) {
                if (create != null && !create.equals(method)) return List.of();
                create = method;
            }
            if (isTalkOwner(owner)) {
                if (talk != null && !talk.equals(method)) return List.of();
                talk = method;
            }
        }
        if (create == null) return List.of();
        Method gateSync = findGateSyncPredicate(gate);
        List<Method> selected = new ArrayList<>(3);
        selected.add(create);
        if (talk != null && !talk.equals(create)) {
            selected.add(talk);
        }
        if (gateSync != null && !gateSync.equals(create) && !gateSync.equals(talk)) {
            selected.add(gateSync);
        }
        return selected.size() >= 2 ? selected : List.of();
    }

    /** Sole non-static, non-abstract, non-native, non-synthetic 0-arg boolean method on the gate class. */
    static Method findGateSyncPredicate(Class<?> gate) {
        if (gate == null) return null;
        Method found = null;
        for (Method method : gate.getDeclaredMethods()) {
            if (!isPredicate(method)) continue;
            if (found != null) return null;
            found = method;
        }
        return found;
    }

    static boolean isPredicate(Method method) {
        if (method == null) return false;
        int flags = method.getModifiers();
        return method.getParameterCount() == 0 && method.getReturnType() == boolean.class
                && !Modifier.isStatic(flags) && !Modifier.isAbstract(flags) && !Modifier.isNative(flags)
                && !method.isSynthetic() && !method.isBridge();
    }

    /** Create/SearchLive controller constructor: (AccountId, gate, boolean) in 17.84+ or (AccountId, gate, boolean, long) earlier. */
    static boolean isCreateConstructor(Class<?>[] p, Class<?> gate) {
        if (gate == null || p == null) return false;
        if (p.length == 3) {
            return ACCOUNT_ID.equals(p[0].getName()) && p[1] == gate && p[2] == boolean.class;
        }
        if (p.length == 4) {
            return ACCOUNT_ID.equals(p[0].getName()) && p[1] == gate && p[2] == boolean.class && p[3] == long.class;
        }
        return false;
    }

    private static boolean hasCreateConstructor(Class<?> owner, Class<?> gate) {
        for (Constructor<?> constructor : owner.getDeclaredConstructors()) {
            if (isCreateConstructor(constructor.getParameterTypes(), gate)) return true;
        }
        return false;
    }

    private static Class<?> extractGateFromCreate(Class<?> owner) {
        Class<?> gate = null;
        for (Constructor<?> constructor : owner.getDeclaredConstructors()) {
            Class<?>[] p = constructor.getParameterTypes();
            if ((p.length == 3 && ACCOUNT_ID.equals(p[0].getName()) && !p[1].isPrimitive() && p[2] == boolean.class)
                    || (p.length == 4 && ACCOUNT_ID.equals(p[0].getName()) && !p[1].isPrimitive()
                    && p[2] == boolean.class && p[3] == long.class)) {
                if (gate != null && gate != p[1]) return null;
                gate = p[1];
            }
        }
        return gate;
    }

    private static boolean isTalkOwner(Class<?> owner) {
        if (!hasModeGetter(owner)) return false;
        for (Constructor<?> constructor : owner.getDeclaredConstructors()) {
            if (isTalkConstructor(constructor.getParameterTypes())) return true;
        }
        return false;
    }

    /** Three to six leading references, a run of boolean flags, and one trailing reference (rule from Coogle 1.6.0). */
    static boolean isTalkConstructor(Class<?>[] p) {
        // Layouts seen so far: three references with 2/6/10 flags (17.67-17.70), four with 10+ flags (17.72-17.84+).
        if (p.length < 6 || p.length > 32) return false;
        Class<?> last = p[p.length - 1];
        if (last.isPrimitive() || last == Boolean.class) return false;
        int flagsStart = 0;
        while (flagsStart < p.length - 1 && !p[flagsStart].isPrimitive()) flagsStart++;
        if (flagsStart < 3 || flagsStart > 6 || p.length - 1 - flagsStart < 2) return false;
        for (int i = flagsStart; i < p.length - 1; i++) if (p[i] != boolean.class) return false;
        return true;
    }

    private static boolean hasModeGetter(Class<?> owner) {
        int count = 0;
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getReturnType() == long.class && method.getParameterCount() == 0
                    && !Modifier.isStatic(method.getModifiers()) && !method.isSynthetic()) {
                count++;
            }
        }
        return count == 1;
    }

    private LensBinding() {}
}
