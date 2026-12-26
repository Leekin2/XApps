package io.github.leekin2.xgoogle;

import android.app.role.RoleManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Process;
import android.provider.Settings;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Makes Google the default NFC payment app when the Wallet switch is turned on, through the
 * system's own wallet role (or the older NFC setting); the double press opens the default wallet
 * only.
 */
final class WalletPayment {
    enum Problem { NO_WALLET, NO_NFC, FAILED }
    static final class Failure extends IOException {
        final Problem problem;
        Failure(Problem problem) { super("Wallet payment: " + problem); this.problem = problem; }
    }
    record Previous(String roleHolder, String component, boolean roleChanged, boolean componentChanged) { }

    private static final String GMS = "com.google.android.gms";
    private static final String DEFAULT = "nfc_payment_default_component";
    private static final String ROLE_WALLET = "android.app.role.WALLET";
    private static final Pattern PACKAGE_PATTERN = Pattern.compile("[A-Za-z0-9_.]+");
    private static final Pattern COMPONENT_PATTERN = Pattern.compile("[A-Za-z0-9_.$/]+");
    private final Context context;
    private final int user = Process.myUid() / 100000;
    WalletPayment(Context context) { this.context = context; }

    /** Returns null when nothing had to change, otherwise the previous state for rollback. */
    Previous ensureGoogle() throws Exception {
        PackageManager pm = context.getPackageManager();
        try {
            if (!pm.getApplicationInfo(WalletPowerPolicy.WALLET_PACKAGE, 0).enabled) throw new Failure(Problem.NO_WALLET);
        } catch (PackageManager.NameNotFoundException missing) { throw new Failure(Problem.NO_WALLET); }
        if (!pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)) throw new Failure(Problem.NO_NFC);
        RoleManager roles = context.getSystemService(RoleManager.class);
        boolean useRole = roles != null && roles.isRoleAvailable(ROLE_WALLET);
        String previousHolder = null;
        boolean roleIsGoogle = true;
        if (useRole) {
            previousHolder = firstHolder(RootShell.run("cmd role get-role-holders --user " + user
                    + " " + ROLE_WALLET, 20));
            roleIsGoogle = GMS.equals(previousHolder);
        }
        String previousComponent = current();
        boolean componentIsGoogle = isGoogle(previousComponent);
        if (roleIsGoogle && componentIsGoogle) return null;
        // HyperOS does not copy the wallet role into the NFC setting (or the other way round),
        // so set both: the role for the double press, the setting for the tap at the reader.
        String serviceComponent = paymentService(pm).replace("'", "'\\''");
        boolean roleChanged = false;
        boolean componentChanged = false;
        try {
            if (!roleIsGoogle) {
                // Flagged before it runs: a command that times out may still have worked.
                roleChanged = true;
                RootShell.run("cmd role add-role-holder --user " + user + " " + ROLE_WALLET + " " + GMS + " 0", 20);
                // The role callback may still update the NFC setting itself; give it a moment.
                try { Thread.sleep(500); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            String setting = "cur=$(settings --user " + user + " get secure " + DEFAULT + " 2>/dev/null | head -n 1 | tr -d '\\r'); "
                    + "if [ \"$cur\" != '" + serviceComponent + "' ]; then "
                    + "settings --user " + user + " put secure " + DEFAULT + " '" + serviceComponent + "' || exit 1; fi";
            componentChanged = !componentIsGoogle;
            RootShell.run(setting, 20);
            if (!isGoogle(current())) throw new Failure(Problem.FAILED);
        } catch (Exception failure) {
            if (roleChanged || componentChanged) {
                try {
                    restore(new Previous(previousHolder, previousComponent, roleChanged, componentChanged));
                } catch (Throwable ignored) { }
            }
            throw failure;
        }
        return new Previous(previousHolder, previousComponent, roleChanged, componentChanged);
    }

    void restore(Previous previous) throws Exception {
        String command = restoreCommand(previous, user);
        if (command != null) RootShell.run(command, 20);
    }

    static String restoreCommand(Previous previous, int user) {
        if (previous == null || user < 0) return null;
        StringBuilder cmd = new StringBuilder();
        if (previous.roleChanged()) {
            String holder = previous.roleHolder();
            if (holder == null || holder.isEmpty()) {
                cmd.append("cmd role remove-role-holder --user ").append(user)
                        .append(' ').append(ROLE_WALLET).append(" '").append(GMS).append("' 0");
            } else if (isValidPackage(holder)) {
                cmd.append("cmd role add-role-holder --user ").append(user)
                        .append(' ').append(ROLE_WALLET).append(" '").append(holder).append("' 0");
            }
        }
        if (previous.componentChanged()) {
            String component = previous.component();
            if (component == null || component.isEmpty()) {
                if (cmd.length() > 0) cmd.append("; ");
                cmd.append("settings --user ").append(user).append(" delete secure ").append(DEFAULT);
            } else if (isValidComponent(component)) {
                if (cmd.length() > 0) cmd.append("; ");
                cmd.append("settings --user ").append(user).append(" put secure ")
                        .append(DEFAULT).append(" '").append(component).append('\'');
            }
        }
        return cmd.length() == 0 ? null : cmd.toString();
    }

    private static boolean isValidPackage(String value) {
        return value != null && PACKAGE_PATTERN.matcher(value).matches();
    }

    private static boolean isValidComponent(String value) {
        if (value == null || !COMPONENT_PATTERN.matcher(value).matches()) return false;
        int slash = value.indexOf('/');
        if (slash <= 0 || slash >= value.length() - 1) return false;
        if (value.indexOf('/', slash + 1) >= 0) return false;
        return isValidPackage(value.substring(0, slash));
    }

    private static String firstHolder(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "null".equals(trimmed)) return null;
        int end = trimmed.length();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == ',' || c == ';' || c == '\n' || c == '\r' || Character.isWhitespace(c)) {
                end = i;
                break;
            }
        }
        String first = trimmed.substring(0, end).trim();
        return first.isEmpty() ? null : first;
    }

    private String current() throws Exception {
        try { return Settings.Secure.getString(context.getContentResolver(), DEFAULT); }
        catch (SecurityException hidden) {
            // Android 12+ hides this key from ordinary apps.
            String value = RootShell.run("settings --user " + user + " get secure " + DEFAULT, 20).trim();
            return value.isEmpty() || "null".equals(value) ? null : value;
        }
    }

    private boolean isGoogle(String component) {
        if (!WalletPowerPolicy.isGooglePayment(component)) return false;
        ComponentName selected = ComponentName.unflattenFromString(component);
        if (selected == null) return false;
        try {
            ServiceInfo service = context.getPackageManager().getServiceInfo(selected,
                    PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
            return service.enabled && service.applicationInfo != null && service.applicationInfo.enabled;
        } catch (PackageManager.NameNotFoundException missing) { return false; }
    }

    private static String paymentService(PackageManager pm) throws Failure {
        var found = pm.queryIntentServices(new android.content.Intent(android.nfc.cardemulation.HostApduService.SERVICE_INTERFACE)
                .setPackage(GMS), PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
        for (var result : found) {
            ServiceInfo service = result.serviceInfo;
            if (service != null && service.enabled && service.exported
                    && "android.permission.BIND_NFC_SERVICE".equals(service.permission)
                    && service.name != null && service.name.endsWith("TpHceService"))
                return new ComponentName(service.packageName, service.name).flattenToString();
        }
        throw new Failure(Problem.FAILED);
    }
}
