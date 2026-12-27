#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
[ -r "$MODDIR/lib/device.sh" ] && . "$MODDIR/lib/device.sh"
[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"
google='WARN: Google is not a system app'
[ -e "$MODDIR/google-app-damaged" ] && google='WARN: Google copy is damaged, install XApps again'
enrollment='WARN: Enrollment components not ready'
dsp='WARN: DSP not working'
MI_OS=$(getprop ro.mi.os.version.name 2>/dev/null | tr -d '\r')
# HyperOS uses Google's software detection by design; no session yet is not a fault.
[ -n "$MI_OS" ] && dsp='WAIT: Waiting for the Hey Google session'
# The app's own flags line: permission lines can mention SYSTEM too.
if dumpsys -t 10 package com.google.android.googlequicksearchbox 2>/dev/null |
   grep -E '^[[:space:]]+(pkgF|f)lags=\[' | head -n 1 |
   grep -Eq '(^|[[:space:]]|\[)SYSTEM([[:space:]]|\]|$)'; then
    google='OK: Google is a system app'
fi
hotword_util_jar=0
for hw_jar in /data/xapps_fw/com.android.hotwordenrollment.common.util.jar \
              /system_ext/framework/com.android.hotwordenrollment.common.util.jar \
              /product/framework/com.android.hotwordenrollment.common.util.jar \
              /system/framework/com.android.hotwordenrollment.common.util.jar; do
    [ -r "$hw_jar" ] && { hotword_util_jar=1; break; }
done
library=$(pm list libraries 2>/dev/null)
if pm path com.android.hotwordenrollment.xgoogle 2>/dev/null | grep -q '^package:' &&
   pm path com.android.hotwordenrollment.okgoogle 2>/dev/null | grep -q '^package:' &&
   [ "$hotword_util_jar" = "1" ] &&
   printf '%s\n' "$library" | grep -Fq 'com.android.hotwordenrollment.common.util'; then
    enrollment='OK: Enrollment components loaded'
fi
# BusyBox ships in a different place per root manager (KernelSU, APatch, Magisk).
BB=""
for candidate in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    if [ -x "$candidate" ]; then BB="$candidate"; break; fi
done
hotword_dump() {
    dumpsys -t 10 voiceinteraction 2>/dev/null
    dumpsys -t 5 soundtrigger 2>/dev/null
}
if [ -n "$BB" ]; then
    state=$(hotword_dump | "$BB" awk -f "$MODDIR/hotword-status.awk")
elif command -v busybox > /dev/null 2>&1; then
    state=$(hotword_dump | busybox awk -f "$MODDIR/hotword-status.awk")
elif command -v awk > /dev/null 2>&1; then
    state=$(hotword_dump | awk -f "$MODDIR/hotword-status.awk")
else
    state=unknown
fi
# The awk check sees a live, initialized detector session or active Google SoundTrigger recognition.
case "$state" in
    dsp) dsp='OK: DSP session ready' ;;
    software) dsp='INFO: Software detection session ready' ;;
    # HyperOS uses software detection, so an unknown DSP state is not news there.
    unknown) if [ -n "$MI_OS" ]; then dsp='WAIT: Waiting for the Hey Google session'; else dsp='WAIT: DSP state unknown'; fi ;;
esac
# Report PAL audio XML patch failures on Qualcomm ColorOS and HyperOS; MediaTek uses VoW XMLs instead.
mtk_plat=0
for prop in ro.board.platform ro.hardware ro.hardware.chipname; do
    pval=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$pval" in
        mt*) mtk_plat=1; break ;;
    esac
done
audio=$(cat "$MODDIR/audio-state" 2>/dev/null | tr -d '\r')
case "$audio" in
    unsupported|missing) [ "$mtk_plat" = "1" ] || dsp="$dsp; audio config not supported" ;;
    inherited-overlay) dsp="$dsp; original config is mounted, no overlay created" ;;
    io-failed) dsp="$dsp; audio config could not be written" ;;
    label-failed) dsp="$dsp; audio label could not be set" ;;
esac
tablet_note=""
if command -v is_tablet > /dev/null 2>&1 && is_tablet; then
    skipped=""
    has_real_android_auto || skipped="${skipped}${skipped:+, }Android Auto"
    has_telephony || skipped="${skipped}${skipped:+, }Telephony"
    has_nfc || skipped="${skipped}${skipped:+, }NFC"
    has_aod_hw || skipped="${skipped}${skipped:+, }LCD AOD"
    [ -n "$skipped" ] && tablet_note=" | INFO: $skipped: skipped (tablet)"
fi
freepps_note=""
if [ -r "$MODDIR/freepps-ctl.sh" ]; then
    case "$(/system/bin/sh "$MODDIR/freepps-ctl.sh" status 2>/dev/null)" in
        ACTIVE\ *|ACTIVE) freepps_note=" | INFO: FreePPS active" ;;
    esac
fi
caption_note=""
ADB_DIR=${XAPPS_ADB_DIR:-/data/adb}
# "stock": the ROM ships Android System Intelligence itself, so XApps keeps no copy.
if [ -f "$ADB_DIR/xapps_live_caption" ] && [ ! -L "$ADB_DIR/xapps_live_caption" ] &&
   [ "$(head -n 1 "$MODDIR/caption-state" 2>/dev/null | tr -d '\r')" != stock ]; then
    if [ ! -f "$MODDIR/system/priv-app/AndroidSystemIntelligence/base.apk" ] ||
       [ ! -f "$MODDIR/system/priv-app/PrivateComputeServices/base.apk" ]; then
        caption_note=" | WARN: Live Caption copy missing, install XApps again"
    fi
fi
description="[$google | $enrollment | $dsp$tablet_note$freepps_note$caption_note]"
# Newer KernelSU builds mount module files only through a mount metamodule; without one none of the
# above can work, so say what is missing first.
if [ ! -f /product/etc/permissions/xgoogle-hyperos.xml ] && [ ! -f /proc/1/root/product/etc/permissions/xgoogle-hyperos.xml ]; then
    description="[INFO: Module files not loaded: restart the device fully (a soft reboot is not enough); if it stays, install a mount module (Hybrid Mount) | ${description#[}"
fi
# module.prop is rebuilt from the clean copy taken at install: a write cut short by a crash once
# left it without its id line, and the mount module then skipped XApps altogether.
base="$MODDIR/module.prop.base"
if ! grep -q '^id=' "$base" 2>/dev/null; then
    grep -q '^id=' "$MODDIR/module.prop" 2>/dev/null || exit 1
    base_tmp="$base.$$"
    grep -av '^description=' "$MODDIR/module.prop" > "$base_tmp" || { rm -f "$base_tmp"; exit 1; }
    mv -f "$base_tmp" "$base" || { rm -f "$base_tmp"; exit 1; }
fi
# The boot script and the app can run this at the same time; each writes its own file.
tmp="$MODDIR/module.prop.$$"
{ cat "$base" && printf 'description=%s\n' "$description"; } > "$tmp" || { rm -f "$tmp"; exit 1; }
chmod 0644 "$tmp"
sync 2>/dev/null || true
mv -f "$tmp" "$MODDIR/module.prop" || { rm -f "$tmp"; exit 1; }
printf '%s\n' "$description"
