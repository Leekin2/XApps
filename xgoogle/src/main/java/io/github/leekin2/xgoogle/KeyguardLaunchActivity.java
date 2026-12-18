package io.github.leekin2.xgoogle;

import android.app.Activity;
import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import java.util.Set;

/**
 * HyperOS lock screen shortcuts expect the opened screen to show over the lock screen, and say
 * "Couldn't launch app" when it does not. Google Assistant and Lens never show over it. This
 * invisible screen does; Lens, the Assistant (Gemini), Google Home's controls and Wallet's
 * tap-to-pay screen then open over the lock screen.
 */
public final class KeyguardLaunchActivity extends Activity {
    private static final String GOOGLE = "com.google.android.googlequicksearchbox";
    private static final String SHOW_ASSISTANT = "io.github.leekin2.xgoogle.SHOW_ASSISTANT";
    private static final String SHOW_HOME_CONTROLS = "io.github.leekin2.xgoogle.SHOW_HOME_CONTROLS";
    private static final String HOME = "com.google.android.apps.chromecast.app";
    private static final String SHOW_WALLET = "io.github.leekin2.xgoogle.SHOW_WALLET";
    private static final int PER_USER_RANGE = 100_000;
    private static final Set<String> TRUSTED_CALLER_PACKAGES = Set.of(
            "android",
            "com.android.systemui",
            "com.miui.aod",
            "com.miui.home",
            "com.android.settings"
    );

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent incoming = getIntent();
        if (!isTrustedCaller(incoming)) { finish(); return; }
        Intent target = target(incoming == null ? null : incoming.getData());
        if (target == null) { finish(); return; }
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (keyguard == null || !keyguard.isKeyguardLocked()) { open(target); return; }
        // Gemini's panel shows over the lock screen, as after "Hey Google"; so do the Home controls.
        if (SHOW_ASSISTANT.equals(target.getAction())) { showAssistant(keyguard); return; }
        if (SHOW_HOME_CONTROLS.equals(target.getAction())) { showHomeControls(keyguard); return; }
        // Lens shows over the lock screen (XGoogle marks it in the Google app), like a camera.
        if (Intent.ACTION_VIEW.equals(target.getAction())) {
            open(target.putExtra(LensHooks.KEYGUARD_EXTRA, true));
            return;
        }
        // Require device unlock before opening Google Wallet so locked devices cannot expose
        // cards, toggle NFC, or complete tap-to-pay without authentication.
        if (WalletPowerPolicy.QUICKDRAW_ACTION.equals(target.getAction())) {
            keyguard.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override public void onDismissSucceeded() {
                    if (!isFinishing() && !isDestroyed()) showWalletUnlocked(target);
                }
                @Override public void onDismissCancelled() { finish(); }
                @Override public void onDismissError() { finish(); }
            });
            return;
        }
        keyguard.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
            @Override public void onDismissSucceeded() { if (!isFinishing() && !isDestroyed()) open(target); }
            @Override public void onDismissCancelled() { finish(); }
            @Override public void onDismissError() { finish(); }
        });
    }

    /**
     * Only XApps itself, SYSTEM_UID (appId 1000), or explicit HyperOS lockscreen/AOD/launcher/Settings
     * system callers may invoke this activity. Blocks 3rd-party and arbitrary system-app launches.
     */
    private boolean isTrustedCaller(Intent incoming) {
        if (Build.VERSION.SDK_INT >= 34) {
            int callerUid = getLaunchedFromUid();
            String callerPkg = getLaunchedFromPackage();
            if (callerUid == Process.myUid()) return true;
            if (callerUid >= 0) {
                if ((callerUid % PER_USER_RANGE) == Process.SYSTEM_UID) return true;
                return isTrustedCallerPackage(callerPkg);
            }
        }
        // When a system caller (e.g. SystemUI/AOD) does not set shareIdentityEnabled, fall back
        // strictly to the ATMS-populated mReferrer after stripping any caller-supplied intent extras.
        if (incoming == null) return false;
        try {
            incoming.removeExtra(Intent.EXTRA_REFERRER);
            incoming.removeExtra(Intent.EXTRA_REFERRER_NAME);
        } catch (RuntimeException malformed) {
            return false;
        }
        Uri referrer = getReferrer();
        if (referrer == null || !"android-app".equals(referrer.getScheme())) return false;
        return isTrustedCallerPackage(referrer.getAuthority());
    }

    private boolean isTrustedCallerPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (getPackageName().equals(pkg)) return true;
        if (!TRUSTED_CALLER_PACKAGES.contains(pkg)) return false;
        try {
            ApplicationInfo info = getPackageManager().getApplicationInfo(pkg, 0);
            return (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
            return false;
        }
    }

    /**
     * Gemini's floating panel, as a long press of the power key opens it: only SystemUI can start
     * that session, so ask XGoogle's SystemUI hook. Without it, open the Gemini app (or the Google
     * app's assistant screen when Gemini is not installed).
     */
    private void showAssistant(KeyguardManager keyguard) {
        Intent ask = new Intent(SHOW_ASSISTANT).setPackage("com.android.systemui");
        try {
            sendOrderedBroadcast(ask, null, new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context context, Intent intent) {
                    if (isFinishing() || isDestroyed()) return;
                    if (getResultCode() == 1) { finish(); return; }
                    Intent gemini = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.bard");
                    Intent app = gemini != null ? gemini : new Intent(Intent.ACTION_ASSIST).setPackage(GOOGLE);
                    if (keyguard != null && keyguard.isKeyguardLocked()) {
                        keyguard.requestDismissKeyguard(KeyguardLaunchActivity.this, new KeyguardManager.KeyguardDismissCallback() {
                            @Override public void onDismissSucceeded() {
                                if (!isFinishing() && !isDestroyed()) openAssistantFallback(app);
                            }
                            @Override public void onDismissCancelled() { finish(); }
                            @Override public void onDismissError() { finish(); }
                        });
                        return;
                    }
                    openAssistantFallback(app);
                }
            }, null, 0, null, null);
        } catch (Throwable failure) {
            Log.w("XGoogle", "Assistant broadcast failed", failure);
            finish();
        }
    }

    private void openAssistantFallback(Intent app) {
        try { startActivity(app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); }
        catch (Exception e) { Log.w("XGoogle", "Assistant unavailable", e); }
        finish();
    }

    /**
     * Google Home's device controls, as Android's lock screen controls show them: only SystemUI can
     * open its controls screen, so ask XGoogle's SystemUI hook. Without it, open Google Home after
     * the lock.
     */
    private void showHomeControls(KeyguardManager keyguard) {
        try {
            sendOrderedBroadcast(new Intent(SHOW_HOME_CONTROLS).setPackage("com.android.systemui"), null,
                    new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context context, Intent intent) {
                    if (isFinishing() || isDestroyed()) return;
                    if (getResultCode() == 1) { finish(); return; }
                    Intent app = getPackageManager().getLaunchIntentForPackage(HOME);
                    if (app == null) { finish(); return; }
                    keyguard.requestDismissKeyguard(KeyguardLaunchActivity.this, new KeyguardManager.KeyguardDismissCallback() {
                        @Override public void onDismissSucceeded() { if (!isFinishing() && !isDestroyed()) open(app); }
                        @Override public void onDismissCancelled() { finish(); }
                        @Override public void onDismissError() { finish(); }
                    });
                }
            }, null, 0, null, null);
        } catch (Throwable failure) {
            Log.w("XGoogle", "Home controls broadcast failed", failure);
            finish();
        }
    }

    /**
     * Opens Google Wallet only after the device is unlocked. Uses SystemUI's SHOW_WALLET route
     * first to avoid HyperOS's chain-start prompt, falling back to direct startActivity.
     */
    private void showWalletUnlocked(Intent wallet) {
        try {
            sendOrderedBroadcast(new Intent(SHOW_WALLET).setPackage("com.android.systemui"), null,
                    new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context context, Intent intent) {
                    if (isFinishing() || isDestroyed()) return;
                    if (getResultCode() == 1) { finish(); return; }
                    open(wallet);
                }
            }, null, 0, null, null);
        } catch (Throwable failure) {
            Log.w("XGoogle", "Wallet broadcast failed", failure);
            open(wallet);
        }
    }

    private Intent target(Uri data) {
        String which = data == null ? null : data.getLastPathSegment();
        if ("home".equals(which)) return new Intent(SHOW_HOME_CONTROLS);
        if ("assistant".equals(which)) return new Intent(SHOW_ASSISTANT);
        // Wallet's tap-to-pay screen, as a double press of the power key opens it.
        if ("wallet".equals(which)) return new Intent(WalletPowerPolicy.QUICKDRAW_ACTION)
                .setClassName(WalletPowerPolicy.WALLET_PACKAGE, WalletPowerPolicy.QUICKDRAW_ACTIVITY);
        if ("lens".equals(which)) return new Intent(Intent.ACTION_VIEW, Uri.parse("googleapp://lens")).setPackage(GOOGLE);
        return null;
    }

    private void open(Intent target) {
        if (SHOW_ASSISTANT.equals(target.getAction())) { showAssistant(null); return; }
        if (SHOW_HOME_CONTROLS.equals(target.getAction())) {
            Intent app = getPackageManager().getLaunchIntentForPackage(HOME);
            if (app == null) { finish(); return; }
            target = app;
        }
        try {
            Intent launch = target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= 34 && launch.getBooleanExtra(LensHooks.KEYGUARD_EXTRA, false)) {
                startActivity(launch, ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
            } else {
                startActivity(launch);
            }
        } catch (Exception e) {
            Log.w("XGoogle", "Lock screen shortcut target unavailable", e);
        }
        finish();
    }
}
