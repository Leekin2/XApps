#!/system/bin/sh
# Stop XApps FreePPS daemon cleanly via PID file + pidof/ps (verified argv0, zero /proc fork storm)
# and restore PD nodes only when Discharging.
_fp_cands=""
if [ -f /data/adb/xapps_freepps.pid ] && [ ! -L /data/adb/xapps_freepps.pid ]; then
    _fp_pf=$({ tr -d '\r\n[:space:]' 2>/dev/null < /data/adb/xapps_freepps.pid; } 2>/dev/null)
    case "$_fp_pf" in ""|*[!0-9]*) ;; *) _fp_cands="$_fp_pf" ;; esac
fi
_fp_pidof=""
if command -v pidof > /dev/null 2>&1; then
    _fp_pidof=$(pidof xapps-freepps 2>/dev/null)
else
    for _fp_bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
        [ -x "$_fp_bb" ] && { _fp_pidof=$("$_fp_bb" pidof xapps-freepps 2>/dev/null); break; }
    done
fi
if [ -z "$_fp_pidof" ]; then
    _fp_ps=""
    if command -v ps > /dev/null 2>&1; then
        _fp_ps=$(ps -A -o pid=,args= 2>/dev/null || ps -o pid,args 2>/dev/null || ps w 2>/dev/null || ps 2>/dev/null) || _fp_ps=""
    fi
    if [ -z "$_fp_ps" ]; then
        for _fp_bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
            [ -x "$_fp_bb" ] && { _fp_ps=$("$_fp_bb" ps -o pid,args 2>/dev/null || "$_fp_bb" ps w 2>/dev/null || "$_fp_bb" ps 2>/dev/null); [ -n "$_fp_ps" ] && break; }
        done
    fi
    [ -n "$_fp_ps" ] && _fp_pidof=$(printf '%s\n' "$_fp_ps" | sed -n '/[x]apps-freepps/s/^[[:space:]]*\([0-9][0-9]*\).*/\1/p')
fi
for _fp_p in $_fp_pidof; do
    case " $_fp_cands " in *" $_fp_p "*) continue ;; esac
    case "$_fp_p" in ""|*[!0-9]*) continue ;; esac
    _fp_cands="${_fp_cands}${_fp_cands:+ }$_fp_p"
done
_fp_live=""
for _fp_pid in $_fp_cands; do
    [ -r "/proc/$_fp_pid/cmdline" ] || continue
    _fp_arg0=$(cat "/proc/$_fp_pid/cmdline" 2>/dev/null | tr '\0' '\n' 2>/dev/null | head -n 1)
    case "$_fp_arg0" in
        xapps-freepps|*/xapps-freepps)
            kill -TERM "$_fp_pid" 2>/dev/null || kill -15 "$_fp_pid" 2>/dev/null || true
            _fp_live="${_fp_live}${_fp_live:+ }$_fp_pid"
            ;;
    esac
done
if [ -n "$_fp_live" ]; then
    sleep 1
    for _fp_pid in $_fp_live; do
        [ -r "/proc/$_fp_pid/cmdline" ] || continue
        _fp_arg0=$(cat "/proc/$_fp_pid/cmdline" 2>/dev/null | tr '\0' '\n' 2>/dev/null | head -n 1)
        case "$_fp_arg0" in
            xapps-freepps|*/xapps-freepps)
                kill -KILL "$_fp_pid" 2>/dev/null || kill -9 "$_fp_pid" 2>/dev/null || true
                ;;
        esac
    done
fi
if [ "$(cat /sys/class/power_supply/battery/status 2>/dev/null | tr -d '\r\n[:space:]')" = "Discharging" ]; then
    [ -e /sys/class/qcom-battery/pd_verifed ] && [ ! -L /sys/class/qcom-battery/pd_verifed ] &&
        { printf '0' 2>/dev/null > /sys/class/qcom-battery/pd_verifed; } 2>/dev/null || true
    [ -e /sys/class/Charging_Adapter/pd_adapter/usbpd_verifed ] && [ ! -L /sys/class/Charging_Adapter/pd_adapter/usbpd_verifed ] &&
        { printf '0' 2>/dev/null > /sys/class/Charging_Adapter/pd_adapter/usbpd_verifed; } 2>/dev/null || true
fi

