package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import java.lang.reflect.Method;

/**
 * Replaces Security Center's home header video ({@code MainVideoView}) with a live 3D spinning
 * score-colored cube (green / amber / red, accelerating during active scans) and adds crisp
 * translucent glass borders to the home screen cards.
 */
final class HomeCubeHooks {
    private static final String TAG_CUBE = "xsecurity.home_cube";
    private static volatile int currentScore = 100;
    private static volatile boolean scanning;

    private HomeCubeHooks() { }

    static void install(Hooks hooks, ClassLoader loader) throws Throwable {
        Class<?> videoView = Class.forName("com.miui.securityscan.ui.main.MainVideoView", false, loader);

        // Attach our 3D spinning cube when MainVideoView inflates and keep stock video/image layers hidden.
        hooks.install(videoView.getDeclaredMethod("onFinishInflate"), chain -> {
            Object res = chain.proceed();
            try {
                if (chain.getThisObject() instanceof FrameLayout host) {
                    host.post(() -> {
                        try { attachCube(host); } catch (Throwable t) { hooks.error("home 3D cube attach", t); }
                    });
                }
            } catch (Throwable t) {
                hooks.error("home 3D cube attach", t);
            }
            return res;
        });

        // Track scan state via setPlaySpeed so the cube spins faster while scanning.
        try {
            hooks.install(videoView.getDeclaredMethod("setPlaySpeed", float.class), chain -> {
                float spd = (Float) chain.getArg(0);
                scanning = spd > 1.05f;
                return null;
            });
        } catch (Throwable ignored) { }

        // Track live security score so the cube's face palette reflects green / amber / red.
        try {
            Class<?> scoreText = Class.forName("com.miui.common.customview.ScoreTextView", false, loader);
            hooks.install(scoreText.getDeclaredMethod("setScore", int.class), chain -> {
                currentScore = (Integer) chain.getArg(0);
                return chain.proceed();
            });
        } catch (Throwable ignored) { }

        // Subtle glass card border on MainFragment views when inflated (HyperOS 4 uses onInflateView; older ROMs use onViewCreated).
        try {
            Class<?> mainFrag = Class.forName("com.miui.securityscan.MainFragment", false, loader);
            for (Method m : resolveMainFragmentViewHooks(mainFrag)) {
                if ("onInflateView".equals(m.getName())) {
                    hooks.install(m, chain -> {
                        Object res = chain.proceed();
                        if (res instanceof View root) {
                            root.post(() -> decorateGlassCards(root));
                        }
                        return res;
                    });
                } else {
                    hooks.install(m, chain -> {
                        Object res = chain.proceed();
                        if (chain.getArg(0) instanceof View root) {
                            root.post(() -> decorateGlassCards(root));
                        }
                        return res;
                    });
                }
            }
        } catch (Throwable ignored) { }
    }

    /** Resolves MainFragment view-inflation callbacks across HyperOS 4 (onInflateView) and older ROMs (onViewCreated). */
    static java.util.List<Method> resolveMainFragmentViewHooks(Class<?> mainFrag) {
        java.util.List<Method> found = new java.util.ArrayList<>(2);
        if (mainFrag == null) return found;
        for (Method m : mainFrag.getDeclaredMethods()) {
            String name = m.getName();
            if ("onInflateView".equals(name) && m.getParameterCount() == 3
                    && View.class.isAssignableFrom(m.getReturnType())) {
                found.add(m);
            } else if ("onViewCreated".equals(name) && m.getParameterCount() == 2) {
                found.add(m);
            }
        }
        return found;
    }

