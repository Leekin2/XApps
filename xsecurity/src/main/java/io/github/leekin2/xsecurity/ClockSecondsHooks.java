package io.github.leekin2.xsecurity;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Seconds on the status bar clock (HH:MM:SS). Idea from HyperCeiler's StatusBarClockNew
 * (AGPL-3.0, https://github.com/ReChronoRain/HyperCeiler), written anew: the clock keeps its own
 * text (12/24 hours, AM/PM, date parts) and only gets the seconds after the minutes, refreshed once
 * a second while it is on screen.
 */
final class ClockSecondsHooks {
    /** Hours and minutes, neither preceded nor followed by more digits or seconds. */
    private static final Pattern TIME = Pattern.compile("(?<![\\d:.])(\\d{1,2}[:.]\\d{2})(?![\\d:.]\\d)");
    private static final Pattern HAS_SECONDS = Pattern.compile("(?<![\\d:.])\\d{1,2}[:.]\\d{2}:\\d{2}(?![\\d:.])");
    private final Hooks hooks;
    private final ClassLoader loader;
    private final Set<TextView> clocks = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tickTask = this::tick;
    private Method updateTime;
    private Field controllerField;
    private volatile Field calendarField;
    private volatile Method setTimeInMillis;
    private volatile int statusBarClockId = -1;
    private volatile boolean screenReceiverRegistered;
    private volatile boolean screenIsOff;
    private boolean ticking;
    /** The time the clock text was made from, so the seconds match the hours and minutes. */
    private long shownAt;

    ClockSecondsHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        if (!Features.enabled(Features.CLOCK_SECONDS)) return;
        try {
            Class<?> clock = loader.loadClass("com.android.systemui.statusbar.views.MiuiClock");
            if (!TextView.class.isAssignableFrom(clock)) throw new IllegalStateException("Unknown clock type");
            // Every target is looked up first, so nothing is hooked when one of them is missing.
            updateTime = clock.getDeclaredMethod("updateTime");
            updateTime.setAccessible(true);
            Method attach = clock.getDeclaredMethod("onAttachedToWindow");
            Method detach = clock.getDeclaredMethod("onDetachedFromWindow");
            controllerField = clock.getDeclaredField("mMiuiStatusBarClockController");
            controllerField.setAccessible(true);
            hooks.install(updateTime, chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof TextView view && isStatusBarClock(view)) {
                    addSeconds(view);
                    if (!ticking && !screenIsOff && view.isAttachedToWindow() && screenOn(view)) {
                        startTicking();
                    }
                }
                return result;
            });
            hooks.install(attach, chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof TextView view && isStatusBarClock(view)) {
                    ensureScreenWatcher(view);
                    clocks.add(view);
                    if (screenOn(view)) {
                        screenIsOff = false;
                        startTicking();
                    }
                }
                return result;
            });
            hooks.install(detach, chain -> {
                Object self = chain.getThisObject();
                if (self instanceof TextView view) {
                    clocks.remove(view);
                    if (clocks.isEmpty()) stopTicking();
                }
                return chain.proceed();
            });
            hooks.info("Clock seconds ready");
        } catch (Throwable failure) {
            hooks.error("Clock seconds unavailable; stock clock kept", failure);
        }
    }

    /** Only the clock in the status bar, not the larger clocks in the control center. */
    private boolean isStatusBarClock(TextView view) {
        int id = view.getId();
        if (id == 0 || id == android.view.View.NO_ID) return false;
        int cached = statusBarClockId;
        if (cached != -1) return id == cached;
        try {
            if ("clock".equals(view.getResources().getResourceEntryName(id))) {
                statusBarClockId = id;
                return true;
            }
            return false;
        } catch (RuntimeException unnamed) {
            return false;
        }
    }

    private void ensureScreenWatcher(TextView view) {
        if (screenReceiverRegistered) return;
        synchronized (this) {
            if (screenReceiverRegistered) return;
            try {
                Context app = view.getContext().getApplicationContext();
                if (app == null) return;
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_SCREEN_ON);
                filter.addAction(Intent.ACTION_SCREEN_OFF);
                app.registerReceiver(new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (intent == null) return;
                        String action = intent.getAction();
                        if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                            screenIsOff = true;
                            main.post(ClockSecondsHooks.this::stopTicking);
                        } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                            screenIsOff = false;
                            main.post(ClockSecondsHooks.this::startTicking);
                        }
                    }
                }, filter, Context.RECEIVER_NOT_EXPORTED);
                screenReceiverRegistered = true;
            } catch (Throwable ignored) {
                // Without the screen receiver, tick() still gates itself via screenOn().
            }
        }
    }

    private void addSeconds(TextView view) {
        long at = shownAt != 0 ? shownAt : System.currentTimeMillis();
        String updated = appendSeconds(view.getText(), at);
        if (updated != null) view.setText(updated);
    }

    static String appendSeconds(CharSequence text, long atMillis) {
        if (text == null || text.length() == 0 || HAS_SECONDS.matcher(text).find()) return null;
        // A date such as "06.11" also looks like a time, before or after the real one. A time
        // with ":" wins; only without one is the last "." match taken (locales writing 14.05).
        Matcher time = TIME.matcher(text);
        int colon = -1, any = -1;
        while (time.find()) {
            any = time.end(1);
            if (time.group(1).indexOf(':') >= 0) colon = time.end(1);
        }
        int end = colon >= 0 ? colon : any;
        if (end < 0) return null;
        int sec = (int) (Math.floorMod(atMillis / 1000L, 60L));
        StringBuilder updated = new StringBuilder(text.length() + 3);
        updated.append(text, 0, end)
                .append(':')
                .append((char) ('0' + sec / 10))
                .append((char) ('0' + sec % 10))
                .append(text, end, text.length());
        return updated.toString();
    }

    /** Moves the clock's calendar to now; it is otherwise moved only by the minute tick. */
    private void setClockTime(TextView view, long now) {
        try {
            Object controller = controllerField.get(view);
            if (controller == null) return;
            Field calField = calendarField;
            if (calField == null || calField.getDeclaringClass() != controller.getClass()) {
                calField = controller.getClass().getDeclaredField("mCalendar");
                calField.setAccessible(true);
                calendarField = calField;
            }
            Object calendar = calField.get(controller);
            if (calendar == null) return;
            Method setTime = setTimeInMillis;
            if (setTime == null || !setTime.getDeclaringClass().isInstance(calendar)) {
                setTime = calendar.getClass().getMethod("setTimeInMillis", long.class);
                setTimeInMillis = setTime;
            }
            setTime.invoke(calendar, now);
        } catch (Throwable ignored) {
            // Without it the clock still shows the right minute from its own tick.
        }
    }

    private void startTicking() {
        if (ticking || screenIsOff || clocks.isEmpty()) return;
        ticking = true;
        main.removeCallbacks(tickTask);
        main.postDelayed(tickTask, 1000 - System.currentTimeMillis() % 1000);
    }

    private void stopTicking() {
        ticking = false;
        main.removeCallbacks(tickTask);
    }

    private static boolean screenOn(TextView view) {
        android.view.Display display = view.getDisplay();
        return display != null && display.getState() == android.view.Display.STATE_ON;
    }

    /** Runs on the main thread once a second while a status bar clock is attached and the screen is on. */
    private void tick() {
        if (screenIsOff || clocks.isEmpty()) {
            ticking = false;
            return;
        }
        TextView[] snapshot;
        synchronized (clocks) {
            if (clocks.isEmpty()) {
                ticking = false;
                return;
            }
            snapshot = clocks.toArray(new TextView[0]);
        }
        long now = System.currentTimeMillis();
        boolean anyOn = false;
        for (TextView view : snapshot) {
            if (view == null || !view.isAttachedToWindow() || !screenOn(view)) continue;
            anyOn = true;
            try {
                setClockTime(view, now);
                shownAt = now;
                updateTime.invoke(view);
            } catch (Throwable ignored) {
                // The next second tries again; one missed update is harmless.
            } finally {
                shownAt = 0;
            }
        }
        if (!anyOn && screenReceiverRegistered) {
            // Screen is off/dozing; wait for ACTION_SCREEN_ON or next updateTime instead of waking every second.
            ticking = false;
            return;
        }
        main.postDelayed(tickTask, 1000 - System.currentTimeMillis() % 1000);
    }
}