# Unmount any live bind-mounted GPP lists or audio configs and remove module state/cache files immediately.
for target in /product/etc/displayconfig/gpp_app_list /system_ext/etc/gpp_app_list \
              /odm/etc/resourcemanager*.xml /odm/etc/audio/resourcemanager*.xml /odm/etc/audio/*/resourcemanager*.xml \
              /vendor/etc/resourcemanager*.xml /vendor/etc/audio/resourcemanager*.xml /vendor/etc/audio/*/resourcemanager*.xml; do
    if [ -f "$target" ] && grep -Fq " $target " /proc/mounts 2>/dev/null; then
        umount "$target" 2>/dev/null || umount -l "$target" 2>/dev/null
    fi
done
auto_role_ours=0
[ -f /data/adb/xapps_android_auto_role ] && [ ! -L /data/adb/xapps_android_auto_role ] && auto_role_ours=1
caption_role_ours=0
[ -f /data/adb/xapps_live_caption_role ] && [ ! -L /data/adb/xapps_live_caption_role ] && caption_role_ours=1
rm -rf /data/adb/xapps_gpp_sync.lock /data/adb/xapps_gpp_sync.lock.stale.* /data/adb/.xapps_gpp_sync.lock /data/adb/xapps_gpp_gb.*.tmp /data/adb/.xapps-setup.* /data/xapps_fw /data/adb/xapps_freepps.lock.ctl /data/adb/xapps_freepps.lock.ctl.stale.*
rm -f /data/adb/xapps_google_mount_off \
    /data/adb/xapps_live_caption /data/adb/xapps_live_caption.* \
    /data/adb/xapps_live_caption_role /data/adb/xapps_live_caption_role.* \
    /data/adb/xapps_android_auto_role \
    /data/adb/xapps_dsp_off \
    /data/adb/xapps_freepps /data/adb/xapps_freepps.* \
    /data/adb/xapps_adsp_ops.cache /data/adb/xapps_adsp_ops.cache.tmp.* \
    /data/adb/xapps_apk.cert \
    /data/adb/xapps_apk.sha256 \
    /data/adb/xapps_scope_vc /data/adb/xapps_scope_vc.* \
    /data/adb/xapps_gpp_on /data/adb/xapps_gpp_on.* \
    /data/adb/xapps_gpp_app_list /data/adb/xapps_gpp_app_list.* \
    /data/adb/xapps_gpp_stock_list /data/adb/xapps_gpp_stock_list.* \
    /data/adb/xapps_gpp_stock_fp \
    /data/adb/xapps_gpp_extra_pkgs /data/adb/xapps_gpp_extra_pkgs.* \
    /data/adb/xapps_gpp_pm3.* /data/adb/xapps_gpp_games.* \
    /data/adb/xgoogle_granted.dump.* /data/adb/xgoogle_granted.tmp.* /data/adb/xgoogle_granted.wl.* \
    /data/adb/xgoogle_keys_backup.tmp.*

