package io.github.leekin2.xgoogle;

import android.graphics.Point;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Writes final fields. Reflection still does it for instance fields; Android 17 refuses static
 * finals, so those are written through Unsafe at the field's ART offset. Approach from
 * Howard20181/HyperPasskey (GPL-3.0), rewritten for XGoogle.
 */
public final class FinalFields {
    private static Object unsafe;
    private static Method getInt, putInt, putBoolean, putObject, objectFieldOffset;
    private static volatile long offsetOfOffset = -1;

    public static void set(Field field, Object target, Object value) throws ReflectiveOperationException {
        field.setAccessible(true);
        try {
            field.set(target, value);
            return;
        } catch (IllegalAccessException | RuntimeException refused) {
            if (!Modifier.isStatic(field.getModifiers())) throw refused;
        }
        field.get(null); // initializes the class and resolves the field before its offset is read
        // unsafe() fills the Method fields; call it before reading them.
        Object u = unsafe();
        long at = offsetOfOffset();
        long offset = Integer.toUnsignedLong(((Number) getInt.invoke(u, field, at)).intValue());
        Class<?> type = field.getType();
        if (type == boolean.class) putBoolean.invoke(u, field.getDeclaringClass(), offset, value);
        else if (type == int.class) putInt.invoke(u, field.getDeclaringClass(), offset, value);
        else if (!type.isPrimitive()) putObject.invoke(u, field.getDeclaringClass(), offset, value);
        else throw new UnsupportedOperationException("Unsupported primitive static final type: " + type.getName());
    }

    private static synchronized Object unsafe() throws ReflectiveOperationException {
        if (unsafe != null) return unsafe;
        Class<?> type = Class.forName("sun.misc.Unsafe");
        Field the = type.getDeclaredField("theUnsafe");
        the.setAccessible(true);
        getInt = type.getMethod("getInt", Object.class, long.class);
        putInt = type.getMethod("putInt", Object.class, long.class, int.class);
        putBoolean = type.getMethod("putBoolean", Object.class, long.class, boolean.class);
        putObject = type.getMethod("putObject", Object.class, long.class, Object.class);
        objectFieldOffset = type.getMethod("objectFieldOffset", Field.class);
        unsafe = the.get(null);
        return unsafe;
    }

    /** Where java.lang.reflect.Field keeps the ART offset: its "offset" field, or found by probing. */
    private static synchronized long offsetOfOffset() throws ReflectiveOperationException {
        if (offsetOfOffset >= 0) return offsetOfOffset;
        Object u = unsafe();
        try {
            offsetOfOffset = ((Number) objectFieldOffset.invoke(u, Field.class.getDeclaredField("offset"))).longValue();
            return offsetOfOffset;
        } catch (ReflectiveOperationException | RuntimeException hidden) {
            // Hidden from reflection: find the int that holds a known field's offset and check it moves.
        }
        Field probeX = Point.class.getDeclaredField("x");
        Field probeY = Point.class.getDeclaredField("y");
        int realX = ((Number) objectFieldOffset.invoke(u, probeX)).intValue();
        int realY = ((Number) objectFieldOffset.invoke(u, probeY)).intValue();
        long limit = fieldObjectSize(u);
        for (long at = 8; at + 4 <= limit; at += 4) {
            if (((Number) getInt.invoke(u, probeX, at)).intValue() != realX
                    || ((Number) getInt.invoke(u, probeY, at)).intValue() != realY) continue;
            int seen;
            putInt.invoke(u, probeX, at, ~realX);
            try {
                seen = ((Number) objectFieldOffset.invoke(u, probeX)).intValue();
            } finally {
                putInt.invoke(u, probeX, at, realX);
            }
            if (seen == ~realX) return offsetOfOffset = at;
        }
        throw new NoSuchFieldException("Field.offset");
    }

    /** Bounds the fallback scan within a java.lang.reflect.Field object instead of reading past it. */
    private static long fieldObjectSize(Object u) {
        try {
            Field objectSize = Class.class.getDeclaredField("objectSize");
            objectSize.setAccessible(true);
            int size = objectSize.getInt(Field.class);
            if (size >= 16 && size <= 128) return size;
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
        long maxEnd = 8;
        for (Class<?> c = Field.class; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    long off = ((Number) objectFieldOffset.invoke(u, f)).longValue();
                    Class<?> t = f.getType();
                    long len = (t == long.class || t == double.class) ? 8
                            : (t == boolean.class || t == byte.class) ? 1
                            : (t == short.class || t == char.class) ? 2 : 4;
                    if (off + len > maxEnd) maxEnd = off + len;
                } catch (ReflectiveOperationException | RuntimeException ignored) { }
            }
        }
        long aligned = (maxEnd + 3L) & ~3L;
        return Math.min(48L, Math.max(aligned + 8L, 36L));
    }

    private FinalFields() { }
}
