package io.github.leekin2.xsecurity;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.net.TrafficStats;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Live network speed pill (↓ download · ↑ upload) inside Security's Data Usage header
 * ({@code MainTrafficUsedView}), updating every second while attached to the window.
 */
final class NetSpeedHooks {
    private static final String TAG_SPEED = "xsecurity.net_speed";

    private NetSpeedHooks() { }

    static void install(Hooks hooks, ClassLoader loader) throws Throwable {
        Class<?> viewCls = Class.forName("com.miui.networkassistant.ui.view.MainTrafficUsedView", false, loader);
        Method init = viewCls.getDeclaredMethod("initView");
        hooks.install(init, chain -> {
            Object res = chain.proceed();
            try {
                if (chain.getThisObject() instanceof ViewGroup host) {
                    attach(host);
                }
            } catch (Throwable t) {
                hooks.error("live network speed", t);
            }
            return res;
        });
        hooks.deoptimize(init);
    }

    private static void attach(ViewGroup host) {
        if (host.findViewWithTag(TAG_SPEED) != null) return;
        Context ctx = host.getContext();
        if (ctx == null) return;
        float dp = ctx.getResources().getDisplayMetrics().density;

        SpeedTextView speed = new SpeedTextView(ctx);
        speed.setTag(TAG_SPEED);
        speed.setTextColor(0xE8FFFFFF);
        speed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        speed.setGravity(Gravity.CENTER);
        int hPad = Math.round(10 * dp);
        int vPad = Math.round(4 * dp);
        speed.setPadding(hPad, vPad, hPad, vPad);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(12 * dp);
        bg.setColor(0x28000000);
        speed.setBackground(bg);

        ViewGroup target = host;
        int bgId = ctx.getResources().getIdentifier("na_main_background", "id", ctx.getPackageName());
        View cardBg = bgId != 0 ? host.findViewById(bgId) : null;
        if (cardBg instanceof ViewGroup vg) target = vg;

        if (target instanceof RelativeLayout) {
            RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            lp.addRule(RelativeLayout.ALIGN_PARENT_END);
            lp.topMargin = Math.round(12 * dp);
            lp.setMarginEnd(Math.round(16 * dp));
            target.addView(speed, lp);
        } else if (target instanceof LinearLayout) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.topMargin = Math.round(6 * dp);
            target.addView(speed, lp);
        } else {
            ViewGroup.MarginLayoutParams lp = new ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Math.round(12 * dp);
            target.addView(speed, lp);
        }
    }

    private static final class SpeedTextView extends TextView implements Runnable {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private long lastRx = -1;
        private long lastTx = -1;
        private long lastMs = -1;
        private boolean running;

        SpeedTextView(Context context) {
            super(context);
            setText("↓ 0 B/s  ↑ 0 B/s");
        }

        private void updateRunning() {
            boolean shouldRun = isAttachedToWindow() && getWindowVisibility() == VISIBLE && isShown();
            if (shouldRun && !running) {
                lastRx = TrafficStats.getTotalRxBytes();
                lastTx = TrafficStats.getTotalTxBytes();
                lastMs = SystemClock.elapsedRealtime();
                running = true;
                handler.removeCallbacks(this);
                handler.postDelayed(this, 1000L);
            } else if (!shouldRun && running) {
                running = false;
                handler.removeCallbacks(this);
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            updateRunning();
        }

        @Override protected void onDetachedFromWindow() {
            running = false;
            handler.removeCallbacks(this);
            super.onDetachedFromWindow();
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            updateRunning();
        }

        @Override protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            updateRunning();
        }

        @Override public void run() {
            if (!running || !isAttachedToWindow() || getWindowVisibility() != VISIBLE || !isShown()) {
                running = false;
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long rx = TrafficStats.getTotalRxBytes();
            long tx = TrafficStats.getTotalTxBytes();
            long dt = Math.max(100L, now - lastMs);
            long rxRate = computeRate(rx, lastRx, dt);
            long txRate = computeRate(tx, lastTx, dt);
            lastRx = rx;
            lastTx = tx;
            lastMs = now;
            setText("↓ " + formatRate(rxRate) + "  ↑ " + formatRate(txRate));
            handler.postDelayed(this, 1000L);
        }
    }

    static long computeRate(long currentBytes, long prevBytes, long elapsedMs) {
        if (currentBytes < 0 || prevBytes < 0 || currentBytes < prevBytes) return 0L;
        long dt = Math.max(100L, elapsedMs);
        long delta = currentBytes - prevBytes;
        if (delta > Long.MAX_VALUE / 1000L) {
            return (long) (((double) delta * 1000.0) / dt);
        }
        return delta * 1000L / dt;
    }

    static String formatRate(long bytesPerSec) {
        if (bytesPerSec < 0) bytesPerSec = 0;
        if (bytesPerSec < 1024L) return bytesPerSec + " B/s";
        if (bytesPerSec < 1024L * 1024L) return String.format(Locale.getDefault(), "%.1f KB/s", bytesPerSec / 1024.0);
        if (bytesPerSec < 1024L * 1024L * 1024L) return String.format(Locale.getDefault(), "%.2f MB/s", bytesPerSec / (1024.0 * 1024.0));
        return String.format(Locale.getDefault(), "%.2f GB/s", bytesPerSec / (1024.0 * 1024.0 * 1024.0));
    }
}
