# The APK groups and their metadata must agree before the backend sees them.
copy_apk_checked() {
    _ca_src=$1
    _ca_dst=$2
    [ -f "$_ca_src" ] && [ ! -L "$_ca_dst" ] || return 1
    cp -f "$_ca_src" "$_ca_dst" || return 1
    if ! command -v stat >/dev/null 2>&1; then
        # Legacy Google copies do not require a sizes list.
        [ "$3" = optional ] && return 0
        return 1
    fi
    _ca_s1=$(stat -c '%s' "$_ca_src" 2>/dev/null) || return 1
    _ca_s2=$(stat -c '%s' "$_ca_dst" 2>/dev/null) || return 1
    case "$_ca_s1" in
        ""|*[!0-9]*) return 1 ;;
    esac
    [ "$_ca_s1" = "$_ca_s2" ] || return 1
    chown 0:0 "$_ca_dst" 2>/dev/null || true
    chmod 0644 "$_ca_dst" || return 1
    run_chcon u:object_r:system_file:s0 "$_ca_dst" || return 1
    return 0
}

install_google_app() {
    overlay_path "$MODPATH" priv-app/GoogleQuickSearchBox || return 1
    # XGoogle: the Google app as a system app.
    # EEA/Global ROMs already ship Google as a system priv-app (e.g. /product/priv-app/Velvet);
    # keep the stock system partition copy untouched to avoid duplicate priv-app folders and
    # partition-level privapp permission mismatches on Android 16/17.
    ui_print "- XGoogle system parts"
    stock_google_privapp=0
    for g_apk in /product/priv-app/Velvet/*.apk \
                 /system/product/priv-app/Velvet/*.apk \
                 /system_ext/priv-app/Velvet/*.apk \
                 /system/system_ext/priv-app/Velvet/*.apk \
                 /mi_ext/product/priv-app/Velvet/*.apk \
                 /system/priv-app/Velvet/*.apk \
                 /product/priv-app/GoogleQuickSearchBox/*.apk \
                 /system/product/priv-app/GoogleQuickSearchBox/*.apk \
                 /system_ext/priv-app/GoogleQuickSearchBox/*.apk \
                 /mi_ext/product/priv-app/GoogleQuickSearchBox/*.apk; do
        [ -f "$g_apk" ] && { stock_google_privapp=1; break; }
    done
    if [ "$stock_google_privapp" = "0" ]; then
        if dumpsys -t 5 package "$PACKAGE" 2>/dev/null | grep -Eq 'codePath=(/system)?/(product|system_ext|mi_ext/product)/priv-app/|codePath=/system/priv-app/Velvet'; then
            stock_google_privapp=1
        fi
    fi
    if [ "$stock_google_privapp" = "0" ]; then
        for g_apk in /system/priv-app/GoogleQuickSearchBox/*.apk; do
            [ -f "$g_apk" ] || continue
            if [ ! -f /data/adb/modules/xapps/system/priv-app/GoogleQuickSearchBox/base.apk ] &&
               [ ! -f /data/adb/modules/xgoogle_companion/system/priv-app/GoogleQuickSearchBox/base.apk ] &&
               [ ! -f /data/adb/modules/coogle_companion/system/priv-app/GoogleQuickSearchBox/base.apk ]; then
                stock_google_privapp=1
                break
            fi
        done
    fi
    if [ "$stock_google_privapp" = "1" ]; then
        rm -rf "${MODPATH:?}/system/priv-app/GoogleQuickSearchBox" "$MODPATH/google-app.sizes"
        ui_print "  Stock Google priv-app detected — keeping system version"
    else
        mkdir -p "$APP_DIR"
        rm -f "$APP_DIR"/*.apk "$MODPATH/google-app.sizes" "$MODPATH/google-app.sizes.tmp"
        # A damaged copy set aside by post-fs-data.sh is of no use; free its space before copying again.
        rm -rf "${XAPPS_ADB_DIR:-/data/adb}/modules/xapps/google-app-damaged"
        paths=$(pm path "$PACKAGE" 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')
        base_apk=$(printf '%s\n' "$paths" | grep -F '/base.apk' | head -n 1)
        if [ -n "$base_apk" ]; then
            apk_dir=${base_apk%/*}
            paths=$(printf '%s\n' "$paths" | grep -F -- "$apk_dir/" | sort -u)
        fi
        google_found=false
        google=true
        had_ifs=${IFS+1}
        OLD_IFS=$IFS
        case $- in *f*) had_noglob=1 ;; *) had_noglob=0; set -f ;; esac
        IFS='
'
        for apk in $paths; do
            [ -n "$apk" ] || continue
            if [ -f "$apk" ]; then
                google_found=true
                copy_apk_checked "$apk" "$APP_DIR/${apk##*/}" optional || google=false
            else
                google=false
            fi
        done
        if [ -n "$had_ifs" ]; then IFS=$OLD_IFS; else unset IFS; fi
        [ "$had_noglob" = 0 ] && set +f
        # When the switch is off, Google may not have an installed user copy. Preserve the saved
        # APK and splits across module updates so the user can turn the option back on later.
        if [ -z "$paths" ] && [ -e "${XAPPS_ADB_DIR:-/data/adb}/xapps_google_mount_off" ]; then
            saved="${XAPPS_ADB_DIR:-/data/adb}/modules/xapps/google-app-off"
            if [ -f "$saved/base.apk" ]; then
                google_found=true
                for _s_apk in "$saved"/*.apk; do
                    [ -f "$_s_apk" ] || continue
                    copy_apk_checked "$_s_apk" "$APP_DIR/${_s_apk##*/}" optional || google=false
                done
            fi
        fi
        [ -f "$APP_DIR/base.apk" ] || google=false
        if [ "$google" = true ] && command -v stat >/dev/null 2>&1; then
            if apk_sizes "$APP_DIR" > "$MODPATH/google-app.sizes.tmp"; then
                mv -f "$MODPATH/google-app.sizes.tmp" "$MODPATH/google-app.sizes" || { rm -f "$MODPATH/google-app.sizes.tmp"; google=false; }
            else
                rm -f "$MODPATH/google-app.sizes.tmp"
                google=false
            fi
        fi
        if [ "$google" = true ]; then
            # NoMount merges instead of replacing; the same check runs again on every boot (post-fs-data.sh).
            prepare_google_mount "$MODPATH" || google=false
        fi
        if [ "$google" = true ]; then
            if [ -f "$APP_DIR/.replace" ]; then ui_print "  Google is a system app (replace mode)"; else ui_print "  Google is a system app (NoMount merge mode)"; fi
        else
            rm -rf "${MODPATH:?}/system/priv-app/GoogleQuickSearchBox" "$MODPATH/google-app.sizes" "$MODPATH/google-app.sizes.tmp"
            if [ "$google_found" = true ]; then
                ui_print "  Google app could not be copied: free some storage, then flash XApps again"
            else
                ui_print "  Google app not found: install it from the Play Store, then flash XApps again"
            fi
        fi
        if [ -f "$APP_DIR/base.apk" ]; then
            apply_google_mount_choice "$MODPATH" || abort "! Could not apply the Google system app preference"
        fi
    fi
    return 0
}

