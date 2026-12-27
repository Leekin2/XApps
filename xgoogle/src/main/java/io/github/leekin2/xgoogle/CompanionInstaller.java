package io.github.leekin2.xgoogle;

import android.content.Context;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import static io.github.leekin2.xgoogle.RootShell.run;

/** Root is used only after the user asks to check/install the companion. */
public final class CompanionInstaller {
    /** XGoogle's system parts live in the XApps root module (once the separate xgoogle_companion). */
    private static final String DIR="/data/adb/modules/xapps";
    private static final String UPDATE_DIR="/data/adb/modules_update/xapps";
    /** The module packed into the APK: the XApps module without the app itself. */
    private static final String ASSET="xapps-module.zip";
    /** Separate companion modules; an installed one is reported as out of date so XApps replaces it. */
    private static final String OLD_DIRS="/data/adb/modules/xgoogle_companion /data/adb/modules/coogle_companion";
    /**
     * A file only the module puts on the system, looked up in init's mount view: newer KernelSU
     * builds mount module files only through a mount metamodule, and without one nothing shows up.
     */
    private static final String MOUNTED="/proc/1/root/product/etc/permissions/xgoogle-hyperos.xml";
    private static volatile Integer cachedBundledVersion;
    /**
     * MISSING, DISABLED, PENDING, READY, OUTDATED when the installed one is older than the bundled
     * one, or NOT_MOUNTED when it is installed but its files are not on the system.
     */
    public static String check(Context context) throws Exception {
        String output = run("d="+DIR+"; u="+UPDATE_DIR+"; old=MISSING; "
                +"for o in "+OLD_DIRS+"; do [ -f \"$o/module.prop\" ] && [ ! -f \"$o/remove\" ] && old=OLD; done; "
                +"if [ -f \"$u/module.prop\" ]; then "
                +"if [ -f \"$u/disable\" ] || [ -f \"$u/remove\" ]; then echo DISABLED; else echo PENDING; fi; "
                +"elif [ ! -f \"$d/module.prop\" ]; then echo $old; "
                +"elif [ -f \"$d/disable\" ] || [ -f \"$d/remove\" ]; then echo DISABLED; "
                +"else vc=$(sed -n 's/^versionCode=//p' \"$d/module.prop\" | head -n 1 | tr -d '\\r'); "
                +"[ -n \"$vc\" ] || vc=unknown; "
                +"m=$([ -f "+MOUNTED+" ] && echo mounted || echo unmounted); "
                +"echo \"READY $vc $m\"; fi", 20).trim();
        String[] last = output.substring(output.lastIndexOf('\n') + 1).trim().split("\\s+");
        String state = last[0];
        if ("OLD".equals(state)) return "OUTDATED";
        if (!java.util.Set.of("MISSING", "DISABLED", "PENDING", "READY").contains(state))
            throw new java.io.IOException("Companion module state unreadable");
        if ("READY".equals(state)) {
            if (last.length > 1) {
                try { if (Integer.parseInt(last[1].trim()) < bundledVersion(context)) return "OUTDATED"; }
                catch (NumberFormatException unreadable) { /* an unreadable version is not reported as outdated */ }
            }
            if (last.length < 3 || !"mounted".equals(last[2])) return "NOT_MOUNTED";
        }
        return state;
    }
    private static final String GOOGLE_MOUNT_OFF = "/data/adb/xapps_google_mount_off";
    private static final String LIVE_CAPTION_MARKER = "/data/adb/xapps_live_caption";
    private static final String GOOGLE_MOUNT_AVAILABLE = """
            d=%s
            mount_available() {
                [ -f "$d/module.prop" ] && [ ! -e "$d/remove" ] && [ ! -e "$d/disable" ] &&
                    grep -q apply_google_mount_choice "$d/post-fs-data.sh" &&
                    { [ -f "$d/system/priv-app/GoogleQuickSearchBox/base.apk" ] ||
                      [ -f "$d/google-app-off/base.apk" ]; }
            }
            """.formatted(DIR);

    /** The switch controls the APK copy managed by XApps, independently of ROM copies and updates. */
    public static Boolean googleMountEnabled() throws Exception {
        String result = run(GOOGLE_MOUNT_AVAILABLE + """
                if ! mount_available; then echo unavailable
                elif [ -e %s ]; then echo off
                else echo on
                fi
                """.formatted(GOOGLE_MOUNT_OFF), 20).trim();
        return switch (result.substring(result.lastIndexOf('\n') + 1)) {
            case "on" -> true;
            case "off" -> false;
            case "unavailable" -> null;
            default -> throw new java.io.IOException("Google mount state unreadable");
        };
    }

