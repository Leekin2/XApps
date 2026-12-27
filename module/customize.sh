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
    copy_apk_checked() {
        _ca_src=$1
        _ca_dst=$2
        [ -f "$_ca_src" ] || return 1
        cp -f "$_ca_src" "$_ca_dst" || return 1
        if command -v stat >/dev/null 2>&1; then
            _ca_s1=$(stat -c '%s' "$_ca_src" 2>/dev/null) || return 1
            _ca_s2=$(stat -c '%s' "$_ca_dst" 2>/dev/null) || return 1
            case "$_ca_s1" in
                ""|*[!0-9]*) return 1 ;;
            esac
            [ "$_ca_s1" = "$_ca_s2" ] || return 1
        fi
        return 0
    }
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
            copy_apk_checked "$apk" "$APP_DIR/${apk##*/}" || google=false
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
                copy_apk_checked "$_s_apk" "$APP_DIR/${_s_apk##*/}" || google=false
            done
        fi
    fi
    [ -f "$APP_DIR/base.apk" ] || google=false
    . "$MODPATH/mount-google.sh"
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
    # XRING O1/O3: never inject Qualcomm HEXAGON_WIDEBAND APKs on Xiaomi XRING SoCs.
    xring_plat=0
    for prop in ro.mi.os.soc.vendor ro.soc.manufacturer ro.board.platform ro.hardware ro.hardware.chipname ro.soc.model; do
        pval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
        case "$pval" in
            *xring*|o[0-9]_asic|o[0-9][0-9]_asic) xring_plat=1; break ;;
        esac
    done
    if [ "$xring_plat" = "0" ]; then
        soc_mfr=$(getprop ro.soc.manufacturer 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
        soc_mod=$(getprop ro.soc.model 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
        case "$soc_mfr" in
            *xiaomi*)
                case "$soc_mod" in
                    o[0-9]|o[0-9][!0-9]*) xring_plat=1 ;;
                esac
                ;;
        esac
    fi
    if [ "$xring_plat" = "0" ]; then
        for dprop in ro.product.device ro.product.vendor.device ro.product.odm.device; do
            dval=$(getprop "$dprop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
            case "$dval" in
                dijun|jinghu|violin|yingtian|lhasa) xring_plat=1; break ;;
            esac
        done
    fi
    # MediaTek VoW (RISC-V): never shadow stock RISCV_WIDEBAND APKs with Qualcomm HEXAGON_WIDEBAND APKs.
    mtk_plat=0
    for prop in ro.board.platform ro.hardware ro.hardware.chipname; do
        pval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
        case "$pval" in
            mt[0-9]*|mtk*) mtk_plat=1; break ;;
        esac
    done
    has_riscv=0
    for r_apk in /product/priv-app/HotwordEnrollment*RISCV_WIDEBAND*/*.apk \
                 /system/product/priv-app/HotwordEnrollment*RISCV_WIDEBAND*/*.apk \
                 /system_ext/priv-app/HotwordEnrollment*RISCV_WIDEBAND*/*.apk; do
        [ -f "$r_apk" ] && { has_riscv=1; break; }
    done
    if [ "$has_riscv" = "0" ]; then
        if pm path com.android.hotwordenrollment.xgoogle 2>/dev/null | grep -Fq 'RISCV_WIDEBAND' ||
           pm path com.android.hotwordenrollment.okgoogle 2>/dev/null | grep -Fq 'RISCV_WIDEBAND'; then
            has_riscv=1
        fi
    fi
    if [ "$xring_plat" = "1" ]; then
        rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
               "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
        ui_print "  XRING platform: keeping stock hotword enrollment"
    elif [ "$has_riscv" = "1" ] || { [ "$mtk_plat" = "1" ] && [ ! -e /vendor/firmware_mnt/image/adsp.mbn ] && [ ! -e /vendor/firmware/adsp.mbn ]; }; then
        rm -rf "$MODPATH/system/product/priv-app/HotwordEnrollmentXGoogle" \
               "$MODPATH/system/product/priv-app/HotwordEnrollmentYGoogle"
        ui_print "  MediaTek platform: keeping stock hotword enrollment"
    else
        # EEA Global / Android 17 ROMs already ship v37+ or HEXAGON_WIDEBAND stock enrollment APKs.
        # Keep the system packages untouched to avoid duplicate priv-app folders and v37 -> v36 downgrades.
        has_stock_hotword=0
        for h_apk in /product/priv-app/HotwordEnrollment*HEXAGON*/*.apk \
                     /system/product/priv-app/HotwordEnrollment*HEXAGON*/*.apk \
                     /system_ext/priv-app/HotwordEnrollment*HEXAGON*/*.apk; do
            [ -f "$h_apk" ] && { has_stock_hotword=1; break; }
        done
        if [ "$has_stock_hotword" = "0" ]; then
            for h_pkg in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                h_vc=$(dumpsys -t 5 package "$h_pkg" 2>/dev/null | sed -n 's/^[[:space:]]*versionCode=\([0-9][0-9]*\).*/\1/p' | sort -rn | head -n 1 | tr -d '\r')
                case "$h_vc" in
                    ""|*[!0-9]*) h_vc=0 ;;
                esac
                if [ "$h_vc" -ge 37 ]; then
                    has_stock_hotword=1
                    break
                fi
            done
        fi
        if [ "$has_stock_hotword" = "1" ]; then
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
stock_aa_privapp=0
for aa_apk in /product/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system/product/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system_ext/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system/system_ext/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /mi_ext/product/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system/priv-app/AndroidAutoStubPrebuilt/*.apk; do
    [ -f "$aa_apk" ] && { stock_aa_privapp=1; break; }
done
if [ "$stock_aa_privapp" = "0" ]; then
    if dumpsys -t 5 package com.google.android.projection.gearhead 2>/dev/null | grep -Fq 'AndroidAutoStubPrebuilt'; then
        stock_aa_privapp=1
    fi
fi
if [ "$stock_aa_privapp" = "1" ]; then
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
# Stage the shared hotword util library on /data immediately so it is ready before the first reboot.
if [ "$stock_hotword_lib" != "1" ] && [ -f "$MODPATH/hotword-util/com.android.hotwordenrollment.common.util.jar" ] && [ ! -L /data/xapps_fw ]; then
    bb_cust=$(find_busybox)
    jar_dst=/data/xapps_fw/com.android.hotwordenrollment.common.util.jar
    jar_tmp="$jar_dst.$$.tmp"
    mkdir -p /data/xapps_fw
    chown 0:0 /data/xapps_fw 2>/dev/null || true
    chmod 0755 /data/xapps_fw
    chcon u:object_r:system_file:s0 /data/xapps_fw 2>/dev/null ||
        { [ -n "$bb_cust" ] && "$bb_cust" chcon u:object_r:system_file:s0 /data/xapps_fw 2>/dev/null; } ||
        chcon u:object_r:apk_data_file:s0 /data/xapps_fw 2>/dev/null ||
        { [ -n "$bb_cust" ] && "$bb_cust" chcon u:object_r:apk_data_file:s0 /data/xapps_fw 2>/dev/null; } || true
    if [ ! -L "$jar_dst" ] && cp -f "$MODPATH/hotword-util/com.android.hotwordenrollment.common.util.jar" "$jar_tmp"; then
        chown 0:0 "$jar_tmp" 2>/dev/null || true
        chmod 0644 "$jar_tmp"
        if chcon u:object_r:system_file:s0 "$jar_tmp" 2>/dev/null ||
           { [ -n "$bb_cust" ] && "$bb_cust" chcon u:object_r:system_file:s0 "$jar_tmp" 2>/dev/null; } ||
           chcon u:object_r:apk_data_file:s0 "$jar_tmp" 2>/dev/null ||
           { [ -n "$bb_cust" ] && "$bb_cust" chcon u:object_r:apk_data_file:s0 "$jar_tmp" 2>/dev/null; }; then
            mv -f "$jar_tmp" "$jar_dst" || rm -f "$jar_tmp"
        else
            rm -f "$jar_tmp"
        fi
    else
        rm -f "$jar_tmp"
    fi
fi
/system/bin/sh "$MODPATH/prepare-audio.sh"
# KernelSU's own overlay mount module (meta-overlayfs) merges an update into its copy of the module and keeps what
# the update no longer has. The audio files from builds up to 153 would go on covering all of /vendor and /odm (#6),
# and the GPP list from builds up to 150 would stay active. It copies what is still needed right after this script.
# The folders are mounted until the reboot, and deleting them now would make /vendor and /odm list as empty, also for
# prepare-audio.sh if the zip is installed again. So they only get another name, and boot-completed.sh deletes them.
old_copy=/data/adb/metamodule/mnt/xapps
for old_part in vendor odm system_ext; do
    [ ! -d "$old_copy/$old_part" ] || mv "$old_copy/$old_part" "$old_copy/old-$old_part.$$"
done
rm -f "$old_copy/product/etc/displayconfig/gpp_app_list"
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