verify_google_app() {
    if command -v stat >/dev/null 2>&1 &&
       ! apk_copy_intact "$MODDIR/system/priv-app/GoogleQuickSearchBox" "$MODDIR/google-app.sizes"; then
        rm -rf "${MODDIR:?}/google-app-damaged"
        mv "$MODDIR/system/priv-app/GoogleQuickSearchBox" "$MODDIR/google-app-damaged" 2>/dev/null ||
            rm -rf "${MODDIR:?}/system/priv-app/GoogleQuickSearchBox"
    else
        prepare_google_mount "$MODDIR"
    fi
}

verify_caption() {
    # Live Caption: verify both staged priv-app copies and their XMLs together before mounting.
    # Unlike Google app, Live Caption has no legacy installs without .sizes lists; any missing/damaged
    # file removes both APK dirs and both XMLs so privapp-permissions never mismatches mounted APKs.
    for _parent in priv-app etc/permissions etc/sysconfig; do
        overlay_path "$MODDIR" "$_parent" || return 1
    done
    _cap_asi="$MODDIR/system/priv-app/AndroidSystemIntelligence"
    _cap_pcs="$MODDIR/system/priv-app/PrivateComputeServices"
    _cap_perm="$MODDIR/system/etc/permissions/privapp-permissions-xapps-caption.xml"
    _cap_sys="$MODDIR/system/etc/sysconfig/xapps-caption.xml"
    _cap_asi_sizes="$MODDIR/caption-asi.sizes"
    _cap_pcs_sizes="$MODDIR/caption-pcs.sizes"
    if [ -e "$_cap_asi" ] || [ -e "$_cap_pcs" ] || [ -e "$_cap_perm" ] || [ -e "$_cap_sys" ]; then
        _cap_ok=0
        if [ -d "$_cap_asi" ] && [ ! -L "$_cap_asi" ] &&
           [ -d "$_cap_pcs" ] && [ ! -L "$_cap_pcs" ] &&
           [ -f "$_cap_perm" ] && [ ! -L "$_cap_perm" ] &&
           [ -f "$_cap_sys" ] && [ ! -L "$_cap_sys" ] &&
           [ -s "$_cap_asi_sizes" ] && [ ! -L "$_cap_asi_sizes" ] &&
           [ -s "$_cap_pcs_sizes" ] && [ ! -L "$_cap_pcs_sizes" ] &&
           command -v stat >/dev/null 2>&1 &&
           apk_copy_intact "$_cap_asi" "$_cap_asi_sizes" &&
           apk_copy_intact "$_cap_pcs" "$_cap_pcs_sizes"; then
            _cap_ok=1
        fi
        if [ "$_cap_ok" != "1" ]; then
            rm -rf "$_cap_asi" "$_cap_pcs" "$_cap_perm" "$_cap_sys" "$_cap_asi_sizes" "$_cap_pcs_sizes"
            rmdir "$MODDIR/system/etc/sysconfig" 2>/dev/null || true
        fi
    fi
}

