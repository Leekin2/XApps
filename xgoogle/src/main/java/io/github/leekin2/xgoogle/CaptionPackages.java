package io.github.leekin2.xgoogle;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Package metadata, signing certificates, and readiness checks for Google Live Caption (ASI + PCS). */
public final class CaptionPackages {
    public static final String ASI = "com.google.android.as";
    public static final String PCS = "com.google.android.as.oss";
    public static final String CAPTIONS_SERVICE =
            "com.google.android.as/com.google.android.apps.miphone.aiai.captions.SystemCaptionsManagerService";
    public static final String SETTINGS_ACTION = "com.android.settings.action.live_caption";
    public static final String ROLE_SYSTEM_AUDIO_INTELLIGENCE =
            "android.app.role.SYSTEM_AUDIO_INTELLIGENCE";

    /**
     * The captions service is not direct-boot aware and system_server asks before the user has
     * unlocked. Without both flags PackageManager hides it then, and captions never start.
     */
    static final int SERVICE_FLAGS =
            PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;

    private static final byte[] ASI_CERT = decodeHex(
            "3af39ab967aaa5d279e49b5f769cb66e40799838bc8799343ee57ae435d2455b");
    private static final byte[] PCS_CERT = decodeHex(
            "071f09456bf1a8e8ad2e808ffe6a0ebc13582a7e6f9aba13e47280ad9a85d833");

    private static volatile boolean privilegedMethodChecked;
    private static volatile Method isPrivilegedAppMethod;

    static byte[] decodeHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            throw new IllegalArgumentException("Invalid hex string");
        }
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                throw new IllegalArgumentException("Invalid hex character");
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static byte[] certificateFor(String packageName) {
        if (ASI.equals(packageName)) return ASI_CERT.clone();
        if (PCS.equals(packageName)) return PCS_CERT.clone();
        return null;
    }

    /** Verifies Google's signing lineage (including authorized key rotation) via PackageManager. */
    public static boolean trusted(PackageManager pm, String packageName) {
        if (pm == null) return false;
        byte[] cert = ASI.equals(packageName) ? ASI_CERT : PCS.equals(packageName) ? PCS_CERT : null;
        return cert != null && pm.hasSigningCertificate(packageName, cert, PackageManager.CERT_INPUT_SHA256);
    }

    /** Pure check for an app-side installed package before staging. */
    static boolean isInstalledPackageValid(String versionName, boolean hasAppInfo, boolean trusted) {
        return hasAppInfo && trusted && versionName != null && !versionName.contains("-stub");
    }

    /** Pure ordering of missing/untrusted packages (ASI first, then PCS). */
    static List<String> missingFrom(Predicate<String> valid) {
        List<String> out = new ArrayList<>(2);
        if (valid == null || !valid.test(ASI)) out.add(ASI);
        if (valid == null || !valid.test(PCS)) out.add(PCS);
        return out;
    }

    /** App-side check: returns ordered list of packages missing or not signed by Google. */
    public static List<String> missing(Context context) {
        if (context == null) return List.of(ASI, PCS);
        PackageManager pm = context.getPackageManager();
        if (pm == null) return List.of(ASI, PCS);
        return missingFrom(pkg -> isInstalledAndTrusted(pm, pkg));
    }

    private static boolean isInstalledAndTrusted(PackageManager pm, String pkg) {
        try {
            PackageInfo info = pm.getPackageInfo(pkg, 0);
            if (info == null) return false;
            return isInstalledPackageValid(info.versionName, info.applicationInfo != null, trusted(pm, pkg));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Pure privileged check: prefers hidden ApplicationInfo.isPrivilegedApp() when available,
     * falling back to /priv-app/ path or UPDATED_SYSTEM_APP only if the method cannot be found.
     */
    static boolean isPrivileged(Boolean reflectedPrivileged, String sourceDir, int flags) {
        if (reflectedPrivileged != null) return reflectedPrivileged;
        return (sourceDir != null && sourceDir.contains("/priv-app/"))
                || (flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
    }

    /** Pure system_server readiness check for a single package. */
    static boolean isPackageReady(boolean enabled, int flags, boolean privileged, boolean trusted) {
        return enabled && (flags & ApplicationInfo.FLAG_SYSTEM) != 0 && privileged && trusted;
    }

    /** Pure enabled check for ASI's SystemCaptionsManagerService component. */
    static boolean isServiceEnabled(boolean manifestEnabled, int componentEnabledSetting) {
        if (componentEnabledSetting == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return true;
        if (componentEnabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) return manifestEnabled;
        return false;
    }

    private static Boolean invokePrivilegedApp(ApplicationInfo app) {
        if (app == null) return null;
        if (!privilegedMethodChecked) {
            try {
                Method m = ApplicationInfo.class.getMethod("isPrivilegedApp");
                m.setAccessible(true);
                isPrivilegedAppMethod = m;
            } catch (Throwable ignored) {
                isPrivilegedAppMethod = null;
            } finally {
                privilegedMethodChecked = true;
            }
        }
        Method m = isPrivilegedAppMethod;
        if (m == null) return null;
        try {
            Object res = m.invoke(app);
            return res instanceof Boolean ? (Boolean) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * system_server check: true when both ASI and PCS are enabled privileged system apps signed by
     * Google and ASI's captions service is present and enabled; false when not; null when
     * PackageManager is unavailable or throws an unexpected error during early boot.
     */
    public static Boolean ready(Context context) {
        if (context == null) return null;
        PackageManager pm = context.getPackageManager();
        if (pm == null) return null;
        try {
            for (String pkg : new String[]{ASI, PCS}) {
                ApplicationInfo app = pm.getApplicationInfo(pkg, 0);
                if (app == null) return Boolean.FALSE;
                boolean privileged = isPrivileged(invokePrivilegedApp(app), app.sourceDir, app.flags);
                if (!isPackageReady(app.enabled, app.flags, privileged, trusted(pm, pkg))) {
                    return Boolean.FALSE;
                }
            }
            ComponentName component = ComponentName.unflattenFromString(CAPTIONS_SERVICE);
            if (component == null) return Boolean.FALSE;
            ServiceInfo service = pm.getServiceInfo(component, SERVICE_FLAGS);
            if (service == null) return Boolean.FALSE;
            int setting = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
            try {
                setting = pm.getComponentEnabledSetting(component);
            } catch (Throwable ignored) {
                // Fall back to manifest enabled flag if component setting cannot be read.
            }
            return isServiceEnabled(service.enabled, setting);
        } catch (PackageManager.NameNotFoundException notFound) {
            return Boolean.FALSE;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private CaptionPackages() {}
}
