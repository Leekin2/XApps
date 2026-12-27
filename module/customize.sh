#!/system/bin/sh
# XApps: one module for XGoogle, XSecurity and XNotify. Installs the app, sets LSPosed up and
# puts XGoogle's system parts in place (they used to be the separate xgoogle_companion module).
PACKAGE=com.google.android.googlequicksearchbox
APP_DIR=$MODPATH/system/priv-app/GoogleQuickSearchBox

SDK=${API:-$(getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')}
case "$SDK" in
    ""|*[!0-9]*) SDK="" ;;
esac
if [ -n "$SDK" ] && [ "$SDK" -lt 35 ]; then
    abort "! Android 15 or newer is required (this device: API $SDK)"
fi

. "$MODPATH/lib/runtime.sh"
. "$MODPATH/lib/device.sh"
. "$MODPATH/lib/overlay.sh"
. "$MODPATH/common.sh"

ui_print "*******************************************"
ui_print " XApps: XGoogle + XSecurity + XNotify"
ui_print " Needs LSPosed 2.x (API 102);"
ui_print " on KernelSU also Zygisk Next."
ui_print "*******************************************"
DEV_NAME=$(device_display_name)
if is_tablet; then
    DEV_CODE=$(device_codename)
    ui_print "- Device: Tablet ($DEV_NAME / $DEV_CODE) — scanning capabilities"
    tablet_skipped=0
    if ! has_telephony; then
        ui_print "  No cellular modem (skipping telephony scope/hooks)"
        tablet_skipped=1
    fi
    if ! has_nfc; then
        ui_print "  No NFC (skipping Wallet hooks)"
        tablet_skipped=1
    fi
    if ! has_aod_hw; then
        ui_print "  LCD display (skipping OLED AOD)"
        tablet_skipped=1
    fi
    if ! has_real_android_auto; then
        ui_print "  Skipping Android Auto stub"
        tablet_skipped=1
    fi
    if [ "$tablet_skipped" = "0" ]; then
        ui_print "  All optional hardware detected — full XApps mode"
    fi
else
    ui_print "- Device: Phone ($DEV_NAME) — full XApps mode"
fi
if [ ! -f "$LSPD_DB" ]; then
    ui_print "! LSPosed not found. Install LSPosed, reboot,"
    ui_print "  then flash this zip again."
fi

# The app and LSPosed. The zip from the XApps app itself carries no APK.
ui_print "- XApps app"
apk_file="$MODPATH/xapps.apk"
[ ! -f "$apk_file" ] && [ -f "$MODPATH/XApps.apk" ] && apk_file="$MODPATH/XApps.apk"
app_ok=true
out=$(xapps_setup "$apk_file") || app_ok=false
if [ -n "$out" ]; then
    printf '%s\n' "$out" > "$MODPATH/setup.log" 2>/dev/null || true
    printf '%s\n' "$out" | while IFS= read -r line; do ui_print "  $line"; done
fi
[ "$app_ok" = true ] && rm -f "$MODPATH/xapps.apk" "$MODPATH/XApps.apk"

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

if [ -d /data/adb/modules/FreePPS ] || [ -d /data/adb/modules_update/FreePPS ]; then
    if [ ! -f /data/adb/modules/FreePPS/disable ] && [ ! -f /data/adb/modules/FreePPS/remove ]; then
        ui_print "- Standalone FreePPS module detected (kept untouched; enabling FreePPS in XApps will take over cleanly)"
    fi
fi

. "$MODPATH/mount-google.sh"
. "$MODPATH/lib/privapps.sh"
install_google_app || abort "! Invalid Google app directory"

# Live Caption (opt-in via /data/adb/xapps_live_caption): stage user-installed ASI + PCS.
case "$(/system/bin/sh "$MODPATH/systemize-caption.sh" "$MODPATH")" in
    off) ;;
    ok) ui_print "  Live Caption (ASI/PCS) staged as privileged system apps" ;;
    stock) ui_print "  Stock Android System Intelligence detected — skipping Live Caption staging" ;;
    missing) ui_print "  Live Caption skipped: install Android System Intelligence and Private Compute Services first" ;;
    *) ui_print "  Live Caption could not be staged (free storage or reinstall ASI and PCS)" ;;