# Both recovery installs and pre-mount boots need this jar before package scan.
stage_hotword_library() (
    for library in /system_ext/etc/permissions/com.android.hotwordenrollment.common.util.xml \
                   /product/etc/permissions/com.android.hotwordenrollment.common.util.xml \
                   /system/etc/permissions/com.android.hotwordenrollment.common.util.xml; do
        [ ! -f "$library" ] || exit 0
    done
    jar=com.android.hotwordenrollment.common.util.jar
    [ -f "$1/system/product/etc/sysconfig/xgoogle-hotword-library.xml" ] &&
        [ -f "$1/hotword-util/$jar" ] && [ ! -L /data/xapps_fw ] || exit 0
    dst=/data/xapps_fw/$jar
    [ ! -L "$dst" ] || exit 1
    mkdir -p /data/xapps_fw && chmod 0755 /data/xapps_fw || exit 1
    run_chcon u:object_r:system_file:s0 /data/xapps_fw ||
        run_chcon u:object_r:apk_data_file:s0 /data/xapps_fw || exit 1
    same_bytes "$1/hotword-util/$jar" "$dst" && exit 0
    tmp="$dst.$$.tmp"
    trap 'rm -f "$tmp"' EXIT
    cp "$1/hotword-util/$jar" "$tmp" && chmod 0644 "$tmp" || exit 1
    run_chcon u:object_r:system_file:s0 "$tmp" ||
        run_chcon u:object_r:apk_data_file:s0 "$tmp" || exit 1
    mv -f "$tmp" "$dst"
)

# Keep the initial boot and post-unlock retry on the same enrollment policy.
install_enrollment_update() (
    [ -n "$sdk" ] && [ "$sdk" -ge 36 ] || exit 1
    case "$1" in
        com.android.hotwordenrollment.xgoogle) name=HotwordEnrollmentXGoogle ;;
        com.android.hotwordenrollment.okgoogle) name=HotwordEnrollmentYGoogle ;;
        *) exit 1 ;;
    esac
    apk="$MODDIR/system/product/priv-app/$name/${name}HEXAGON_WIDEBAND.apk"
    [ -r "$apk" ] && ! has_stock_hotword_v37 "$1" || exit 1
    pm path "$1" 2>/dev/null | grep -Fq /data/app/ && exit 1
    digest=$(sha256_of "$apk") || exit 1
    size=$(wc -c 2>/dev/null < "$apk" | tr -d '[:space:]')
    is_uint "$size" && [ "$size" -gt 0 ] || exit 1
    # Stream the APK to PackageManager so it receives a pipe descriptor.
    cat "$apk" | pm install -r -S "$size" >/dev/null 2>&1 || exit 1
    write_state "${XAPPS_ADB_DIR:-/data/adb}/xapps_update_$1" "$digest" || true
    pm enable --user 0 "$1" >/dev/null 2>&1 || pm enable "$1" >/dev/null 2>&1
    pm unstop --user 0 "$1" >/dev/null 2>&1 || true
)

# Leave pre-existing and subsequently updated enrollment packages alone.
remove_enrollment_update() (
    record="${XAPPS_ADB_DIR:-/data/adb}/xapps_update_$1"
    [ -f "$record" ] && [ ! -L "$record" ] || exit 0
    apk=$(pm path "$1" 2>/dev/null | sed -n 's/^package:\(\/data\/app\/.*\/base.apk\)$/\1/p' | head -n 1)
    digest=$(cat "$record")
    if [ -n "$apk" ] && is_sha256_hex "$digest" && [ "$(sha256_of "$apk")" = "$digest" ]; then
        pm uninstall-system-updates "$1" 2>/dev/null || pm uninstall "$1" 2>/dev/null
    fi
    rm -f "$record"
)
