# A role that was already held at install is not ours to remove.
ROLE_DIR=${XAPPS_ADB_DIR:-/data/adb}
AA_ROLE=android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION
AA_PACKAGE=com.google.android.projection.gearhead
AA_RECORD="$ROLE_DIR/xapps_android_auto_role"
CAP_ROLE=android.app.role.SYSTEM_AUDIO_INTELLIGENCE
CAP_PACKAGE=com.google.android.as
CAP_RECORD="$ROLE_DIR/xapps_live_caption_role"

grant_role() {
    [ ! -L "$3" ] || return 1
    _holders=$(cmd role get-role-holders --user 0 "$1" 2>/dev/null) || return 1
    if [ -n "$_holders" ]; then
        [ "$_holders" = "$2" ] || rm -f "$3"
        return 0
    fi
    cmd role add-role-holder --user 0 "$1" "$2" 0 >/dev/null 2>&1 || return 1
    write_state "$3" "$2" ||
        cmd role remove-role-holder --user 0 "$1" "$2" 0 >/dev/null 2>&1
}

release_role() {
    [ -f "$3" ] && [ ! -L "$3" ] && [ "$(cat "$3")" = "$2" ] || return 0
    _holders=$(cmd role get-role-holders --user 0 "$1" 2>/dev/null) || return 1
    if printf '%s\n' "$_holders" | grep -Fxq "$2"; then
        cmd role remove-role-holder --user 0 "$1" "$2" 0 >/dev/null 2>&1 || return 1
    fi
    rm -f "$3"
}

caption_pkg_system_ready() {
    if pm path "$1" 2>/dev/null | tr -d '\r' | grep -Fq '/system/priv-app/'; then
        return 0
    fi
    dumpsys -t 10 package "$1" 2>/dev/null |
        grep -E '^[[:space:]]+(pkgF|f)lags=\[' | head -n 1 |
        grep -Eq '(^|[[:space:]]|\[)UPDATED_SYSTEM_APP([[:space:]]|\]|$)'
}
sync_privileged_roles() {
    if is_tablet && ! has_real_android_auto; then
        release_role "$AA_ROLE" "$AA_PACKAGE" "$AA_RECORD"
    elif pm path "$AA_PACKAGE" >/dev/null 2>&1; then
        # Refresh the permission list for the next boot after Play Store updates.
        /system/bin/sh "$MODDIR/systemize-aa.sh" "$MODDIR" >/dev/null 2>&1
        grant_role "$AA_ROLE" "$AA_PACKAGE" "$AA_RECORD"
    fi
    if [ -f "$ROLE_DIR/xapps_live_caption" ] && [ ! -L "$ROLE_DIR/xapps_live_caption" ]; then
        if caption_pkg_system_ready "$CAP_PACKAGE" && caption_pkg_system_ready com.google.android.as.oss; then
            grant_role "$CAP_ROLE" "$CAP_PACKAGE" "$CAP_RECORD"
        fi
    else
        release_role "$CAP_ROLE" "$CAP_PACKAGE" "$CAP_RECORD"
    fi
}