    private static void attachCube(FrameLayout host) {
        for (int i = 0; i < host.getChildCount(); i++) {
            View child = host.getChildAt(i);
            if (!TAG_CUBE.equals(child.getTag())) {
                child.setVisibility(View.GONE);
            }
        }
        if (host.findViewWithTag(TAG_CUBE) != null) return;
        CubeView cube = new CubeView(host.getContext());
        cube.setTag(TAG_CUBE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        host.addView(cube, lp);
        host.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
            @Override public void onChildViewAdded(View parent, View child) {
                if (child != null && !TAG_CUBE.equals(child.getTag())) {
                    child.setVisibility(View.GONE);
                }
            }
            @Override public void onChildViewRemoved(View parent, View child) { }
        });
    }

    private static void decorateGlassCards(View root) {
        if (!(root instanceof ViewGroup vg)) return;
        boolean dark = (root.getContext().getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        float dp = root.getContext().getResources().getDisplayMetrics().density;
        int stroke = Math.max(1, Math.round(0.9f * dp));
        int borderColor = dark ? 0x26FFFFFF : 0x1A000000;
        applyGlassRecursive(vg, stroke, borderColor, dp, 0);
    }

    private static void applyGlassRecursive(ViewGroup vg, int stroke, int borderColor, float dp, int depth) {
        if (depth > 5) return;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            String idName = null;
            if (child.getId() != View.NO_ID) {
                try { idName = child.getResources().getResourceEntryName(child.getId()); } catch (Throwable ignored) { }
            }
            if (idName != null && (idName.contains("card") || idName.contains("func_container") || idName.contains("grid"))) {
                if (child.getBackground() != null && child.getForeground() == null) {
                    try {
                        GradientDrawable rim = new GradientDrawable();
                        rim.setCornerRadius(18 * dp);
                        rim.setColor(0x00000000);
                        rim.setStroke(stroke, borderColor);
                        child.setForeground(rim);
                    } catch (Throwable ignored) { }
                }
            }
            if (child instanceof ViewGroup sub) {
                applyGlassRecursive(sub, stroke, borderColor, dp, depth + 1);
            }
        }
    }

    /** Hardware-accelerated 3D spinning translucent cube tinted by the current Security score. */
    private static final class CubeView extends View {
        private static final float[][] VERTS = {
                {-1, -1, -1}, {1, -1, -1}, {1, 1, -1}, {-1, 1, -1},
                {-1, -1,  1}, {1, -1,  1}, {1, 1,  1}, {-1, 1,  1}
        };
        private static final int[][] FACES = {
                {0, 1, 2, 3}, {4, 5, 6, 7}, {0, 1, 5, 4},
                {2, 3, 7, 6}, {0, 3, 7, 4}, {1, 2, 6, 5}
        };

        private final float[][] proj = new float[8][3];
        private final int[] faceOrder = {0, 1, 2, 3, 4, 5};
        private final float[] faceDepth = new float[6];
        private final Paint facePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private LinearGradient cachedGlowShader;
        private float cachedShaderW = -1f;
        private float cachedShaderH = -1f;
        private int cachedShaderColor;
        private float angleY = 0.6f;
        private float angleX = 0.45f;
        private long lastMs = SystemClock.uptimeMillis();
        private boolean running;

        CubeView(Context context) {
            super(context);
            float dp = context.getResources().getDisplayMetrics().density;
            facePaint.setStyle(Paint.Style.FILL);
            edgePaint.setStyle(Paint.Style.STROKE);
            edgePaint.setStrokeWidth(1.5f * dp);
            edgePaint.setStrokeJoin(Paint.Join.ROUND);
            edgePaint.setColor(0x88FFFFFF);
            glowPaint.setStyle(Paint.Style.FILL);
        }

        private void updateRunning() {
            boolean shouldRun = isAttachedToWindow() && getWindowVisibility() == VISIBLE && isShown();
            if (shouldRun && !running) {
                running = true;
                lastMs = SystemClock.uptimeMillis();
                postInvalidateOnAnimation();
            } else if (!shouldRun) {
                running = false;
            }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            updateRunning();
        }

        @Override protected void onDetachedFromWindow() {
            running = false;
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

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            long now = SystemClock.uptimeMillis();
            float dt = Math.min(0.05f, Math.max(0f, (now - lastMs) / 1000f));
            lastMs = now;
            float speed = scanning ? 2.4f : 0.62f;
            angleY += dt * speed;
            angleX = 0.48f + (float) Math.sin(angleY * 0.65f) * 0.24f;

            float cx = w * 0.5f;
            float cy = h * 0.48f;
            float size = Math.min(w, h) * 0.27f;

            int baseColor = currentScore >= 80 ? 0xFF2EB872
                    : (currentScore >= 50 ? 0xFFF2A11B : 0xFFE5484D);

            // Soft ambient backdrop halo (reused unless bounds or score palette changed)
            if (cachedGlowShader == null || cachedShaderW != w || cachedShaderH != h || cachedShaderColor != baseColor) {
                cachedGlowShader = new LinearGradient(
                        cx - size * 1.4f, cy - size * 1.4f, cx + size * 1.4f, cy + size * 1.4f,
                        (baseColor & 0x00FFFFFF) | 0x38000000,
                        (baseColor & 0x00FFFFFF) | 0x06000000,
                        Shader.TileMode.CLAMP);
                cachedShaderW = w;
                cachedShaderH = h;
                cachedShaderColor = baseColor;
                glowPaint.setShader(cachedGlowShader);
            }
            canvas.drawCircle(cx, cy, size * 1.45f, glowPaint);

            float cosY = (float) Math.cos(angleY), sinY = (float) Math.sin(angleY);
            float cosX = (float) Math.cos(angleX), sinX = (float) Math.sin(angleX);

            for (int i = 0; i < 8; i++) {
                float x = VERTS[i][0], y = VERTS[i][1], z = VERTS[i][2];
                // Rotate around Y
                float x1 = x * cosY + z * sinY;
                float z1 = -x * sinY + z * cosY;
                // Rotate around X
                float y2 = y * cosX - z1 * sinX;
                float z2 = y * sinX + z1 * cosX;
                float persp = 3.8f / (3.8f - z2);
                proj[i][0] = cx + x1 * size * persp;
                proj[i][1] = cy + y2 * size * persp;
                proj[i][2] = z2;
            }

            for (int f = 0; f < 6; f++) {
                int[] idx = FACES[f];
                faceDepth[f] = (proj[idx[0]][2] + proj[idx[1]][2] + proj[idx[2]][2] + proj[idx[3]][2]) * 0.25f;
            }
            for (int i = 1; i < 6; i++) {
                int key = faceOrder[i];
                float kd = faceDepth[key];
                int j = i - 1;
                while (j >= 0 && faceDepth[faceOrder[j]] > kd) {
                    faceOrder[j + 1] = faceOrder[j];
                    j--;
                }
                faceOrder[j + 1] = key;
            }

            for (int i = 0; i < 6; i++) {
                int fIdx = faceOrder[i];
                if (faceDepth[fIdx] < -0.15f) continue; // draw front-facing glass faces
                int[] idx = FACES[fIdx];
                path.rewind();
                path.moveTo(proj[idx[0]][0], proj[idx[0]][1]);
                path.lineTo(proj[idx[1]][0], proj[idx[1]][1]);
                path.lineTo(proj[idx[2]][0], proj[idx[2]][1]);
                path.lineTo(proj[idx[3]][0], proj[idx[3]][1]);
                path.close();

                float shade = 0.55f + 0.45f * Math.max(0f, Math.min(1f, (faceDepth[fIdx] + 1f) * 0.5f));
                int r = Math.min(255, Math.round(((baseColor >> 16) & 0xFF) * shade + 24));
                int g = Math.min(255, Math.round(((baseColor >> 8) & 0xFF) * shade + 24));
                int b = Math.min(255, Math.round((baseColor & 0xFF) * shade + 24));
                facePaint.setColor((0xB8 << 24) | (r << 16) | (g << 8) | b);
                canvas.drawPath(path, facePaint);
                canvas.drawPath(path, edgePaint);
            }

            if (running && isAttachedToWindow() && getWindowVisibility() == VISIBLE && isShown()) {
                postInvalidateOnAnimation();
            }
        }
    }
}
