package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.FaceDetector;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.luckypray.dexkit.query.matchers.FieldMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Software front-camera Anti-Peep engine for devices without Xiaomi's hardware AON sensor.
 * Hooks SecurityCenter's own {@code MiAONManager}, {@code AntiPeepingSplashActivity}, and
 * {@code PeepingUtils} so the stock Anti-Peep UI & notification-hiding system work natively:
 * - Local-only 3-pose owner face enrollment stored in app-private {@code xsecurity_peep_face.bin}
 * - Low-resolution periodic Camera2 polling while an Anti-Peep protected app is active
 * - Immediately pauses on screen-off and yields the camera whenever another app needs it
 */
final class AntiPeepHooks {
    private static final String TAG = "XSecurity-AntiPeep";
    private static final String FACE_FILE = "xsecurity_peep_face.bin";
    private static final int FEAT_DIM = 16; // 16x16 normalized grayscale face descriptor (256 floats)
    private static final int FEAT_LEN = FEAT_DIM * FEAT_DIM;
    private static final int MAX_POSES = 3;
    private static final long POLL_INTERVAL_MS = 1200L;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile boolean active;
    private static volatile boolean screenOff;
    private static volatile boolean cameraBusyExternal;
    private static volatile boolean openingCamera;
    private static volatile Object activeAonManager;
    private static volatile Method cachedDispatch;
    private static volatile float[][] ownerTemplates;
    private static int strangerStreak;

    private static HandlerThread camThread;
    private static Handler camHandler;
    private static CameraDevice camDevice;
    private static CameraCaptureSession camSession;
    private static ImageReader imageReader;
    private static CaptureRequest singleCaptureReq;
    private static int warmupRemaining;
    private static Runnable pollRunnable;
    private static String frontCamId;
    private static int sensorOrientation = 270;
    private static Range<Integer> lowFpsRange;
    private static CameraManager.AvailabilityCallback availCallback;
    private static BroadcastReceiver screenReceiver;

    private AntiPeepHooks() { }

    static void install(Hooks hooks, ClassLoader loader, DexTargets targets) throws Throwable {
        Class<?> aonCls = Class.forName("com.miui.antipeeping.common.MiAONManager", false, loader);

        // If the device already has real hardware AON support, let stock hardware run untouched.
        if (hasRealHardwareAon()) {
            hooks.info("Anti-Peep: hardware AON present; skipping software camera fallback");
            return;
        }

        // 1. Unlock MiAONManager inner capability-check helpers (all 0-arg instance boolean checks).
        for (Class<?> inner : aonCls.getDeclaredClasses()) {
            if (inner.isInterface() || inner.isEnum()) continue;
            for (Method m : inner.getDeclaredMethods()) {
                if (m.getReturnType() == boolean.class && m.getParameterCount() == 0
                        && !Modifier.isStatic(m.getModifiers()) && !Modifier.isAbstract(m.getModifiers())) {
                    hooks.constant(m, true);
                }
            }
        }

        // 2. Unlock PeepingUtils: supportAntiPeeping + enrolled face state check (version-independent).
        Class<?> peepUtils = targets.classUsing("peep_utils", "ANTI.PeepingUtils", "supportAntiPeeping: not above os3 version");
        if (peepUtils != null) {
            List<Method> supportMethods = targets.inClassUsing("peep_utils_support", peepUtils, "boolean", 0, "supportAntiPeeping: not above os3 version");
            for (Method m : supportMethods) {
                hooks.constant(m, true);
            }
            List<Method> skip = new java.util.ArrayList<>(supportMethods);
            skip.addAll(targets.inClassUsing("peep_utils_enabled", peepUtils, "boolean", 0, "is_anti_peeping_enable"));
            skip.addAll(targets.inClassUsing("peep_utils_pixel", peepUtils, "boolean", 0, "ro.sf.support_privacy_shield"));
            for (Method m : peepUtils.getDeclaredMethods()) {
                if (m.getReturnType() == boolean.class && m.getParameterCount() == 0
                        && Modifier.isStatic(m.getModifiers()) && !skip.contains(m)) {
                    hooks.install(m, chain -> {
                        if (Boolean.TRUE.equals(chain.proceed())) return true;
                        Context ctx = currentApp();
                        return ctx != null && hasEnrolledFace(ctx);
                    });
                }
            }
        }

        // 3. Hook AntiPeepingSplashActivity face-enrollment button to open our front-camera enroller.
        try {
            Class<?> splash = Class.forName("com.miui.antipeeping.v1.ui.activity.AntiPeepingSplashActivity", false, loader);
            List<Method> enrollBtns = targets.inClassUsing("peep_splash_enroll", splash, "void", 3,
                    "com.android.settings.faceunlock.MiuiFaceDataInput");
            for (Method m : enrollBtns) {
                hooks.install(m, chain -> {
                    Activity act = chain.getArg(0) instanceof Activity a ? a : null;
                    if (act == null) return chain.proceed();
                    if (chain.getArg(1) instanceof DialogInterface d) {
                        try { d.dismiss(); } catch (Throwable ignored) { }
                    }
                    showEnrollDialog(act);
                    return null;
                });
            }
        } catch (Throwable ignored) { }

        // 4. Hook MiAONManager lifecycle: bind (m), isBound (q), start (x), stop (n).
        Method dispatch = null;
        for (Method m : aonCls.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == void.class && p.length == 1 && p[0] == int[].class) {
                m.setAccessible(true);
                dispatch = m;
                break;
            }
        }
        cachedDispatch = dispatch;

