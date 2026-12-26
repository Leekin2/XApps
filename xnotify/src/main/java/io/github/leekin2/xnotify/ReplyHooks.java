package io.github.leekin2.xnotify;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.shapes.PathShape;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HyperOS System UI has its own reply box (miui_remote_input) and action buttons, but only uses
 * them for notifications it draws itself. Notifications drawn with Android's templates, which is
 * every MessagingStyle app (Telegram, WhatsApp, SMS...), get the AOSP reply box and pill buttons.
 * Use Xiaomi's look for those too. (Formerly the separate XReply module.)
 */
final class ReplyHooks {
    private static final String TAG = "XNotify";
    /** The old standalone module; when it is still active its own hooks already do this. */
    static final String XREPLY = "io.github.leekin2.xreply";
    private static final String SYSTEMUI = "com.android.systemui";
    private static final String SB = "com.android.systemui.statusbar.";
    private static final String ROW = SB + "notification.row.ExpandableNotificationRow";
    private static final String REMOTE_INPUT_VIEW = SB + "policy.RemoteInputView";
    private static final String INJECTOR = SB + "notification.policy.RemoteInputViewInjectorImp";
    private static final String WRAPPER = SB + "notification.row.wrapper.NotificationViewWrapper";
    private static final String WRAPPER_INJECTOR = SB + "notification.row.wrapper.NotificationViewWrapperInjector";

    /** View tag keys from the framework's private range. */
    private static final int TAG_GAP = 0x7f0f_5ee1;
    private static final int TAG_MATCH_LISTENER = 0x7f0f_5ee2;
    private static final int TAG_STYLE_TASK = 0x7f0f_5ee3;
    private static final int TAG_REPLY_GAP = 0x7f0f_5ee4;
    private static final int TAG_APPLIED_SIZE = 0x7f0f_5ee5;
    private static final int TAG_STRIP = 0x7f0f_5ee6;
    private static final int TAG_STRIP_WATCH = 0x7f0f_5ee7;

    /** Xiaomi's own send blue (notification_reply_send_bg_enabled). */
    private static final int SEND_BLUE = 0xFF0D84FF;

    private static final ViewOutlineProvider OVAL_OUTLINE = new ViewOutlineProvider() {
        @Override
        public void getOutline(View v, Outline outline) {
            outline.setOval(0, 0, v.getWidth(), v.getHeight());
        }
    };

    /** Cached MIUI blur methods so ROMs without them do not fail reflection on every view. */
    private static volatile boolean blurResolved;
    private static volatile Method blurBgMode, blurBgRadius, blurViewMode;

    /** Cached System UI action chip resource IDs: [bg, text, size, pad]. */
    private static volatile int[] actionResIds;
    private static final int[][] CHIP_STEPS = {{14, 10}, {12, 8}, {10, 8}, {9, 6}, {8, 6}, {7, 5}, {6, 4}};