    public static void setGoogleMountEnabled(boolean enabled) throws Exception {
        run(GOOGLE_MOUNT_AVAILABLE + "mount_available || exit 1\n"
                + (enabled ? "rm -f " : "touch ") + GOOGLE_MOUNT_OFF, 20);
    }

    /** Creates or removes the opt-in marker read by systemize-caption.sh during module install. */
    public static void setLiveCaption(boolean enabled) throws Exception {
        if (enabled) {
            run("[ ! -L " + LIVE_CAPTION_MARKER + " ] || rm -f " + LIVE_CAPTION_MARKER + "; "
                    + "tmp=" + LIVE_CAPTION_MARKER + ".$$.tmp; "
                    + "printf '1\\n' > \"$tmp\" && chmod 0600 \"$tmp\" && mv -f \"$tmp\" " + LIVE_CAPTION_MARKER
                    + " || { rm -f \"$tmp\"; exit 1; }", 20);
        } else {
            run("rm -f " + LIVE_CAPTION_MARKER, 20);
        }
    }

    /**
     * Whether the last module install left Live Caption ready: both copies staged, or a ROM that has
     * its own. The installer itself succeeds without them, so this has to be asked separately.
     */
    public static boolean liveCaptionPrepared() throws Exception {
        return isLiveCaptionPrepared(run("for d in " + UPDATE_DIR + " " + DIR + "; do "
                + "[ -f \"$d/module.prop\" ] || continue; "
                + "cat \"$d/caption-state\" 2>/dev/null; break; done", 20));
    }

    static boolean isLiveCaptionPrepared(String output) {
        if (output == null) return false;
        String text = output.trim();
        String state = text.substring(text.lastIndexOf('\n') + 1).trim();
        return "ok".equals(state) || "stock".equals(state);
    }

