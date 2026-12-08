#!/system/bin/sh
# Unmount any live bind-mounted GPP lists and remove module state/cache files immediately.
for target in /product/etc/displayconfig/gpp_app_list /system_ext/etc/gpp_app_list; do
    if grep -Fq " $target " /proc/mounts 2>/dev/null; then
        umount "$target" 2>/dev/null || umount -l "$target" 2>/dev/null
    fi
done
rm -rf /data/adb/xapps_gpp_sync.lock /data/adb/.xapps_gpp_sync.lock /data/adb/.xapps-setup.* /data/xapps_fw
rm -f /data/adb/xapps_google_mount_off \
    /data/adb/xapps_dsp_off \
    /data/adb/xapps_adsp_ops.cache \
    /data/adb/xapps_apk.cert \
    /data/adb/xapps_apk.sha256 \
    /data/adb/xapps_gpp_app_list /data/adb/xapps_gpp_app_list.* \
    /data/adb/xapps_gpp_stock_list /data/adb/xapps_gpp_stock_list.* \
    /data/adb/xapps_gpp_stock_fp \
    /data/adb/xapps_gpp_extra_pkgs /data/adb/xapps_gpp_extra_pkgs.* \
    /data/adb/xapps_gpp_pm3.*

# HyperOS: restore the key choices saved by boot-completed.sh, reset compat flags, and uninstall
# the XApps app. Root managers run uninstall.sh early at boot before am/pm/settings are up, so
# wait for sys.boot_completed in the background.
backup=/data/adb/xgoogle_keys_backup
wallet_backup=/data/adb/xgoogle_double_click_power_key
(
    waited=0
    until [ "$(getprop sys.boot_completed)" = 1 ] || [ "$waited" -ge 180 ]; do
        sleep 2
        waited=$((waited + 1))
    done
    # Do not delete backups if boot or package/settings services never became ready.
    [ "$(getprop sys.boot_completed)" = 1 ] || exit 0
    pm_waited=0
    until pm path android > /dev/null 2>&1 || [ "$pm_waited" -ge 30 ]; do
        sleep 2
        pm_waited=$((pm_waited + 1))
    done
    pm path android > /dev/null 2>&1 || exit 0
    sleep 5
    for package in com.android.hotwordenrollment.xgoogle com.android.hotwordenrollment.okgoogle; do
        am compat reset 255038118 "$package"
        pm uninstall-system-updates "$package" 2>/dev/null || pm uninstall "$package" 2>/dev/null
        pm enable "$package" 2>/dev/null
    done
    # Double press: only restore when a backup exists and Wallet is still selected.
    if [ -f "$wallet_backup" ]; then
        cur_wallet=$(settings get system double_click_power_key 2>/dev/null)
        if [ "$cur_wallet" = launch_QAW_wallet ]; then
            value=$(tr -d '\r\n' < "$wallet_backup")
            if [ -z "$value" ] || [ "$value" = null ]; then value=none; fi
            settings put system double_click_power_key "$value" && rm -f "$wallet_backup"
        elif [ -n "$cur_wallet" ]; then
            rm -f "$wallet_backup"
        fi
    fi
    # Restore lockscreen_show_controls if Google Home shortcut saved a previous value.
    saved_controls=$(settings get secure xgoogle_saved_lockscreen_show_controls 2>/dev/null)
    if [ -n "$saved_controls" ] && [ "$saved_controls" != null ]; then
        if [ "$(settings get secure lockscreen_show_controls 2>/dev/null)" = 1 ]; then
            if [ "$saved_controls" = -1 ]; then
                settings delete secure lockscreen_show_controls 2>/dev/null
            else
                settings put secure lockscreen_show_controls "$saved_controls" 2>/dev/null
            fi
        fi
        settings delete secure xgoogle_saved_lockscreen_show_controls 2>/dev/null
    fi
    # Remove Android Auto projection role added by boot-completed.sh.
    cmd role remove-role-holder --user 0 android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION com.google.android.projection.gearhead 0 2>/dev/null || true
    # Remove only Doze whitelist entries added by XApps.
    if [ -f /data/adb/xapps_doze_added ]; then
        while IFS= read -r pkg; do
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