    private static final ClassValue<Optional<Field>> COLLAPSIBLE_INDENT_FIELD = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            try {
                return Optional.of(field(type, "mCollapsibleIndentDimen"));
            } catch (NoSuchFieldException ignored) {
                return Optional.empty();
            }
        }
    };

    /** System UI's layout ids, resolved on first use: [AOSP remote_input, miui_remote_input]. */
    private volatile int[] layouts;

    private final XposedInterface xposed;

    /** False when the bubble button becomes the floating window button instead of going away. */
    private final boolean hideBubble;

    ReplyHooks(XposedInterface xposed, boolean hideBubble) {
        this.xposed = xposed;
        this.hideBubble = hideBubble;
    }

    void install(ClassLoader loader) {
        try { hookReplyBox(loader); } catch (Throwable t) { error("Reply box hook unavailable", t); }
        try { hookActionButtons(loader); } catch (Throwable t) { error("Action button hook unavailable", t); }
        try { hookSentReply(loader); } catch (Throwable t) { error("Sent reply hook unavailable", t); }
        try { hookCountPill(); } catch (Throwable t) { error("Count pill hook unavailable", t); }
        if (hideBubble) {
            try { hookBubbleButton(loader); } catch (Throwable t) { error("Bubble button hook unavailable", t); }
        }
    }

    private XposedInterface.HookBuilder hook(Method method) {
        return xposed.hook(method);
    }

    // --- Reply box -----------------------------------------------------------------------------

    private void hookReplyBox(ClassLoader loader) throws Exception {
        // NotificationContentView.applyRemoteInput inflates remote_input for Android templates and
        // miui_remote_input otherwise; remote_input is inflated nowhere else.
        Method inflate = LayoutInflater.class.getDeclaredMethod("inflate", int.class, ViewGroup.class, boolean.class);
        hook(inflate).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (!(chain.getArg(0) instanceof Integer idVal)) return chain.proceed();
            int id = idVal;
            int[] cached = layouts;
            if (cached != null && (cached[0] == 0 || id != cached[0])) return chain.proceed();
            if (!(chain.getThisObject() instanceof LayoutInflater inflater)) return chain.proceed();
            int[] ids = layouts(inflater);
            if (ids == null || id != ids[0]) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[0] = ids[1];
            return chain.proceed(args);
        });

        // Animations, margins and the box background follow this check; keep them on Xiaomi's side.
        // Initialize injector class before hooking so ART <clinit>/FixupStaticTrampolines finishes first.
        Class<?> injectorClass = Class.forName(INJECTOR, true, loader);
        Method showMiuiStyle = injectorClass
                .getDeclaredMethod("showMiuiStyle", Class.forName(ROW, false, loader));
        boolean staticMiuiStyle = Modifier.isStatic(showMiuiStyle.getModifiers());
        AtomicBoolean miuiStyleInited = new AtomicBoolean(!staticMiuiStyle);
        hook(showMiuiStyle).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (miuiStyleInited.compareAndSet(false, true)) {
                try { chain.proceed(); } catch (Throwable ignored) { }
            }
            return true;
        });
        // Deoptimize callers on RemoteInputViewInjectorImp so ART 16/17 cannot inline showMiuiStyle().
        for (Method m : injectorClass.getDeclaredMethods()) {
            if (!"showMiuiStyle".equals(m.getName())
                    && !Modifier.isAbstract(m.getModifiers()) && !Modifier.isNative(m.getModifiers())) {
                try { xposed.deoptimize(m); } catch (Throwable ignored) { }
            }
        }

        // With the Xiaomi style the box fades out the action row by System UI's own id, which
        // Android's templates do not have; fall back to the framework's row.
        Class<?> remoteInputView = Class.forName(REMOTE_INPUT_VIEW, false, loader);
        Method actions = remoteInputView.getDeclaredMethod("getActionsContainerLayout");
        int frameworkRow = Resources.getSystem().getIdentifier("actions_container_layout", "id", "android");
        hook(actions).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object found = chain.proceed();
            if (found != null || frameworkRow == 0) return found;
            if (!(chain.getThisObject() instanceof View self)) return null;
            ViewParent parent = self.getParent();
            return parent instanceof ViewGroup group ? group.findViewById(frameworkRow) : null;
        });

        Method finish = remoteInputView.getDeclaredMethod("onFinishInflate");
        Field injectorField = remoteInputView.getDeclaredField("mInjector");
        Field contentField = remoteInputView.getDeclaredField("mContentView");
        Field sendField = remoteInputView.getDeclaredField("mSendButton");
        Field progressField = remoteInputView.getDeclaredField("mProgressBar");
        progressField.setAccessible(true);
        Field editField = remoteInputView.getDeclaredField("mEditText");
        editField.setAccessible(true);
        Field miuiBgField = Class.forName(INJECTOR, false, loader).getDeclaredField("miuiContentBackground");
        for (Field f : new Field[] {injectorField, contentField, sendField, miuiBgField}) f.setAccessible(true);

        // For Android templates System UI paints the AOSP rounded slab behind the box (Xiaomi's
        // own notifications have none) and tints the arrow with the app colour, which disappears
        // on the grey button in the light theme.
        Method tint = remoteInputView.getDeclaredMethod("setBackgroundTintColor", int.class, boolean.class);
        hook(tint).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!(chain.getThisObject() instanceof View view)) return result;
            Context context = view.getContext();
            if (context == null) return result;
            view.setBackground(null);
            // HyperOS picks white or black text per notification (lock screen, wallpaper colours),
            // which need not match the system theme; follow the notification's own text.
            boolean light = lightInk(view, night(context));
            Object injector = injectorField.get(view);
            if (injector != null) reshapeBox(miuiBgField.get(injector), context, light);
            Object rawContent = contentField.get(view);
            if (rawContent instanceof View content) reshapeBox(content.getBackground(), context, light);
            Object edit = editField.get(view);
            if (edit instanceof TextView tv) {
                tv.setTextColor(light ? 0xE6FFFFFF : 0xE6000000);
                tv.setHintTextColor(light ? 0x99FFFFFF : 0x8C000000);
            }
            Object send = sendField.get(view);
            if (send instanceof ImageView iv) {
                // Empty box: dim icon on the frosted grey circle; text typed: white on blue.
                iv.setBackground(sendBackground(context, light));
                iv.setImageTintList(new ColorStateList(
                        new int[][] {{android.R.attr.state_enabled}, {}},
                        new int[] {0xFFFFFFFF, light ? 0x80FFFFFF : 0x73000000}));
            }
            Object progress = progressField.get(view);
            if (progress instanceof ProgressBar pb) {
                pb.setIndeterminateTintList(ColorStateList.valueOf(light ? 0xE6FFFFFF : 0xCC000000));
                pb.setBackground(circle(surface(context, light, 0x40FFFFFF, 0x33000000, 0x26000000), 0));
            }
            return result;
        });

        // Xiaomi's box with softer edges: a full pill with a grey outline instead of blue, and a
        // larger grey send button.
        hook(finish).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!(chain.getThisObject() instanceof View view)) return result;
            Context context = view.getContext();
            if (context == null) return result;
            boolean isNight = night(context);
            Object injector = injectorField.get(view);
            if (injector != null) reshapeBox(miuiBgField.get(injector), context, isNight);
            Object rawContent = contentField.get(view);
            View content = rawContent instanceof View v ? v : null;
            if (content != null) reshapeBox(content.getBackground(), context, isNight);
            Object rawSend = sendField.get(view);
            View send = rawSend instanceof View v ? v : null;
            Object rawProgress = progressField.get(view);
            View progress = rawProgress instanceof View v ? v : null;
            if (send instanceof ImageView iv) {
                iv.setImageDrawable(planeIcon(context));
                iv.setScaleType(ImageView.ScaleType.CENTER);
            }
            if (send != null) {
                send.setBackground(sendBackground(context, isNight));
                frost(send, context);
            }
            // While sending, the spinner turns inside the same frosted circle instead of a bare
            // accent-coloured ring next to the box.
            if (progress != null) {
                progress.setBackground(circle(isNight ? 0x40FFFFFF : 0x26000000, 0));
                frost(progress, context);
            }
            if (content != null && send != null) matchSendToBox(content, send, progress);
            padReplyBox(view);
            return result;
        });
        info("Reply box: Xiaomi style for every notification");
    }

    private static boolean night(Context context) {
        if (context == null || context.getResources() == null || context.getResources().getConfiguration() == null) {
            return false;
        }
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private static void reshapeBox(Object background, Context context, boolean light) {
        if (!(background instanceof GradientDrawable gd)) return;
        GradientDrawable box = (GradientDrawable) gd.mutate();
        float dp = context.getResources().getDisplayMetrics().density;
        box.setCornerRadius(100 * dp);
        box.setColor(surface(context, light, 0x1AFFFFFF, 0x26000000, 0x0F000000));
        box.setStroke(Math.round(2 * dp), surface(context, light, 0x40FFFFFF, 0x66FFFFFF, 0x29000000));
    }

    /** True when the notification around {@code view} draws light (white) text. */
    private static boolean lightInk(View view, boolean fallback) {
        View title = findTitle(view);
        return title instanceof TextView tv ? lightInk(tv.getCurrentTextColor()) : fallback;
    }

    private static boolean lightInk(int color) {
        return Color.luminance(color | 0xFF000000) > 0.5f;
    }

    /** The notification title, searched outward from {@code from}. */
    private static View findTitle(View from) {
        View v = from;
        for (int i = 0; i < 8 && v != null; i++) {
            View title = v.findViewById(android.R.id.title);
            if (title != null) return title;
            v = v.getParent() instanceof View parent ? parent : null;
        }
        return null;
    }

    /** Material "send" paper plane, 22dp, tinted by the button state. */
    private static Drawable planeIcon(Context context) {
        float dp = context.getResources().getDisplayMetrics().density;
        int size = Math.max(1, Math.round(22 * dp));
        Path plane = new Path();
        plane.moveTo(2.01f, 21f);
        plane.lineTo(23f, 12f);
        plane.lineTo(2.01f, 3f);
        plane.lineTo(2f, 10f);
        plane.lineTo(17f, 12f);
        plane.lineTo(2f, 14f);
        plane.close();
        // Centre the plane's bounds (x 2..23, y 3..21) exactly on the 24x24 canvas.
        plane.offset(-0.5f, 0f);
        ShapeDrawable icon = new ShapeDrawable(new PathShape(plane, 24, 24));
        icon.setIntrinsicWidth(size);
        icon.setIntrinsicHeight(size);
        icon.getPaint().setColor(0xFFFFFFFF);
        return icon;
    }

    private static StateListDrawable sendBackground(Context context, boolean light) {
        int size = Math.max(1, Math.round(40 * context.getResources().getDisplayMetrics().density));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_enabled}, circle(SEND_BLUE, size));
        states.addState(new int[0], circle(surface(context, light, 0x1FFFFFFF, 0x33000000, 0x14000000), size));
        return states;
    }

    /**
     * Fill behind light or dark text. White text in the dark theme sits on a faint white veil.
     * The lock screen keeps white text in the light theme too, on a light card where a white veil
     * vanishes; there a dark veil keeps it readable.
     */
    private static int surface(Context context, boolean lightInk, int onDark, int onLight, int darkInk) {
        if (!lightInk) return darkInk;
        return night(context) ? onDark : onLight;
    }

    /** Centre the box and the send button on one line, the button as tall as the box. */
    private static void matchSendToBox(View content, View send, View progress) {
        ViewGroup.LayoutParams boxParams = content.getLayoutParams();
        if (boxParams instanceof LinearLayout.LayoutParams lp) {
            lp.gravity = Gravity.CENTER_VERTICAL;
            content.setLayoutParams(lp);
        }
        if (Boolean.TRUE.equals(content.getTag(TAG_MATCH_LISTENER))) return;
        content.setTag(TAG_MATCH_LISTENER, Boolean.TRUE);
        Runnable resize = () -> {
            int size = content.getHeight();
            if (size <= 0 || send.getVisibility() != View.VISIBLE) return;
            long targetKey = sizeKey(size, size);
            if (!Long.valueOf(targetKey).equals(send.getTag(TAG_APPLIED_SIZE))
                    && (send.getWidth() != size || send.getHeight() != size)) {
                square(send, size);
            } else {
                send.setTag(TAG_APPLIED_SIZE, targetKey);
            }
            if (progress != null && !Long.valueOf(targetKey).equals(progress.getTag(TAG_APPLIED_SIZE))) {
                int inset = Math.round(size * 0.27f);
                progress.setPadding(inset, inset, inset, inset);
                square(progress, size);
            }
        };
        // A size change requested from inside a layout pass can be dropped, which left the circle
        // a few pixels short of the box; apply it on the next frame instead.
        content.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int size = b - t;
            if (size <= 0 || send.getVisibility() != View.VISIBLE) return;
            long targetKey = sizeKey(size, size);
            if (Long.valueOf(targetKey).equals(send.getTag(TAG_APPLIED_SIZE))) return;
            if (size == ob - ot && send.getWidth() == size && send.getHeight() == size) return;
            v.removeCallbacks(resize);
            v.post(resize);
        });
        content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { }
            @Override public void onViewDetachedFromWindow(View v) {
                v.removeCallbacks(resize);
            }
        });
    }

    private static long sizeKey(int width, int height) {
        return (((long) width) << 32) | (height & 0xffffffffL);
    }

    private static void square(View view, int size) {
        if (size <= 0) return;
        long key = sizeKey(size, size);
        if (Long.valueOf(key).equals(view.getTag(TAG_APPLIED_SIZE))) return;
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp == null) return;
        view.setTag(TAG_APPLIED_SIZE, key);
        boolean changed = lp.width != size || lp.height != size;
        lp.width = size;
        lp.height = size;
        if (lp instanceof FrameLayout.LayoutParams flp && flp.gravity != Gravity.CENTER) {
            flp.gravity = Gravity.CENTER;
            changed = true;
        }
        if (view.getMinimumWidth() != size) view.setMinimumWidth(size);
        if (view.getMinimumHeight() != size) view.setMinimumHeight(size);
        if (changed) view.setLayoutParams(lp);
        // The send button's frame may be shorter than the box; let it grow with the button.
        if (view.getParent() instanceof View frame) {
            ViewGroup.LayoutParams flp = frame.getLayoutParams();
            if (flp != null && flp.height != ViewGroup.LayoutParams.WRAP_CONTENT && flp.height < size && flp.height >= 0) {
                flp.height = size;
                frame.setLayoutParams(flp);
            }
        }
    }

    /**
     * HyperOS' own background blur (the API its lock screen and shade use), clipped to the
     * circle; the translucent grey fill sits on top. Skipped where the ROM lacks it.
     */
    private static void frost(View view, Context context) {
        view.setOutlineProvider(OVAL_OUTLINE);
        view.setClipToOutline(true);
        if (!blurResolved) {
            try {
                blurBgMode = View.class.getMethod("setMiBackgroundBlurMode", int.class);
                blurBgRadius = View.class.getMethod("setMiBackgroundBlurRadius", int.class);
                blurViewMode = View.class.getMethod("setMiViewBlurMode", int.class);
            } catch (Throwable ignored) {
                blurBgMode = null;
                blurBgRadius = null;
                blurViewMode = null;
            }
            blurResolved = true;
        }
        if (blurBgMode == null || blurBgRadius == null || blurViewMode == null) return;
        try {
            int radius = Math.round(20 * context.getResources().getDisplayMetrics().density);
            blurBgMode.invoke(view, 1);
            blurBgRadius.invoke(view, radius);
            blurViewMode.invoke(view, 1);
        } catch (Throwable ignored) {
            // No HyperOS blur on this ROM: the translucent circle alone.
        }
    }

    private static GradientDrawable circle(int color, int size) {
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(color);
        circle.setSize(size, size);
        return circle;
    }

    // --- Sent reply ----------------------------------------------------------------------------

    /** RemoteInputCoordinator, weakly held when the notification pipeline attaches it. */
    private volatile WeakReference<Object> coordinatorRef;
    private volatile Method cachedRebuild, cachedUpdate;

    /**
     * After a reply System UI spins until the app updates its notification. Since Android 15 the
     * system keeps the notification alive with the reply (FLAG_LIFETIME_EXTENDED_BY_DIRECT_REPLY)
     * when the app cancels or ignores it, which the CN ROM never does: apps like Telegram that do
     * not repost leave the spinner turning forever and the reply missing. If nothing arrived
     * shortly after sending, add the reply to the notification the way System UI itself does.
     */
    private void hookSentReply(ClassLoader loader) throws Exception {
        Class<?> coordinatorClass = Class.forName(SB + "notification.collection.coordinator.RemoteInputCoordinator", false, loader);
        Method attach = null;
        for (Method m : coordinatorClass.getDeclaredMethods()) if (m.getName().equals("attach")) attach = m;
        if (attach == null) throw new NoSuchMethodException("RemoteInputCoordinator.attach");
        hook(attach).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (self != null) coordinatorRef = new WeakReference<>(self);
            return result;
        });
        Field rebuilderField = coordinatorClass.getDeclaredField("mRebuilder");
        Field updaterField = coordinatorClass.getDeclaredField("mNotifUpdater");
        rebuilderField.setAccessible(true);
        updaterField.setAccessible(true);

        Class<?> controllerImpl = Class.forName(SB + "policy.RemoteInputViewControllerImpl", false, loader);
        Field entryField = controllerImpl.getDeclaredField("entry");
        Field inputControllerField = controllerImpl.getDeclaredField("remoteInputController");
        entryField.setAccessible(true);
        inputControllerField.setAccessible(true);
        Class<?> entryClass = entryField.getType();
        Field keyField = field(entryClass, "key");
        Field textField = field(entryClass, "remoteInputText");
        Field mimeField = field(entryClass, "remoteInputMimeType");
        Field uriField = field(entryClass, "remoteInputUri");
        Field spinningField = field(inputControllerField.getType(), "mSpinning");

        Class<?> sendTask = resolveSendRemoteInputTaskClass(controllerImpl, loader);
        if (sendTask == null) throw new ClassNotFoundException("RemoteInputViewControllerImpl send listener");
        Field outer = resolveOuterControllerField(sendTask, controllerImpl);
        if (outer == null) throw new NoSuchFieldException(sendTask.getName() + ".this$0");
        Handler main = new Handler(Looper.getMainLooper());
        hook(sendTask.getDeclaredMethod("run")).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object task = chain.getThisObject();
            Object impl = task == null ? null : outer.get(task);
            Object entry = impl == null ? null : entryField.get(impl);
            Object inputController = impl == null ? null : inputControllerField.get(impl);
            if (entry == null || inputController == null) return result;
            Object rawKey = keyField.get(entry);
            Object rawTextObj = textField.get(entry);
            if (!(rawKey instanceof String key) || !(rawTextObj instanceof CharSequence rawText) || rawText.length() == 0) {
                return result;
            }
            String text = rawText.toString();
            Object rawSpinningAtSend = spinningField.get(inputController);
            Object token = rawSpinningAtSend instanceof Map<?, ?> m ? m.get(key) : null;
            if (token == null) return result;
            // Capture attachment metadata immediately before entry fields are cleared.
            Object mime = mimeField.get(entry);
            Object uri = uriField.get(entry);
            WeakReference<Object> entryRef = new WeakReference<>(entry);
            WeakReference<Object> controllerRef = new WeakReference<>(inputController);
            main.postDelayed(() -> {
                try {
                    Object liveEntry = entryRef.get();
                    Object liveController = controllerRef.get();
                    if (liveEntry == null || liveController == null) return;
                    Object rawSpinning = spinningField.get(liveController);
                    Map<?, ?> spinning = rawSpinning instanceof Map<?, ?> m ? m : null;
                    WeakReference<Object> ref = coordinatorRef;
                    Object owner = ref == null ? null : ref.get();
                    // The app answered (WhatsApp reposts with the reply) or a newer reply replaced it: nothing to do.
                    if (owner == null || spinning == null || spinning.get(key) != token) return;
                    Object rebuilder = rebuilderField.get(owner);
                    Object updater = updaterField.get(owner);
                    if (rebuilder == null || updater == null) return;
                    Method rebuild = cachedRebuild;
                    if (rebuild == null || !rebuild.getDeclaringClass().isInstance(rebuilder)) {
                        rebuild = method(rebuilder.getClass(), "rebuildWithRemoteInputInserted", 5);
                        cachedRebuild = rebuild;
                    }
                    Method update = cachedUpdate;
                    if (update == null || !update.getDeclaringClass().isInstance(updater)) {
                        update = method(updater.getClass(), "onInternalNotificationUpdate", 2);
                        cachedUpdate = update;
                    }
                    if (rebuild.getParameterCount() != 5 || update.getParameterCount() != 2) return;
                    Object sbn = rebuild.invoke(rebuilder, liveEntry, text, false, mime, uri);
                    if (sbn != null) {
                        update.invoke(updater, sbn, "XNotify: reply sent, app did not update");
                        info("Reply shown in the notification (app did not update it)");
                    }
                } catch (Throwable t) {
                    error("Showing the sent reply failed", t);
                }
            }, 1500);
            return result;
        });
        info("Sent replies: shown in the notification when the app does not update it");
    }

    /**
     * Resolves the Runnable class backing {@code RemoteInputViewControllerImpl.onSendRemoteInputListener}
     * without assuming the Kotlin compiler's {@code $1} suffix never shifts across SystemUI updates.
     */
    static Class<?> resolveSendRemoteInputTaskClass(Class<?> controllerImpl, ClassLoader loader) {
        if (controllerImpl == null) return null;
        try {
            Field f = controllerImpl.getDeclaredField("onSendRemoteInputListener");
            Class<?> fieldType = f.getType();
            if (!fieldType.isInterface() && !Modifier.isAbstract(fieldType.getModifiers())
                    && Runnable.class.isAssignableFrom(fieldType)) {
                return fieldType;
            }
        } catch (NoSuchFieldException ignored) { }
        Class<?> match = null;
        try {
            for (Class<?> inner : controllerImpl.getDeclaredClasses()) {
                if (inner.isInterface() || Modifier.isAbstract(inner.getModifiers())) continue;
                if (!Runnable.class.isAssignableFrom(inner)) continue;
                if (inner.getName().contains("$onSendRemoteInputListener$")) {
                    if (match != null) return null;
                    match = inner;
                }
            }
        } catch (Throwable ignored) { }
        if (match != null) return match;
        if (loader != null) {
            try {
                Class<?> fallback = Class.forName(controllerImpl.getName() + "$onSendRemoteInputListener$1", false, loader);
                if (Runnable.class.isAssignableFrom(fallback)) return fallback;
            } catch (ClassNotFoundException ignored) { }
        }
        return null;
    }

    /** Locates the enclosing controller reference on the send-listener Runnable. */
    static Field resolveOuterControllerField(Class<?> taskClass, Class<?> controllerImpl) {
        if (taskClass == null || controllerImpl == null) return null;
        try {
            Field f = taskClass.getDeclaredField("this$0");
            if (controllerImpl.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        } catch (NoSuchFieldException ignored) { }
        Field match = null;
        for (Field f : taskClass.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (!controllerImpl.isAssignableFrom(f.getType())) continue;
            if (match != null) return null;
            match = f;
        }
        if (match != null) match.setAccessible(true);
        return match;
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }

    private static Method method(Class<?> owner, String name, int paramCount) throws NoSuchMethodException {
        Method fallback = null;
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                if (m.getParameterCount() == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
                if (fallback == null) fallback = m;
            }
        }
        if (fallback != null) {
            fallback.setAccessible(true);
            return fallback;
        }
        throw new NoSuchMethodException(owner.getName() + "." + name);
    }

    // --- Message count pill --------------------------------------------------------------------

    /**
     * Android tints the expand pill with the app's accent once it shows a message count (purple
     * for Telegram); keep the plain grey/white pill it has without a count.
     */
    @SuppressLint({"BlockedPrivateApi", "PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"}) // runs inside System UI, a platform app
    private void hookCountPill() throws Exception {
        Class<?> button = Class.forName("com.android.internal.widget.NotificationExpandButton");
        Field[] pairs = {
                button.getDeclaredField("mHighlightPillColor"), button.getDeclaredField("mDefaultPillColor"),
                button.getDeclaredField("mHighlightTextColor"), button.getDeclaredField("mDefaultTextColor")};
        for (Field f : pairs) f.setAccessible(true);
        Method update = button.getDeclaredMethod("updateColors");
        hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object self = chain.getThisObject();
            if (self != null) {
                for (int i = 0; i < pairs.length; i += 2) pairs[i].setInt(self, pairs[i + 1].getInt(self));
            }
            return chain.proceed();
        });
        info("Message count pill: default colours");
    }

    // --- Bubble button -------------------------------------------------------------------------

    /** Drop the "open as bubble" button at the end of conversation notifications' action row. */
    private void hookBubbleButton(ClassLoader loader) throws Exception {
        Method show = Class.forName(SB + "notification.row.NotificationContentView", false, loader)
                .getDeclaredMethod("shouldShowBubbleButton");
        hook(show).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> false);

        // Xiaomi's own templates keep a second copy of the button in the wrapper's injector.
        Class<?> template = Class.forName(SB + "notification.row.wrapper.NotificationTemplateViewWrapper", false, loader);
        Field injector = template.getDeclaredField("mInjector");
        injector.setAccessible(true);
        Field button = injector.getType().getDeclaredField("bubbleButton");
        button.setAccessible(true);
        Method updated = template.getDeclaredMethod("onContentUpdated", Class.forName(ROW, false, loader));
        hook(updated).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            Object holder = self == null ? null : injector.get(self);
            Object rawBubble = holder == null ? null : button.get(holder);
            if (rawBubble instanceof View bubble) bubble.setVisibility(View.GONE);
            return result;
        });
        info("Bubble button hidden");
    }

    private int[] layouts(LayoutInflater inflater) {
        Context context = inflater == null ? null : inflater.getContext();
        if (context == null || !SYSTEMUI.equals(context.getPackageName())) return null;
        int[] ids = layouts;
        if (ids != null) return ids[0] == 0 ? null : ids;
        Resources res = context.getResources();
        int aosp = res.getIdentifier("remote_input", "layout", SYSTEMUI);
        int miui = res.getIdentifier("miui_remote_input", "layout", SYSTEMUI);
        ids = aosp != 0 && miui != 0 ? new int[] {aosp, miui} : new int[] {0, 0};
        if (ids[0] == 0) info("miui_remote_input not found; reply box left as is");
        layouts = ids;
        return ids[0] == 0 ? null : ids;
    }

    // --- Action buttons ------------------------------------------------------------------------

    private void hookActionButtons(ClassLoader loader) throws Exception {
        Class<?> wrapper = Class.forName(WRAPPER, false, loader);
        Class<?> row = Class.forName(ROW, false, loader);
        Field viewField = wrapper.getDeclaredField("mView");
        viewField.setAccessible(true);
        Method isNative = Class.forName(WRAPPER_INJECTOR, false, loader).getDeclaredMethod("isNativeNotificationViewWrapper", wrapper);
        isNative.setAccessible(true);
        Resources systemRes = Resources.getSystem();
        int actionsId = systemRes.getIdentifier("actions", "id", "android");
        int containerId = systemRes.getIdentifier("actions_container", "id", "android");
        if (actionsId == 0) throw new NoSuchFieldException("android:id/actions");
        int[] stripIds = {
                systemRes.getIdentifier("notification_headerless_view_row", "id", "android"),
                systemRes.getIdentifier("conversation_image_message_container", "id", "android"),
                systemRes.getIdentifier("right_icon", "id", "android")
        };
        Method isHeadsUp = findNoArgBoolMethod(row, "isHeadsUpState", "isHeadsUp");
        Method isPinned = findNoArgBoolMethod(row, "isPinned");

        Method updated = wrapper.getDeclaredMethod("onContentUpdated", row);
        hook(updated).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (self == null || !Boolean.TRUE.equals(isNative.invoke(null, self))) return result;
            Object rawContent = viewField.get(self);
            Object rawRow = chain.getArg(0);
            if (!(rawContent instanceof View content) || !(rawRow instanceof View rowView)) return result;
            // Coalesce rapid updates before the next frame.
            Object prev = content.getTag(TAG_STYLE_TASK);
            if (prev instanceof Runnable prevTask) content.removeCallbacks(prevTask);
            Runnable task = () -> {
                content.setTag(TAG_STYLE_TASK, null);
                try {
                    View list = content.findViewById(actionsId);
                    if (list instanceof ViewGroup group) styleButtons(group, rowView.getContext());
                    trimCollapsedStrip(content, stripIds);
                    // Action buttons only need the gap in pop-ups (the handle). The reply box gets
                    // its own gap when it is inflated (see padReplyBox): it is created after this.
                    boolean buttons = list instanceof ViewGroup group && hasVisibleButtons(group);
                    View container = containerId != 0 ? content.findViewById(containerId) : null;
                    if (container != null) keepClearOfHandle(container, buttons && isPopUp(rowView, isHeadsUp, isPinned));
                } catch (Throwable t) {
                    error("Styling action buttons failed", t);
                }
            };
            content.setTag(TAG_STYLE_TASK, task);
            // Subclasses finish their own setup after this call; style once they are done.
            content.post(task);
            return result;
        });
        info("Action buttons: Xiaomi style for every notification");
    }

    /**
     * Collapsed Android-template cards carry an empty ~12dp strip under the headerless row (stock
     * HyperOS too). Text-only cards are fine with it, but a card with a thumbnail is as tall as the
     * thumbnail already and ends up visibly bottom-heavy, so the strip goes away for those only.
     */
    private static void trimCollapsedStrip(View content, int[] stripIds) {
        applyStripTrim(content, stripIds);
        // Rows inside an expanded group are laid out later than the update that styled them, and
        // the strip can come back, so look again whenever the row is laid out.
        View top = findStripRow(content, stripIds[0]);
        if (top != null && top.getTag(TAG_STRIP_WATCH) == null) {
            top.setTag(TAG_STRIP_WATCH, Boolean.TRUE);
            top.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyStripTrim(content, stripIds));
        }
    }

    private static View findStripRow(View content, int rowId) {
        if (rowId == 0) return null;
        View headerless = content.findViewById(rowId);
        return headerless != null && headerless.getParent() instanceof View parent ? parent : null;
    }

    private static void applyStripTrim(View content, int[] stripIds) {
        View top = findStripRow(content, stripIds[0]);
        if (top == null || !(top.getParent() instanceof ViewGroup column)) return;
        boolean thumbnail = isShown(content, stripIds[1]) || isShown(content, stripIds[2]);
        for (int i = 0; i < column.getChildCount(); i++) {
            View child = column.getChildAt(i);
            if (child == top || !(child instanceof ViewGroup g)) continue;
            boolean empty = true;
            for (int k = 0; k < g.getChildCount(); k++) {
                if (g.getChildAt(k).getVisibility() == View.VISIBLE) {
                    empty = false;
                    break;
                }
            }
            if (empty && thumbnail) {
                if (child.getVisibility() != View.VISIBLE) continue;
                child.setTag(TAG_STRIP, Boolean.TRUE);
                child.setVisibility(View.GONE);
            } else if (child.getTag(TAG_STRIP) != null) {
                // The row was reused for a notification without a thumbnail, or an update brought
                // buttons, which Android puts in this very strip: give it back.
                child.setTag(TAG_STRIP, null);
                child.setVisibility(View.VISIBLE);
            }
        }
    }

    private static boolean isShown(View root, int id) {
        if (id == 0) return false;
        View v = root.findViewById(id);
        return v != null && v.getVisibility() == View.VISIBLE;
    }

    /**
     * Pop-ups draw Xiaomi's floating-window handle just under the content. Xiaomi's own templates
     * leave room for it; under Android's the handle touches the buttons and cuts through the
     * reply box (both live in actions_container). The framework resets this margin on every
     * re-apply, so add the gap to whatever it set.
     */
    private static void keepClearOfHandle(View container, boolean popUp) {
        if (container == null || !(container.getLayoutParams() instanceof ViewGroup.MarginLayoutParams lp)) return;
        int gap = Math.round(10 * container.getResources().getDisplayMetrics().density);
        Object applied = container.getTag(TAG_GAP);
        boolean has = applied instanceof Integer prev && lp.bottomMargin == prev;
        if (popUp == has) {
            if (!popUp && applied != null) container.setTag(TAG_GAP, null);
            return;
        }
        if (popUp) {
            lp.bottomMargin += gap;
            container.setTag(TAG_GAP, lp.bottomMargin);
        } else {
            // The row was a pop-up earlier and now sits in the shade, which has no handle.
            lp.bottomMargin = Math.max(0, lp.bottomMargin - gap);
            container.setTag(TAG_GAP, null);
        }
        container.setLayoutParams(lp);
    }

    /**
     * The reply box is inflated when the user taps Reply, long after the row was styled, and sits
     * flush against the card's bottom edge. Give it the same breathing room as the buttons.
     * This is padding applied while inflating, so it is part of the box's own measured height:
     * a margin set after layout is not counted in the row's height, and tall notifications
     * (several messages, long text, inline chips) clip it away.
     */
    private static void padReplyBox(View box) {
        if (box.getTag(TAG_REPLY_GAP) != null) return;
        box.setTag(TAG_REPLY_GAP, Boolean.TRUE);
        int gap = Math.round(10 * box.getResources().getDisplayMetrics().density);
        box.setPadding(box.getPaddingLeft(), box.getPaddingTop(), box.getPaddingRight(), box.getPaddingBottom() + gap);
    }

    private static boolean hasVisibleButtons(ViewGroup list) {
        if (list.getVisibility() == View.GONE) return false;
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof Button && child.getVisibility() != View.GONE) return true;
        }
        return false;
    }

    static Method findNoArgBoolMethod(Class<?> owner, String... names) {
        if (owner == null || names == null) return null;
        for (String name : names) {
            if (name == null) continue;
            try {
                Method m = owner.getMethod(name);
                if (m.getParameterCount() == 0 && (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class)) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (Throwable ignored) { }
            for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod(name);
                    if (m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class) {
                        m.setAccessible(true);
                        return m;
                    }
                } catch (NoSuchMethodException ignored) { }
            }
        }
        return null;
    }

    /** True while the row is shown as a heads-up pop-up (the only place the handle is drawn). */
    private static boolean isPopUp(View row, Method isHeadsUp, Method isPinned) {
        if (isHeadsUp != null) {
            try {
                if (Boolean.TRUE.equals(isHeadsUp.invoke(row))) return true;
            } catch (Throwable ignored) { }
        }
        if (isPinned != null) {
            try {
                if (Boolean.TRUE.equals(isPinned.invoke(row))) return true;
            } catch (Throwable ignored) { }
        }
        return false;
    }

    private static int[] resolveActionResIds(Resources res) {
        int[] ids = actionResIds;
        if (ids != null) return ids;
        ids = new int[] {
                res.getIdentifier("notification_action_bg_color", "color", SYSTEMUI),
                res.getIdentifier("notification_action_text_color", "color", SYSTEMUI),
                res.getIdentifier("notification_action_text_size", "dimen", SYSTEMUI),
                res.getIdentifier("notification_action_padding", "dimen", SYSTEMUI)
        };
        actionResIds = ids;
        return ids;
    }

    /** Xiaomi's notification_action look: grey 20dp rounded chip, its text colour and size. */
    private static void styleButtons(ViewGroup list, Context systemUi) {
        if (systemUi == null) return;
        Resources res = systemUi.getResources();
        int[] ids = resolveActionResIds(res);
        int bg = ids[0], text = ids[1], size = ids[2], pad = ids[3];
        if (bg == 0 || text == 0) return;

        List<Button> buttons = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            View child = list.getChildAt(i);
            if (child instanceof Button button && child.getVisibility() != View.GONE) {
                buttons.add(button);
            }
        }
        if (buttons.isEmpty()) return;

        float dp = res.getDisplayMetrics().density;
        // Same as the reply box: follow the notification's own text colour, not the theme.
        View title = findTitle(list);
        boolean light;
        if (title instanceof TextView tv) {
            light = lightInk(tv.getCurrentTextColor());
        } else {
            int fallbackColor;
            try { fallbackColor = systemUi.getColor(text); } catch (Throwable ignored) { fallbackColor = night(systemUi) ? 0xFFFFFFFF : 0xFF000000; }
            light = lightInk(fallbackColor);
        }
        int chipColor = surface(systemUi, light, 0x26FFFFFF, 0x33000000, 0x17000000);
        int textColor = light ? 0xE6FFFFFF : 0xCC000000;
        float textSizePx = 0f;
        if (size != 0) {
            try { textSizePx = res.getDimension(size); } catch (Throwable ignored) { }
        }
        float textWidth = 0f;
        for (Button button : buttons) {
            GradientDrawable chip = new GradientDrawable();
            chip.setCornerRadius(20 * dp);
            chip.setColor(chipColor);
            button.setBackground(chip);
            button.setBackgroundTintList(null);
            button.setTextColor(textColor);
            if (textSizePx > 0f) button.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx);
            button.setMinHeight(0);
            button.setMinimumHeight(0);
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            button.setAllCaps(false);
            CharSequence label = button.getText();
            if (label != null && label.length() > 0) {
                textWidth += button.getPaint().measureText(label, 0, label.length());
            }
        }

        // Xiaomi's chips are wider than Android's. When the row no longer fits beside the text
        // column, Android drops its start indent and the row jumps to the card edge (WhatsApp's
        // three buttons); tighten the chips step by step until it fits again.
        int available = list.getWidth() - list.getPaddingLeft() - list.getPaddingRight() - collapsibleIndent(list);
        int horizontal = Math.round(14 * dp);
        int gap = Math.round(10 * dp);
        for (int[] step : CHIP_STEPS) {
            horizontal = Math.round(step[0] * dp);
            gap = Math.round(step[1] * dp);
            int used = Math.round(textWidth) + buttons.size() * 2 * horizontal + Math.max(0, buttons.size() - 1) * gap;
            if (available <= 0 || used < available) break;
        }

        int vertical = Math.round(7 * dp);
        if (pad != 0) {
            try { vertical = res.getDimensionPixelSize(pad); } catch (Throwable ignored) { }
        }
        for (int i = 0; i < buttons.size(); i++) {
            Button button = buttons.get(i);
            button.setPadding(horizontal, vertical, horizontal, vertical);
            ViewGroup.LayoutParams lp = button.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams params) {
                params.setMarginStart(i == 0 ? 0 : gap);
                params.setMarginEnd(0);
                button.setLayoutParams(params);
            }
        }
    }

    /** The start indent NotificationActionListLayout drops when the row does not fit. */
    private static int collapsibleIndent(View list) {
        Optional<Field> f = COLLAPSIBLE_INDENT_FIELD.get(list.getClass());
        if (f.isEmpty()) return 0;
        try {
            int dimen = f.get().getInt(list);
            return dimen == 0 ? 0 : list.getResources().getDimensionPixelOffset(dimen);
        } catch (Throwable t) {
            return 0;
        }
    }

    private void info(String message) {
        xposed.log(Log.INFO, TAG, message);
    }

    private void error(String message, Throwable t) {
        xposed.log(Log.ERROR, TAG, message, t);
    }
}
