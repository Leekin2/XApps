#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
. "$MODDIR/lib/runtime.sh"
. "$MODDIR/lib/device.sh"
[ -f "$MODDIR/common.sh" ] && . "$MODDIR/common.sh"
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

# Start XApps FreePPS daemon immediately on boot_completed if the user opted in
# (does not depend on pm/settings; exits immediately when disabled).
[ -r "$MODDIR/freepps-ctl.sh" ] && /system/bin/sh "$MODDIR/freepps-ctl.sh" boot > /dev/null 2>&1 || true

. "$MODDIR/lib/audio.sh"
audio_ready=0
verify_audio && audio_ready=1

# Wait briefly for PackageManager and SettingsProvider to become responsive right after boot_completed.
svc_wait=0
while [ "$svc_wait" -lt 30 ]; do
    if pm path android > /dev/null 2>&1 && settings get global device_provisioned > /dev/null 2>&1; then
        break
    fi
    sleep 2
    svc_wait=$((svc_wait + 1))
done

MI_OS=$(getprop ro.mi.os.version.name 2>/dev/null | tr -d '\r')
# HyperOS: route the power key and nav handle to Google (the CN ROM resets the
# nav-handle key during boot, so reapply both every time).
if [ -n "$MI_OS" ]; then
    # Keep the user's own choices once, outside the module, for uninstall.sh.
    backup=/data/adb/xgoogle_keys_backup
    if [ ! -f "$backup" ]; then
        if power=$(settings get system long_press_power_key 2>/dev/null) &&
           home=$(settings get system long_press_home_key 2>/dev/null); then
            power=$(printf '%s' "$power" | tr -d '\r')
            home=$(printf '%s' "$home" | tr -d '\r')
            # Already ours (e.g. an earlier install): the original is unknown, use the CN defaults.
            [ "$power" = launch_google_search ] && power=launch_voice_assistant
            [ "$home" = launch_google_search ] && home=launch_xiaoai_screen_identification
            if printf 'power=%s\nhome=%s\n' "$power" "$home" > "$backup.tmp.$$" 2>/dev/null; then
                mv -f "$backup.tmp.$$" "$backup" || rm -f "$backup.tmp.$$"
            else
                rm -f "$backup.tmp.$$"
            fi
        fi
    fi
    # The power key belongs to XGoogle's power switch; the app leaves this marker while it is off.
    [ -f /data/adb/xgoogle_power_off ] || settings put system long_press_power_key launch_google_search > /dev/null 2>&1
    # The nav handle belongs to XGoogle's Circle to Search switch; the app leaves this
    # marker while it is off (and has put the user's choice back).
    [ -f /data/adb/xgoogle_nav_off ] || settings put system long_press_home_key launch_google_search > /dev/null 2>&1
    adsp_hotword=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null | tr -d '\r')
    case "$adsp_hotword" in
        0|1|none) ;;
        *) detect_hotword_ops boot ;;
    esac
    check_sthal_status() {
        st_dump=$(dumpsys -t 5 soundtrigger_middleware 2>/dev/null)
        if ! printf '%s\n' "$st_dump" | grep -Eq 'supportedModelArch[[:space:]]*[:=]'; then
            echo pending
        elif printf '%s\n' "$st_dump" | grep -E 'supportedModelArch[[:space:]]*[:=][[:space:]]*[^[:space:],}]+' | grep -Eviq '12345678-1234-1234-1234-123456789012|injection|supportedModelArch[[:space:]]*[:=][[:space:]]*(null|""|none)([[:space:],}]|$)'; then
            echo real
        else
            echo stub
        fi
    }
    mtk_riscv=0
    if [ "$(getprop ro.vendor.audio.soundtrigger.aosp_supported 2>/dev/null)" = 1 ] && has_riscv_enrollment; then
        mtk_riscv=1
    fi
    hotword_changed=0
    sdk=$(getprop ro.build.version.sdk 2>/dev/null | tr -d '\r')
    case "$sdk" in
        ""|*[!0-9]*) sdk="" ;;
    esac
    sthal_status=pending
    if [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ] || [ "$mtk_riscv" = "1" ]; then
        sthal_status=$(check_sthal_status)
    fi
    if [ "$mtk_riscv" = "1" ]; then
        # MediaTek RISC-V VoW ships stock RISCV_WIDEBAND enrollment APKs; never overwrite them with
        # Qualcomm HEXAGON_WIDEBAND APKs. Respect user opt-out via /data/adb/xapps_dsp_off.
        if [ -f /data/adb/xapps_dsp_off ]; then
            disabled=$(pm list packages -d 2>/dev/null | tr -d '\r')
            for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                printf '%s\n' "$disabled" | grep -Fqx "package:$package" || pm disable-user --user 0 "$package" > /dev/null 2>&1
            done
        elif [ "$sthal_status" = "real" ]; then
            for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                pm enable --user 0 "$package" > /dev/null 2>&1 || pm enable "$package" > /dev/null 2>&1
                pm unstop --user 0 "$package" > /dev/null 2>&1
                am compat disable 255038118 "$package" > /dev/null 2>&1
            done
        fi
    elif [ ! -f /data/adb/xapps_dsp_off ] && { [ "$adsp_hotword" = "0" ] || [ "$adsp_hotword" = "1" ]; } && [ "$audio_ready" = "1" ] && [ "$sthal_status" = "real" ]; then
        disabled_before=$(pm list packages -d 2>/dev/null | tr -d '\r')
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
            # Bundled HotwordEnrollment APKs require API 36 (Android 16+); skip install on Android 15
            # and never downgrade stock v37+ / HEXAGON_WIDEBAND system enrollment APKs.
            if [ -n "$sdk" ] && [ "$sdk" -ge 36 ] && [ -r "$apk" ] && ! has_stock_hotword_v37 "$package" && ! pm path "$package" 2>/dev/null | grep -Fq '/data/app/'; then
                # Stream through cat: system_server receives a pipefs FD instead of an adb_data_file FD.
                size=$(wc -c 2>/dev/null < "$apk" | tr -d '[:space:]')
                case "$size" in ""|*[!0-9]*) size=0 ;; esac
                if [ "$size" -gt 0 ]; then
                    if cat "$apk" 2>/dev/null | pm install -r -S "$size" > /dev/null 2>&1; then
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
        # Never disable HotwordEnrollment while soundtrigger_middleware is still starting (pending),
        # and keep stock EEA/Android 17 v37/HEXAGON enrollment intact unless the user turned DSP off
        # or STHAL is explicitly a stub.
        disabled=$(pm list packages -d 2>/dev/null | tr -d '\r')
        for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
            if [ ! -f /data/adb/xapps_dsp_off ] && [ "$sthal_status" != "stub" ] && has_stock_hotword_v37 "$package"; then
                continue
            fi
            printf '%s\n' "$disabled" | grep -Fqx "package:$package" || pm disable-user --user 0 "$package" > /dev/null 2>&1
        done
    fi
