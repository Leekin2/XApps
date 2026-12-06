#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
# HyperOS: route the power key and nav handle to Google (the CN ROM resets the
# nav-handle key during boot, so reapply both every time).
if [ -n "$(getprop ro.mi.os.version.name)" ]; then
    # Keep the user's own choices once, outside the module, for uninstall.sh.
    backup=/data/adb/xgoogle_keys_backup
    if [ ! -f "$backup" ]; then
        power=$(settings get system long_press_power_key 2>/dev/null)
        home=$(settings get system long_press_home_key 2>/dev/null)
        # Already ours (e.g. an earlier install): the original is unknown, use the CN defaults.
        [ "$power" = launch_google_search ] && power=launch_voice_assistant
        [ "$home" = launch_google_search ] && home=launch_xiaoai_screen_identification
        printf 'power=%s\nhome=%s\n' "$power" "$home" > "$backup.tmp.$$" && mv -f "$backup.tmp.$$" "$backup" || rm -f "$backup.tmp.$$"
    fi
    # The power key belongs to XGoogle's power switch; the app leaves this marker while it is off.
    [ -f /data/adb/xgoogle_power_off ] || settings put system long_press_power_key launch_google_search
    # The nav handle belongs to XGoogle's Circle to Search switch; the app leaves this
    # marker while it is off (and has put the user's choice back).
    [ -f /data/adb/xgoogle_nav_off ] || settings put system long_press_home_key launch_google_search
    # HyperOS: enable real hardware DSP HotwordEnrollment when Qualcomm ADSP firmware ships
    # Google's Hotword TFLM engine (ro.xapps.hotword_signal_ops = 0 or 1).
    # Re-scan here if /vendor/firmware_mnt was not mounted yet during post-fs-data.
    adsp_hotword=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null)
    if [ "$adsp_hotword" != "0" ] && [ "$adsp_hotword" != "1" ]; then
        BB=""
        for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
            [ -x "$bb" ] && { BB="$bb"; break; }
        done
        [ -n "$BB" ] || BB=$(command -v busybox 2>/dev/null || true)
        ADSP_HAS_SIGNAL=0
        ADSP_HAS_NATIVE=0
        for f in /vendor/firmware_mnt/image/adsp.b* /vendor/firmware_mnt/image/adsp.mbn \
                 /firmware/image/adsp.b* /firmware/image/adsp.mbn \
                 /vendor/firmware/adsp.b* /vendor/firmware/adsp.mbn \
                 /odm/firmware/adsp* \
                 /vendor/dsp/adsp/*.so /vendor/lib/rfsa/adsp/*.so /odm/lib/rfsa/adsp/*.so; do
            [ -r "$f" ] || continue
            if [ -n "$BB" ]; then
                "$BB" grep -qa "SignalFramer" "$f" 2>/dev/null && { ADSP_HAS_SIGNAL=1; break; }
                [ "$ADSP_HAS_NATIVE" = "0" ] && "$BB" grep -qa "BasicClassifier" "$f" 2>/dev/null && ADSP_HAS_NATIVE=1
            else
                grep -qa "SignalFramer" "$f" 2>/dev/null && { ADSP_HAS_SIGNAL=1; break; }
                [ "$ADSP_HAS_NATIVE" = "0" ] && grep -qa "BasicClassifier" "$f" 2>/dev/null && ADSP_HAS_NATIVE=1
            fi
        done
        if [ "$ADSP_HAS_SIGNAL" = "1" ]; then
            adsp_hotword=1
        elif [ "$ADSP_HAS_NATIVE" = "1" ]; then
            adsp_hotword=0
        fi
        if [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ]; then
            cur_fp=$(getprop ro.build.fingerprint 2>/dev/null)
            [ -n "$cur_fp" ] && printf '%s|%s\n' "$cur_fp" "$adsp_hotword" > /data/adb/xapps_adsp_ops.cache 2>/dev/null
            prop_set=0
            for rp in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop /sbin/resetprop /debug_ramdisk/resetprop; do
                if [ -x "$rp" ]; then
                    "$rp" ro.xapps.hotword_signal_ops "$adsp_hotword" > /dev/null 2>&1
                    prop_set=1
                    break
                fi
            done
            if [ "$prop_set" = "0" ]; then
                for mg in /data/adb/magisk/magisk /sbin/magisk /system/bin/magisk; do
                    if [ -x "$mg" ]; then
                        "$mg" resetprop ro.xapps.hotword_signal_ops "$adsp_hotword" > /dev/null 2>&1
                        break
                    fi
                done
            fi
        fi
    fi
    hotword_changed=0
    if [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ]; then
        disabled_before=$(pm list packages -d 2>/dev/null)
        for entry in \
            "com.android.hotwordenrollment.xgoogle:$MODDIR/system/product/priv-app/HotwordEnrollmentXGoogle/HotwordEnrollmentXGoogleHEXAGON_WIDEBAND.apk" \
            "com.android.hotwordenrollment.okgoogle:$MODDIR/system/product/priv-app/HotwordEnrollmentYGoogle/HotwordEnrollmentYGoogleHEXAGON_WIDEBAND.apk"; do
            package=${entry%%:*}
            apk=${entry#*:}
            if printf '%s\n' "$disabled_before" | grep -Fqx "package:$package"; then
                hotword_changed=1
            fi
            pm enable --user 0 "$package" > /dev/null 2>&1 || pm enable "$package" > /dev/null 2>&1
            pm unstop --user 0 "$package" > /dev/null 2>&1
            am compat disable 255038118 "$package" > /dev/null 2>&1
            if [ -r "$apk" ] && ! pm path "$package" 2>/dev/null | grep -Fq '/data/app/'; then
                # Stream via stdin: system_server cannot read APKs directly under /data/adb (0700).
                size=$(wc -c < "$apk" 2>/dev/null | tr -d '[:space:]')
                if [ -n "$size" ] && [ "$size" -gt 0 ]; then
                    if pm install -r -S "$size" < "$apk" > /dev/null 2>&1; then
                        hotword_changed=1
                    fi
                fi
                pm enable --user 0 "$package" > /dev/null 2>&1 || pm enable "$package" > /dev/null 2>&1
                pm unstop --user 0 "$package" > /dev/null 2>&1
            fi
        done
        if [ "$hotword_changed" = "1" ]; then
            am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
        fi
    else
        disabled=$(pm list packages -d 2>/dev/null)
        for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
            printf '%s\n' "$disabled" | grep -Fqx "package:$package" || pm disable-user --user 0 "$package" > /dev/null 2>&1
        done
    fi
fi
# Keep the Android Auto allow-list in step with Play Store updates for the next boot.
if pm path com.google.android.projection.gearhead > /dev/null 2>&1; then
    /system/bin/sh "$MODDIR/systemize-aa.sh" "$MODDIR" > /dev/null 2>&1
    # The CN ROM never assigns the car projection role by itself.
    role=android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION
    cmd role get-role-holders --user 0 "$role" 2>/dev/null | grep -Fq com.google.android.projection.gearhead ||
        cmd role add-role-holder --user 0 "$role" com.google.android.projection.gearhead 0 > /dev/null 2>&1
fi
# Google's permissions, and HyperOS's own permission prompts for Google apps.
/system/bin/sh "$MODDIR/grant-google.sh" > /dev/null 2>&1
# Sync installed games into Qualcomm GPP whitelist so hardware SR / Frame Insertion work on all games.
/system/bin/sh "$MODDIR/sync-gpp-games.sh" > /dev/null 2>&1
# Run delayed setup, status update, and voice-interaction reconnect in the background so
# root managers running boot-completed.sh sequentially are not stalled for 2 minutes.
(
    sleep 30
    # Binder shell commands require pipe FDs rather than module-directory FDs.
    # setup.sh enrolls a DSP keyphrase model. On HyperOS the Qualcomm DSP path crashes the
    # Google assistant and an enrolled model the Google app cannot use stops Hey Google
    # entirely, so HyperOS stays on Google's software detection.
    if [ -z "$(getprop ro.mi.os.version.name)" ]; then
        /system/bin/sh "$MODDIR/setup.sh" 2>&1 | cat > /dev/null
    fi
    /system/bin/sh "$MODDIR/status.sh" > /dev/null 2>&1

    # HyperOS can kill the Google app during boot; the voice interaction service then stays
    # bound but disconnected (power key and Hey Google stop responding). Restarting the app
    # makes the system reconnect it. Only when Google is the chosen assistant.
    for attempt in 1 2 3; do
        sleep 30
        case "$(settings get secure voice_interaction_service)" in
            com.google.android.googlequicksearchbox/*) ;;
            *) break ;;
        esac
        dumpsys -t 10 voiceinteraction 2>/dev/null | grep -Fq 'mService=null' || break
        am force-stop com.google.android.googlequicksearchbox
    done
) > /dev/null 2>&1 &