# HyperOS: restore the key choices saved by boot-completed.sh, reset compat flags, and uninstall
# the XApps app. Root managers run uninstall.sh early at boot before am/pm/settings are up, so
# wait for sys.boot_completed in the background.
backup=/data/adb/xgoogle_keys_backup
wallet_backup=/data/adb/xgoogle_double_click_power_key
(
    waited=0
    until [ "$(getprop sys.boot_completed 2>/dev/null)" = 1 ] || [ "$waited" -ge 180 ]; do
        sleep 2
        waited=$((waited + 1))
    done
    # Do not delete backups if boot or package/settings services never became ready.
    [ "$(getprop sys.boot_completed 2>/dev/null)" = 1 ] || exit 0
    pm_waited=0
    until { pm path android > /dev/null 2>&1 && settings get global device_provisioned > /dev/null 2>&1; } || [ "$pm_waited" -ge 30 ]; do
        sleep 2
        pm_waited=$((pm_waited + 1))
    done
    pm path android > /dev/null 2>&1 || exit 0
    sleep 5
    for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
        am compat reset 255038118 "$package" 2>/dev/null
        pm uninstall-system-updates "$package" 2>/dev/null || pm uninstall "$package" 2>/dev/null
        pm enable --user 0 "$package" 2>/dev/null || pm enable "$package" 2>/dev/null
    done
    # Double press: only restore when a backup exists and Wallet is still selected.
    if [ -f "$wallet_backup" ]; then
        cur_wallet=$(settings get system double_click_power_key 2>/dev/null | head -n 1 | tr -d '\r')
        if [ "$cur_wallet" = launch_QAW_wallet ]; then
            value=$(tr -d '\r\n' < "$wallet_backup")
            if [ -z "$value" ] || [ "$value" = null ]; then value=none; fi
            settings put system double_click_power_key "$value" && rm -f "$wallet_backup"
        elif [ -n "$cur_wallet" ]; then
            rm -f "$wallet_backup"
        fi
    fi
    # Restore lockscreen_show_controls if Google Home shortcut saved a previous value.
    saved_controls=$(settings get secure xgoogle_saved_lockscreen_show_controls 2>/dev/null | head -n 1 | tr -d '\r')
    if [ -n "$saved_controls" ] && [ "$saved_controls" != null ]; then
        if [ "$(settings get secure lockscreen_show_controls 2>/dev/null | head -n 1 | tr -d '\r')" = 1 ]; then
            if [ "$saved_controls" = -1 ]; then
                settings delete secure lockscreen_show_controls 2>/dev/null
            else
                settings put secure lockscreen_show_controls "$saved_controls" 2>/dev/null
            fi
        fi
        settings delete secure xgoogle_saved_lockscreen_show_controls 2>/dev/null
    fi
    # Put back the native power-menu choices XGoogle's switch in Settings replaced.
    for key in power_button_long_press key_chord_power_volume_up; do
        saved_value=$(settings get global "xgoogle_saved_$key" 2>/dev/null | head -n 1 | tr -d '\r')
        case "$saved_value" in
            ""|null) continue ;;
            unset) settings delete global "$key" ;;
            *) settings put global "$key" "$saved_value" ;;
        esac
        settings delete global "xgoogle_saved_$key"
    done
    # Heads-up notifications paused for a video that was still playing; the marker is boot:pid:value.
    saved_value=$(settings get global xsecurity_saved_heads_up 2>/dev/null | head -n 1 | tr -d '\r')
    case "$saved_value" in
        *:[0-9])
            settings put global heads_up_notifications_enabled "${saved_value##*:}"
            settings delete global xsecurity_saved_heads_up
            ;;
    esac
    # Remove Android Auto projection role only if boot-completed.sh granted it.
    if [ "$auto_role_ours" = "1" ]; then
        cmd role remove-role-holder --user 0 android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION com.google.android.projection.gearhead 0 2>/dev/null || true
    fi
    # Remove Live Caption audio intelligence role only if XApps granted it.
    if [ "$caption_role_ours" = "1" ]; then
        cmd role remove-role-holder --user 0 android.app.role.SYSTEM_AUDIO_INTELLIGENCE com.google.android.as 0 2>/dev/null || true
    fi
    # Remove only Doze whitelist entries added by XApps.
    if [ -f /data/adb/xapps_doze_added ]; then
        while IFS= read -r pkg || [ -n "$pkg" ]; do
            pkg=$(printf '%s' "$pkg" | tr -d '\r')
            [ -n "$pkg" ] && dumpsys deviceidle whitelist "-$pkg" > /dev/null 2>&1
        done < /data/adb/xapps_doze_added
        rm -f /data/adb/xapps_doze_added
    fi
    backup_restored=true
    if [ -f "$backup" ]; then
        for entry in power:long_press_power_key home:long_press_home_key; do
            value=$(sed -n "s/^${entry%%:*}=//p" "$backup" | head -n 1 | tr -d '\r')
            if [ -z "$value" ] || [ "$value" = null ]; then
                settings delete system "${entry#*:}" || backup_restored=false
            else
                settings put system "${entry#*:}" "$value" || backup_restored=false
            fi
        done
    fi
    [ "$backup_restored" = true ] && rm -f "$backup"
    rm -f /data/adb/xgoogle_nav_off /data/adb/xgoogle_power_off /data/adb/xgoogle_granted
    # User enrollment/model databases are intentionally not erased during uninstall.
    # Removing the module removes the XApps app too.
    pm uninstall io.github.leekin2.xapps
) > /dev/null 2>&1 &
