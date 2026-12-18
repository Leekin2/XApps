package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.SparseBooleanArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;

/**
 * Xiaomi Backup (com.miui.backup): adds a pinned, theme-aware search bar to the Backup and
 * Restore selection screens (Phone Local, USB, NAS) so users can filter 600+ third-party and
 * system apps instantaneously.
 *
 * Filtering operates strictly at the ExpandableList view-mapping layer: DataAdapter.o and every
 * GroupInfo's backing ArrayList<ChildInfo> remain 100% untouched so toggling checkboxes while
 * filtered mutates the exact real ChildInfo, keeps selected counts and byte totals accurate, and
 * ensures tapping "Back up" or "Restore" while filtered always includes every selected item.
 */
final class BackupSearchHooks {
    private static final String DATA_ADAPTER = "com.miui.backup.adapter.DataAdapter";
    private static final String EXPANDABLE_ADAPTER =
            "com.miui.backup.recyclerview.ExpandableRecyclerViewAdapter";
    private static final String EXPANDABLE_LIST =
            "com.miui.backup.recyclerview.models.ExpandableList";
    private static final String EXPANDABLE_LIST_POS =
            "com.miui.backup.recyclerview.models.ExpandableListPosition";
    private static final String GROUP_INFO = "com.miui.backup.bean.GroupInfo";
    private static final String CATEGORY = "com.miui.backup.bean.Category";
    private static final String CHILD_INFO = "com.miui.backup.bean.ChildInfo";
    private static final String BR_ITEM = "com.miui.backup.service.BRItem";
    private static final String RECYCLER_VIEW = "androidx.recyclerview.widget.RecyclerView";
    private static final String RECYCLER_ADAPTER =
            "androidx.recyclerview.widget.RecyclerView$Adapter";
    private static final String ON_ITEM_TOUCH_LISTENER =
            "androidx.recyclerview.widget.RecyclerView$OnItemTouchListener";

    static final int POS_TYPE_CHILD = 1;
    static final int POS_TYPE_GROUP = 2;
    private static final int OVERLAY_TAG = 0x58534201;
    private static final int IME_DISMISS_TOUCH_TAG = 0x58534202;

    private final Hooks hooks;
    private final ClassLoader loader;

    // Resolved reflectively by exact type signature (resilient to R8 member renaming).
    private Class<?> dataAdapterCls;
    private Field adapterExpandableListField;
    private Field listGroupsField;
    private Field listExpandedField;
    private Method posObtainMethod;
    private Field posGroupPosField;
    private Field groupChildrenField;
    private Field categoryTypeField;
    private Field childLabelField;
    private Field childPackageField;
    private Method adapterNotifyChangedMethod;

    private final Object filterLock = new Object();
    private final WeakHashMap<Object, FilterState> statesByExpandableList = new WeakHashMap<>();
    private final ThreadLocal<Boolean> refreshingInNotify = ThreadLocal.withInitial(() -> Boolean.FALSE);

    BackupSearchHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        if (!Features.enabled(Features.BACKUP_SEARCH)) return;
        try {
            resolveTargets();
            hookExpandableList();
            hookExpandableAdapter();
            hookRecyclerSetAdapter();
            hooks.info("backup: search bar ready for Backup & Restore lists");
        } catch (Throwable failure) {
            hooks.error("backup: search target unavailable; stock UI kept", failure);
        }
    }

    private void resolveTargets() throws ReflectiveOperationException {
        dataAdapterCls = Class.forName(DATA_ADAPTER, false, loader);
        Class<?> expandableAdapterCls = Class.forName(EXPANDABLE_ADAPTER, false, loader);
        Class<?> expandableListCls = Class.forName(EXPANDABLE_LIST, false, loader);
        Class<?> posCls = Class.forName(EXPANDABLE_LIST_POS, false, loader);
        Class<?> groupCls = Class.forName(GROUP_INFO, false, loader);
        Class<?> categoryCls = Class.forName(CATEGORY, false, loader);
        Class<?> childCls = Class.forName(CHILD_INFO, false, loader);
        Class<?> brItemCls = Class.forName(BR_ITEM, false, loader);

        adapterExpandableListField = findUniqueField(expandableAdapterCls, expandableListCls);
        listGroupsField = findUniqueFieldAssignable(expandableListCls, List.class);
        listExpandedField = findUniqueField(expandableListCls, SparseBooleanArray.class);
        posObtainMethod = findStaticMethod(posCls, posCls, int.class, int.class, int.class, int.class);
        posGroupPosField = probePositionGroupField(posCls, posObtainMethod);
        groupChildrenField = findUniqueFieldAssignable(groupCls, List.class);
        categoryTypeField = findUniqueField(categoryCls, int.class);
        childLabelField = findUniqueField(childCls, String.class);
        childPackageField = brItemCls.getField("packageName");
        childPackageField.setAccessible(true);
        adapterNotifyChangedMethod = expandableAdapterCls.getMethod("notifyDataSetChanged");
    }

    private void hookExpandableList() throws ReflectiveOperationException {
        Class<?> expandableListCls = Class.forName(EXPANDABLE_LIST, false, loader);
        Class<?> posCls = Class.forName(EXPANDABLE_LIST_POS, false, loader);

        Method visibleInGroup = findInstanceMethod(expandableListCls, int.class, int.class);
        Method totalCount = findInstanceMethod(expandableListCls, int.class);
        Method unflatten = findInstanceMethod(expandableListCls, posCls, int.class);
        Method flatGroupIndex = findInstanceMethod(expandableListCls, int.class, posCls);

        hooks.install(visibleInGroup, chain -> {
            if (!Features.enabled(Features.BACKUP_SEARCH)) return chain.proceed();
            Object listObj = chain.getThisObject();
            FilterState state = getActiveFilterState(listObj);
            if (state == null) return chain.proceed();
            Object arg0 = chain.getArg(0);
            if (!(arg0 instanceof Integer groupIdx)) return chain.proceed();
            return computeVisibleInGroup(listObj, state, groupIdx);
        });
        hooks.deoptimize(visibleInGroup);

        hooks.install(totalCount, chain -> {
            if (!Features.enabled(Features.BACKUP_SEARCH)) return chain.proceed();
            Object listObj = chain.getThisObject();
            FilterState state = getActiveFilterState(listObj);
            if (state == null) return chain.proceed();
            return computeVisibleTotalForList(listObj, state);
        });
        hooks.deoptimize(totalCount);

        hooks.install(unflatten, chain -> {
            if (!Features.enabled(Features.BACKUP_SEARCH)) return chain.proceed();
            Object listObj = chain.getThisObject();
            FilterState state = getActiveFilterState(listObj);
            if (state == null) return chain.proceed();
            Object arg0 = chain.getArg(0);
            if (!(arg0 instanceof Integer flatPos)) return chain.proceed();
            int[] resolved = resolveFlatPositionForList(listObj, state, flatPos);
            if (resolved == null) {
                refreshSnapshotIfDatasetChanged(listObj, state);
                resolved = resolveFlatPositionForList(listObj, state, flatPos);
            }
            if (resolved == null) {
                List<?> groups = readGroups(listObj);
                if (groups != null && !groups.isEmpty()) {
                    return posObtainMethod.invoke(null, POS_TYPE_GROUP, 0, -1, 0);
                }
                return chain.proceed();
            }
            return posObtainMethod.invoke(null, resolved[0], resolved[1], resolved[2], flatPos);
        });
        hooks.deoptimize(unflatten);

        hooks.install(flatGroupIndex, chain -> {
            if (!Features.enabled(Features.BACKUP_SEARCH)) return chain.proceed();
            Object listObj = chain.getThisObject();
            FilterState state = getActiveFilterState(listObj);
            if (state == null) return chain.proceed();
            Object posObj = chain.getArg(0);
            if (posObj == null) return chain.proceed();
            int groupIdx = readPositionGroupIndex(posObj);
            if (groupIdx < 0) return chain.proceed();
            return computeFlatGroupIndexForList(listObj, state, groupIdx);
        });
        hooks.deoptimize(flatGroupIndex);
    }

    private void hookExpandableAdapter() throws ReflectiveOperationException {
        Class<?> expandableAdapterCls = Class.forName(EXPANDABLE_ADAPTER, false, loader);
        for (Method m : expandableAdapterCls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())
                    || m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (m.getReturnType() == void.class && m.getParameterCount() == 2
                    && m.getParameterTypes()[0] == int.class
                    && m.getParameterTypes()[1] == int.class) {
                // ExpandCollapseListener callbacks: stock passes raw group.a() count to
                // notifyItemRangeRemoved/Inserted, which crashes RecyclerView when filtered.
                hooks.install(m, chain -> {
                    if (!Features.enabled(Features.BACKUP_SEARCH)) return chain.proceed();
                    Object adapter = chain.getThisObject();
                    Object listObj = getExpandableList(adapter);
                    FilterState state = getActiveFilterState(listObj);
                    if (state != null) {
                        notifyAdapterSafely(adapter);
                        return null;
                    }
                    return chain.proceed();
                });
                hooks.deoptimize(m);
            } else if ("getItemCount".equals(m.getName())
                    || "getItemViewType".equals(m.getName())
                    || "onBindViewHolder".equals(m.getName())) {
                hooks.deoptimize(m);
            }
        }
        try {
            Method getItemId = dataAdapterCls.getDeclaredMethod("getItemId", int.class);
            hooks.deoptimize(getItemId);
        } catch (Throwable ignored) { }
        try {
            // Deoptimize DataAdapter group-click & ExpandCollapseController callers so ART never
            // inlines final ExpandableList methods while a search filter is active.
            for (Method m : dataAdapterCls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) && !Modifier.isAbstract(m.getModifiers())
                        && !m.isBridge() && !m.isSynthetic()
                        && m.getReturnType() == boolean.class
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == int.class) {
                    hooks.deoptimize(m);
                }
            }
        } catch (Throwable ignored) { }
        try {
            Class<?> controllerCls = Class.forName(
                    "com.miui.backup.recyclerview.ExpandCollapseController", false, loader);
            for (Method m : controllerCls.getDeclaredMethods()) {
                if (!Modifier.isAbstract(m.getModifiers()) && !m.isBridge() && !m.isSynthetic()) {
                    hooks.deoptimize(m);
                }
            }
        } catch (Throwable ignored) { }

        // Refresh active filter snapshots atomically BEFORE notifyDataSetChanged() dispatches
        // to CardGroupAdapter and RecyclerView (e.g. when ScanItemsTask.onPostExecute finishes
        // populating app labels). ExpandableList read hooks remain strictly side-effect-free.
        if (adapterNotifyChangedMethod != null) {
            hooks.install(adapterNotifyChangedMethod, chain -> {
                if (Features.enabled(Features.BACKUP_SEARCH)
                        && !Boolean.TRUE.equals(refreshingInNotify.get())) {
                    Object adapter = chain.getThisObject();
                    if (adapter != null && dataAdapterCls.isInstance(adapter)) {
                        Object listObj = getExpandableList(adapter);
                        FilterState state = getActiveFilterState(listObj);
                        if (state != null) {
                            refreshSnapshotIfDatasetChanged(listObj, state);
                        }
                    }
                }
                return chain.proceed();
            });
            hooks.deoptimize(adapterNotifyChangedMethod);
        }
    }

    private void hookRecyclerSetAdapter() throws ReflectiveOperationException {
        Class<?> rvCls = Class.forName(RECYCLER_VIEW, false, loader);
        Class<?> adapterCls = Class.forName(RECYCLER_ADAPTER, false, loader);
        Method setAdapter = rvCls.getMethod("setAdapter", adapterCls);
        hooks.install(setAdapter, chain -> {
            Object res = chain.proceed();
            if (!Features.enabled(Features.BACKUP_SEARCH)) return res;
            Object adapter = chain.getArg(0);
            Object rvObj = chain.getThisObject();
            if (adapter != null && dataAdapterCls.isInstance(adapter) && rvObj instanceof View rv) {
                attachSearchOverlay(rv, adapter);
            }
            return res;
        });
    }

    private void attachSearchOverlay(View rv, Object adapter) {
        try {
            Object listObj = getExpandableList(adapter);
            if (listObj == null) return;
            FilterState state = getOrCreateFilterState(listObj);
            state.adapterRef = new WeakReference<>(adapter);

            ViewParent rawParent = rv.getParent();
            if (!(rawParent instanceof ViewGroup host)) return;

            Object tagObj = rv.getTag(OVERLAY_TAG);
            SearchOverlay overlay = tagObj instanceof SearchOverlay existing ? existing : null;
            if (overlay == null) {
                Context ctx = rv.getContext();
                if (ctx == null) return;
                overlay = buildSearchOverlay(ctx, rv);
                rv.setTag(OVERLAY_TAG, overlay);
                installImeDismissTouchListener(rv, overlay.input);
            }
            overlay.listRef = new WeakReference<>(listObj);
            overlay.adapterRef = new WeakReference<>(adapter);

            ensureOverlayAttached(rv, overlay);

            // Re-apply any query already typed in this search bar onto the newly attached adapter.
            String currentText = overlay.input.getText() != null
                    ? overlay.input.getText().toString() : "";
            if (!currentText.isEmpty()) {
                applyQueryToList(listObj, adapter, currentText);
            }

            SearchOverlay targetOverlay = overlay;
            syncOverlayInset(rv, targetOverlay);
            rv.post(() -> syncOverlayInset(rv, targetOverlay));
        } catch (Throwable failure) {
            hooks.error("backup: search overlay attach failed", failure);
        }
    }

    private static void ensureOverlayAttached(View rv, SearchOverlay overlay) {
        ViewGroup host = resolveOverlayHost(rv, overlay);
        if (host == null) return;
        ViewParent curParent = overlay.wrapper.getParent();
        if (curParent instanceof ViewGroup oldParent && oldParent != host) {
            oldParent.removeView(overlay.wrapper);
            curParent = null;
        }
        if (curParent == null) {
            ViewGroup.LayoutParams lp = createOverlayLayoutParams(host);
            if (isActionBarOverlayLayout(host)) {
                // Adding right after ActionBarContainer inside ActionBarOverlayLayout places the
                // search bar AFTER ActionBarContainer in z-order and OUTSIDE android.R.id.content's
                // DST_IN fade mask, while staying below any contextual action mode / split bars.
                int targetIdx = findActionBarChildIndex(host);
                if (targetIdx >= 0 && targetIdx + 1 <= host.getChildCount()) {
                    host.addView(overlay.wrapper, targetIdx + 1, lp);
                } else {
                    host.addView(overlay.wrapper, lp);
                }
            } else {
                int rvIndex = host.indexOfChild(rv);
                if (rvIndex >= 0 && rvIndex + 1 <= host.getChildCount()) {
                    host.addView(overlay.wrapper, rvIndex + 1, lp);
                } else {
                    host.addView(overlay.wrapper, lp);
                }
            }
        } else if (isActionBarOverlayLayout(host)) {
            int abcIdx = findActionBarChildIndex(host);
            int curIdx = host.indexOfChild(overlay.wrapper);
            if (abcIdx >= 0 && curIdx >= 0 && curIdx < abcIdx) {
                overlay.wrapper.bringToFront();
            }
        }
    }

    private static int findActionBarChildIndex(ViewGroup host) {
        int count = host.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = host.getChildAt(i);
            if (child != null && child.getClass().getName().endsWith(".ActionBarContainer")) {
                return i;
            }
        }
        return -1;
    }

    private static ViewGroup resolveOverlayHost(View rv, SearchOverlay overlay) {
        for (ViewParent p = rv.getParent(); p instanceof ViewGroup vg; p = vg.getParent()) {
            if (isActionBarOverlayLayout(vg)) return vg;
        }
        View abc = resolveTopActionBarContainer(rv, overlay);
        if (abc != null && abc.getParent() instanceof ViewGroup abcParent
                && isActionBarOverlayLayout(abcParent)) {
            return abcParent;
        }
        return rv.getParent() instanceof ViewGroup host ? host : null;
    }

    private static boolean isActionBarOverlayLayout(View v) {
        return v != null && v.getClass().getName().endsWith(".ActionBarOverlayLayout");
    }

    private SearchOverlay buildSearchOverlay(Context ctx, View rv) {
        float density = Math.max(1f, ctx.getResources().getDisplayMetrics().density);
        boolean dark = isNightMode(ctx);
        String[] labels = searchLabels(ctx);

        FrameLayout wrapper = new FrameLayout(ctx);
        int padH = Math.round(16f * density);
        int padV = Math.round(6f * density);
        wrapper.setPadding(padH, padV, padH, padV);
        wrapper.setElevation(0f);
        wrapper.setOutlineProvider(null);
        wrapper.setClickable(true);
        wrapper.setFocusable(false);
        wrapper.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        LinearLayout searchRow = new LinearLayout(ctx);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setMinimumHeight(Math.round(42f * density));
        searchRow.setClickable(true);
        int rowPadH = Math.round(14f * density);
        int rowPadV = Math.round(6f * density);
        searchRow.setPadding(rowPadH, rowPadV, rowPadH, rowPadV);

        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(20f * density);
        searchRow.setBackground(pill);

        EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setMaxLines(1);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        input.setHint(labels[0]);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        input.setBackground(null);
        input.setFocusable(true);
        input.setFocusableInTouchMode(true);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        int inputPadV = Math.round(6f * density);
        input.setPadding(0, inputPadV, Math.round(8f * density), inputPadV);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView clearBtn = new TextView(ctx);
        clearBtn.setText(labels[1]);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        clearBtn.setPadding(Math.round(8f * density), inputPadV, 0, inputPadV);
        clearBtn.setVisibility(View.GONE);
        clearBtn.setClickable(true);
        clearBtn.setFocusable(true);
        clearBtn.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        clearBtn.setOnClickListener(v -> input.setText(""));

        searchRow.setOnClickListener(v -> {
            input.requestFocus();
            showSoftKeyboard(input);
        });

        searchRow.addView(input, inputLp);
        searchRow.addView(clearBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrapper.addView(searchRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int estimatedHeightPx = Math.round(54f * density);
        SearchOverlay overlay = new SearchOverlay(wrapper, input, clearBtn, pill, estimatedHeightPx, density);
        applyOverlayThemeColors(ctx, overlay, dark);

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override
            public void afterTextChanged(Editable s) {
                String query = s != null ? s.toString() : "";
                clearBtn.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
                Object listObj = overlay.listRef.get();
                Object adapter = overlay.adapterRef.get();
                if (listObj != null && adapter != null) {
                    applyQueryToList(listObj, adapter, query);
                }
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_SEARCH) return false;
            hideSoftKeyboard(v);
            v.clearFocus();
            return true;
        });

        WeakReference<View> rvRef = new WeakReference<>(rv);
        View.OnLayoutChangeListener layoutSync = (v, l, t, r, b, ol, ot, or, ob) -> {
            View listView = rvRef.get();
            if (listView != null) {
                syncOverlayInset(listView, overlay);
            }
        };
        rv.addOnLayoutChangeListener(layoutSync);
        wrapper.addOnLayoutChangeListener(layoutSync);

        // MIUIX ActionBarImpl.t0() repositions registered RecyclerViews via offsetTopAndBottom()
        // (which does not fire OnLayoutChangeListener) and collapses/expands ActionBarContainer on
        // scroll. A lightweight OnPreDrawListener keeps the search bar locked right below
        // ActionBarContainer + tabs at 60/120fps with zero mutations on steady frames.
        ViewTreeObserver.OnPreDrawListener preDrawSync = () -> {
            View listView = rvRef.get();
            if (listView != null && listView.isAttachedToWindow()) {
                syncOverlayInset(listView, overlay);
            }
            return true;
        };
        rv.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                ensureOverlayAttached(v, overlay);
                attachPreDrawListener(v, preDrawSync, overlay);
                syncOverlayInset(v, overlay);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                detachPreDrawListener(v, preDrawSync, overlay);
                overlay.wrapper.setVisibility(View.GONE);
                if (overlay.wrapper.getParent() instanceof ViewGroup p && p != v.getParent()) {
                    p.removeView(overlay.wrapper);
                }
            }
        });
        if (rv.isAttachedToWindow()) {
            attachPreDrawListener(rv, preDrawSync, overlay);
        }
        return overlay;
    }

    private static boolean isNightMode(Context ctx) {
        return (ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static void applyOverlayThemeColors(Context ctx, SearchOverlay overlay, boolean dark) {
        int textColor = resolveThemeColor(ctx, android.R.attr.textColorPrimary,
                dark ? 0xFFEBEBEB : 0xFF1C1C1E);
        int hintColor = resolveThemeColor(ctx, android.R.attr.textColorHint,
                dark ? 0x99FFFFFF : 0x80000000);
        int cardBg = resolveThemeColor(ctx, android.R.attr.windowBackground,
                dark ? 0xFF000000 : 0xFFF7F7F7) | 0xFF000000;
        overlay.wrapper.setBackgroundColor(cardBg);
        overlay.pill.setColor(dark ? 0xFF242426 : 0xFFEEEEF2);
        overlay.pill.setStroke(Math.max(1, Math.round(overlay.density * 0.75f)),
                dark ? 0x2EFFFFFF : 0x1E000000);
        overlay.input.setTextColor(textColor);
        overlay.input.setHintTextColor(hintColor);
        overlay.clearBtn.setTextColor(hintColor);
        overlay.darkMode = dark;
    }

    private static void attachPreDrawListener(View rv, ViewTreeObserver.OnPreDrawListener listener,
                                              SearchOverlay overlay) {
        try {
            if (overlay.preDrawAttached) return;
            ViewTreeObserver vto = rv.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnPreDrawListener(listener);
                overlay.attachedVtoRef = new WeakReference<>(vto);
                overlay.preDrawAttached = true;
            }
        } catch (Throwable ignored) { }
    }

    private static void detachPreDrawListener(View rv, ViewTreeObserver.OnPreDrawListener listener,
                                              SearchOverlay overlay) {
        try {
            if (!overlay.preDrawAttached) return;
            ViewTreeObserver prev = overlay.attachedVtoRef.get();
            if (prev != null && prev.isAlive()) {
                prev.removeOnPreDrawListener(listener);
            }
            ViewTreeObserver cur = rv.getViewTreeObserver();
            if (cur != null && cur != prev && cur.isAlive()) {
                cur.removeOnPreDrawListener(listener);
            }
        } catch (Throwable ignored) {
        } finally {
            overlay.attachedVtoRef = new WeakReference<>(null);
            overlay.preDrawAttached = false;
        }
    }

    private void installImeDismissTouchListener(View rv, EditText input) {
        if (rv.getTag(IME_DISMISS_TOUCH_TAG) != null) return;
        try {
            ClassLoader rvLoader = rv.getClass().getClassLoader();
            Class<?> listenerCls = Class.forName(ON_ITEM_TOUCH_LISTENER, false, rvLoader);
            Method addListener = rv.getClass().getMethod("addOnItemTouchListener", listenerCls);
            Context ctx = rv.getContext();
            int rawSlop = ctx != null ? ViewConfiguration.get(ctx).getScaledTouchSlop() : 24;
            final int touchSlop = Math.max(8, rawSlop);
            final float[] downXY = {Float.NaN, Float.NaN};
            final int[] activePointer = {MotionEvent.INVALID_POINTER_ID};
            WeakReference<EditText> inputRef = new WeakReference<>(input);
            Object proxy = Proxy.newProxyInstance(
                    listenerCls.getClassLoader(),
                    new Class<?>[]{listenerCls},
                    (pObj, method, args) -> {
                        String name = method.getName();
                        if ("onInterceptTouchEvent".equals(name)) {
                            if (args != null && args.length >= 2 && args[1] instanceof MotionEvent ev) {
                                int action = ev.getActionMasked();
                                if (action == MotionEvent.ACTION_DOWN) {
                                    activePointer[0] = ev.getPointerId(0);
                                    downXY[0] = ev.getX(0);
                                    downXY[1] = ev.getY(0);
                                } else if (action == MotionEvent.ACTION_MOVE) {
                                    EditText et = inputRef.get();
                                    if (et != null && et.hasFocus() && !Float.isNaN(downXY[0])) {
                                        int idx = activePointer[0] != MotionEvent.INVALID_POINTER_ID
                                                ? ev.findPointerIndex(activePointer[0]) : 0;
                                        if (idx < 0) idx = 0;
                                        float dx = Math.abs(ev.getX(idx) - downXY[0]);
                                        float dy = Math.abs(ev.getY(idx) - downXY[1]);
                                        if (dx > touchSlop || dy > touchSlop) {
                                            hideSoftKeyboard(et);
                                            et.clearFocus();
                                            downXY[0] = Float.NaN;
                                            downXY[1] = Float.NaN;
                                        }
                                    }
                                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                                    activePointer[0] = MotionEvent.INVALID_POINTER_ID;
                                    downXY[0] = Float.NaN;
                                    downXY[1] = Float.NaN;
                                }
                            }
                            return Boolean.FALSE;
                        }
                        if ("hashCode".equals(name)) return System.identityHashCode(pObj);
                        if ("equals".equals(name)) return args != null && args.length == 1 && pObj == args[0];
                        if ("toString".equals(name)) return "XSecurityBackupImeDismissListener";
                        return null;
                    });
            addListener.invoke(rv, proxy);
            rv.setTag(IME_DISMISS_TOUCH_TAG, proxy);
        } catch (Throwable ignored) { }
    }

    private static ViewGroup.LayoutParams createOverlayLayoutParams(ViewGroup host) {
        if (host instanceof RelativeLayout) {
            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            return lp;
        }
        if (host instanceof FrameLayout) {
            return new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP);
        }
        return new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static void syncOverlayInset(View rv, SearchOverlay overlay) {
        if (!rv.isAttachedToWindow() || !rv.isShown()) {
            if (overlay.wrapper.getVisibility() != View.GONE) {
                overlay.wrapper.setVisibility(View.GONE);
                if (overlay.input.hasFocus()) {
                    hideSoftKeyboard(overlay.input);
                    overlay.input.clearFocus();
                }
            }
            return;
        }
        Context ctx = rv.getContext();
        if (ctx != null) {
            boolean dark = isNightMode(ctx);
            if (dark != overlay.darkMode) {
                applyOverlayThemeColors(ctx, overlay, dark);
            }
        }
        ensureOverlayAttached(rv, overlay);
        ViewParent wrapperParent = overlay.wrapper.getParent();
        if (!(wrapperParent instanceof View wrapperHost)) return;

        View abc = resolveTopActionBarContainer(rv, overlay);
        if (abc != null && abc.getVisibility() == View.VISIBLE && abc.getHeight() <= 0) {
            // ActionBarContainer has not completed its initial measure/layout yet; keep hidden
            // instead of placing the search bar at y=0 behind or over the title bar.
            if (overlay.wrapper.getVisibility() == View.VISIBLE) {
                overlay.wrapper.setVisibility(View.INVISIBLE);
            }
            return;
        }

        int measured = overlay.wrapper.getHeight();
        int barHeight = measured > 0 ? measured : overlay.estimatedHeightPx;
        int currentTop = rv.getPaddingTop();
        int rvTop = rv.getTop();
        int rvWidth = rv.getWidth();
        if (rvWidth > 0 && rvWidth != overlay.lastRvWidth) {
            overlay.lastRvWidth = rvWidth;
            overlay.maxObservedRvTop = Integer.MIN_VALUE;
            overlay.paddingLockedWithValidBar = false;
        }

        int abcBottomInRvHost = computeViewBottomInTarget(abc, rv.getParent(), overlay.tmpLocA, overlay.tmpLocB);
        int abcBottomInWrapperHost = computeViewBottomInTarget(abc, wrapperHost, overlay.tmpLocA, overlay.tmpLocB);

        // Update RecyclerView top padding ONLY at rest / layout setup (initial mount, stock
        // padding change, bar height measurement, or ActionBarImpl.t0() initial downward offset).
        // Never mutate rv.setPadding() while MIUIX ActionBarImpl.v1() scrolls rv upward via
        // offsetTopAndBottom(), eliminating the 120 Hz requestLayout() scroll fight.
        boolean stockChangedPadding = currentTop != overlay.lastAppliedRvPaddingTop;
        boolean barHeightChanged = barHeight != overlay.lastAppliedBarHeight;
        boolean rvRestingTopGrew = rvTop > overlay.maxObservedRvTop;
        boolean awaitingValidBar = !overlay.paddingLockedWithValidBar && abcBottomInRvHost > 0;
        if (stockChangedPadding || barHeightChanged || rvRestingTopGrew || awaitingValidBar) {
            if (rvRestingTopGrew) {
                overlay.maxObservedRvTop = rvTop;
            }
            int[] result = overlay.insetTracker.update(currentTop, rvTop, abcBottomInRvHost, barHeight);
            int desiredTotalTop = result[1];
            overlay.lastAppliedRvPaddingTop = desiredTotalTop;
            overlay.lastAppliedBarHeight = barHeight;
            if (abcBottomInRvHost > 0 && measured > 0) {
                overlay.paddingLockedWithValidBar = true;
            }
            if (currentTop != desiredTotalTop) {
                rv.setPadding(rv.getPaddingLeft(), desiredTotalTop,
                        rv.getPaddingRight(), rv.getPaddingBottom());
            }
        }

        int overlayTop;
        if (abcBottomInWrapperHost > 0) {
            overlayTop = abcBottomInWrapperHost;
        } else {
            int rvTopInWrapperHost = computeViewTopInTarget(rv, wrapperHost, overlay.tmpLocA, overlay.tmpLocB);
            overlayTop = Math.max(0, rvTopInWrapperHost + overlay.insetTracker.basePaddingTop());
        }
        int hostHeight = wrapperHost.getHeight();
        if (hostHeight > barHeight) {
            overlayTop = Math.min(overlayTop, hostHeight - barHeight);
        }
        if (abc != null) {
            float desiredZ = Math.max(0f, abc.getZ());
            if (Math.abs(overlay.wrapper.getTranslationZ() - desiredZ) > 0.1f) {
                overlay.wrapper.setTranslationZ(desiredZ);
            }
        }
        if (overlay.wrapper.getVisibility() != View.VISIBLE) {
            overlay.wrapper.setVisibility(View.VISIBLE);
        }
        if (Math.abs(overlay.wrapper.getTranslationY() - overlayTop) > 0.5f) {
            overlay.wrapper.setTranslationY(overlayTop);
        }
    }

    private static int computeViewBottomInTarget(View view, Object targetObj, int[] locA, int[] locB) {
        if (view == null || !(targetObj instanceof View target)
                || view.getVisibility() != View.VISIBLE || view.getHeight() <= 0) {
            return 0;
        }
        view.getLocationInWindow(locA);
        target.getLocationInWindow(locB);
        return Math.max(0, (locA[1] + view.getHeight()) - locB[1]);
    }

    private static int computeViewTopInTarget(View view, View target, int[] locA, int[] locB) {
        if (view == null || target == null) return 0;
        view.getLocationInWindow(locA);
        target.getLocationInWindow(locB);
        return Math.max(0, locA[1] - locB[1]);
    }

    private static View resolveTopActionBarContainer(View rv, SearchOverlay overlay) {
        View cached = overlay.topActionBarRef.get();
        if (cached != null && cached.isAttachedToWindow()
                && cached.getVisibility() == View.VISIBLE && cached.getHeight() > 0) {
            return cached;
        }
        View root = rv.getRootView();
        if (!(root instanceof ViewGroup rootGroup)) return null;
        int rootHeight = rootGroup.getHeight();
        int maxTopY = rootHeight > 0 ? rootHeight / 2 : Integer.MAX_VALUE;
        View found = findTopActionBarContainer(rootGroup, maxTopY, overlay.tmpLocA, 0, true);
        if (found != null && found.getHeight() > 0) {
            overlay.topActionBarRef = new WeakReference<>(found);
            return found;
        }
        overlay.topActionBarRef = new WeakReference<>(null);
        return findTopActionBarContainer(rootGroup, maxTopY, overlay.tmpLocA, 0, false);
    }

    private static View findTopActionBarContainer(View view, int maxTopY, int[] loc, int depth,
                                                  boolean requirePositiveHeight) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE) return null;
        String clsName = view.getClass().getName();
        if (clsName.endsWith(".ActionBarContainer")
                && (!requirePositiveHeight || view.getHeight() > 0)) {
            view.getLocationInWindow(loc);
            if (loc[1] < maxTopY) {
                return view;
            }
        }
        if (view instanceof ViewGroup group) {
            int count = group.getChildCount();
            for (int i = 0; i < count; i++) {
                View hit = findTopActionBarContainer(group.getChildAt(i), maxTopY, loc,
                        depth + 1, requirePositiveHeight);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private void applyQueryToList(Object listObj, Object adapter, String rawQuery) {
        FilterState state = getOrCreateFilterState(listObj);
        String trimmed = rawQuery == null ? "" : rawQuery.trim();
        boolean wasActive = state.isActive();
        state.query = trimmed;
        boolean nowActive = state.isActive();

        List<?> groups = readGroups(listObj);
        SparseBooleanArray expanded = readExpandedArray(listObj);
        if (groups == null || expanded == null) {
            notifyAdapterSafely(adapter);
            return;
        }

        int groupCount = groups.size();
        boolean[] currentExpanded = readExpandedSnapshot(expanded, groupCount);

        if (nowActive) {
            if (!wasActive && state.savedExpanded == null) {
                state.savedExpanded = currentExpanded.clone();
            }
            rebuildFilterIndices(groups, state);
            boolean[] nextExpanded = computeExpandedForFilter(
                    currentExpanded, state.savedExpanded, true, state.filteredChildIndices);
            writeExpandedSnapshot(expanded, nextExpanded);
        } else {
            state.filteredChildIndices = null;
            state.fingerprint = 0L;
            if (state.savedExpanded != null) {
                boolean[] restored = computeExpandedForFilter(
                        currentExpanded, state.savedExpanded, false, null);
                writeExpandedSnapshot(expanded, restored);
                state.savedExpanded = null;
            }
        }
        notifyAdapterSafely(adapter);
    }

    private void refreshSnapshotIfDatasetChanged(Object listObj, FilterState state) {
        List<?> groups = readGroups(listObj);
        if (groups == null) return;
        long fp = computeGroupsFingerprint(groups);
        if (!shouldRefreshSnapshot(state.filteredChildIndices != null, state.fingerprint, fp)) {
            return;
        }
        rebuildFilterIndices(groups, state);
        state.fingerprint = fp;
        SparseBooleanArray expanded = readExpandedArray(listObj);
        if (expanded != null && state.isActive()) {
            boolean[] cur = readExpandedSnapshot(expanded, groups.size());
            boolean[] next = computeExpandedForFilter(
                    cur, state.savedExpanded, true, state.filteredChildIndices);
            writeExpandedSnapshot(expanded, next);
        }
    }

    static boolean shouldRefreshSnapshot(boolean hasExistingSnapshot, long previousFingerprint,
                                         long currentFingerprint) {
        return !hasExistingSnapshot || previousFingerprint != currentFingerprint;
    }

    private void rebuildFilterIndices(List<?> groups, FilterState state) {
        int groupCount = groups.size();
        int[][] filtered = new int[groupCount][];
        for (int g = 0; g < groupCount; g++) {
            Object group = groups.get(g);
            if (group == null) continue;
            int cat = readCategoryType(group);
            if (!shouldFilterGroupCategory(cat)) {
                filtered[g] = null;
                continue;
            }
            List<?> children = readChildren(group);
            if (children == null || children.isEmpty()) {
                filtered[g] = new int[0];
                continue;
            }
            int childCount = children.size();
            List<String> labels = new ArrayList<>(childCount);
            List<String> pkgs = new ArrayList<>(childCount);
            for (int c = 0; c < childCount; c++) {
                Object child = children.get(c);
                labels.add(readChildLabel(child));
                pkgs.add(readChildPackage(child));
            }
            filtered[g] = computeMatchingChildIndices(labels, pkgs, state.query);
        }
        state.filteredChildIndices = filtered;
        state.fingerprint = computeGroupsFingerprint(groups);
    }

    private long computeGroupsFingerprint(List<?> groups) {
        int groupCount = groups.size();
        int totalChildren = 0;
        long hash = 0xCBF29CE484222325L;
        hash = (hash ^ groupCount) * 0x100000001B3L;
        for (int g = 0; g < groupCount; g++) {
            List<?> children = readChildren(groups.get(g));
            if (children == null) {
                hash = (hash ^ -1) * 0x100000001B3L;
                continue;
            }
            int n = children.size();
            totalChildren += n;
            hash = (hash ^ n) * 0x100000001B3L;
            for (int c = 0; c < n; c++) {
                Object child = children.get(c);
                String lbl = readChildLabel(child);
                String pkg = readChildPackage(child);
                hash = (hash ^ (lbl != null ? lbl.hashCode() : 0)) * 0x100000001B3L;
                hash = (hash ^ (pkg != null ? pkg.hashCode() : 0)) * 0x100000001B3L;
            }
        }
        hash = (hash ^ totalChildren) * 0x100000001B3L;
        return hash == 0L ? 1L : hash;
    }

    private int computeVisibleInGroup(Object listObj, FilterState state, int groupIdx) {
        List<?> groups = readGroups(listObj);
        SparseBooleanArray expanded = readExpandedArray(listObj);
        if (groups == null || expanded == null || groupIdx < 0 || groupIdx >= groups.size()) {
            return 1;
        }
        boolean isExp = expanded.get(groupIdx);
        int rawCount = readChildrenSize(groups.get(groupIdx));
        int[] indices = state.filteredChildIndices != null && groupIdx < state.filteredChildIndices.length
                ? state.filteredChildIndices[groupIdx] : null;
        return visibleCountForGroup(isExp, rawCount, indices);
    }

    private int computeVisibleTotalForList(Object listObj, FilterState state) {
        List<?> groups = readGroups(listObj);
        SparseBooleanArray expanded = readExpandedArray(listObj);
        if (groups == null || expanded == null) return 0;
        int n = groups.size();
        boolean[] exp = readExpandedSnapshot(expanded, n);
        int[] rawCounts = readRawChildCounts(groups);
        return computeVisibleTotal(exp, rawCounts, state.filteredChildIndices);
    }

    private int[] resolveFlatPositionForList(Object listObj, FilterState state, int flatPos) {
        List<?> groups = readGroups(listObj);
        SparseBooleanArray expanded = readExpandedArray(listObj);
        if (groups == null || expanded == null) return null;
        int n = groups.size();
        boolean[] exp = readExpandedSnapshot(expanded, n);
        int[] rawCounts = readRawChildCounts(groups);
        return resolveFlatPosition(flatPos, exp, rawCounts, state.filteredChildIndices);
    }

    private int computeFlatGroupIndexForList(Object listObj, FilterState state, int targetGroupIdx) {
        List<?> groups = readGroups(listObj);
        SparseBooleanArray expanded = readExpandedArray(listObj);
        if (groups == null || expanded == null) return 0;
        int n = groups.size();
        boolean[] exp = readExpandedSnapshot(expanded, n);
        int[] rawCounts = readRawChildCounts(groups);
        return computeFlatGroupIndex(targetGroupIdx, exp, rawCounts, state.filteredChildIndices);
    }

    // --- Pure testable filtering, mapping, auto-expand, and top-inset logic ---

    /**
     * Expandable app/item groups in com.miui.backup.bean.Category:
     * 6 = Third party apps and app data, 4/5 = Third party apk/data, 2 = QQ & WeChat,
     * 1 = Other system app data, 13 = SMS, contacts, and call history.
     * Media/files groups (0 = Images, 3 = Audio/videos/files) are non-expandable.
     */
    static boolean shouldFilterGroupCategory(int categoryType) {
        return categoryType == 6 || categoryType == 4 || categoryType == 5
                || categoryType == 2 || categoryType == 1 || categoryType == 13;
    }

    static int[] computeMatchingChildIndices(List<String> labels, List<String> packages, String query) {
        if (labels == null && packages == null) return new int[0];
        int count = Math.max(labels != null ? labels.size() : 0, packages != null ? packages.size() : 0);
        int[] buf = new int[count];
        int out = 0;
        for (int i = 0; i < count; i++) {
            String label = labels != null && i < labels.size() ? labels.get(i) : null;
            String pkg = packages != null && i < packages.size() ? packages.get(i) : null;
            if (AppSearch.matches(label, pkg, query)) {
                buf[out++] = i;
            }
        }
        if (out == count) return buf;
        int[] trimmed = new int[out];
        System.arraycopy(buf, 0, trimmed, 0, out);
        return trimmed;
    }

    static int countValidFilteredIndices(int[] filteredIndices, int rawChildCount) {
        if (filteredIndices == null || filteredIndices.length == 0 || rawChildCount <= 0) return 0;
        // Fast path: computeMatchingChildIndices produces strictly ascending non-negative indices.
        if (filteredIndices[0] >= 0 && filteredIndices[filteredIndices.length - 1] < rawChildCount) {
            return filteredIndices.length;
        }
        int valid = 0;
        for (int idx : filteredIndices) {
            if (idx >= 0 && idx < rawChildCount) valid++;
        }
        return valid;
    }

    static int resolveValidFilteredIndex(int[] filteredIndices, int rawChildCount, int offset) {
        if (filteredIndices == null || offset < 0 || rawChildCount <= 0) return -1;
        if (filteredIndices.length > offset
                && filteredIndices[0] >= 0
                && filteredIndices[filteredIndices.length - 1] < rawChildCount) {
            return filteredIndices[offset];
        }
        int seen = 0;
        for (int idx : filteredIndices) {
            if (idx >= 0 && idx < rawChildCount) {
                if (seen == offset) return idx;
                seen++;
            }
        }
        return -1;
    }

    static int visibleCountForGroup(boolean expanded, int rawChildCount, int[] filteredIndices) {
        if (!expanded) return 1;
        int safeRaw = Math.max(0, rawChildCount);
        int childCount = filteredIndices != null
                ? countValidFilteredIndices(filteredIndices, safeRaw)
                : safeRaw;
        return childCount + 1;
    }

    static int computeVisibleTotal(boolean[] expanded, int[] rawChildCounts, int[][] filteredIndices) {
        int n = Math.min(expanded.length, rawChildCounts.length);
        int total = 0;
        for (int g = 0; g < n; g++) {
            int[] idx = filteredIndices != null && g < filteredIndices.length ? filteredIndices[g] : null;
            total += visibleCountForGroup(expanded[g], rawChildCounts[g], idx);
        }
        return total;
    }

    static int computeFlatGroupIndex(int targetGroupIdx, boolean[] expanded,
                                     int[] rawChildCounts, int[][] filteredIndices) {
        int limit = Math.min(Math.max(0, targetGroupIdx), Math.min(expanded.length, rawChildCounts.length));
        int flat = 0;
        for (int g = 0; g < limit; g++) {
            int[] idx = filteredIndices != null && g < filteredIndices.length ? filteredIndices[g] : null;
            flat += visibleCountForGroup(expanded[g], rawChildCounts[g], idx);
        }
        return flat;
    }

    /**
     * Translates a flat RecyclerView adapter position to {@code [posType, groupIdx, realChildIdx]}.
     * For child rows, {@code realChildIdx} is the original index into the untouched
     * {@code GroupInfo}'s backing {@code ArrayList<ChildInfo>}.
     */
    static int[] resolveFlatPosition(int flatPos, boolean[] expanded,
                                     int[] rawChildCounts, int[][] filteredIndices) {
        if (flatPos < 0) return null;
        int n = Math.min(expanded.length, rawChildCounts.length);
        int rem = flatPos;
        for (int g = 0; g < n; g++) {
            int[] idx = filteredIndices != null && g < filteredIndices.length ? filteredIndices[g] : null;
            int vis = visibleCountForGroup(expanded[g], rawChildCounts[g], idx);
            if (rem == 0) {
                return new int[]{POS_TYPE_GROUP, g, -1};
            }
            if (rem < vis) {
                int offset = rem - 1;
                int safeRaw = Math.max(0, rawChildCounts[g]);
                int realChildIdx = idx != null
                        ? resolveValidFilteredIndex(idx, safeRaw, offset)
                        : (offset < safeRaw ? offset : -1);
                if (realChildIdx < 0) return null;
                return new int[]{POS_TYPE_CHILD, g, realChildIdx};
            }
            rem -= vis;
        }
        return null;
    }

    /**
     * Auto-expands every filtered group that has at least one match while a query is active,
     * and restores the exact pre-search expanded state when the query is cleared.
     */
    static boolean[] computeExpandedForFilter(boolean[] currentExpanded, boolean[] savedExpanded,
                                              boolean filterActive, int[][] filteredIndices) {
        int n = currentExpanded.length;
        boolean[] out = new boolean[n];
        if (!filterActive) {
            for (int g = 0; g < n; g++) {
                out[g] = savedExpanded != null && g < savedExpanded.length
                        ? savedExpanded[g] : currentExpanded[g];
            }
            return out;
        }
        for (int g = 0; g < n; g++) {
            int[] idx = filteredIndices != null && g < filteredIndices.length ? filteredIndices[g] : null;
            if (idx != null) {
                out[g] = idx.length > 0;
            } else {
                out[g] = currentExpanded[g];
            }
        }
        return out;
    }

    static String[] searchLabelsForLanguage(String language) {
        if (language == null) return new String[]{"Search apps", "Clear"};
        return switch (language.toLowerCase(Locale.ROOT)) {
            case "tr" -> new String[]{"Uygulama ara", "Temizle"};
            case "ru" -> new String[]{"Поиск приложений", "Очистить"};
            case "es" -> new String[]{"Buscar aplicaciones", "Borrar"};
            case "zh" -> new String[]{"搜索应用", "清除"};
            default -> new String[]{"Search apps", "Clear"};
        };
    }

    /**
     * Tracks stock MIUIX ActionBar top offset ({@code rv.getTop()} via {@code offsetTopAndBottom}
     * and {@code ActionBarContainer}'s bottom in host coordinates) plus stock {@code paddingTop}
     * versus our added search bar height, so the search bar always sits below the entire ActionBar
     * and tab bar without ever double-adding {@code paddingTop}.
     */
    static final class TopInsetTracker {
        private int basePaddingTop;
        private int lastAppliedPaddingTop = -1;

        int basePaddingTop() {
            return basePaddingTop;
        }

        /**
         * @return {@code [overlayTranslationY, desiredRecyclerPaddingTop]}
         */
        int[] update(int currentRecyclerPaddingTop, int rvTop,
                     int actionBarBottomInHost, int barHeightPx) {
            int safeBar = Math.max(0, barHeightPx);
            if (currentRecyclerPaddingTop != lastAppliedPaddingTop) {
                basePaddingTop = Math.max(0, currentRecyclerPaddingTop);
            }
            int contentStartFromRv = rvTop + basePaddingTop;
            int overlayTop = Math.max(0, Math.max(contentStartFromRv, actionBarBottomInHost));
            int desiredTotalPadding = Math.max(basePaddingTop, overlayTop - rvTop) + safeBar;
            lastAppliedPaddingTop = desiredTotalPadding;
            return new int[]{overlayTop, desiredTotalPadding};
        }
    }

    // --- Reflection & UI helpers ---

    private FilterState getActiveFilterState(Object listObj) {
        if (listObj == null) return null;
        synchronized (filterLock) {
            FilterState st = statesByExpandableList.get(listObj);
            return (st != null && st.isActive()) ? st : null;
        }
    }

    private FilterState getOrCreateFilterState(Object listObj) {
        synchronized (filterLock) {
            FilterState st = statesByExpandableList.get(listObj);
            if (st == null) {
                st = new FilterState();
                statesByExpandableList.put(listObj, st);
            }
            return st;
        }
    }

    private Object getExpandableList(Object adapter) {
        if (adapter == null || adapterExpandableListField == null) return null;
        try {
            return adapterExpandableListField.get(adapter);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private List<?> readGroups(Object listObj) {
        if (listObj == null || listGroupsField == null) return null;
        try {
            Object v = listGroupsField.get(listObj);
            return v instanceof List<?> l ? l : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private SparseBooleanArray readExpandedArray(Object listObj) {
        if (listObj == null || listExpandedField == null) return null;
        try {
            Object v = listExpandedField.get(listObj);
            return v instanceof SparseBooleanArray s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private List<?> readChildren(Object groupObj) {
        if (groupObj == null || groupChildrenField == null) return null;
        try {
            Object v = groupChildrenField.get(groupObj);
            return v instanceof List<?> l ? l : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private int readChildrenSize(Object groupObj) {
        List<?> children = readChildren(groupObj);
        return children != null ? children.size() : 0;
    }

    private int[] readRawChildCounts(List<?> groups) {
        int n = groups.size();
        int[] counts = new int[n];
        for (int i = 0; i < n; i++) {
            counts[i] = readChildrenSize(groups.get(i));
        }
        return counts;
    }

    private int readCategoryType(Object groupObj) {
        if (groupObj == null || categoryTypeField == null) return -1;
        try {
            return categoryTypeField.getInt(groupObj);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private String readChildLabel(Object childObj) {
        if (childObj == null || childLabelField == null) return null;
        try {
            Object v = childLabelField.get(childObj);
            return v instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String readChildPackage(Object childObj) {
        if (childObj == null || childPackageField == null) return null;
        try {
            Object v = childPackageField.get(childObj);
            return v instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private int readPositionGroupIndex(Object posObj) {
        if (posGroupPosField != null) {
            try {
                return posGroupPosField.getInt(posObj);
            } catch (Throwable ignored) { }
        }
        try {
            String s = posObj.toString();
            int idx = s.indexOf("groupPos=");
            if (idx >= 0) {
                int start = idx + 9;
                int end = start;
                while (end < s.length() && s.charAt(end) >= '0' && s.charAt(end) <= '9') end++;
                if (end > start) {
                    return Integer.parseInt(s.substring(start, end));
                }
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    private static Field probePositionGroupField(Class<?> posCls, Method obtainMethod) {
        try {
            Object sample = obtainMethod.invoke(null, POS_TYPE_GROUP, 77711, 88822, 99933);
            if (sample != null) {
                for (Field f : posCls.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType() != int.class) continue;
                    f.setAccessible(true);
                    if (f.getInt(sample) == 77711) {
                        return f;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private void notifyAdapterSafely(Object adapter) {
        if (adapter == null || adapterNotifyChangedMethod == null) return;
        refreshingInNotify.set(Boolean.TRUE);
        try {
            adapterNotifyChangedMethod.invoke(adapter);
        } catch (Throwable ignored) {
        } finally {
            refreshingInNotify.set(Boolean.FALSE);
        }
    }

    private static boolean[] readExpandedSnapshot(SparseBooleanArray arr, int size) {
        boolean[] out = new boolean[size];
        for (int i = 0; i < size; i++) {
            out[i] = arr.get(i);
        }
        return out;
    }

    private static void writeExpandedSnapshot(SparseBooleanArray arr, boolean[] values) {
        for (int i = 0; i < values.length; i++) {
            arr.put(i, values[i]);
        }
    }

    private static void hideSoftKeyboard(View view) {
        try {
            InputMethodManager imm = (InputMethodManager) view.getContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
        } catch (Throwable ignored) { }
    }

    private static void showSoftKeyboard(View view) {
        try {
            InputMethodManager imm = (InputMethodManager) view.getContext()
                    .getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
        } catch (Throwable ignored) { }
    }

    private static int resolveThemeColor(Context ctx, int attr, int fallback) {
        try {
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(attr, tv, true)) {
                if (tv.resourceId != 0) return ctx.getColor(tv.resourceId);
                return tv.data;
            }
        } catch (Throwable ignored) { }
        return fallback;
    }

    private static String[] searchLabels(Context ctx) {
        try {
            Locale locale = ctx.getResources().getConfiguration().getLocales().get(0);
            if (locale != null) return searchLabelsForLanguage(locale.getLanguage());
        } catch (Throwable ignored) { }
        return searchLabelsForLanguage("en");
    }

    private static Field findUniqueField(Class<?> owner, Class<?> exactType)
            throws NoSuchFieldException {
        Field match = null;
        for (Field f : owner.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType() == exactType) {
                if (match != null) {
                    throw new NoSuchFieldException("Ambiguous field of type " + exactType.getName()
                            + " in " + owner.getName());
                }
                match = f;
            }
        }
        if (match == null) {
            throw new NoSuchFieldException("Missing field of type " + exactType.getName()
                    + " in " + owner.getName());
        }
        match.setAccessible(true);
        return match;
    }

    private static Field findUniqueFieldAssignable(Class<?> owner, Class<?> superType)
            throws NoSuchFieldException {
        Field match = null;
        for (Field f : owner.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (superType.isAssignableFrom(f.getType())) {
                if (match != null) {
                    throw new NoSuchFieldException("Ambiguous assignable field " + superType.getName()
                            + " in " + owner.getName());
                }
                match = f;
            }
        }
        if (match == null) {
            throw new NoSuchFieldException("Missing assignable field " + superType.getName()
                    + " in " + owner.getName());
        }
        match.setAccessible(true);
        return match;
    }

    private static Method findInstanceMethod(Class<?> owner, Class<?> returnType, Class<?>... params)
            throws NoSuchMethodException {
        Method match = null;
        for (Method m : owner.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())
                    || m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (m.getReturnType() == returnType && matchesParams(m.getParameterTypes(), params)) {
                if (match != null) {
                    throw new NoSuchMethodException("Ambiguous method returning "
                            + returnType.getName() + " in " + owner.getName());
                }
                match = m;
            }
        }
        if (match == null) {
            throw new NoSuchMethodException("Missing method returning "
                    + returnType.getName() + " in " + owner.getName());
        }
        match.setAccessible(true);
        return match;
    }

    private static Method findStaticMethod(Class<?> owner, Class<?> returnType, Class<?>... params)
            throws NoSuchMethodException {
        Method match = null;
        for (Method m : owner.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || m.isBridge() || m.isSynthetic()) continue;
            if (m.getReturnType() == returnType && matchesParams(m.getParameterTypes(), params)) {
                if (match != null) {
                    throw new NoSuchMethodException("Ambiguous static method returning "
                            + returnType.getName() + " in " + owner.getName());
                }
                match = m;
            }
        }
        if (match == null) {
            throw new NoSuchMethodException("Missing static method returning "
                    + returnType.getName() + " in " + owner.getName());
        }
        match.setAccessible(true);
        return match;
    }

    private static boolean matchesParams(Class<?>[] actual, Class<?>[] expected) {
        if (actual.length != expected.length) return false;
        for (int i = 0; i < actual.length; i++) {
            if (actual[i] != expected[i]) return false;
        }
        return true;
    }

    private static final class FilterState {
        volatile String query = "";
        volatile int[][] filteredChildIndices;
        volatile boolean[] savedExpanded;
        volatile long fingerprint;
        volatile WeakReference<Object> adapterRef = new WeakReference<>(null);

        boolean isActive() {
            String q = query;
            return q != null && !q.isEmpty();
        }
    }

    private static final class SearchOverlay {
        final FrameLayout wrapper;
        final EditText input;
        final TextView clearBtn;
        final GradientDrawable pill;
        final int estimatedHeightPx;
        final float density;
        final TopInsetTracker insetTracker = new TopInsetTracker();
        final int[] tmpLocA = new int[2];
        final int[] tmpLocB = new int[2];
        boolean darkMode;
        boolean preDrawAttached;
        boolean paddingLockedWithValidBar;
        int lastAppliedRvPaddingTop = -1;
        int lastAppliedBarHeight = -1;
        int lastRvWidth = -1;
        int maxObservedRvTop = Integer.MIN_VALUE;
        WeakReference<ViewTreeObserver> attachedVtoRef = new WeakReference<>(null);
        WeakReference<View> topActionBarRef = new WeakReference<>(null);
        WeakReference<Object> listRef = new WeakReference<>(null);
        WeakReference<Object> adapterRef = new WeakReference<>(null);

        SearchOverlay(FrameLayout wrapper, EditText input, TextView clearBtn,
                      GradientDrawable pill, int estimatedHeightPx, float density) {
            this.wrapper = wrapper;
            this.input = input;
            this.clearBtn = clearBtn;
            this.pill = pill;
            this.estimatedHeightPx = estimatedHeightPx;
            this.density = density;
        }
    }
}
