#!/system/bin/sh
MODDIR=${XAPPS_MODDIR:-${0%/*}}
[ "$MODDIR" = "$0" ] && MODDIR=.
ADB_DIR=${XAPPS_ADB_DIR:-/data/adb}
GPP_OPT_IN=${XAPPS_GPP_OPT_IN:-$ADB_DIR/xapps_gpp_on}
. "$MODDIR/lib/runtime.sh"
. "$MODDIR/lib/device.sh"
. "$MODDIR/lib/overlay.sh"
# EEA ROMs declare powered-off finding (Google's Find Hub) with this property. Set it only where the
# vendor really ships the Bluetooth finder HAL; elsewhere it would promise what the phone cannot do.
VINTF_ROOT=${XAPPS_VINTF_ROOT:-}
if grep_bin_q android.hardware.bluetooth.finder \
        "$VINTF_ROOT"/vendor/etc/vintf/*.xml "$VINTF_ROOT"/vendor/etc/vintf/manifest/*.xml \
        "$VINTF_ROOT"/odm/etc/vintf/*.xml "$VINTF_ROOT"/odm/etc/vintf/manifest/*.xml \
        "$VINTF_ROOT"/vendor/manifest.xml "$VINTF_ROOT"/apex/*/etc/vintf/*.xml; then
    set_prop -n persist.bluetooth.finder.supported true
fi
# Every boot: NoMount may have been installed, enabled or removed since the companion was installed.
. "$MODDIR/mount-google.sh"
. "$MODDIR/lib/privapps.sh"
if apply_google_mount_choice "$MODDIR" && [ -d "$MODDIR/system/priv-app/GoogleQuickSearchBox" ]; then
    verify_google_app
fi
verify_caption

stage_hotword_library "$MODDIR" || true
# The two GPP properties are safe only on ROMs that advertise FRC support.
detect_soc
if [ -f "$GPP_OPT_IN" ] && [ ! -L "$GPP_OPT_IN" ] && has_qualcomm_gpp_service; then
    if [ "$(getprop ro.vendor.gpp.frc.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = true ] ||
       [ "$(getprop ro.vendor.gpp.gfrc.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = true ]; then
        set_prop vendor.gpp.create_frc_extension 1
        set_prop vendor.gpp.dynamic.settings.enable 1
    fi
else
    cleanup_gpp_overlays "$MODDIR"
fi
# Clear any stale dynamic render FPS cap left behind across an unclean reboot/crash.
fps_cap="${XAPPS_ROM_ROOT:-}/data/system/mcd/df"
if [ -s "$fps_cap" ] && [ ! -L "$fps_cap" ]; then
    : > "$fps_cap" 2>/dev/null || true
    chmod 0666 "$fps_cap" 2>/dev/null || true
fi
CUR_FP=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
if [ -n "$CUR_FP" ] && [ -f "$ADB_DIR/xapps_gpp_stock_fp" ]; then
    GPP_FP=$(cat "$ADB_DIR/xapps_gpp_stock_fp" 2>/dev/null | tr -d '\r')
    if [ "$GPP_FP" != "$CUR_FP" ]; then
        cleanup_gpp_overlays "$MODDIR"
        rm -f "$ADB_DIR/xapps_gpp_stock_fp" "$ADB_DIR/xapps_gpp_stock_list" 2>/dev/null
    fi
fi
detect_hotword_ops early
# Installation and OTA repair both publish into the normal module tree.
if [ -f "$MODDIR/prepare-audio.sh" ]; then
    IS_MTK=$IS_MTK IS_XRING=$IS_XRING sh "$MODDIR/prepare-audio.sh" pre-mount || true
fi
