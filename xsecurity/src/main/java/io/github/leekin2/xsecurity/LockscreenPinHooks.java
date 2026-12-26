package io.github.leekin2.xsecurity;

import android.view.View;
import android.view.ViewGroup;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HyperOS 4 phone & tablet PIN layout. Adapted from HyperCeiler ScramblePIN (AGPL-3.0,
 * Copyright 2023-2026 HyperCeiler Contributions); see NOTICE. Moves complete digit views,
 * preserving their labels, input callbacks, IDs and values. Verification is never hooked.
 */
final class LockscreenPinHooks {
    static final String MIUI_PIN_VIEW = "com.android.keyguard.widget.MiuiKeyguardPINView";
    static final String LEGACY_PIN_VIEW = "com.android.keyguard.KeyguardPINView";
    static final String NUM_PAD_KEY = "com.android.keyguard.NumPadKey";

    private final Hooks hooks;
    private final ClassLoader loader;
    private final AtomicBoolean reported = new AtomicBoolean();

    LockscreenPinHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        if (!Features.enabled(Features.LOCKSCREEN_PIN_SCRAMBLE)) return;
        try {
            // A build can carry both classes and use only one of them for its keypad, so every one present is hooked.
            List<Class<?>> pins = resolvePinViewClasses(loader, MIUI_PIN_VIEW, LEGACY_PIN_VIEW);
            Class<?> key = loadViewClass(loader, NUM_PAD_KEY);
            if (pins.isEmpty() || key == null) {
                hooks.info("lockscreen PIN: target view classes absent on this build; original keypad retained");
                return;
            }
            Field digit = optionalField(key, "mDigit", int.class);
            if (digit == null) {
                hooks.info("lockscreen PIN: NumPadKey.mDigit absent on this build; original keypad retained");
                return;
            }
            for (Class<?> pin : pins) hookPinView(pin, pins, key, digit);
        } catch (Throwable failure) {
            hooks.info("lockscreen PIN unavailable (" + failure.getMessage() + "); original keypad retained");
        }
    }

    private void hookPinView(Class<?> pin, List<Class<?>> pins, Class<?> key, Field digit) {
        try {
            Field views = optionalField(pin, "mViews", View[][].class);
            Field numbers = optionalField(pin, "mNumViews", View[][].class);
            Method inflate = findLifecycleMethod(pin, "onFinishInflate");
            hooks.install(inflate, chain -> {
                Object result = chain.proceed();
                if (ownerOf(chain.getThisObject(), pins) == pin) {
                    shuffleSafely(chain.getThisObject(), key, views, numbers, digit);
                }
                return result;
            });
            hooks.deoptimizeReported(inflate);

            try {
                Method appear = findLifecycleMethod(pin, "startAppearAnimation");
                if (appear != null) {
                    hooks.install(appear, chain -> {
                        // New order before the entry animation, never during digit entry.
                        if (ownerOf(chain.getThisObject(), pins) == pin) {
                            shuffleSafely(chain.getThisObject(), key, views, numbers, digit);
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimizeReported(appear);
                }
            } catch (Throwable appearFailure) {
                hooks.info("lockscreen PIN: startAppearAnimation hook skipped (" + appearFailure.getMessage() + ")");
            }

            hooks.info("lockscreen PIN: layout hooks ready (" + pin.getName() + "); credential verification unchanged");
        } catch (Throwable failure) {
            hooks.info("lockscreen PIN: " + pin.getName() + " unavailable (" + failure.getMessage() + "); original keypad retained");
        }
    }

    /** The first listed class {@code view} belongs to, so a view that is both is shuffled once. */
    static Class<?> ownerOf(Object view, List<Class<?>> pins) {
        for (Class<?> pin : pins) if (pin.isInstance(view)) return pin;
        return null;
    }

    static Class<?> loadViewClass(ClassLoader loader, String className) {
        if (loader == null || className == null || className.isEmpty()) return null;
        try {
            Class<?> cls = loader.loadClass(className);
            return View.class.isAssignableFrom(cls) ? cls : null;
        } catch (Throwable absent) {
            return null;
        }
    }

    static List<Class<?>> resolvePinViewClasses(ClassLoader loader, String... candidateNames) {
        List<Class<?>> found = new ArrayList<>();
        if (loader == null || candidateNames == null) return found;
        for (String name : candidateNames) {
            Class<?> cls = loadViewClass(loader, name);
            if (cls != null && findLifecycleMethod(cls, "onFinishInflate") != null) found.add(cls);
        }
        return found;
    }

    static Method findLifecycleMethod(Class<?> owner, String name) {
        for (Class<?> cur = owner; cur != null && cur != View.class && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name);
                if (m.getReturnType() == void.class && !Modifier.isStatic(m.getModifiers())) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    private void shuffleSafely(Object self, Class<?> key, Field views, Field numbers, Field digit) {
        if (!Features.enabled(Features.LOCKSCREEN_PIN_SCRAMBLE)) return;
        try {
            View[][] viewMatrix = views == null ? null : (View[][]) views.get(self);
            View[][] numberMatrix = numbers == null ? null : (View[][]) numbers.get(self);
            boolean changed = shuffle((View) self, key, digit, viewMatrix, numberMatrix);
            if (reported.compareAndSet(false, true)) {
                hooks.info(changed ? "lockscreen PIN: digit views shuffled" : "lockscreen PIN: unsupported layout; original keypad retained");
            }
        } catch (Throwable failure) { hooks.error("lockscreen PIN layout; original order restored where possible", failure); }
    }

    private static Field optionalField(Class<?> owner, String name, Class<?> type) {
        for (Class<?> cur = owner; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                if (f.getType() == type && !Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    static boolean shuffle(View root, Class<?> key, Field digit, View[][] views, View[][] numbers)
            throws IllegalAccessException {
        if (shufflePhoneLayout(root, key, digit, views, numbers)) return true;
        return shuffleGenericLayout(root, key, digit, views, numbers);
    }

    /** Exact HyperOS phone 6-view / 4-row PIN layout; kept intact for zero phone regressions. */
    private static boolean shufflePhoneLayout(View root, Class<?> key, Field digit, View[][] views, View[][] numbers)
            throws IllegalAccessException {
        if (root == null || views == null || numbers == null || views.length != 6 || numbers.length != 4
                || views[4] == null || views[4].length != 3 || numbers[3] == null || numbers[3].length != 3
                || views[4][1] != numbers[3][1]) return false;
        ViewGroup[] rows = new ViewGroup[4];
        IdentityHashMap<ViewGroup, Boolean> groups = new IdentityHashMap<>();
        for (int row = 0; row < 4; row++) {
            int id = root.getResources().getIdentifier("row" + (row + 1), "id", "com.android.systemui");
            View candidate = id == 0 ? null : root.findViewById(id);
            if (!(candidate instanceof ViewGroup group) || group.getChildCount() != 3 || groups.put(group, true) != null) return false;
            if (row < 3 && (views[row + 1] == null || views[row + 1].length != 3 || numbers[row] != views[row + 1])) return false;
            rows[row] = group;
        }
        List<View> original = new ArrayList<>();
        ViewGroup.LayoutParams[] positions = new ViewGroup.LayoutParams[10];
        IdentityHashMap<View, Boolean> identities = new IdentityHashMap<>();
        boolean[] digits = new boolean[10];
        for (int index = 0; index < 10; index++) {
            int row = index < 9 ? index / 3 : 3, col = index < 9 ? index % 3 : 1;
            View view = rows[row].getChildAt(col);
            if (view == null || view.getClass() != key || view != views[row + 1][col]
                    || view.getParent() != rows[row] || identities.put(view, true) != null) return false;
            int value = digit.getInt(view);
            if (value < 0 || value > 9 || digits[value] || view.getLayoutParams() == null) return false;
            digits[value] = true;
            positions[index] = view.getLayoutParams();
            original.add(view);
        }
        if (key.isInstance(rows[3].getChildAt(0)) || key.isInstance(rows[3].getChildAt(2))) return false;
        List<View> order = shuffledOrder(original);
        try { move(rows, original, order, positions); }
        catch (RuntimeException failure) {
            try { move(rows, original, original, positions); }
            catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
        for (int index = 0; index < 9; index++) views[index / 3 + 1][index % 3] = order.get(index);
        views[4][1] = order.get(9);
        numbers[3][1] = order.get(9);
        return true;
    }

    /**
     * Fallback for tablet / landscape two-pane HyperOS PIN hierarchies whose row IDs or mViews
     * dimensions differ from the phone layout. Only shuffles when exactly 10 unique NumPadKey
     * digit views (0..9) with valid parents and LayoutParams are discovered; otherwise leaves the
     * stock keypad untouched.
     */
    private static boolean shuffleGenericLayout(View root, Class<?> key, Field digit, View[][] views, View[][] numbers)
            throws IllegalAccessException {
        if (root == null || key == null || digit == null) return false;
        List<View> original = new ArrayList<>(10);
        IdentityHashMap<View, Boolean> seen = new IdentityHashMap<>();
        collectDigitKeys(root, key, original, seen);
        if (original.size() != 10) return false;

        ViewGroup[] parents = new ViewGroup[10];
        int[] indices = new int[10];
        ViewGroup.LayoutParams[] positions = new ViewGroup.LayoutParams[10];
        boolean[] digits = new boolean[10];
        for (int i = 0; i < 10; i++) {
            View view = original.get(i);
            if (!(view.getParent() instanceof ViewGroup parent)) return false;
            int idx = parent.indexOfChild(view);
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (idx < 0 || lp == null) return false;
            int value = digit.getInt(view);
            if (value < 0 || value > 9 || digits[value]) return false;
            digits[value] = true;
            parents[i] = parent;
            indices[i] = idx;
            positions[i] = lp;
        }

        List<View> order = shuffledOrder(original);
        try {
            moveSlots(original, order, parents, indices, positions);
        } catch (RuntimeException failure) {
            try { moveSlots(original, original, parents, indices, positions); }
            catch (RuntimeException rollback) { failure.addSuppressed(rollback); }
            throw failure;
        }
        remapMatrices(original, order, views, numbers);
        return true;
    }

    private static void collectDigitKeys(View node, Class<?> key, List<View> out, IdentityHashMap<View, Boolean> seen) {
        if (node == null) return;
        if (key.isInstance(node)) {
            if (seen.put(node, Boolean.TRUE) == null) out.add(node);
            return;
        }
        if (node instanceof ViewGroup group) {
            int count = group.getChildCount();
            for (int i = 0; i < count; i++) {
                collectDigitKeys(group.getChildAt(i), key, out, seen);
            }
        }
    }

    private static List<View> shuffledOrder(List<View> original) {
        List<View> order = new ArrayList<>(original);
        Collections.shuffle(order);
        boolean identical = true;
        for (int i = 0; i < original.size(); i++) identical &= order.get(i) == original.get(i);
        if (identical && order.size() > 1) Collections.rotate(order, 1);
        return order;
    }

    private static void moveSlots(List<View> original, List<View> order, ViewGroup[] parents, int[] indices,
                                  ViewGroup.LayoutParams[] positions) {
        for (View view : original) {
            if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
        }
        // DFS visits children of each parent in ascending index order, so re-adding in slot order
        // restores every non-digit sibling's relative position cleanly.
        for (int i = 0; i < original.size(); i++) {
            ViewGroup parent = parents[i];
            int targetIdx = Math.min(indices[i], parent.getChildCount());
            parent.addView(order.get(i), targetIdx, positions[i]);
        }
    }

    /** Remaps one or more animation matrices while ensuring any shared View[] row is permuted at most once. */
    static void remapMatrices(List<View> original, List<View> order, View[][]... matrices) {
        if (matrices == null || original == null || order == null || original.size() != order.size()) return;
        IdentityHashMap<View, View> map = new IdentityHashMap<>(original.size());
        for (int i = 0; i < original.size(); i++) {
            map.put(original.get(i), order.get(i));
        }
        IdentityHashMap<View[], Boolean> visitedRows = new IdentityHashMap<>();
        for (View[][] matrix : matrices) {
            if (matrix == null) continue;
            for (View[] row : matrix) {
                if (row == null || visitedRows.put(row, Boolean.TRUE) != null) continue;
                for (int col = 0; col < row.length; col++) {
                    View replacement = map.get(row[col]);
                    if (replacement != null) row[col] = replacement;
                }
            }
        }
    }

    /** Updates animation view matrices so each original digit reference maps to its replacement. */
    static void remapMatrix(View[][] matrix, List<View> original, List<View> order) {
        remapMatrices(original, order, matrix);
    }

    private static void move(ViewGroup[] rows, List<View> original, List<View> order, ViewGroup.LayoutParams[] positions) {
        for (View view : original) if (view.getParent() instanceof ViewGroup parent) parent.removeView(view);
        for (int index = 0; index < 10; index++) {
            rows[index < 9 ? index / 3 : 3].addView(order.get(index), index < 9 ? index % 3 : 1, positions[index]);
        }
    }
}
