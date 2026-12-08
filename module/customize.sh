#!/system/bin/sh
# XApps: one module for XGoogle, XSecurity and XNotify. Installs the app, sets LSPosed up and
# puts XGoogle's system parts in place (they used to be the separate xgoogle_companion module).
PACKAGE=com.google.android.googlequicksearchbox
APP_DIR=$MODPATH/system/priv-app/GoogleQuickSearchBox

SDK=${API:-$(getprop ro.build.version.sdk 2>/dev/null)}
if [ -n "$SDK" ] && [ "$SDK" -lt 35 ]; then
    abort "! Android 15 or newer is required (this device: API $SDK)"
fi

. "$MODPATH/common.sh"

ui_print "*******************************************"
ui_print " XApps: XGoogle + XSecurity + XNotify"
ui_print " Needs LSPosed 2.x (API 102);"
ui_print " on KernelSU also Zygisk Next."
ui_print "*******************************************"
if [ ! -f "$LSPD_DB" ]; then
    ui_print "! LSPosed not found. Install LSPosed, reboot,"
    ui_print "  then flash this zip again."
fi

# The app and LSPosed. The zip from the XApps app itself carries no APK.
ui_print "- XApps app"
app_ok=true
out=$(xapps_setup "$MODPATH/xapps.apk") || app_ok=false
[ -n "$out" ] && printf '%s\n' "$out" | while IFS= read -r line; do ui_print "  $line"; done
[ "$app_ok" = true ] && rm -f "$MODPATH/xapps.apk"

# Retire the separate companion modules; without their uninstall script the saved key choices
# stay for this module, and the root manager removes them on the next boot.
for old in coogle_companion xgoogle_companion; do
    for dir in "/data/adb/modules/$old" "/data/adb/modules_update/$old"; do
        [ -d "$dir" ] || continue
        rm -f "$dir/uninstall.sh"
        touch "$dir/remove"
    done
    { [ -d "/data/adb/modules/$old" ] || [ -d "/data/adb/modules_update/$old" ]; } &&
        ui_print "- Old $old module will be removed on reboot (XApps contains it)"
done

