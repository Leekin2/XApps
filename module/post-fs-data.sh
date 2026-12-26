#!/system/bin/sh
MODDIR=${XAPPS_MODDIR:-${0%/*}}
[ "$MODDIR" = "$0" ] && MODDIR=.
ADB_DIR=${XAPPS_ADB_DIR:-/data/adb}
GPP_OPT_IN=${XAPPS_GPP_OPT_IN:-$ADB_DIR/xapps_gpp_on}
GPP_BIN_SYSEXT=${XAPPS_GPP_BIN_SYSEXT:-/system_ext/bin/gppservice}
GPP_BIN_VENDOR=${XAPPS_GPP_BIN_VENDOR:-/vendor/bin/gppservice}
find_busybox() {
    for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
        [ -x "$bb" ] && { printf '%s\n' "$bb"; return 0; }
    done
    command -v busybox 2>/dev/null || true
}
# set_prop [-n] NAME VALUE; -n bypasses property_service, so a persist.* value is not written to disk.
set_prop() {
    if [ -n "${XAPPS_RESETPROP:-}" ] && [ -x "$XAPPS_RESETPROP" ]; then
        "$XAPPS_RESETPROP" "$@"
        return $?
    fi
    for rp in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop /sbin/resetprop /debug_ramdisk/resetprop; do
        if [ -x "$rp" ]; then
            "$rp" "$@"
            return $?
        fi
    done
    if command -v resetprop > /dev/null 2>&1; then
        resetprop "$@"
        return $?
    fi
    for mg in /data/adb/magisk/magisk /sbin/magisk /system/bin/magisk; do
        if [ -x "$mg" ]; then
            "$mg" resetprop "$@"
            return $?
        fi
    done
    return 1
}
BB=$(find_busybox)
# grep_bin_q TEXT FILE...; true when any of the files has the text, missing files are skipped.
grep_bin_q() {
    needle=$1
    shift
    if [ -n "$BB" ]; then
        "$BB" grep -Fqa "$needle" "$@" 2>/dev/null
    else
        grep -Fqa "$needle" "$@" 2>/dev/null
    fi
}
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
if apply_google_mount_choice "$MODDIR" && [ -d "$MODDIR/system/priv-app/GoogleQuickSearchBox" ]; then
    if command -v stat >/dev/null 2>&1 &&
       ! apk_copy_intact "$MODDIR/system/priv-app/GoogleQuickSearchBox" "$MODDIR/google-app.sizes"; then
        rm -rf "${MODDIR:?}/google-app-damaged"
        mv "$MODDIR/system/priv-app/GoogleQuickSearchBox" "$MODDIR/google-app-damaged" 2>/dev/null ||
            rm -rf "${MODDIR:?}/system/priv-app/GoogleQuickSearchBox"
    else
        prepare_google_mount "$MODDIR"
    fi
fi
# Live Caption: verify both staged priv-app copies and their XMLs together before mounting.
# Unlike Google app, Live Caption has no legacy installs without .sizes lists; any missing/damaged
# file removes both APK dirs and both XMLs so privapp-permissions never mismatches mounted APKs.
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
# Skip staging /data/xapps_fw when the ROM ships stock hotword util library XML
# or customize.sh already removed xgoogle-hotword-library.xml on EEA/Global ROMs.
stock_hotword_lib=0
for lib_xml in /system_ext/etc/permissions/com.android.hotwordenrollment.common.util.xml \
               /product/etc/permissions/com.android.hotwordenrollment.common.util.xml \
               /system/etc/permissions/com.android.hotwordenrollment.common.util.xml; do
    [ -f "$lib_xml" ] && { stock_hotword_lib=1; break; }
done
if [ "$stock_hotword_lib" != "1" ] &&
   [ -f "$MODDIR/system/product/etc/sysconfig/xgoogle-hotword-library.xml" ] &&
   [ -f "$MODDIR/hotword-util/com.android.hotwordenrollment.common.util.jar" ] &&
   [ ! -L /data/xapps_fw ]; then
    jar_dst=/data/xapps_fw/com.android.hotwordenrollment.common.util.jar
    jar_tmp="$jar_dst.$$.tmp"
    mkdir -p /data/xapps_fw
    chown 0:0 /data/xapps_fw 2>/dev/null || true
    chmod 0755 /data/xapps_fw
    chcon u:object_r:system_file:s0 /data/xapps_fw 2>/dev/null ||
        { [ -n "$BB" ] && "$BB" chcon u:object_r:system_file:s0 /data/xapps_fw 2>/dev/null; } ||
        chcon u:object_r:apk_data_file:s0 /data/xapps_fw 2>/dev/null || true
    if [ ! -L "$jar_dst" ] && cp -f "$MODDIR/hotword-util/com.android.hotwordenrollment.common.util.jar" "$jar_tmp"; then
        chown 0:0 "$jar_tmp" 2>/dev/null || true
        chmod 0644 "$jar_tmp"
        chcon u:object_r:system_file:s0 "$jar_tmp" 2>/dev/null ||
            { [ -n "$BB" ] && "$BB" chcon u:object_r:system_file:s0 "$jar_tmp" 2>/dev/null; } ||
            chcon u:object_r:apk_data_file:s0 "$jar_tmp" 2>/dev/null || true
        mv -f "$jar_tmp" "$jar_dst" || rm -f "$jar_tmp"
    else
        rm -f "$jar_tmp"
    fi
fi
# Detect Xiaomi XRING SoCs (O1/O3 set ro.vendor.gpp.frc.support=true for FISR without Qualcomm GPP)
# and MediaTek platforms (which never ship Qualcomm GPP or Qualcomm ADSP hotword firmware).
IS_XRING=0
for prop in ro.mi.os.soc.vendor ro.soc.manufacturer ro.board.platform ro.hardware ro.hardware.chipname ro.soc.model ro.product.board; do
    pval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$pval" in
        *xring*|*o1_asic*|*o3_asic*) IS_XRING=1; break ;;
    esac
done
if [ "$IS_XRING" != "1" ]; then
    soc_mfg=$(getprop ro.soc.manufacturer 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    soc_model=$(getprop ro.soc.model 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$soc_mfg:$soc_model" in
        xiaomi:o1|xiaomi:o1*|xiaomi:o3|xiaomi:o3*) IS_XRING=1 ;;
    esac
fi
if [ "$IS_XRING" != "1" ]; then
    for prop in ro.product.device ro.product.vendor.device ro.product.odm.device ro.product.system.device; do
        dval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
        case "$dval" in
            dijun|jinghu|violin|yingtian|lhasa) IS_XRING=1; break ;;
        esac
    done
fi
IS_MTK=0
for prop in ro.mi.os.soc.vendor ro.soc.manufacturer ro.board.platform ro.hardware ro.hardware.chipname ro.soc.model ro.mediatek.platform; do
    pval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$pval" in
        mt[0-9]*|mtk|mtk_*|mtk-*|*mediatek*|*dimensity*) IS_MTK=1; break ;;
    esac
done
cleanup_gpp_overlays() {
    rm -f "$MODDIR/system/product/etc/displayconfig/gpp_app_list" \
          "$MODDIR/system/product/etc/displayconfig/gpp_app_list."*.tmp \
          "$MODDIR/system/system_ext/etc/gpp_app_list" \
          "$MODDIR/system/system_ext/etc/gpp_app_list."*.tmp 2>/dev/null || true
    rmdir "$MODDIR/system/product/etc/displayconfig" 2>/dev/null || true
    rmdir "$MODDIR/system/system_ext/etc" 2>/dev/null || true
    rmdir "$MODDIR/system/system_ext" 2>/dev/null || true
}
# Require explicit user opt-in (/data/adb/xapps_gpp_on) before touching Qualcomm GPP props or keeping
# generated gpp_app_list overlays. Without opt-in, remove any stale overlays from earlier versions
# before KernelSU/Magisk mounts $MODDIR/system and leave all vendor.gpp.* properties untouched.
GPP_HAS_OPT_IN=0
if [ -f "$GPP_OPT_IN" ] && [ ! -L "$GPP_OPT_IN" ]; then
    GPP_HAS_OPT_IN=1
fi
GPP_HAS_SERVICE=0
if [ "$IS_XRING" != "1" ] && [ "$IS_MTK" != "1" ] && {
       [ -x "$GPP_BIN_SYSEXT" ] || [ -x "$GPP_BIN_VENDOR" ] ||
       [ "$(getprop ro.vendor.display.gppservice.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = "true" ];
   }; then
    GPP_HAS_SERVICE=1
fi
GPP_STOCK_FRC=0
if [ "$(getprop ro.vendor.gpp.frc.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = "true" ] ||
   [ "$(getprop ro.vendor.gpp.gfrc.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')" = "true" ]; then
    GPP_STOCK_FRC=1
fi
if [ "$GPP_HAS_OPT_IN" = "1" ] && [ "$GPP_HAS_SERVICE" = "1" ]; then
    # Enable Qualcomm GPP FRC Surface extension props ONLY when the stock ROM already declares
    # Qualcomm FRC/G-FRC support (e.g. SM8750/SM8850 xuanyuan/piano/canoe). Never force
    # create_frc_extension=1 on non-FRC SoCs (e.g. SM8635 / Redmi Turbo 3) where libgui.so
    # breaks Chromium/WebView surfaces. Standalone ro.vendor.gpp.frc.support=true is still
    # excluded on XRING/MTK via IS_XRING/IS_MTK and GPP_HAS_SERVICE above.
    if [ "$GPP_STOCK_FRC" = "1" ]; then
        set_prop vendor.gpp.create_frc_extension 1
        set_prop vendor.gpp.dynamic.settings.enable 1
    fi
else
    cleanup_gpp_overlays
fi
# Clear any stale dynamic render FPS cap left behind across an unclean reboot/crash.
if [ -s /data/system/mcd/df ] && [ ! -L /data/system/mcd/df ]; then
    : > /data/system/mcd/df 2>/dev/null || true
    chmod 0666 /data/system/mcd/df 2>/dev/null || true
fi
# Refresh PAL audio XML and GPP overlays automatically after a ROM OTA so stale files never break HALs.
CUR_FP=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
if [ -n "$CUR_FP" ] && [ -f "$MODDIR/audio-fp" ]; then
    AUDIO_FP=$(cat "$MODDIR/audio-fp" 2>/dev/null | tr -d '\r')
    if [ "$AUDIO_FP" != "$CUR_FP" ]; then
        rm -rf "$MODDIR/audio-originals" "$MODDIR/audio-patched" \
               "$ADB_DIR/xapps_gpp_stock_fp" "$ADB_DIR/xapps_gpp_stock_list" 2>/dev/null
        cleanup_gpp_overlays
        [ -f "$MODDIR/prepare-audio.sh" ] && /system/bin/sh "$MODDIR/prepare-audio.sh" > /dev/null 2>&1
    fi
fi
# Mount every patched PAL audio file over its stock file, one by one, before the audio service starts.
# They used to sit in $MODDIR/system/{vendor,odm}; overlay mount modules then covered both partitions
# completely, GPU driver included, and Chrome kept crashing on a phone with meta-overlayfsx (#6).
same_bytes() {
    if command -v cmp > /dev/null 2>&1; then
        cmp -s "$1" "$2" 2>/dev/null
    else
        [ -n "$BB" ] && "$BB" cmp -s "$1" "$2" 2>/dev/null
    fi
}
sha256_of() {
    if command -v sha256sum > /dev/null 2>&1; then
        sum=$(sha256sum "$1" 2>/dev/null)
    else
        sum=$([ -n "$BB" ] && "$BB" sha256sum "$1" 2>/dev/null)
    fi
    printf '%s\n' "${sum%% *}"
}
mount_audio_file() {
    audio_src="$1"
    [ -f "$audio_src" ] && [ ! -L "$audio_src" ] || return 0
    audio_rel=${audio_src#"$MODDIR/audio-patched/"}
    audio_dst=$(readlink -f "/$audio_rel" 2>/dev/null)
    [ -n "$audio_dst" ] && [ -f "$audio_dst" ] || return 0
    grep -Fq " $audio_dst " /proc/mounts 2>/dev/null && return 0
    # A broken or foreign config would leave the phone without sound: mount only an intact copy, and only
    # over the very file it was made from.
    audio_sum=$(cat "$audio_src.sha256" 2>/dev/null)
    [ -n "$audio_sum" ] && [ "$(sha256_of "$audio_src")" = "$audio_sum" ] || return 0
    same_bytes "$MODDIR/audio-originals/$audio_rel" "$audio_dst" || return 0
    audio_ctx=$(/system/bin/ls -dZ "$audio_dst" 2>/dev/null || ls -dZ "$audio_dst" 2>/dev/null)
    audio_ctx=${audio_ctx%% *}
    case "$audio_ctx" in
        u:object_r:*:s0*) ;;
        *) audio_ctx="u:object_r:vendor_configs_file:s0" ;;
    esac
    chown 0:0 "$audio_src" 2>/dev/null || true
    chmod 0644 "$audio_src" 2>/dev/null || true
    chcon "$audio_ctx" "$audio_src" 2>/dev/null ||
        { [ -n "$BB" ] && "$BB" chcon "$audio_ctx" "$audio_src" 2>/dev/null; } || return 0
    if mount -o bind "$audio_src" "$audio_dst" 2>/dev/null; then
        # BusyBox only: toybox applies "remount,bind,ro" to the whole file system, which is /data here.
        [ -n "$BB" ] && "$BB" mount -o remount,bind,ro "$audio_dst" 2>/dev/null
        # KernelSU: hide it from the apps that module mounts are hidden from. Older versions lack the commands.
        if [ -x "$ADB_DIR/ksud" ]; then
            "$ADB_DIR/ksud" kernel umount add "$audio_dst" --flags 2 > /dev/null 2>&1
            "$ADB_DIR/ksud" kernel notify-module-mounted > /dev/null 2>&1
        fi
    fi
    return 0
}
for part in odm vendor; do
    for audio_xml in "$MODDIR/audio-patched/$part/etc"/resourcemanager*.xml \
                     "$MODDIR/audio-patched/$part/etc/audio"/resourcemanager*.xml \
                     "$MODDIR/audio-patched/$part/etc/audio"/*/resourcemanager*.xml; do
        mount_audio_file "$audio_xml"
    done
done
if [ -n "$CUR_FP" ] && [ -f "$ADB_DIR/xapps_gpp_stock_fp" ]; then
    GPP_FP=$(cat "$ADB_DIR/xapps_gpp_stock_fp" 2>/dev/null | tr -d '\r')
    if [ "$GPP_FP" != "$CUR_FP" ]; then
        cleanup_gpp_overlays
        rm -rf "$ADB_DIR/xapps_gpp_stock_fp" "$ADB_DIR/xapps_gpp_stock_list" 2>/dev/null
    fi
fi
# Detect whether Qualcomm ADSP hotword TFLM firmware uses Signal* ops (SignalFramer) or native ops (Framer).
# Skip Qualcomm ADSP scanning on MediaTek platforms (IS_MTK computed above) when no Qualcomm ADSP firmware exists.
# Cache per ro.build.fingerprint so subsequent boots avoid scanning firmware blobs during post-fs-data.
ADSP_CACHE=/data/adb/xapps_adsp_ops.cache
ADSP_CACHED=""
if [ -n "$CUR_FP" ] && [ -r "$ADSP_CACHE" ]; then
    cached_line=$(cat "$ADSP_CACHE" 2>/dev/null | tr -d '\r')
    case "$cached_line" in
        "$CUR_FP|1") ADSP_CACHED=1 ;;
        "$CUR_FP|0") ADSP_CACHED=0 ;;
        "$CUR_FP|none|boot") ADSP_CACHED=none ;;
    esac
