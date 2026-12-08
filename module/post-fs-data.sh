#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
find_busybox() {
    for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
        [ -x "$bb" ] && { printf '%s\n' "$bb"; return 0; }
    done
    command -v busybox 2>/dev/null
}
set_prop() {
    for rp in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop /sbin/resetprop /debug_ramdisk/resetprop; do
        if [ -x "$rp" ]; then
            "$rp" "$1" "$2"
            return $?
        fi
    done
    if command -v resetprop > /dev/null 2>&1; then
        resetprop "$1" "$2"
        return $?
    fi
    for mg in /data/adb/magisk/magisk /sbin/magisk /system/bin/magisk; do
        if [ -x "$mg" ]; then
            "$mg" resetprop "$1" "$2"
            return $?
        fi
    done
    return 1
}
BB=$(find_busybox)
grep_bin_q() {
    if [ -n "$BB" ]; then
        "$BB" grep -qa "$1" "$2" 2>/dev/null
    else
        grep -qa "$1" "$2" 2>/dev/null
    fi
}
# Every boot: NoMount may have been installed, enabled or removed since the companion was installed.
. "$MODDIR/mount-google.sh"
if apply_google_mount_choice "$MODDIR" && [ -d "$MODDIR/system/priv-app/GoogleQuickSearchBox" ]; then
    prepare_google_mount "$MODDIR"
fi
if [ -f "$MODDIR/hotword-util/com.android.hotwordenrollment.common.util.jar" ]; then
    mkdir -p /data/xapps_fw
    cp -f "$MODDIR/hotword-util/com.android.hotwordenrollment.common.util.jar" /data/xapps_fw/com.android.hotwordenrollment.common.util.jar.tmp &&
        mv -f /data/xapps_fw/com.android.hotwordenrollment.common.util.jar.tmp /data/xapps_fw/com.android.hotwordenrollment.common.util.jar
    chown 0:0 /data/xapps_fw /data/xapps_fw/com.android.hotwordenrollment.common.util.jar 2>/dev/null || true
    chmod 0755 /data/xapps_fw
    chmod 0644 /data/xapps_fw/com.android.hotwordenrollment.common.util.jar
    for target in /data/xapps_fw /data/xapps_fw/com.android.hotwordenrollment.common.util.jar; do
        chcon u:object_r:system_file:s0 "$target" 2>/dev/null ||
            { [ -n "$BB" ] && "$BB" chcon u:object_r:system_file:s0 "$target" 2>/dev/null; } ||
            chcon u:object_r:apk_data_file:s0 "$target" 2>/dev/null || true
    done
fi
# Enable Qualcomm GPP Surface extension only on devices that actually ship GPP hardware/service.
if [ -x /system_ext/bin/gppservice ] || [ -f /product/etc/displayconfig/gpp_app_list ] || [ -f /system_ext/etc/gpp_app_list ] ||
   [ "$(getprop ro.vendor.display.gppservice.support)" = "true" ] || [ "$(getprop ro.vendor.gpp.frc.support)" = "true" ]; then
    set_prop vendor.gpp.create_frc_extension 1
    set_prop vendor.gpp.dynamic.settings.enable 1
fi
# Refresh PAL audio XML overlays automatically after a ROM OTA so stale resourcemanager XMLs never break audio HAL.
CUR_FP=$(getprop ro.build.fingerprint 2>/dev/null)
if [ -n "$CUR_FP" ] && [ -f "$MODDIR/audio-fp" ]; then
    AUDIO_FP=$(cat "$MODDIR/audio-fp" 2>/dev/null)
    if [ "$AUDIO_FP" != "$CUR_FP" ]; then
        rm -rf "$MODDIR/system/vendor/etc/audio" "$MODDIR/system/odm/etc/audio" \
               "$MODDIR/system/odm/etc/resourcemanager"*.xml "$MODDIR/system/vendor/etc/resourcemanager"*.xml \
               "$MODDIR/audio-originals" "$MODDIR/audio-patched" \
               "$MODDIR/system/product/etc/displayconfig/gpp_app_list" \
               "$MODDIR/system/system_ext/etc/gpp_app_list" \
               /data/adb/xapps_gpp_stock_fp 2>/dev/null
        [ -x "$MODDIR/prepare-audio.sh" ] && /system/bin/sh "$MODDIR/prepare-audio.sh" > /dev/null 2>&1
    fi
fi
# Detect whether Qualcomm ADSP hotword TFLM firmware uses Signal* ops (SignalFramer) or native ops (Framer).
# Cache per ro.build.fingerprint so subsequent boots avoid scanning firmware blobs during post-fs-data.
ADSP_CACHE=/data/adb/xapps_adsp_ops.cache
ADSP_CACHED=""
if [ -n "$CUR_FP" ] && [ -r "$ADSP_CACHE" ]; then
    cached_line=$(cat "$ADSP_CACHE" 2>/dev/null)
    case "$cached_line" in
        "$CUR_FP|1") ADSP_CACHED=1 ;;
        "$CUR_FP|0") ADSP_CACHED=0 ;;
        "$CUR_FP|none|boot") ADSP_CACHED=none ;;
    esac
fi
if [ "$ADSP_CACHED" = "0" ] || [ "$ADSP_CACHED" = "1" ] || [ "$ADSP_CACHED" = "none" ]; then
    set_prop ro.xapps.hotword_signal_ops "$ADSP_CACHED"
else
    ADSP_HAS_SIGNAL=0
    ADSP_HAS_NATIVE=0
    for f in /vendor/firmware_mnt/image/adsp.b* /vendor/firmware_mnt/image/adsp.mbn \
             /firmware/image/adsp.b* /firmware/image/adsp.mbn \
             /vendor/firmware/adsp.b* /vendor/firmware/adsp.mbn \
             /odm/firmware/adsp* \
             /vendor/dsp/adsp/*.so /vendor/lib/rfsa/adsp/*.so /odm/lib/rfsa/adsp/*.so; do
        [ -r "$f" ] || continue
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
        if [ -n "$CUR_FP" ] && printf '%s|1\n' "$CUR_FP" > "$ADSP_CACHE.tmp.$$" 2>/dev/null; then
            mv -f "$ADSP_CACHE.tmp.$$" "$ADSP_CACHE" 2>/dev/null || rm -f "$ADSP_CACHE.tmp.$$"
        fi
    elif [ "$ADSP_HAS_NATIVE" = "1" ]; then
        set_prop ro.xapps.hotword_signal_ops 0
        if [ -n "$CUR_FP" ] && printf '%s|0\n' "$CUR_FP" > "$ADSP_CACHE.tmp.$$" 2>/dev/null; then
            mv -f "$ADSP_CACHE.tmp.$$" "$ADSP_CACHE" 2>/dev/null || rm -f "$ADSP_CACHE.tmp.$$"
        fi
    fi
fi
