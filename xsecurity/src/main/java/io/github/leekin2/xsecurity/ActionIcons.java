package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.drawable.Drawable;

/** Material Rounded vectors, the icon family used by the current LSPosed manager. See NOTICE. */
final class ActionIcons {
    static Drawable load(Context host, String action, int color) {
        if (host == null) throw new IllegalArgumentException("Host context required");
        int id = drawableIdForAction(action);
        try {
            // Resource IDs belong to XSecurity, not the hooked Security app's Resources.
            Resources own = host.getPackageManager().getResourcesForApplication(BuildConfig.APPLICATION_ID);
            Drawable raw = own.getDrawable(id, null);
            if (raw == null) throw new IllegalStateException("XSecurity icon drawable missing: " + action);
            Drawable icon = raw.mutate();
            icon.setTint(color);
            return icon;
        } catch (PackageManager.NameNotFoundException | Resources.NotFoundException failure) {
            throw new IllegalStateException("XSecurity icon resources unavailable", failure);
        }
    }

    static int drawableIdForAction(String action) {
        if (action == null) throw new IllegalArgumentException("Unknown app action: null");
        return switch (action) {
            case "open" -> R.drawable.xsecurity_action_open;
            case "path" -> R.drawable.xsecurity_action_path;
            case "default" -> R.drawable.xsecurity_action_default;
            default -> throw new IllegalArgumentException("Unknown app action: " + action);
        };
    }

    private ActionIcons() { }
}