fi
if [ "$IS_MTK" = "1" ] && [ ! -r /vendor/firmware_mnt/image/adsp.mbn ] && [ ! -r /vendor/firmware/adsp.mbn ]; then
    :
elif [ "$ADSP_CACHED" = "0" ] || [ "$ADSP_CACHED" = "1" ] || [ "$ADSP_CACHED" = "none" ]; then
    set_prop ro.xapps.hotword_signal_ops "$ADSP_CACHED"
else
    ADSP_HAS_SIGNAL=0
    ADSP_HAS_NATIVE=0
    for f in /vendor/firmware_mnt/image/adsp.b* /vendor/firmware_mnt/image/adsp.mbn \
             /firmware/image/adsp.b* /firmware/image/adsp.mbn \
             /vendor/firmware/adsp.b* /vendor/firmware/adsp.mbn \
             /odm/firmware/adsp* \
             /vendor/dsp/adsp/*.so /vendor/lib/rfsa/adsp/*.so /odm/lib/rfsa/adsp/*.so; do
        [ -f "$f" ] && [ -r "$f" ] || continue
        if grep_bin_q "SignalFramer" "$f"; then
            ADSP_HAS_SIGNAL=1
            break
        fi
        if [ "$ADSP_HAS_NATIVE" = "0" ] && grep_bin_q "BasicClassifier" "$f"; then
            ADSP_HAS_NATIVE=1
        fi
    done
    # Only cache positive detections here; boot-completed.sh handles 'none' after firmware_mnt mounts.
    if [ "$ADSP_HAS_SIGNAL" = "1" ]; then
        set_prop ro.xapps.hotword_signal_ops 1
        if [ -n "$CUR_FP" ]; then
            if printf '%s|1\n' "$CUR_FP" > "$ADSP_CACHE.tmp.$$" 2>/dev/null; then
                mv -f "$ADSP_CACHE.tmp.$$" "$ADSP_CACHE" 2>/dev/null || rm -f "$ADSP_CACHE.tmp.$$"
            else
                rm -f "$ADSP_CACHE.tmp.$$"
            fi
        fi
    elif [ "$ADSP_HAS_NATIVE" = "1" ]; then
        set_prop ro.xapps.hotword_signal_ops 0
        if [ -n "$CUR_FP" ]; then
            if printf '%s|0\n' "$CUR_FP" > "$ADSP_CACHE.tmp.$$" 2>/dev/null; then
                mv -f "$ADSP_CACHE.tmp.$$" "$ADSP_CACHE" 2>/dev/null || rm -f "$ADSP_CACHE.tmp.$$"
            else
                rm -f "$ADSP_CACHE.tmp.$$"
            fi
        fi
    fi
fi