esac

# Bundled HotwordEnrollment APKs require API 36 (Android 16+); keep stock enrollment on Android 15.
if [ -n "$SDK" ] && [ "$SDK" -lt 36 ]; then
    rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
           "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
    ui_print "  Android 15 (API $SDK): keeping stock hotword enrollment (updated DSP enrollment APKs require Android 16+)"
else
    detect_soc
    if [ "$IS_XRING" = 1 ]; then
        rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
               "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
        ui_print "  XRING platform: keeping stock hotword enrollment"
    elif has_riscv_enrollment || { [ "$IS_MTK" = 1 ] && [ ! -e /vendor/firmware_mnt/image/adsp.mbn ] && [ ! -e /vendor/firmware/adsp.mbn ]; }; then
        rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
               "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
        ui_print "  MediaTek platform: keeping stock hotword enrollment"
    else
        # EEA Global / Android 17 ROMs already ship v37+ or HEXAGON_WIDEBAND stock enrollment APKs.
        # Keep the system packages untouched to avoid duplicate priv-app folders and v37 -> v36 downgrades.
        if has_stock_hotword_v37 com.android.hotwordenrollment.xgoogle ||
           has_stock_hotword_v37 com.android.hotwordenrollment.okgoogle; then
            rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
                   "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
            ui_print "  Stock HotwordEnrollment (v37/HEXAGON) detected — keeping system version"
        fi
    fi
fi

# Avoid duplicate <library name="com.android.hotwordenrollment.common.util"> when the ROM already declares it.
stock_hotword_lib=0
for lib_xml in /system_ext/etc/permissions/com.android.hotwordenrollment.common.util.xml \
               /product/etc/permissions/com.android.hotwordenrollment.common.util.xml \
               /system/etc/permissions/com.android.hotwordenrollment.common.util.xml; do
    [ -f "$lib_xml" ] && { stock_hotword_lib=1; break; }
done
if [ "$stock_hotword_lib" = "0" ]; then
    for lib_xml in /system_ext/etc/permissions/*.xml \
                   /product/etc/permissions/*.xml \
                   /system/etc/permissions/*.xml \
                   /product/etc/sysconfig/*.xml \
                   /system_ext/etc/sysconfig/*.xml \
                   /mi_ext/product/etc/permissions/*.xml; do
        [ -f "$lib_xml" ] || continue
        case "$lib_xml" in
            */xgoogle-hotword-library.xml) continue ;;
        esac
        if grep -Fq 'name="com.android.hotwordenrollment.common.util"' "$lib_xml" 2>/dev/null; then
            stock_hotword_lib=1
            break
        fi
    done
fi
if [ "$stock_hotword_lib" = "1" ]; then
    rm -f "$MODPATH/system/product/etc/sysconfig/xgoogle-hotword-library.xml"
    ui_print "  Stock hotword util library declaration detected — skipping duplicate XML"
fi

# Android Auto: a system stub; the Play Store version installs over it at any time.
# Skip stub injection on EEA/Global ROMs that already ship AndroidAutoStubPrebuilt,
# and on tablets unless a real (non-stub) Android Auto package is installed.
if has_stock_android_auto; then
    rm -rf "$MODPATH/system/product/priv-app/AndroidAutoStub" \
           "$MODPATH/system/product/etc/permissions/privapp-permissions-xgoogle-androidauto.xml"
    ui_print "  Stock Android Auto priv-app detected — skipping duplicate stub"
elif is_tablet && ! has_real_android_auto; then
    rm -rf "$MODPATH/system/product/priv-app/AndroidAutoStub" \
           "$MODPATH/system/product/etc/permissions/privapp-permissions-xgoogle-androidauto.xml"
    ui_print "  Tablet detected — skipping Android Auto stub"
