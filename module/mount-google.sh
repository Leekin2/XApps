#!/system/bin/sh
# Picks how the systemized Google app is mounted, before the metamodule mounts it.
# NoMount turns .replace into a whiteout and drops every file below it, so Google would vanish from
# /system/priv-app: merge while NoMount is the active metamodule, replace otherwise.
is_nomount_active() {
    [ -f /data/adb/nomount/disable ] && return 1
    _nm_backend=$(readlink -f /data/adb/metamodule 2>/dev/null || true)
    # NoMount 2.4 may be installed as /data/adb/metamodule or as a standalone module under /data/adb/modules,
    # and may load its driver later (metamount.sh), so check module.prop across common locations.
    for _nm_dir in "$_nm_backend" /data/adb/metamodule \
                   /data/adb/modules/nomount /data/adb/modules/NoMount \
                   /data/adb/modules/*nomount* /data/adb/modules/*NoMount*; do
        [ -n "$_nm_dir" ] && [ -d "$_nm_dir" ] && [ -f "$_nm_dir/module.prop" ] || continue
        [ -f "$_nm_dir/disable" ] || [ -f "$_nm_dir/remove" ] && continue
        if grep -iEq '^id=.*nomount' "$_nm_dir/module.prop" 2>/dev/null; then
            return 0
        fi
    done
    return 1
}

# Prints sorted "SIZE NAME" lines for *.apk files in DIR (names without directory).
apk_sizes() {
    _as_dir=$1
    [ -n "$_as_dir" ] && [ -d "$_as_dir" ] || return 1
    command -v stat >/dev/null 2>&1 || return 1
    _as_out=$(
        cd "$_as_dir" || exit 1
        _as_found=0
        for _as_f in *.apk; do
            [ -f "$_as_f" ] || continue
            _as_line=$(stat -c '%s %n' "$_as_f" 2>/dev/null) || exit 1
            case "${_as_line%% *}" in
                ""|*[!0-9]*) exit 1 ;;
            esac
            printf '%s\n' "$_as_line"
            _as_found=1
        done
        [ "$_as_found" = 1 ] || exit 1
    ) || return 1
    printf '%s\n' "$_as_out" | LC_ALL=C sort
}

# Returns 0 when LIST is absent/empty (legacy installs) or matches apk_sizes DIR exactly.
apk_copy_intact() {
    _aci_dir=$1
    _aci_list=$2
    [ -n "$_aci_list" ] && [ -s "$_aci_list" ] || return 0
    _aci_expected=$(cat "$_aci_list" 2>/dev/null) || return 1
    [ -n "$_aci_expected" ] || return 0
    _aci_actual=$(apk_sizes "$_aci_dir") || return 1
    [ "$_aci_actual" = "$_aci_expected" ]
}

prepare_google_mount() {
    [ -n "$1" ] || return 1
    google_dir="$1/system/priv-app/GoogleQuickSearchBox"
    [ -d "$google_dir" ] && [ ! -L "$google_dir" ] || return 1
    [ ! -L "$google_dir/.replace" ] || return 1
    if is_nomount_active; then
        rm -f "$google_dir/.replace"
    else
        : > "$google_dir/.replace"
    fi
}

# Stage only XApps' own Google APK copy outside the module's mount tree when switched off.
# Same-filesystem rename keeps the APK and split files together across interrupted boots.
apply_google_mount_choice() {
    mount_root="$1"
    [ -n "$mount_root" ] && [ ! -L "$mount_root/system" ] && [ ! -L "$mount_root/system/priv-app" ] || return 1
    mount_live="$mount_root/system/priv-app/GoogleQuickSearchBox"
    mount_parked="$mount_root/google-app-off"
    mount_off="${XAPPS_ADB_DIR:-/data/adb}/xapps_google_mount_off"
    [ ! -L "$mount_live" ] && [ ! -L "$mount_parked" ] || return 1
    if [ -e "$mount_off" ]; then
        if [ -e "$mount_live" ]; then
            if [ ! -e "$mount_parked" ]; then
                mv "$mount_live" "$mount_parked" || return 1
            elif [ ! -f "$mount_live/base.apk" ]; then
                # Leftover stub directory (e.g. .replace from update) while real APKs are already parked.
                rm -rf "$mount_live" || return 1
            else
                # Fresh copy in mount_live while an older parked copy exists: swap atomically.
                mount_old="$mount_parked.old.$$"
                rm -rf "$mount_old"
                if mv "$mount_parked" "$mount_old"; then
                    if mv "$mount_live" "$mount_parked"; then
                        rm -rf "$mount_old"
                    else
                        mv "$mount_old" "$mount_parked" 2>/dev/null || true
                        return 1
                    fi
                else
                    return 1
                fi
            fi
        fi
    elif [ -e "$mount_parked" ]; then
        if [ ! -e "$mount_live" ]; then
            mkdir -p "${mount_live%/*}" && mv "$mount_parked" "$mount_live" || return 1
        elif [ ! -f "$mount_live/base.apk" ] && [ -f "$mount_parked/base.apk" ]; then
            mount_old="$mount_live.old.$$"
            rm -rf "$mount_old"
            if mv "$mount_live" "$mount_old"; then
                if mv "$mount_parked" "$mount_live"; then
                    rm -rf "$mount_old"
                else
                    mv "$mount_old" "$mount_live" 2>/dev/null || true
                    return 1
                fi
            else
                return 1
            fi
        elif [ -f "$mount_live/base.apk" ]; then
            rm -rf "$mount_parked" || return 1
        fi
    fi
    return 0
}