    /** versionCode of the companion module packed into the APK. */
    static int bundledVersion(Context context) throws java.io.IOException {
        Integer cached = cachedBundledVersion;
        if (cached != null) return cached;
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(context.getAssets().open(ASSET))) {
            for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (!"module.prop".equals(entry.getName())) continue;
                for (String line : new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
                    if (line.startsWith("versionCode=")) {
                        try {
                            int version = Integer.parseInt(line.substring(12).trim());
                            cachedBundledVersion = version;
                            return version;
                        } catch (NumberFormatException invalid) {
                            throw new java.io.IOException("Invalid bundled companion version", invalid);
                        }
                    }
                }
            }
        }
        throw new java.io.IOException("Bundled companion version missing");
    }
    public static void install(Context context) throws Exception {
        Path zip=context.getCacheDir().toPath().resolve(ASSET);
        try {
            try (InputStream source=context.getAssets().open(ASSET)) { Files.copy(source,zip,java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            String quoted="'"+zip.toString().replace("'","'\\''")+"'";
            // Some KernelSU-Next / SukiSU builds keep ksud at /data/adb/ksud.
            run("if [ -x /data/adb/ksu/bin/ksud ]; then /data/adb/ksu/bin/ksud module install "+quoted+"; "
                    +"elif [ -x /data/adb/ksud ]; then /data/adb/ksud module install "+quoted+"; "
                    +"elif [ -x /data/adb/apd ]; then /data/adb/apd module install "+quoted+"; "
                    +"else magisk --install-module "+quoted+"; fi",240);
        } finally {
            try { Files.deleteIfExists(zip); } catch (java.io.IOException ignored) { }
        }
        // Grant the Google apps their permissions now rather than at the next boot. The module
        // waits in modules_update until then; a failure here must not fail the install.
        try {
            run("for d in "+UPDATE_DIR+" "+DIR+"; do "
                    +"[ -f \"$d/grant-google.sh\" ] && { /system/bin/sh \"$d/grant-google.sh\"; break; }; done",180);
        } catch (Exception failure) {
            android.util.Log.w("XGoogle", "Google permissions are granted at the next boot instead", failure);
        }
    }
    private static int currentUserId() {
        return android.os.Process.myUid() / 100_000;
    }

    /**
     * HyperOS: point the native double-press-power function at the default wallet
     * (launch_QAW_wallet), remembering the previous choice so turning it off restores it.
     */
    public static void applyHyperOsWalletPower(boolean enabled) throws Exception {
        String saved="/data/adb/xgoogle_double_click_power_key";
        int user=currentUserId();
        if (enabled) run("cur=$(settings --user "+user+" get system double_click_power_key 2>/dev/null | head -n 1 | tr -d '\\r'); "
                +"{ [ \"$cur\" = launch_QAW_wallet ] || printf '%s\\n' \"$cur\" > "+saved+"; } && "
                +"settings --user "+user+" put system double_click_power_key launch_QAW_wallet",20);
        // Restore only if a backup exists and double-press still points at Wallet, so stock/manual choices stay intact.
        else run("if [ -f "+saved+" ]; then "
                +"if [ \"$(settings --user "+user+" get system double_click_power_key 2>/dev/null | head -n 1 | tr -d '\\r')\" = launch_QAW_wallet ]; then "
                +"prev=$(head -n 1 "+saved+" 2>/dev/null | tr -d '\\r'); [ -n \"$prev\" ] && [ \"$prev\" != null ] || prev=none; "
                +"settings --user "+user+" put system double_click_power_key \"$prev\"; fi; rm -f "+saved+"; fi",20);
    }
    /**
     * HyperOS: the companion routes the nav-handle long press to Google on every boot. While
     * Circle to Search is off, leave a marker so it stops, and put the user's own choice back.
     */
    public static void applyHyperOsNavigationKey(boolean enabled) throws Exception {
        String backup="/data/adb/xgoogle_keys_backup", off="/data/adb/xgoogle_nav_off";
        int user=currentUserId();
        if (enabled) run("rm -f "+off+" && if [ -f "+backup+" ]; then "
                +"settings --user "+user+" put system long_press_home_key launch_google_search; fi",20);
        else run("touch "+off+" && if [ -f "+backup+" ] && "
                +"[ \"$(settings --user "+user+" get system long_press_home_key 2>/dev/null | head -n 1 | tr -d '\\r')\" = launch_google_search ]; then "
                +"home=$(sed -n 's/^home=//p' "+backup+" 2>/dev/null | head -n 1 | tr -d '\\r'); "
                +"if [ -z \"$home\" ] || [ \"$home\" = null ]; then settings --user "+user+" delete system long_press_home_key; "
                +"else settings --user "+user+" put system long_press_home_key \"$home\"; fi; fi",20);
    }
    /**
     * HyperOS: the companion routes the power-key long press to Google on every boot. While the
     * power switch is off, leave a marker so it stops, and put the user's own choice (XiaoAi) back.
     */
    public static void applyHyperOsPowerKey(boolean enabled) throws Exception {
        String backup="/data/adb/xgoogle_keys_backup", off="/data/adb/xgoogle_power_off";
        int user=currentUserId();
        if (enabled) run("rm -f "+off+" && if [ -f "+backup+" ]; then "
                +"settings --user "+user+" put system long_press_power_key launch_google_search; fi",20);
        else run("touch "+off+" && if [ \"$(settings --user "+user+" get system long_press_power_key 2>/dev/null | head -n 1 | tr -d '\\r')\" = launch_google_search ]; then "
                +"power=$(sed -n 's/^power=//p' "+backup+" 2>/dev/null | head -n 1 | tr -d '\\r'); "
                +"if [ -z \"$power\" ] || [ \"$power\" = null ]; then power=launch_voice_assistant; fi; "
                +"settings --user "+user+" put system long_press_power_key \"$power\"; fi",20);
    }
    /**
     * HyperOS: toggles Qualcomm hardware DSP (screen-off) Hey Google vs software (screen-on) mode.
     * Turning it off creates /data/adb/xapps_dsp_off, disables HotwordEnrollment packages, and
     * restarts the Google app so it immediately falls back to reliable software detection.
     */
    public static void applyHyperOsHotwordDsp(boolean enabled) throws Exception {
        applyHyperOsHotwordDspResult(enabled);
    }

    /**
     * HyperOS: toggles Qualcomm hardware DSP (screen-off) Hey Google vs software (screen-on) mode.
     *
     * @return {@code true} when enabling DSP requires a device reboot (e.g. DSP APKs were unmounted
     *         at boot or STHAL/audio state is not active yet), {@code false} if applied immediately.
     */
    public static boolean applyHyperOsHotwordDspResult(boolean enabled) throws Exception {
        String off = "/data/adb/xapps_dsp_off";
        int user = currentUserId();
        if (!enabled) {
            run("touch " + off + " || exit 1; "
                    + "for p in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do "
                    + "pm disable-user --user " + user + " \"$p\" >/dev/null 2>&1 || true; done; "
                    + "am force-stop com.google.android.googlequicksearchbox >/dev/null 2>&1 || true; "
                    + "pm unstop --user " + user + " com.google.android.googlequicksearchbox >/dev/null 2>&1 || true", 20);
            return false;
        }
        String out = run("rm -f " + off + " || exit 1; "
                + "adsp=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null); "
                + "st=$(cat " + DIR + "/audio-state 2>/dev/null); "
                + "dump=$(dumpsys -t 5 soundtrigger_middleware 2>/dev/null); "
                + "real_sthal=0; "
                // Same test as check_sthal_status in boot-completed.sh. No \x escapes: Android's grep rejects
                // the whole pattern, which made every phone look like it still needed a reboot.
                + "if printf '%s\\n' \"$dump\" | grep -E 'supportedModelArch[[:space:]]*[:=][[:space:]]*[^[:space:],}]+' | grep -Eviq '12345678-1234-1234-1234-123456789012|injection|supportedModelArch[[:space:]]*[:=][[:space:]]*(null|none|\"\")([[:space:],}]|$)'; then real_sthal=1; fi; "
                + "ok=0; mtk_riscv=0; "
                // The module promotes staged:N to prepared:N only after verifying the live PAL XML.
                // Keep the ready tokens compatible with older companion versions.
                + "case \"$st\" in prepared:*|already-enabled) "
                + "  if { [ \"$adsp\" = 0 ] || [ \"$adsp\" = 1 ]; } && [ \"$real_sthal\" = 1 ]; then ok=1; fi ;; "
                + "esac; "
                + "if [ \"$ok\" = 0 ] && [ \"$real_sthal\" = 1 ] && [ \"$(getprop ro.vendor.audio.soundtrigger.aosp_supported 2>/dev/null)\" = 1 ]; then "
                + "  for base in /product/priv-app /system/product/priv-app /system_ext/priv-app; do "
                + "    if [ -d \"$base/HotwordEnrollmentXGoogleRISCV_WIDEBAND\" ] && [ -d \"$base/HotwordEnrollmentYGoogleRISCV_WIDEBAND\" ]; then ok=1; mtk_riscv=1; break; fi; "
                + "  done; "
                + "fi; "
                + "sdk=$(getprop ro.build.version.sdk 2>/dev/null | tr -d '\\r'); "
                + "case \"$sdk\" in ''|*[!0-9]*) sdk=0 ;; esac; "
                + "needs_reboot=0; "
                + "if [ \"$ok\" = 1 ]; then "
                + "  for p in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do "
                + "    path=$(pm path \"$p\" 2>/dev/null); "
                + "    if [ -z \"$path\" ]; then needs_reboot=1; continue; fi; "
                + "    if [ \"$mtk_riscv\" = 0 ] && [ \"$sdk\" -ge 36 ] && ! printf '%s\\n' \"$path\" | grep -Eq '/data/app/|HotwordEnrollment[^/]*HEXAGON'; then "
                + "      vc=$(dumpsys package \"$p\" 2>/dev/null | sed -n 's/.*versionCode=\\([0-9][0-9]*\\).*/\\1/p' | head -n 1); "
                + "      case \"$vc\" in ''|*[!0-9]*) vc=0 ;; esac; "
                + "      if [ \"$vc\" -lt 37 ]; then needs_reboot=1; fi; "
                + "    fi; "
                + "    if ! { pm enable --user " + user + " \"$p\" >/dev/null 2>&1 || pm enable \"$p\" >/dev/null 2>&1; }; then needs_reboot=1; fi; "
                + "    pm unstop --user " + user + " \"$p\" >/dev/null 2>&1 || true; "
                + "    am compat disable 255038118 \"$p\" >/dev/null 2>&1 || true; "
                + "  done; "
                + "else "
                + "  needs_reboot=1; "
                + "fi; "
                + "am force-stop com.google.android.googlequicksearchbox >/dev/null 2>&1 || true; "
                + "pm unstop --user " + user + " com.google.android.googlequicksearchbox >/dev/null 2>&1 || true; "
                + "if [ \"$needs_reboot\" = 1 ]; then echo DSP_REBOOT; else echo DSP_ACTIVE; fi", 20);
        String trimmed = out == null ? "" : out.trim();
        String lastLine = trimmed.substring(trimmed.lastIndexOf('\n') + 1).trim();
        return !"DSP_ACTIVE".equals(lastLine);
    }
    private CompanionInstaller() {}
}
