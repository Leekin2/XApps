#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
google_in_foreground() {
    focus=$(dumpsys -t 3 window displays 2>/dev/null | grep -E 'mCurrentFocus=|mFocusedApp=')
    case "$focus" in
        *com.google.android.googlequicksearchbox*|*com.google.android.apps.bard*|*com.google.android.documentsui*|*com.android.documentsui*)
            return 0 ;;
    esac
    return 1
}
wait_google_background() {
    fg_wait=0
    while [ "$fg_wait" -lt 180 ]; do
        google_in_foreground || return 0
        sleep 3
        fg_wait=$((fg_wait + 3))
    done
    return 1
}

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
    if [ "$adsp_hotword" != "0" ] && [ "$adsp_hotword" != "1" ] && [ "$adsp_hotword" != "none" ]; then
        cur_fp=$(getprop ro.build.fingerprint 2>/dev/null)
        ADSP_CACHE=/data/adb/xapps_adsp_ops.cache
        if [ -n "$cur_fp" ] && [ -r "$ADSP_CACHE" ]; then
            cached_line=$(cat "$ADSP_CACHE" 2>/dev/null)
            case "$cached_line" in
                "$cur_fp|1") adsp_hotword=1 ;;
                "$cur_fp|0") adsp_hotword=0 ;;
                "$cur_fp|none|boot") adsp_hotword=none ;;
            esac
        fi
        if [ "$adsp_hotword" != "0" ] && [ "$adsp_hotword" != "1" ] && [ "$adsp_hotword" != "none" ]; then
            BB=""
            for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
                [ -x "$bb" ] && { BB="$bb"; break; }
            done
            [ -n "$BB" ] || BB=$(command -v busybox 2>/dev/null || true)
            ADSP_HAS_SIGNAL=0
            ADSP_HAS_NATIVE=0
            ADSP_SCANNED=0
            for f in /vendor/firmware_mnt/image/adsp.b* /vendor/firmware_mnt/image/adsp.mbn \
                     /firmware/image/adsp.b* /firmware/image/adsp.mbn \
                     /vendor/firmware/adsp.b* /vendor/firmware/adsp.mbn \
                     /odm/firmware/adsp* \
                     /vendor/dsp/adsp/*.so /vendor/lib/rfsa/adsp/*.so /odm/lib/rfsa/adsp/*.so; do
                [ -r "$f" ] || continue
                ADSP_SCANNED=1
                if [ -n "$BB" ]; then
                    "$BB" grep -qa "SignalFramer" "$f" 2>/dev/null && { ADSP_HAS_SIGNAL=1; break; }
                    [ "$ADSP_HAS_NATIVE" = "0" ] && "$BB" grep -qa "BasicClassifier" "$f" 2>/dev/null && ADSP_HAS_NATIVE=1
                else
                    grep -qa "SignalFramer" "$f" 2>/dev/null && { ADSP_HAS_SIGNAL=1; break; }
                    [ "$ADSP_HAS_NATIVE" = "0" ] && grep -qa "BasicClassifier" "$f" 2>/dev/null && ADSP_HAS_NATIVE=1
                fi
            done
            cache_val=""
            if [ "$ADSP_HAS_SIGNAL" = "1" ]; then
                adsp_hotword=1
                cache_val=1
            elif [ "$ADSP_HAS_NATIVE" = "1" ]; then
                adsp_hotword=0
                cache_val=0
            else
                adsp_hotword=none
                [ "$ADSP_SCANNED" = "1" ] && cache_val="none|boot"
            fi
            if [ -n "$cur_fp" ] && [ -n "$cache_val" ] &&
               printf '%s|%s\n' "$cur_fp" "$cache_val" > "$ADSP_CACHE.tmp.$$" 2>/dev/null; then
                mv -f "$ADSP_CACHE.tmp.$$" "$ADSP_CACHE" 2>/dev/null || rm -f "$ADSP_CACHE.tmp.$$"
            fi
        fi
        if [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ] || [ "$adsp_hotword" = "none" ]; then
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
    check_sthal_status() {
        st_dump=$(dumpsys -t 5 soundtrigger_middleware 2>/dev/null)
        if ! printf '%s\n' "$st_dump" | grep -Fq "supportedModelArch:"; then
            echo pending
        elif printf '%s\n' "$st_dump" | grep -E 'supportedModelArch:[[:space:]]*[^[:space:],]+' | grep -Evq "12345678-1234-1234-1234-123456789012|injection"; then
            echo real
        else
            echo stub
        fi
    }
    hotword_changed=0
    sdk=$(getprop ro.build.version.sdk 2>/dev/null)
    audio_state=$(cat "$MODDIR/audio-state" 2>/dev/null)
    audio_ready=0
    case "$audio_state" in
        prepared:*|already-enabled) audio_ready=1 ;;
    esac
    sthal_status=pending
    if [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ]; then
        sthal_status=$(check_sthal_status)
    fi
    if [ ! -f /data/adb/xapps_dsp_off ] && { [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ]; } && [ "$audio_ready" = "1" ] && [ "$sthal_status" = "real" ]; then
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
            # Bundled HotwordEnrollment APKs require API 36 (Android 16+); skip install on Android 15.
            if [ -n "$sdk" ] && [ "$sdk" -ge 36 ] && [ -r "$apk" ] && ! pm path "$package" 2>/dev/null | grep -Fq '/data/app/'; then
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
        if [ "$hotword_changed" = "1" ] && ! google_in_foreground; then
            am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
            pm unstop --user 0 com.google.android.googlequicksearchbox > /dev/null 2>&1
        fi
    elif [ -f /data/adb/xapps_dsp_off ] || { [ "$adsp_hotword" != "0" ] && [ "$adsp_hotword" != "1" ]; } || [ "$audio_ready" != "1" ] || [ "$sthal_status" = "stub" ]; then
        # Never disable HotwordEnrollment while soundtrigger_middleware is still starting (pending);
        # only disable when user turned DSP off, hardware/audio is unsupported, or STHAL is a fake stub.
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
# Run delayed setup, status update, cold-boot DSP refresh, and voice-interaction reconnect in the
# background so root managers running boot-completed.sh sequentially are not stalled.
(
    if [ -n "$(getprop ro.mi.os.version.name)" ]; then
        # Wait for user 0 CE storage unlock so Google App and HotwordEnrollment re-register with full
        # credentials, permissions, and settled Qualcomm ADSP / SoundTriggerMiddleware.
        waited=0
        while [ "$waited" -lt 90 ]; do
            if [ "$(getprop sys.user.0.ce_available 2>/dev/null)" = "true" ] ||
               [ -d /data/user/0/com.google.android.googlequicksearchbox/shared_prefs ]; then
                break
            fi
            sleep 2
            waited=$((waited + 2))
        done
        sleep 12

        # Re-check STHAL after audio HAL / ADSP finish booting.
        adsp_now=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null)
        audio_now=$(cat "$MODDIR/audio-state" 2>/dev/null)
        audio_ok=0
        case "$audio_now" in
            prepared:*|already-enabled) audio_ok=1 ;;
        esac
        sthal_now=pending
        if [ "$adsp_now" = "0" ] || [ "$adsp_now" = "1" ]; then
            tries=0
            while [ "$tries" -lt 6 ]; do
                sthal_now=$(check_sthal_status)
                [ "$sthal_now" != "pending" ] && break
                sleep 3
                tries=$((tries + 1))
            done
        fi

        if [ "$sthal_now" = "stub" ]; then
            for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                pm disable-user --user 0 "$package" > /dev/null 2>&1
            done
        elif [ ! -f /data/adb/xapps_dsp_off ] && { [ "$adsp_now" = "0" ] || [ "$adsp_now" = "1" ]; } &&
             [ "$audio_ok" = "1" ] && [ "$sthal_now" = "real" ]; then
            # Always keep DocumentsUI / Bard / Google unstopped right after unlock.
            for p in com.google.android.googlequicksearchbox com.google.android.apps.bard com.google.android.documentsui com.android.documentsui; do
                pm unstop --user 0 "$p" > /dev/null 2>&1
            done
            case "$(settings get secure voice_interaction_service 2>/dev/null)" in
                com.google.android.googlequicksearchbox/*)
                    # Wait until the user is not actively using Google/Gemini/DocumentsUI before cycling
                    # Google App (up to 180s) so foreground tests aren't closed AND DSP refresh never skips.
                    if wait_google_background; then
                        # Cycle HotwordEnrollment + force-stop Google App once (proven to rebind LPI DSP on 17 Pro Max
                        # & 15 Ultra), then immediately unstop Google so DocumentsUI / Gemini never stays FLAG_STOPPED.
                        for p in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                            pm disable-user --user 0 "$p" > /dev/null 2>&1
                        done
                        if ! google_in_foreground; then
                            am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
                        fi
                        sleep 2
                        for p in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                            pm enable --user 0 "$p" > /dev/null 2>&1 || pm enable "$p" > /dev/null 2>&1
                            pm unstop --user 0 "$p" > /dev/null 2>&1
                            am compat disable 255038118 "$p" > /dev/null 2>&1
                        done
                        if [ -n "$sdk" ] && [ "$sdk" -ge 36 ]; then
                            for entry in \
                                "com.android.hotwordenrollment.xgoogle:$MODDIR/system/product/priv-app/HotwordEnrollmentXGoogle/HotwordEnrollmentXGoogleHEXAGON_WIDEBAND.apk" \
                                "com.android.hotwordenrollment.okgoogle:$MODDIR/system/product/priv-app/HotwordEnrollmentYGoogle/HotwordEnrollmentYGoogleHEXAGON_WIDEBAND.apk"; do
                                p=${entry%%:*}
                                apk=${entry#*:}
                                if [ -r "$apk" ] && ! pm path "$p" 2>/dev/null | grep -Fq '/data/app/'; then
                                    size=$(wc -c < "$apk" 2>/dev/null | tr -d '[:space:]')
                                    [ -n "$size" ] && [ "$size" -gt 0 ] && pm install -r -S "$size" < "$apk" > /dev/null 2>&1
                                    pm enable --user 0 "$p" > /dev/null 2>&1 || pm enable "$p" > /dev/null 2>&1
                                    pm unstop --user 0 "$p" > /dev/null 2>&1
                                fi
                            done
                        fi
                        if ! google_in_foreground; then
                            am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
                        fi
                        pm unstop --user 0 com.google.android.googlequicksearchbox > /dev/null 2>&1
                    fi
                    ;;
            esac
        fi
    else
        sleep 30
        # Binder shell commands require pipe FDs rather than module-directory FDs.
        /system/bin/sh "$MODDIR/setup.sh" 2>&1 | cat > /dev/null
    fi

    /system/bin/sh "$MODDIR/status.sh" > /dev/null 2>&1

    # HyperOS can kill the Google app during boot; the voice interaction service then stays
    # bound but disconnected (power key and Hey Google stop responding). Restarting the app
    # makes the system reconnect it. Only when Google is the chosen assistant.
    for attempt in 1 2 3; do
        sleep 20
        case "$(settings get secure voice_interaction_service)" in
            com.google.android.googlequicksearchbox/*) ;;
            *) break ;;
        esac
        dumpsys -t 10 voiceinteraction 2>/dev/null | grep -Fq 'mService=null' || break
        wait_google_background || continue
        am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
        pm unstop --user 0 com.google.android.googlequicksearchbox > /dev/null 2>&1
    done
) > /dev/null 2>&1 &