else
    case "$(/system/bin/sh "$MODPATH/systemize-aa.sh" "$MODPATH")" in
        missing) ui_print "  Android Auto stub added" ;;
        skipped) ui_print "  Stock Android Auto priv-app detected — skipping duplicate stub" ;;
        ok*) ui_print "  Android Auto runs as a system app" ;;
        *) ui_print "  Android Auto stub added; its permission list is refreshed at boot" ;;
    esac
fi

# Newer KernelSU builds mount module files only through a mount metamodule.
if [ "$KSU" = true ] && [ ! -e /data/adb/metamodule ]; then
    ui_print "! No mount module found: if Google is not a system app after the reboot,"
    ui_print "  install Hybrid Mount and reboot again"
fi

# status.sh rebuilds module.prop from this copy.
grep -v '^description=' "$MODPATH/module.prop" > "$MODPATH/module.prop.base"

set_perm_recursive "$MODPATH" 0 0 0755 0644
for script in post-fs-data.sh late-load.sh boot-completed.sh service.sh setup.sh uninstall.sh prepare-audio.sh status.sh systemize-aa.sh systemize-caption.sh grant-google.sh sync-gpp-games.sh freepps-ctl.sh; do
    set_perm "$MODPATH/$script" 0 0 0755
done
[ -f "$MODPATH/bin/xapps-freepps" ] && set_perm "$MODPATH/bin/xapps-freepps" 0 0 0755
stage_hotword_library "$MODPATH" || true
/system/bin/sh "$MODPATH/prepare-audio.sh" install || ui_print "! Audio configuration skipped. Check module status after reboot."
# Qualcomm GPP whitelist overlay is strictly opt-in via /data/adb/xapps_gpp_on.
# On upgrades from earlier builds, preserve opt-in ONLY when readable XApps preferences explicitly
# have GT_SUPER_RES / KASHI_GAME_ALL enabled with XSecurity active on Qualcomm GPP hardware.
GPP_OPT_IN=${XAPPS_GPP_OPT_IN:-/data/adb/xapps_gpp_on}
if [ ! -f "$GPP_OPT_IN" ] && [ ! -L "$GPP_OPT_IN" ]; then
    if has_qualcomm_gpp_service && is_gpp_opt_in_enabled_in_prefs; then
        _gpp_tmp="$GPP_OPT_IN.$$.tmp"
        if { printf '1\n' 2>/dev/null > "$_gpp_tmp"; } 2>/dev/null &&
           chmod 0600 "$_gpp_tmp" 2>/dev/null &&
           mv -f "$_gpp_tmp" "$GPP_OPT_IN" 2>/dev/null; then
            :
        else
            rm -f "$_gpp_tmp" 2>/dev/null || true
        fi
    fi
fi
if [ -f "$GPP_OPT_IN" ] && [ ! -L "$GPP_OPT_IN" ]; then
    XAPPS_MODDIR="$MODPATH" /system/bin/sh "$MODPATH/sync-gpp-games.sh" --no-kill > /dev/null 2>&1 || true
else
    XAPPS_MODDIR="$MODPATH" /system/bin/sh "$MODPATH/sync-gpp-games.sh" --cleanup --no-kill > /dev/null 2>&1 || true
    [ -d /data/adb/modules/xapps ] && cleanup_gpp_overlays /data/adb/modules/xapps
fi

# Magic-Mount-RS does not mount /product on some versions; XGoogle's system parts live there.
meta=$(readlink -f /data/adb/metamodule 2>/dev/null)
case "$meta" in
    *magic_mount*)
        ui_print "! Magic-Mount-RS: if XGoogle says the module files"
        ui_print "  are not loaded after the reboot, use Hybrid Mount."
        ;;
esac

if [ "$app_ok" = true ]; then
    ui_print "- Done. Restart the device fully (not a soft reboot)."
else
    ui_print "- The XApps app is installed on the next boot instead (then reboot once more)."
fi
