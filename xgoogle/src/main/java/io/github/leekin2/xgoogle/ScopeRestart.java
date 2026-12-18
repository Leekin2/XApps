package io.github.leekin2.xgoogle;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Restarts the apps in XGoogle's scope without rebooting; system_server still needs a reboot. */
final class ScopeRestart {
    /**
     * Packages that must be restarted by process kill instead of `am force-stop`:
     * - SystemUI / Phone / PowerKeeper / Updater restart cleanly without leaving core services stopped.
     * - Google app's voice interaction service is not rebound by Android after a force-stop,
     *   which would leave the power key and Hey Google dead until opened manually.
     */
    private static final String GOOGLE = "com.google.android.googlequicksearchbox";
    private static final List<String> GOOGLE_PROCESSES = List.of(
            GOOGLE,
            GOOGLE + ":search",
            GOOGLE + ":interactor",
            GOOGLE + ":googleapp"
    );
    private static final Set<String> SOFT_RESTART_PACKAGES = Set.of(
            "com.android.systemui",
            GOOGLE,
            "com.android.phone",
            "com.android.updater",
            "com.miui.powerkeeper"
    );

    static String command(List<String> packages, int user) throws IOException {
        if (packages == null || packages.isEmpty()) throw new IOException("No app scope to restart");
        StringBuilder command = new StringBuilder();
        for (String name : new LinkedHashSet<>(packages)) {
            if (name == null || FeatureScopes.SYSTEM.equals(name) || "android".equals(name) || BuildConfig.APPLICATION_ID.equals(name)) continue;
            if (!name.matches("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+")) throw new IOException("Invalid package " + name);
            if (SOFT_RESTART_PACKAGES.contains(name)) {
                command.append("for p in $(pidof");
                if (GOOGLE.equals(name)) {
                    for (String proc : GOOGLE_PROCESSES) {
                        command.append(" '").append(proc).append('\'');
                    }
                } else {
                    command.append(" '").append(name).append('\'');
                }
                command.append("); do kill -TERM \"$p\" || ! kill -0 \"$p\" 2>/dev/null || failed=\"$failed ")
                        .append(name).append("\"; done; ");
            } else {
                command.append("am force-stop --user ").append(user).append(" '").append(name)
                        .append("' || failed=\"$failed ").append(name).append("\"; ");
            }
        }
        if (command.length() == 0) throw new IOException("No app scope to restart");
        // Report every app that could not be restarted instead of ending on success.
        return "failed=; " + command.append("[ -z \"$failed\" ] || { echo \"Not restarted:$failed\"; exit 1; }");
    }
    private ScopeRestart() { }
}