        // m() = bind: no-op (no com.xiaomi.aon service on non-AON devices)
        List<Method> bindMethods = targets.inClassUsing("peep_aon_bind", aonCls, "void", 0, "bind: not supported");
        for (Method m : bindMethods) {
            hooks.install(m, chain -> null);
        }
        // isBound check: target only MiAONManager.isBound via DexKit so state queries like isRunning() stay intact.
        List<Method> startMethods = targets.inClassUsing("peep_aon_start", aonCls, "void", 3, "startAONFaceCheck: type ");
        List<Method> stopMethods = targets.inClassUsing("peep_aon_stop", aonCls, "int", 1, "endAONFaceCheck: type ");
        for (Method m : resolveIsBoundMethods(targets, aonCls, bindMethods, startMethods, stopMethods)) {
            hooks.constant(m, true);
        }
        // x(int, float, int) = startAONFaceCheck
        for (Method m : startMethods) {
            hooks.install(m, chain -> {
                activeAonManager = chain.getThisObject();
                setRunningFlag(chain.getThisObject(), true);
                startEngine(contextFromAon(chain.getThisObject()));
                return null;
            });
        }
        // n(int) = endAONFaceCheck
        for (Method m : stopMethods) {
            hooks.install(m, chain -> {
                setRunningFlag(chain.getThisObject(), false);
                stopEngine();
                return 1;
            });
        }
        hooks.info("Anti-Peep front-camera engine ready");
    }

    private static Set<Method> resolveIsBoundMethods(DexTargets targets, Class<?> aonCls,
                                                     List<Method> bindMethods, List<Method> startMethods,
                                                     List<Method> stopMethods) {
        Set<Method> out = new LinkedHashSet<>();
        try {
            for (Method m : targets.inClassUsing("peep_aon_isbound_str", aonCls, "boolean", 0, "isBound")) {
                if (!Modifier.isStatic(m.getModifiers()) && !Modifier.isAbstract(m.getModifiers())) out.add(m);
            }
            if (!out.isEmpty()) return out;

            Set<Method> startInv = collectBoolInvokes(targets, aonCls, startMethods, "peep_aon_start_inv_");
            Set<Method> stopInv = collectBoolInvokes(targets, aonCls, stopMethods, "peep_aon_stop_inv_");
            Set<Method> bindInv = collectBoolInvokes(targets, aonCls, bindMethods, "peep_aon_bind_inv_");
            for (Method m : startInv) {
                if (stopInv.contains(m) || bindInv.contains(m)) out.add(m);
            }
            if (!out.isEmpty()) return out;

            // Exclude methods that read a boolean field (e.g. running flag `e`), keeping binder/service checks.
            Set<Method> boolFieldReaders = new LinkedHashSet<>(targets.matching("peep_aon_bool_field", () ->
                    MethodMatcher.create().declaredClass(aonCls.getName()).returnType("boolean").paramCount(0)
                            .addUsingField(FieldMatcher.create().declaredClass(aonCls.getName()).type("boolean"))));
            for (Method m : startInv) {
                if (!boolFieldReaders.contains(m)) out.add(m);
            }
            if (!out.isEmpty()) return out;
            out.addAll(startInv);
        } catch (Throwable ignored) { }
        if (out.isEmpty()) {
            try {
                Method m = aonCls.getDeclaredMethod("isBound");
                if (m.getReturnType() == boolean.class && !Modifier.isStatic(m.getModifiers())) out.add(m);
            } catch (NoSuchMethodException ignored) { }
        }
        return out;
    }

    private static Set<Method> collectBoolInvokes(DexTargets targets, Class<?> owner, List<Method> callers, String prefix) {
        Set<Method> out = new LinkedHashSet<>();
        for (int i = 0; i < callers.size(); i++) {
            try {
                for (Method m : targets.invokedBy(prefix + i, callers.get(i))) {
                    if (m.getDeclaringClass() == owner && m.getReturnType() == boolean.class
                            && m.getParameterCount() == 0
                            && !Modifier.isStatic(m.getModifiers()) && !Modifier.isAbstract(m.getModifiers())) {
                        out.add(m);
                    }
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

    private static boolean hasRealHardwareAon() {
        try {
            Class<?> fp = Class.forName("miui.util.FeatureParser");
            return Boolean.TRUE.equals(fp.getMethod("getBoolean", String.class, boolean.class)
                    .invoke(null, "support_owner_faces_aon_v2", false));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setRunningFlag(Object mgr, boolean running) {
        if (mgr == null) return;
        try {
            for (Field f : mgr.getClass().getDeclaredFields()) {
                if (f.getType() == boolean.class && f.getName().equals("e")) {
                    f.setAccessible(true);
                    f.setBoolean(mgr, running);
                    return;
                }
            }
        } catch (Throwable ignored) { }
    }

    private static Context contextFromAon(Object mgr) {
        if (mgr != null) {
            try {
                for (Field f : mgr.getClass().getDeclaredFields()) {
                    if (Context.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        Context c = (Context) f.get(mgr);
                        if (c != null) return c.getApplicationContext();
                    }
                }
            } catch (Throwable ignored) { }
        }
        return currentApp();
    }

    private static Context currentApp() {
        try {
            return (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // --- Camera2 background peep-detection engine -----------------------------------------------

    private static synchronized void ensureCamThread() {
        if (camThread == null) {
            camThread = new HandlerThread("xsecurity-peep");
            camThread.start();
            camHandler = new Handler(camThread.getLooper());
        }
    }

    private static synchronized void startEngine(Context ctx) {
        if (ctx == null || active) return;
        CameraManager cm = ctx.getSystemService(CameraManager.class);
        if (cm == null) return;
        String fid = findFrontCamera(cm);
        if (fid == null) return;

        frontCamId = fid;
        ownerTemplates = loadTemplates(ctx);
        active = true;
        screenOff = false;
        cameraBusyExternal = false;
        strangerStreak = 0;

        ensureCamThread();

        if (screenReceiver == null) {
            screenReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                        screenOff = true;
                        closeCameraAsync();
                    } else if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                        screenOff = false;
                        if (active && !cameraBusyExternal) openCameraAsync(c.getApplicationContext());
                    }
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_USER_PRESENT);
            try {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    ctx.registerReceiver(screenReceiver, f);
                }
            } catch (Throwable ignored) { }
        }

        if (availCallback == null) {
            availCallback = new CameraManager.AvailabilityCallback() {
                @Override public void onCameraUnavailable(String cameraId) {
                    if (cameraId.equals(frontCamId) && camDevice == null && !openingCamera) {
                        cameraBusyExternal = true;
                    }
                }
                @Override public void onCameraAvailable(String cameraId) {
                    if (cameraId.equals(frontCamId)) {
                        cameraBusyExternal = false;
                        if (active && !screenOff && camDevice == null && !openingCamera) openCameraAsync(ctx);
                    }
                }
            };
            try { cm.registerAvailabilityCallback(availCallback, camHandler); } catch (Throwable ignored) { }
        }
        openCameraAsync(ctx);
    }

    private static synchronized void stopEngine() {
        active = false;
        activeAonManager = null;
        strangerStreak = 0;
        closeCameraAsync();
        Context ctx = currentApp();
        if (ctx != null && availCallback != null) {
            try {
                CameraManager cm = ctx.getSystemService(CameraManager.class);
                if (cm != null) cm.unregisterAvailabilityCallback(availCallback);
            } catch (Throwable ignored) { }
            availCallback = null;
        }
        if (ctx != null && screenReceiver != null) {
            try { ctx.unregisterReceiver(screenReceiver); } catch (Throwable ignored) { }
            screenReceiver = null;
        }
    }

    private static String findFrontCamera(CameraManager cm) {
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    Integer ori = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    if (ori != null) sensorOrientation = ori;
                    lowFpsRange = pickLowFpsRange(cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
                    return id;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static Range<Integer> pickLowFpsRange(Range<Integer>[] ranges) {
        if (ranges == null || ranges.length == 0) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r == null) continue;
            if (best == null || r.getUpper() < best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() < best.getLower())) {
                best = r;
            }
        }
        return best;
    }

    private static void openCameraAsync(Context ctx) {
        Handler h = camHandler;
        if (h == null) return;
        h.post(() -> {
            if (!active || screenOff || camDevice != null || openingCamera
                    || frontCamId == null || cameraBusyExternal) return;
            try {
                CameraManager cm = ctx.getSystemService(CameraManager.class);
                if (cm == null) return;
                if (imageReader != null) {
                    try { imageReader.close(); } catch (Throwable ignored) { }
                    imageReader = null;
                }
                imageReader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2);
                imageReader.setOnImageAvailableListener(reader -> {
                    try (Image img = reader.acquireLatestImage()) {
                        if (img == null || !active || screenOff) return;
                        if (warmupRemaining > 0) {
                            warmupRemaining--;
                            return;
                        }
                        Bitmap bmp = yuvToRgb565(img, sensorOrientation, true);
                        if (bmp != null) {
                            analyzeFrame(bmp);
                            bmp.recycle();
                        }
                    } catch (Throwable ignored) { }
                }, h);

                openingCamera = true;
                cm.openCamera(frontCamId, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice camera) {
                        openingCamera = false;
                        if (!active || screenOff) {
                            try { camera.close(); } catch (Throwable ignored) { }
                            closeCameraInternal();
                            return;
                        }
                        camDevice = camera;
                        ImageReader reader = imageReader;
                        if (reader == null) {
                            closeCameraInternal();
                            return;
                        }
                        try {
                            Surface surf = reader.getSurface();
                            CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                            req.addTarget(surf);
                            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                            if (lowFpsRange != null) {
                                req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, lowFpsRange);
                            }
                            singleCaptureReq = req.build();
                            camera.createCaptureSession(Collections.singletonList(surf), new CameraCaptureSession.StateCallback() {
                                @Override public void onConfigured(CameraCaptureSession session) {
                                    if (!active || camDevice == null) {
                                        try { session.close(); } catch (Throwable ignored) { }
                                        closeCameraInternal();
                                        return;
                                    }
                                    camSession = session;
                                    warmupRemaining = 1;
                                    startPeriodicCapture();
                                }
                                @Override public void onConfigureFailed(CameraCaptureSession session) {
                                    try { session.close(); } catch (Throwable ignored) { }
                                    closeCameraInternal();
                                }
                            }, h);
                        } catch (Throwable t) {
                            closeCameraInternal();
                        }
                    }
                    @Override public void onDisconnected(CameraDevice camera) {
                        openingCamera = false;
                        if (camDevice == null) {
                            try { camera.close(); } catch (Throwable ignored) { }
                        }
                        closeCameraInternal();
                    }
                    @Override public void onError(CameraDevice camera, int error) {
                        openingCamera = false;
                        if (camDevice == null) {
                            try { camera.close(); } catch (Throwable ignored) { }
                        }
                        closeCameraInternal();
                    }
                }, h);
            } catch (Throwable t) {
                openingCamera = false;
                Log.w(TAG, "front camera open failed: " + t.getMessage());
                closeCameraInternal();
            }
        });
    }

    private static void startPeriodicCapture() {
        Handler h = camHandler;
        if (h == null) return;
        if (pollRunnable != null) h.removeCallbacks(pollRunnable);
        pollRunnable = new Runnable() {
            @Override public void run() {
                if (!active || screenOff || camSession == null || singleCaptureReq == null) return;
                try {
                    camSession.capture(singleCaptureReq, null, h);
                } catch (Throwable ignored) {
                    closeCameraInternal();
                    return;
                }
                long delay = warmupRemaining > 0 ? 180L : POLL_INTERVAL_MS;
                h.postDelayed(this, delay);
            }
        };
        h.post(pollRunnable);
    }

    private static void closeCameraAsync() {
        Handler h = camHandler;
        if (h != null) h.post(AntiPeepHooks::closeCameraInternal);
    }

    private static void closeCameraInternal() {
        Handler h = camHandler;
        if (h != null && pollRunnable != null) h.removeCallbacks(pollRunnable);
        pollRunnable = null;
        openingCamera = false;
        singleCaptureReq = null;
        warmupRemaining = 0;
        try { if (camSession != null) camSession.close(); } catch (Throwable ignored) { }
        camSession = null;
        try { if (camDevice != null) camDevice.close(); } catch (Throwable ignored) { }
        camDevice = null;
        try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) { }
        imageReader = null;
    }

    private static void analyzeFrame(Bitmap bmp) {
        FaceDetector detector = new FaceDetector(bmp.getWidth(), bmp.getHeight(), 4);
        FaceDetector.Face[] faces = new FaceDetector.Face[4];
        int count = detector.findFaces(bmp, faces);
        boolean peep = false;
        if (count > 1) {
            peep = true;
            strangerStreak = 2;
        } else if (count == 1 && ownerTemplates != null && ownerTemplates.length > 0) {
            float[] desc = extractFaceDescriptor(bmp, faces[0]);
            if (desc != null) {
                float bestDist = minDistance(desc, ownerTemplates);
                if (bestDist > 0.34f) {
                    strangerStreak++;
                    if (strangerStreak >= 2) peep = true;
                } else {
                    strangerStreak = 0;
                }
            }
        } else {
            strangerStreak = 0;
        }
        deliverResult(peep);
    }

    private static void deliverResult(boolean peepDetected) {
        Object mgr = activeAonManager;
        Method dispatch = cachedDispatch;
        if (mgr == null || dispatch == null) return;
        int[] data = new int[14];
        data[6] = peepDetected ? 1 : 0;
        MAIN_HANDLER.post(() -> {
            try { dispatch.invoke(mgr, (Object) data); } catch (Throwable ignored) { }
        });
    }

    // --- Local face descriptor & enrollment dialog ----------------------------------------------

    private static boolean hasEnrolledFace(Context ctx) {
        File f = new File(ctx.getApplicationContext().getFilesDir(), FACE_FILE);
        return f.isFile() && f.length() >= 8;
    }

    private static float[][] loadTemplates(Context ctx) {
        File f = new File(ctx.getApplicationContext().getFilesDir(), FACE_FILE);
        if (!f.isFile()) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
            int n = in.readInt();
            if (n <= 0 || n > MAX_POSES) return null;
            float[][] out = new float[n][FEAT_LEN];
            for (int i = 0; i < n; i++) {
                for (int j = 0; j < FEAT_LEN; j++) out[i][j] = in.readFloat();
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void saveTemplates(Context ctx, List<float[]> poses) throws Throwable {
        File f = new File(ctx.getApplicationContext().getFilesDir(), FACE_FILE);
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(f))) {
            out.writeInt(poses.size());
            for (float[] v : poses) {
                for (float x : v) out.writeFloat(x);
            }
        }
        ownerTemplates = poses.toArray(new float[0][]);
    }

    private static float[] extractFaceDescriptor(Bitmap bmp, FaceDetector.Face face) {
        if (face == null || face.confidence() < 0.35f) return null;
        PointF mid = new PointF();
        face.getMidPoint(mid);
        float eye = face.eyesDistance();
        if (eye < 12f) return null;
        int half = Math.round(eye * 1.15f);
        int left = Math.max(0, Math.round(mid.x) - half);
        int top = Math.max(0, Math.round(mid.y) - half);
        int right = Math.min(bmp.getWidth(), Math.round(mid.x) + half);
        int bottom = Math.min(bmp.getHeight(), Math.round(mid.y) + half);
        if (right - left < 16 || bottom - top < 16) return null;
        Bitmap crop = Bitmap.createBitmap(bmp, left, top, right - left, bottom - top);
        Bitmap small = Bitmap.createScaledBitmap(crop, FEAT_DIM, FEAT_DIM, true);
        crop.recycle();
        float[] vec = new float[FEAT_LEN];
        double mean = 0;
        for (int y = 0; y < FEAT_DIM; y++) {
            for (int x = 0; x < FEAT_DIM; x++) {
                int c = small.getPixel(x, y);
                float lum = (0.299f * ((c >> 16) & 0xFF) + 0.587f * ((c >> 8) & 0xFF) + 0.114f * (c & 0xFF)) / 255f;
                vec[y * FEAT_DIM + x] = lum;
                mean += lum;
            }
        }
        small.recycle();
        mean /= FEAT_LEN;
        double norm = 0;
        for (int i = 0; i < FEAT_LEN; i++) {
            vec[i] -= (float) mean;
            norm += vec[i] * vec[i];
        }
        norm = Math.sqrt(norm);
        if (norm < 1e-4) return null;
        for (int i = 0; i < FEAT_LEN; i++) vec[i] /= (float) norm;
        return vec;
    }

    private static float minDistance(float[] probe, float[][] templates) {
        float best = 2f;
        for (float[] t : templates) {
            float dot = 0f;
            for (int i = 0; i < FEAT_LEN; i++) dot += probe[i] * t[i];
            float dist = 1f - dot; // cosine distance [0..2]
            if (dist < best) best = dist;
        }
        return best;
    }

    private static Bitmap yuvToRgb565(Image img, int rotationDeg, boolean mirror) {
        int w = img.getWidth();
        int h = img.getHeight();
        Image.Plane yPlane = img.getPlanes()[0];
        ByteBuffer yBuf = yPlane.getBuffer();
        int rowStride = yPlane.getRowStride();
        int pixelStride = yPlane.getPixelStride();
        int[] pixels = new int[w * h];
        byte[] row = new byte[rowStride];
        for (int y = 0; y < h; y++) {
            int rem = Math.min(rowStride, yBuf.remaining());
            yBuf.get(row, 0, rem);
            int off = y * w;
            for (int x = 0; x < w; x++) {
                int idx = x * pixelStride;
                int v = (idx < rem ? row[idx] : 0) & 0xFF;
                pixels[off + x] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        Bitmap raw = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.RGB_565);
        Bitmap out = raw;
        if (rotationDeg != 0 || mirror) {
            Matrix m = new Matrix();
            if (rotationDeg != 0) m.postRotate(rotationDeg);
            if (mirror) m.postScale(-1f, 1f);
            out = Bitmap.createBitmap(raw, 0, 0, w, h, m, false);
            raw.recycle();
        }
        // FaceDetector requires even width
        if ((out.getWidth() & 1) == 1) {
            Bitmap even = Bitmap.createBitmap(out, 0, 0, out.getWidth() - 1, out.getHeight());
            out.recycle();
            return even;
        }
        return out;
    }

    private static void showEnrollDialog(Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        boolean tr = "tr".equals(Locale.getDefault().getLanguage());
        float dp = act.getResources().getDisplayMetrics().density;
        CameraManager cm0 = act.getSystemService(CameraManager.class);
        if (cm0 != null) findFrontCamera(cm0);
        boolean portraitSensor = (sensorOrientation == 90 || sensorOrientation == 270);

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Math.round(16 * dp);
        root.setPadding(pad, pad, pad, pad);

        TextView hint = new TextView(act);
        hint.setText(tr ? "Ön kameraya doğrudan bakın (0/3)" : "Look straight at the front camera (0/3)");
        hint.setGravity(Gravity.CENTER);
        root.addView(hint);

        TextureView preview = new TextureView(act);
        int pw = Math.round((portraitSensor ? 180 : 240) * dp);
        int ph = Math.round((portraitSensor ? 240 : 180) * dp);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(pw, ph);
        plp.topMargin = Math.round(12 * dp);
        root.addView(preview, plp);

        ensureCamThread();
        final Handler bg = camHandler;
        final Object enrollLock = new Object();
        final boolean[] closed = {false};
        final CameraDevice[] devRef = new CameraDevice[1];
        final CameraCaptureSession[] sesRef = new CameraCaptureSession[1];
        final ImageReader[] readerRef = new ImageReader[1];
        final Surface[] surfRef = new Surface[1];
        final List<float[]> captured = new ArrayList<>();

        AlertDialog dialog = new AlertDialog.Builder(act)
                .setTitle(tr ? "Gözetleme koruması yüz kaydı" : "Anti-peep face enrollment")
                .setView(root)
                .setNegativeButton(android.R.string.cancel, null)
                .create();

        Runnable cleanup = () -> {
            synchronized (enrollLock) {
                closed[0] = true;
                try { if (sesRef[0] != null) sesRef[0].close(); } catch (Throwable ignored) { }
                try { if (devRef[0] != null) devRef[0].close(); } catch (Throwable ignored) { }
                try { if (readerRef[0] != null) readerRef[0].close(); } catch (Throwable ignored) { }
                try { if (surfRef[0] != null) surfRef[0].release(); } catch (Throwable ignored) { }
                sesRef[0] = null;
                devRef[0] = null;
                readerRef[0] = null;
                surfRef[0] = null;
            }
        };
        dialog.setOnDismissListener(d -> cleanup.run());

        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            private long lastTry;

            @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                try {
                    CameraManager cm = act.getSystemService(CameraManager.class);
                    String fid = cm != null ? findFrontCamera(cm) : null;
                    if (cm == null || fid == null) {
                        hint.setText(tr ? "Ön kamera bulunamadı" : "Front camera unavailable");
                        return;
                    }
                    surface.setDefaultBufferSize(320, 240);
                    Surface s = new Surface(surface);
                    ImageReader reader = ImageReader.newInstance(320, 240, ImageFormat.YUV_420_888, 2);
                    synchronized (enrollLock) {
                        if (closed[0]) {
                            s.release();
                            reader.close();
                            return;
                        }
                        surfRef[0] = s;
                        readerRef[0] = reader;
                    }
                    reader.setOnImageAvailableListener(r -> {
                        try (Image img = r.acquireLatestImage()) {
                            if (img == null || closed[0]) return;
                            long now = android.os.SystemClock.elapsedRealtime();
                            if (now - lastTry < 700L) return;
                            lastTry = now;
                            Bitmap rgb = yuvToRgb565(img, sensorOrientation, true);
                            if (rgb == null) return;
                            try {
                                FaceDetector det = new FaceDetector(rgb.getWidth(), rgb.getHeight(), 2);
                                FaceDetector.Face[] faces = new FaceDetector.Face[2];
                                int n = det.findFaces(rgb, faces);
                                if (n == 1) {
                                    float[] desc = extractFaceDescriptor(rgb, faces[0]);
                                    if (desc != null) {
                                        int k;
                                        boolean done;
                                        synchronized (captured) {
                                            if (captured.size() >= MAX_POSES) return;
                                            captured.add(desc);
                                            k = captured.size();
                                            done = (k >= MAX_POSES);
                                            if (done) {
                                                try { saveTemplates(act, captured); } catch (Throwable ignored) { }
                                            }
                                        }
                                        MAIN_HANDLER.post(() -> {
                                            if (!dialog.isShowing() || act.isFinishing() || act.isDestroyed()) return;
                                            if (!done) {
                                                hint.setText(tr
                                                        ? (k == 1 ? "Başınızı hafifçe sola çevirin (1/3)" : "Başınızı hafifçe sağa çevirin (2/3)")
                                                        : (k == 1 ? "Turn slightly left (1/3)" : "Turn slightly right (2/3)"));
                                            } else {
                                                Toast.makeText(act, tr ? "Yüz kaydedildi" : "Face enrolled", Toast.LENGTH_SHORT).show();
                                                dialog.dismiss();
                                                act.recreate();
                                            }
                                        });
                                    }
                                }
                            } finally {
                                rgb.recycle();
                            }
                        } catch (Throwable ignored) { }
                    }, bg);

                    cm.openCamera(fid, new CameraDevice.StateCallback() {
                        @Override public void onOpened(CameraDevice camera) {
                            synchronized (enrollLock) {
                                if (closed[0] || !dialog.isShowing()) {
                                    try { camera.close(); } catch (Throwable ignored) { }
                                    return;
                                }
                                devRef[0] = camera;
                            }
                            try {
                                CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                req.addTarget(s);
                                req.addTarget(reader.getSurface());
                                if (lowFpsRange != null) {
                                    req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, lowFpsRange);
                                }
                                camera.createCaptureSession(java.util.Arrays.asList(s, reader.getSurface()),
                                        new CameraCaptureSession.StateCallback() {
                                            @Override public void onConfigured(CameraCaptureSession session) {
                                                synchronized (enrollLock) {
                                                    if (closed[0] || !dialog.isShowing()) {
                                                        try { session.close(); } catch (Throwable ignored) { }
                                                        return;
                                                    }
                                                    sesRef[0] = session;
                                                }
                                                try { session.setRepeatingRequest(req.build(), null, bg); } catch (Throwable ignored) { }
                                            }
                                            @Override public void onConfigureFailed(CameraCaptureSession session) {
                                                try { session.close(); } catch (Throwable ignored) { }
                                                cleanup.run();
                                            }
                                        }, bg);
                            } catch (Throwable ignored) {
                                cleanup.run();
                            }
                        }
                        @Override public void onDisconnected(CameraDevice camera) {
                            synchronized (enrollLock) {
                                if (devRef[0] == null) {
                                    try { camera.close(); } catch (Throwable ignored) { }
                                }
                            }
                            cleanup.run();
                        }
                        @Override public void onError(CameraDevice camera, int error) {
                            synchronized (enrollLock) {
                                if (devRef[0] == null) {
                                    try { camera.close(); } catch (Throwable ignored) { }
                                }
                            }
                            cleanup.run();
                        }
                    }, bg);
                } catch (Throwable t) {
                    cleanup.run();
                    hint.setText(tr ? "Kamera açılamadı" : "Camera failed");
                }
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { cleanup.run(); return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { }
        });
        dialog.show();
    }
}