# XGoogle: the Google app as a system app.
ui_print "- XGoogle system parts"
mkdir -p "$APP_DIR"
find "$APP_DIR" -maxdepth 1 -type f -name '*.apk' -delete 2>/dev/null
paths=$(pm path "$PACKAGE" 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')
base_apk=$(printf '%s\n' "$paths" | grep -F '/base.apk' | head -n 1)
if [ -n "$base_apk" ]; then
    apk_dir=${base_apk%/*}
    paths=$(printf '%s\n' "$paths" | grep -F "$apk_dir/" | sort -u)
fi
google=true
OLD_IFS=$IFS
IFS='
'
for apk in $paths; do
    cp -f "$apk" "$APP_DIR/${apk##*/}" || google=false
done
IFS=$OLD_IFS
# When the switch is off, Google may not have an installed user copy. Preserve the saved
# APK and splits across module updates so the user can turn the option back on later.
if [ -z "$paths" ] && [ -e /data/adb/xapps_google_mount_off ]; then
    saved=/data/adb/modules/xapps/google-app-off
    if [ -f "$saved/base.apk" ]; then
        cp -f "$saved"/*.apk "$APP_DIR/" || google=false
    fi
fi
[ -f "$APP_DIR/base.apk" ] || google=false
if [ "$google" = true ]; then
    # NoMount merges instead of replacing; the same check runs again on every boot (post-fs-data.sh).
    . "$MODPATH/mount-google.sh"
    prepare_google_mount "$MODPATH" || google=false
fi
if [ "$google" = true ]; then
    if [ -f "$APP_DIR/.replace" ]; then ui_print "  Google is a system app (replace mode)"; else ui_print "  Google is a system app (NoMount merge mode)"; fi
else
    rm -rf "$APP_DIR"
    ui_print "  Google app not found: install it from the Play Store, then flash XApps again"
fi
if [ -f "$APP_DIR/base.apk" ]; then
    apply_google_mount_choice "$MODPATH" || abort "! Could not apply the Google system app preference"
fi

# Bundled HotwordEnrollment APKs require API 36 (Android 16+); keep stock enrollment on Android 15.
api_level=${API:-$(getprop ro.build.version.sdk 2>/dev/null)}
if [ -n "$api_level" ] && [ "$api_level" -lt 36 ]; then
    rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
           "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
    ui_print "  Android 15 (API $api_level): keeping stock hotword enrollment (updated DSP enrollment APKs require Android 16+)"
fi

# Android Auto: a system stub; the Play Store version installs over it at any time.
case "$(/system/bin/sh "$MODPATH/systemize-aa.sh" "$MODPATH")" in
    missing) ui_print "  Android Auto stub added" ;;
    ok*) ui_print "  Android Auto runs as a system app" ;;
    *) ui_print "  Android Auto stub added; its permission list is refreshed at boot" ;;
esac

# Newer KernelSU builds mount module files only through a mount metamodule.
if [ "$KSU" = true ] && [ ! -e /data/adb/metamodule ]; then
    ui_print "! No mount module found: if Google is not a system app after the reboot,"
    ui_print "  install Hybrid Mount and reboot again"
fi

# status.sh rebuilds module.prop from this copy.
grep -v '^description=' "$MODPATH/module.prop" > "$MODPATH/module.prop.base"

set_perm_recursive "$MODPATH" 0 0 0755 0644
for script in post-fs-data.sh boot-completed.sh service.sh setup.sh uninstall.sh prepare-audio.sh status.sh systemize-aa.sh grant-google.sh sync-gpp-games.sh; do
    set_perm "$MODPATH/$script" 0 0 0755
done
# Stage the shared hotword util library on /data immediately so it is ready before the first reboot.
if [ -f "$MODPATH/hotword-util/com.android.hotwordenrollment.common.util.jar" ]; then
    jar_dst=/data/xapps_fw/com.android.hotwordenrollment.common.util.jar
    jar_tmp="$jar_dst.$$.tmp"
    mkdir -p /data/xapps_fw
    chown 0:0 /data/xapps_fw 2>/dev/null || true
    chmod 0755 /data/xapps_fw
    chcon u:object_r:system_file:s0 /data/xapps_fw 2>/dev/null || chcon u:object_r:apk_data_file:s0 /data/xapps_fw 2>/dev/null || true
    if cp -f "$MODPATH/hotword-util/com.android.hotwordenrollment.common.util.jar" "$jar_tmp"; then
        chown 0:0 "$jar_tmp" 2>/dev/null || true
        chmod 0644 "$jar_tmp"
        chcon u:object_r:system_file:s0 "$jar_tmp" 2>/dev/null ||
            chcon u:object_r:apk_data_file:s0 "$jar_tmp" 2>/dev/null || true
        mv -f "$jar_tmp" "$jar_dst" || rm -f "$jar_tmp"
    else
        rm -f "$jar_tmp"
    fi
fi
/system/bin/sh "$MODPATH/prepare-audio.sh"
# Stage Qualcomm GPP game whitelist inside the module tree now so KSU/Magisk mounts it natively on the first boot.
XAPPS_MODDIR="$MODPATH" /system/bin/sh "$MODPATH/sync-gpp-games.sh" > /dev/null 2>&1 || true

# Magic-Mount-RS does not mount /product on some versions; XGoogle's system parts live there.
meta=$(readlink -f /data/adb/metamodule 2>/dev/null)
case "$meta" in
    *magic_mount*)
        ui_print "! Magic-Mount-RS: if XGoogle says the module files"
        ui_print "  are not loaded after the reboot, use Hybrid Mount."
        ;;
esac

if [ "$app_ok" = true ]; then
    ui_print "- Done. Restart the phone fully (not a soft reboot)."
else
    ui_print "- The XApps app is installed on the next boot instead (then reboot once more)."
fi
