package io.github.leekin2.xsecurity;

import android.content.Context;
import android.view.View;
import android.widget.ImageView;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Global-ROM VoLTE / VoNR status bar icons on a China HyperOS build. The SystemUI code is the
 * same in both regions (compared with the global nezha OS4.0.0.10 SystemUI); only two
 * IS_INTERNATIONAL_BUILD checks differ for this icon:
 *  - MiuiOperatorCustomizedPolicy.getMiuiOperatorConfig picks the boxed Vo/LTE and Vo/NR
 *    drawables from the carrier's getStatusBarVolteType on global, the "HD" drawable on China;
 *  - MiuiMobileIconBinder starts the VoLTE visibility collector only on global.
 * Both are reproduced here exactly as the global code runs them. Visibility still comes from
 * Xiaomi's own flows (IMS registration broadcast, VoNR state, Wi-Fi, airplane, satellite); the
 * region flag, carrier settings and IMS itself are never changed.
 */
final class ImsIconHooks {
    private static final String PKG = "com.android.systemui";
    private static final String POLICY = "com.android.systemui.MiuiOperatorCustomizedPolicy";
    private static final String BINDER_PREFIX = "com.android.systemui.statusbar.pipeline.mobile.ui.binder.MiuiMobileIconBinder$bind$1$1$";
    private static final int DEFAULT_BINDER_INDEX = 10;
    private static final String VIEW_MODEL = "com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MiuiMobileIconViewModel";
    private static final String STACKED_VIEW_MODEL =
            "com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MiuiStackedMobileIconViewModel";
    private static final String STACKED_BINDER =
            "com.android.systemui.statusbar.pipeline.mobile.ui.binder.MiuiStackedMobileIconBinder";

    private volatile Field volteResField;
    private volatile Field vonrResField;

    private final Hooks hooks;
    private final ClassLoader loader;

    ImsIconHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        if (!Features.enabled(Features.IMS_ICONS)) return;
        if (!Features.allowTelephony()) return;
        boolean international;
        try {
            international = Class.forName("miui.os.Build", false, loader)
                    .getField("IS_INTERNATIONAL_BUILD").getBoolean(null);
        } catch (Throwable failure) {
            hooks.error("IMS icons: region unknown; original icons kept", failure);
            return;
        }
        // Apply VoLTE/VoNR drawable normalization on BOTH CN and Global/EEA ROMs so carrier types
        // that emit HD+ (stat_sys_signal_vonr_hd_plus) or HD (stat_sys_signal_hd_big) show VoNR/VoLTE.
        try { hookDrawables(); }
        catch (Throwable failure) { hooks.error("IMS icons: drawables unavailable; original icons kept", failure); }
        if (international) {
            hooks.info("IMS icons: global build; HD+/HD drawables normalized to VoNR/VoLTE");
            return;
        }
        try { hookVisibility(); }
        catch (Throwable failure) { hooks.error("IMS icons: visibility unavailable; original icons kept", failure); }
        tryHookStackedVisibility();
    }

    /** Global branch of getMiuiOperatorConfig: volteResId / vonrResId by the carrier's drawable type. */
    private void hookDrawables() throws Exception {
        Class<?> policy = Class.forName(POLICY, false, loader);
        Method config = policy.getDeclaredMethod("getMiuiOperatorConfig", int.class);
        Method type = policy.getDeclaredMethod("getStatusBarVolteType", int.class);
        type.setAccessible(true);
        Field context = field(policy, "mContext");
        hooks.install(config, chain -> {
            Object result = chain.proceed();
            if (result == null) return null;
            try {
                Object self = chain.getThisObject();
                if (self == null || !(chain.getArg(0) instanceof Integer slot)) return result;
                Context ctx = (Context) context.get(self);
                if (ctx == null) return result;
                Object kindObj = type.invoke(self, slot);
                int kind = kindObj instanceof Integer k ? k : 0;
                int volte = drawable(ctx, volteName(kind));
                if (volte == 0) volte = drawable(ctx, "stat_sys_signal_volte");
                int vonr = drawable(ctx, vonrName(kind));
                if (vonr == 0) vonr = drawable(ctx, "stat_sys_signal_vonr");
                if (volte != 0) {
                    Field vf = volteResField;
                    if (vf == null) {
                        vf = field(result.getClass(), "volteResId");
                        volteResField = vf;
                    }
                    vf.setInt(result, volte);
                }
                if (vonr != 0) {
                    Field nf = vonrResField;
                    if (nf == null) {
                        nf = field(result.getClass(), "vonrResId");
                        vonrResField = nf;
                    }
                    nf.setInt(result, vonr);
                }
            } catch (Throwable failure) {
                hooks.error("IMS icons: drawable override skipped", failure);
            }
            return result;
        });
        hooks.deoptimize(config);
        hooks.info("IMS icons: global Vo/LTE and Vo/NR drawables ready");
    }

    static String volteName(int kind) {
        switch (kind) {
            case 1: return "stat_sys_signal_volte_4g";
            case 2: return "stat_sys_signal_volte_no_frame";
            case 3: return "stat_sys_signal_volte_hd_voice";
            case 5: return "stat_sys_signal_volte_vo4g";
            default: return "stat_sys_signal_volte";
        }
    }

    static String vonrName(int kind) {
        return (kind == 1 || kind == 2)
                ? "stat_sys_signal_vonr_no_frame"
                : "stat_sys_signal_vonr";
    }

    private static int drawable(Context context, String name) {
        // R8 inlined SystemUI's R class, so resolve by name.
        return context.getResources().getIdentifier(name, "drawable", PKG);
    }

    /**
     * The binder coroutine runs, on global only:
     *   collectLatest(combine(flowCombine(vm.volteVisibleGlobal, dripEnd, $1), vm.satelliteVisible, vm.isVisible, $2), $3)
     * Run the same chain with Xiaomi's own $1/$2/$3 lambdas when the region check would skip it.
     */
    static int[] binderProbeOrder(int preferred, int max) {
        int clampedMax = Math.max(1, max);
        int[] order = new int[clampedMax];
        int pos = 0;
        if (preferred >= 1 && preferred <= clampedMax) {
            order[pos++] = preferred;
        }
        for (int i = 1; i <= clampedMax; i++) {
            if (i != preferred) order[pos++] = i;
        }
        return order;
    }

    private Class<?> resolveBinderCoroutine(Class<?> suspendLambda, Class<?> vm, Class<?> flow) throws ClassNotFoundException {
        for (int idx : binderProbeOrder(DEFAULT_BINDER_INDEX, 40)) {
            try {
                String name = BINDER_PREFIX + idx;
                Class<?> cand = Class.forName(name, false, loader);
                if (!suspendLambda.isAssignableFrom(cand)) continue;
                Field model = cand.getDeclaredField("$miuiVM");
                Field drip = cand.getDeclaredField("$dripEndFlow");
                cand.getDeclaredField("$mobileGroup");
                Field volte = cand.getDeclaredField("$volte");
                if (vm.isAssignableFrom(model.getType())
                        && flow.isAssignableFrom(drip.getType())
                        && volte.getType() == ImageView.class) {
                    // Verify nested $1/$2/$3 lambdas exist before accepting this coroutine class.
                    Class.forName(name + "$1", false, loader);
                    Class.forName(name + "$2", false, loader);
                    Class.forName(name + "$3", false, loader);
                    return cand;
                }
            } catch (Throwable ignored) { }
        }
        throw new ClassNotFoundException("MiuiMobileIconBinder VoLTE collector coroutine not found");
    }

    private void hookVisibility() throws Exception {
        Class<?> flow = type("kotlinx.coroutines.flow.Flow");
        Class<?> continuation = type("kotlin.coroutines.Continuation");
        Class<?> suspendLambda = type("kotlin.coroutines.jvm.internal.SuspendLambda");
        Class<?> fn2 = type("kotlin.jvm.functions.Function2");
        Class<?> fn3 = type("kotlin.jvm.functions.Function3");
        Class<?> fn4 = type("kotlin.jvm.functions.Function4");
        Class<?> vm = type(VIEW_MODEL);
        Class<?> binder = resolveBinderCoroutine(suspendLambda, vm, flow);
        String binderName = binder.getName();
        Field model = field(binder, "$miuiVM");
        Field drip = field(binder, "$dripEndFlow");
        Field group = field(binder, "$mobileGroup");
        Field volte = field(binder, "$volte");
        Field label = field(binder, "label");
        if (label.getType() != int.class) throw new IllegalStateException("Unknown coroutine label type");
        Class<?> wifiRule = type(binderName + "$1");
        Class<?> satelliteRule = type(binderName + "$2");
        Class<?> collectorClass = type(binderName + "$3");
        if (!suspendLambda.isAssignableFrom(wifiRule) || !fn3.isAssignableFrom(wifiRule)) {
            throw new IllegalStateException("Unexpected wifiRule lambda signature: " + wifiRule.getName());
        }
        wifiRule.getMethod("invoke", Object.class, Object.class, Object.class);
        if (!suspendLambda.isAssignableFrom(satelliteRule) || !fn4.isAssignableFrom(satelliteRule)) {
            throw new IllegalStateException("Unexpected satelliteRule lambda signature: " + satelliteRule.getName());
        }
        satelliteRule.getMethod("invoke", Object.class, Object.class, Object.class, Object.class);
        if (!suspendLambda.isAssignableFrom(collectorClass) || !fn2.isAssignableFrom(collectorClass)) {
            throw new IllegalStateException("Unexpected collector lambda signature: " + collectorClass.getName());
        }
        collectorClass.getMethod("invoke", Object.class, Object.class);
        Constructor<?> collector = collectorClass.getDeclaredConstructor(group.getType(), ImageView.class, continuation);
        collector.setAccessible(true);
        // R8 dropped the lambdas' forwarding constructors; call SuspendLambda(arity, null) on them.
        Constructor<?> lambda = suspendLambda.getDeclaredConstructor(int.class, continuation);
        Class<?> flowKt = type("kotlinx.coroutines.flow.FlowKt");
        Method flowCombine = flowKt.getMethod("flowCombine", flow, flow, fn3);
        Method combine = flowKt.getMethod("combine", flow, flow, flow, fn4);
        Method collectLatest = flowKt.getMethod("collectLatest", flow, fn2, continuation);
        Method visibleGlobal = vm.getMethod("getVolteVisibleGlobal");
        Method satellite = vm.getMethod("getSatelliteVisible");
        Method visible = vm.getMethod("isVisible");
        if (!flow.isAssignableFrom(visibleGlobal.getReturnType())
                || !flow.isAssignableFrom(satellite.getReturnType())
                || !flow.isAssignableFrom(visible.getReturnType())) {
            throw new IllegalStateException("Unexpected ViewModel Flow return type");
        }
        group.getType().getMethod("setChildVisible", View.class, boolean.class);
        Method throwOnFailure = type("kotlin.ResultKt").getMethod("throwOnFailure", Object.class);
        Object suspended = type("kotlin.coroutines.intrinsics.CoroutineSingletons").getField("COROUTINE_SUSPENDED").get(null);
        Object unit = type("kotlin.Unit").getField("INSTANCE").get(null);
        Method invoke = binder.getDeclaredMethod("invokeSuspend", Object.class);
        hooks.install(invoke, chain -> {
            Object self = chain.getThisObject();
            if (self == null) return chain.proceed();
            int state = label.getInt(self);
            if (state == 1) {
                call(throwOnFailure, null, chain.getArg(0));
                return unit;
            }
            if (state != 0) return chain.proceed();
            call(throwOnFailure, null, chain.getArg(0));
            Object vmValue = model.get(self);
            Object dripValue = drip.get(self);
            Object groupValue = group.get(self);
            Object volteValue = volte.get(self);
            if (vmValue == null || dripValue == null || groupValue == null || volteValue == null) {
                return chain.proceed();
            }
            Object shown;
            Object action;
            try {
                Object wifi = call(flowCombine, null, call(visibleGlobal, vmValue), dripValue,
                        hooks.newInstanceSpecial(lambda, wifiRule, 3, null));
                shown = call(combine, null, wifi, call(satellite, vmValue), call(visible, vmValue),
                        hooks.newInstanceSpecial(lambda, satelliteRule, 4, null));
                action = collector.newInstance(groupValue, volteValue, null);
            } catch (Throwable setupFailure) {
                hooks.error("IMS icons: visibility flow setup failed; falling back", setupFailure);
                return chain.proceed();
            }
            label.setInt(self, 1);
            Object result = call(collectLatest, null, shown, action, self);
            return result == suspended ? suspended : unit;
        });
        hooks.deoptimize(invoke);
        try {
            Method invokeWrapper = binder.getDeclaredMethod("invoke", Object.class, Object.class);
            hooks.deoptimize(invokeWrapper);
        } catch (Throwable ignored) { }
        hooks.info("IMS icons: global VoLTE visibility collector ready (" + binderName + ")");
    }

    /**
     * Optional HyperOS 4.1 (OS4.0.100.1+) stacked dual-SIM signal mode compatibility:
     * mirrors the global branch in MiuiStackedMobileIconViewModel.<init> (volteVisibleGlobalFlow)
     * and MiuiStackedMobileIconBinder's content launcher (collectContent$9). Silently skipped on
     * older ROMs where the stacked dual-SIM classes do not exist.
     */
    private void tryHookStackedVisibility() {
        Class<?> stackedVm;
        Class<?> stackedBinder;
        try {
            stackedVm = Class.forName(STACKED_VIEW_MODEL, false, loader);
            stackedBinder = Class.forName(STACKED_BINDER, false, loader);
        } catch (ClassNotFoundException absentOnOlderRom) {
            return;
        }
        try {
            Class<?> fn1 = type("kotlin.jvm.functions.Function1");
            Class<?> fn2 = type("kotlin.jvm.functions.Function2");
            Class<?> fn4 = type("kotlin.jvm.functions.Function4");
            Class<?> suspendLambda = type("kotlin.coroutines.jvm.internal.SuspendLambda");
            Class<?> continuation = type("kotlin.coroutines.Continuation");
            Class<?> flow = type("kotlinx.coroutines.flow.Flow");
            Class<?> mobileVm = type(VIEW_MODEL);
            Method visibleGlobal = mobileVm.getMethod("getVolteVisibleGlobal");

            // 1. MiuiStackedMobileIconViewModel.<init>: replace FlowKt.flowOf(null) with primaryFlow(vm -> vm.getVolteVisibleGlobal()).
            Field volteFlowField = field(stackedVm, "volteVisibleGlobalFlow");
            if (!flow.isAssignableFrom(volteFlowField.getType())) return;
            Method primaryFlow = stackedVm.getDeclaredMethod("primaryFlow", fn1);
            primaryFlow.setAccessible(true);
            Object selector = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{fn1}, (proxy, m, args) -> {
                String name = m.getName();
                if ("invoke".equals(name) && args != null && args.length == 1 && args[0] != null) {
                    return call(visibleGlobal, args[0]);
                }
                if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                if ("equals".equals(name)) return args != null && args.length == 1 && proxy == args[0];
                if ("toString".equals(name)) return "XSecurityStackedVolteSelector";
                return null;
            });
            int vmCtors = 0;
            for (Constructor<?> ctor : stackedVm.getDeclaredConstructors()) {
                hooks.install(ctor, chain -> {
                    Object res = chain.proceed();
                    Object self = chain.getThisObject();
                    if (self != null) {
                        try {
                            Object liveFlow = call(primaryFlow, self, selector);
                            if (liveFlow != null) volteFlowField.set(self, liveFlow);
                        } catch (Throwable failure) {
                            hooks.error("IMS icons: stacked ViewModel flow setup failed", failure);
                        }
                    }
                    return res;
                });
                hooks.deoptimize(ctor);
                vmCtors++;
            }
            if (vmCtors == 0) return;

            // 2. MiuiStackedMobileIconBinder: launch the stacked VoLTE collector coroutine ($collectContent$9) on CN builds.
            Class<?> shellCls = type(STACKED_BINDER + "$ShellState");
            Class<?> viewsCls = type(STACKED_BINDER + "$StackedContentViews");
            Class<?> pairCls = type("kotlin.Pair");
            Class<?> collectCls = resolveStackedVolteCollector(suspendLambda, fn2, fn4, pairCls, shellCls, viewsCls, stackedVm, continuation);
            Class<?> launcherCls = resolveStackedContentLauncher(suspendLambda, fn2, shellCls, viewsCls, stackedVm);
            if (collectCls == null || launcherCls == null) return;
            Constructor<?> collectCtor = collectCls.getDeclaredConstructor(shellCls, viewsCls, stackedVm, continuation);
            collectCtor.setAccessible(true);
            Field fLabel = field(launcherCls, "label");
            if (fLabel.getType() != int.class) return;
            Field fScope = field(launcherCls, "L$0");
            Field fShell = field(launcherCls, "$shell");
            Field fViews = field(launcherCls, "$contentViews");
            Field fVm = field(launcherCls, "$viewModel");
            Method launchDefault = resolveBuildersLaunchDefault(fn2);
            if (launchDefault == null) return;
            Method launcherInvoke = launcherCls.getDeclaredMethod("invokeSuspend", Object.class);
            hooks.install(launcherInvoke, chain -> {
                Object self = chain.getThisObject();
                // Read label and L$0 (CoroutineScope) BEFORE chain.proceed() because Kotlin's
                // coroutine state machine clears this.L$0 = null right before suspending.
                int state = -1;
                Object scope = null;
                Object shell = null;
                Object views = null;
                Object vm = null;
                if (self != null) {
                    try {
                        state = fLabel.getInt(self);
                        if (state == 0) {
                            scope = fScope.get(self);
                            shell = fShell.get(self);
                            views = fViews.get(self);
                            vm = fVm.get(self);
                        }
                    } catch (Throwable ignored) { }
                }
                Object res = chain.proceed();
                if (state == 0 && scope != null && shell != null && views != null && vm != null) {
                    try {
                        Object collector = collectCtor.newInstance(shell, views, vm, null);
                        call(launchDefault, null, buildLaunchDefaultArgs(launchDefault, scope, collector));
                    } catch (Throwable failure) {
                        hooks.error("IMS icons: stacked collector launch failed", failure);
                    }
                }
                return res;
            });
            hooks.deoptimize(launcherInvoke);
            try {
                Method launcherWrapper = launcherCls.getDeclaredMethod("invoke", Object.class, Object.class);
                hooks.deoptimize(launcherWrapper);
            } catch (Throwable ignored) { }
            hooks.info("IMS icons: stacked dual-SIM VoLTE visibility ready ("
                    + stackedBinder.getSimpleName() + ", " + collectCls.getSimpleName() + ")");
        } catch (Throwable failure) {
            hooks.error("IMS icons: stacked dual-SIM visibility unavailable; classic path kept", failure);
        }
    }

    private Class<?> resolveStackedVolteCollector(
            Class<?> suspendLambda, Class<?> fn2, Class<?> fn4, Class<?> pairCls,
            Class<?> shellCls, Class<?> viewsCls, Class<?> stackedVm, Class<?> continuation) {
        for (int idx : binderProbeOrder(9, 30)) {
            try {
                String name = STACKED_BINDER + "$collectContent$" + idx;
                Class<?> cand = Class.forName(name, false, loader);
                if (!suspendLambda.isAssignableFrom(cand) || !fn2.isAssignableFrom(cand)) continue;
                cand.getDeclaredConstructor(shellCls, viewsCls, stackedVm, continuation);
                Class<?> combineFn = Class.forName(name + "$1", false, loader);
                if (isStackedVolteCombineFn(combineFn, suspendLambda, fn4, pairCls)) {
                    return cand;
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    /**
     * Distinguishes the VoLTE combine lambda (collectContent$9$1, L$0: kotlin.Pair) from sibling
     * 4-arg combine lambdas such as the 5G special-icon collector (collectContent$16$1, I$0: int).
     */
    static boolean isStackedVolteCombineFn(Class<?> combineFn, Class<?> suspendLambda, Class<?> fn4, Class<?> pairCls) {
        if (combineFn == null || suspendLambda == null || fn4 == null || pairCls == null) return false;
        if (!suspendLambda.isAssignableFrom(combineFn) || !fn4.isAssignableFrom(combineFn)) return false;
        try {
            return pairCls.isAssignableFrom(combineFn.getDeclaredField("L$0").getType());
        } catch (NoSuchFieldException ignored) {
            return false;
        }
    }

    private Class<?> resolveStackedContentLauncher(
            Class<?> suspendLambda, Class<?> fn2,
            Class<?> shellCls, Class<?> viewsCls, Class<?> stackedVm) {
        for (int idx : binderProbeOrder(2, 6)) {
            try {
                String name = STACKED_BINDER + "$bind$1$1$" + idx + "$1$1";
                Class<?> cand = Class.forName(name, false, loader);
                if (!suspendLambda.isAssignableFrom(cand) || !fn2.isAssignableFrom(cand)) continue;
                Field fShell = cand.getDeclaredField("$shell");
                Field fViews = cand.getDeclaredField("$contentViews");
                Field fVm = cand.getDeclaredField("$viewModel");
                cand.getDeclaredField("L$0");
                if (shellCls.isAssignableFrom(fShell.getType())
                        && viewsCls.isAssignableFrom(fViews.getType())
                        && stackedVm.isAssignableFrom(fVm.getType())) {
                    return cand;
                }
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private Method resolveBuildersLaunchDefault(Class<?> fn2) {
        try {
            return findBuildersLaunchDefault(type("kotlinx.coroutines.BuildersKt"), fn2);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Accepts both R8-trimmed 5-arg and standard 6-arg kotlinx.coroutines.BuildersKt.launch$default. */
    static Method findBuildersLaunchDefault(Class<?> buildersKt, Class<?> fn2) {
        if (buildersKt == null || fn2 == null) return null;
        for (Method m : buildersKt.getDeclaredMethods()) {
            if (!"launch$default".equals(m.getName())) continue;
            Class<?>[] p = m.getParameterTypes();
            if ((p.length == 5 && p[3] == fn2 && p[4] == int.class)
                    || (p.length == 6 && p[3] == fn2 && p[4] == int.class && p[5] == Object.class)) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    static Object[] buildLaunchDefaultArgs(Method launchDefault, Object scope, Object collector) {
        if (launchDefault.getParameterCount() == 5) {
            return new Object[]{scope, null, null, collector, 3};
        }
        return new Object[]{scope, null, null, collector, 3, null};
    }

    private Class<?> type(String name) throws ClassNotFoundException { return Class.forName(name, false, loader); }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Object call(Method method, Object target, Object... args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            throw cause != null ? cause : failure;
        }
    }
}