fi
. "$MODDIR/lib/roles.sh"
sync_privileged_roles
# Google's permissions, and HyperOS's own permission prompts for Google apps.
/system/bin/sh "$MODDIR/grant-google.sh" > /dev/null 2>&1
# Sync installed games into Qualcomm GPP whitelist only when explicitly opted in;
# otherwise discard the generated lists for the next boot.
GPP_OPT_IN=${XAPPS_GPP_OPT_IN:-/data/adb/xapps_gpp_on}
if [ -f "$GPP_OPT_IN" ] && [ ! -L "$GPP_OPT_IN" ]; then
    /system/bin/sh "$MODDIR/sync-gpp-games.sh" --boot > /dev/null 2>&1
else
    /system/bin/sh "$MODDIR/sync-gpp-games.sh" --cleanup --no-kill > /dev/null 2>&1
fi
# Run delayed setup, status update, cold-boot DSP refresh, and voice-interaction reconnect in the
# background so root managers running boot-completed.sh sequentially are not stalled.
(
    if ! command -v user0_unlocked > /dev/null 2>&1; then
        user0_unlocked() {
            [ "$(getprop sys.user.0.ce_available 2>/dev/null | tr -d '\r')" = "true" ] ||
                [ -d /data/user/0/com.google.android.googlequicksearchbox/shared_prefs ] ||
                [ -d /data/user/0/com.android.settings/shared_prefs ]
        }
    fi
    if [ -n "$MI_OS" ]; then
        # Wait for user 0 CE storage unlock so Google App and HotwordEnrollment re-register with full
        # credentials, permissions, and settled Qualcomm ADSP / SoundTriggerMiddleware.
        waited=0
        while [ "$waited" -lt 90 ]; do
            user0_unlocked && break
            sleep 2
            waited=$((waited + 2))
        done
        if ! user0_unlocked; then
            # Device stayed locked past 90s: snapshot boot status now, then wait for user 0 unlock
            # (up to 30 min) so Google App (directBootAware=false) can bind and update module.prop.
            /system/bin/sh "$MODDIR/status.sh" > /dev/null 2>&1
            while [ "$waited" -lt 1800 ]; do
                user0_unlocked && break
                sleep 5
                waited=$((waited + 5))
            done
        fi
        sleep 12

        # Re-check STHAL after audio HAL / ADSP finish booting.
        adsp_now=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null | tr -d '\r')
        audio_ok=0
        verify_audio && audio_ok=1
        sthal_now=pending
        if [ "$adsp_now" = "0" ] || [ "$adsp_now" = "1" ] || [ "$mtk_riscv" = "1" ]; then
            tries=0
            while [ "$tries" -lt 6 ]; do
                sthal_now=$(check_sthal_status)
                [ "$sthal_now" != "pending" ] && break
                sleep 3
                tries=$((tries + 1))
            done
        fi

        if [ "$mtk_riscv" = "1" ]; then
            # Keep stock MediaTek RISC-V enrollment untouched; re-enable if STHAL was pending earlier.
            if [ ! -f /data/adb/xapps_dsp_off ] && [ "$sthal_now" = "real" ]; then
                for p in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                    pm enable --user 0 "$p" > /dev/null 2>&1 || pm enable "$p" > /dev/null 2>&1
                    pm unstop --user 0 "$p" > /dev/null 2>&1
                    am compat disable 255038118 "$p" > /dev/null 2>&1
                done
            fi
            for p in com.google.android.googlequicksearchbox com.google.android.apps.bard com.google.android.documentsui com.android.documentsui; do
                pm unstop --user 0 "$p" > /dev/null 2>&1
            done
        elif [ "$sthal_now" = "stub" ]; then
            for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
                pm disable-user --user 0 "$package" > /dev/null 2>&1
            done
        elif [ ! -f /data/adb/xapps_dsp_off ] && { [ "$adsp_now" = "0" ] || [ "$adsp_now" = "1" ]; } &&
             [ "$audio_ok" = "1" ] && [ "$sthal_now" = "real" ]; then
            # Always keep DocumentsUI / Bard / Google unstopped right after unlock.
            for p in com.google.android.googlequicksearchbox com.google.android.apps.bard com.google.android.documentsui com.android.documentsui; do
                pm unstop --user 0 "$p" > /dev/null 2>&1
            done
            case "$(settings get secure voice_interaction_service 2>/dev/null | tr -d '\r')" in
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
                                if [ -r "$apk" ] && ! has_stock_hotword_v37 "$p" && ! pm path "$p" 2>/dev/null | grep -Fq '/data/app/'; then
                                    size=$(wc -c 2>/dev/null < "$apk" | tr -d '[:space:]')
                                    case "$size" in ""|*[!0-9]*) size=0 ;; esac
                                    [ "$size" -gt 0 ] && cat "$apk" 2>/dev/null | pm install -r -S "$size" > /dev/null 2>&1
                                    pm enable --user 0 "$p" > /dev/null 2>&1 || pm enable "$p" > /dev/null 2>&1
                                    pm unstop --user 0 "$p" > /dev/null 2>&1
                                fi
                            done
                        fi
                        if ! google_in_foreground; then
                            am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
                        fi
                        pm unstop --user 0 com.google.android.googlequicksearchbox > /dev/null 2>&1
                        # Give Google App a moment to rebind HotwordDetectionService before status.sh snapshots module.prop.
                        sleep 3
                    fi
                    ;;
            esac
        fi
    else
        # Non-HyperOS: wait for user 0 CE storage unlock before setup.sh and xapps_setup
        # so shared_prefs are readable and old app settings are never lost.
        waited=0
        while [ "$waited" -lt 1800 ]; do
            user0_unlocked && break
            sleep 3
            waited=$((waited + 3))
        done
        sleep 10
        # Binder shell commands require pipe FDs rather than module-directory FDs.
        /system/bin/sh "$MODDIR/setup.sh" 2>&1 | cat > /dev/null
    fi

    # If the XApps app was updated directly without reflashing the zip, sync any newly added
    # scope.list entries (e.g. com.miui.backup) into LSPosed SQLite DB using the same device filters.
    # Only run after user 0 CE storage is unlocked so xapps_hub_switches/xgoogle_ui/old prefs are readable.
    if user0_unlocked && [ -f "$LSPD_DB" ] && command -v xapps_setup > /dev/null 2>&1; then
        cur_vc=$(dumpsys -t 5 package "$XAPPS_PKG" 2>/dev/null | sed -n 's/^[[:space:]]*versionCode=\([0-9][0-9]*\).*/\1/p' | head -n 1 | tr -d '\r')
        prev_vc=$(cat "${SCOPE_VC_FILE:-/data/adb/xapps_scope_vc}" 2>/dev/null | tr -d '\r')
        if [ -n "$cur_vc" ] && [ "$cur_vc" != "$prev_vc" ]; then
            xapps_setup "" > /dev/null 2>&1 || true
        fi
    fi

    # Poll briefly when Google is the active assistant so module.prop reflects the rebound DSP/software session
    # instead of staying stuck on "Waiting for the Hey Google session" right after boot-time force-stop.
    status_ready=0
    st_try=0
    while [ "$st_try" -lt 15 ]; do
        status_out=$(/system/bin/sh "$MODDIR/status.sh" 2>/dev/null)
        case "$status_out" in
            *'session ready'*)
                status_ready=1
                break
                ;;
        esac
        case "$(settings get secure voice_interaction_service 2>/dev/null | tr -d '\r')" in
            com.google.android.googlequicksearchbox/*) ;;
            *) break ;;
        esac
        st_try=$((st_try + 1))
        [ "$st_try" -lt 15 ] && sleep 3
    done

    # HyperOS can kill the Google app during boot; the voice interaction service then stays
    # bound but disconnected (power key and Hey Google stop responding). Restarting the app
    # makes the system reconnect it. Only when Google is the chosen assistant.
    reconnected=0
    for attempt in 1 2 3; do
        sleep 20
        case "$(settings get secure voice_interaction_service 2>/dev/null | tr -d '\r')" in
            com.google.android.googlequicksearchbox/*) ;;
            *) break ;;
        esac
        dumpsys -t 10 voiceinteraction 2>/dev/null | grep -Fq 'mService=null' || break
        wait_google_background || continue
        am force-stop com.google.android.googlequicksearchbox > /dev/null 2>&1
        pm unstop --user 0 com.google.android.googlequicksearchbox > /dev/null 2>&1
        reconnected=1
    done
    if [ "$reconnected" = "1" ]; then
        sleep 6
        /system/bin/sh "$MODDIR/status.sh" > /dev/null 2>&1
    elif [ "$status_ready" = "0" ]; then
        /system/bin/sh "$MODDIR/status.sh" > /dev/null 2>&1
    fi

    # While it starts, HyperOS's PowerKeeper drops the Doze exemptions of apps it restricts, ours too.
    # It has settled by now, so an exemption put back here stays.
    [ -n "$MI_OS" ] && /system/bin/sh "$MODDIR/grant-google.sh"
) > /dev/null 2>&1 &
