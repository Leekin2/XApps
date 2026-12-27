#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
# The XApps app, when installing it while flashing was not possible (e.g. flashed from recovery).
apk_file=""
if [ -f "$MODDIR/xapps.apk" ]; then
    apk_file="$MODDIR/xapps.apk"
elif [ -f "$MODDIR/XApps.apk" ]; then
    apk_file="$MODDIR/XApps.apk"
fi
if [ -n "$apk_file" ]; then
    (
        until [ "$(getprop sys.boot_completed 2>/dev/null)" = 1 ]; do sleep 2; done
        pm_wait=0
        until pm path android > /dev/null 2>&1 || [ "$pm_wait" -ge 30 ]; do
            sleep 2
            pm_wait=$((pm_wait + 1))
        done
        . "$MODDIR/lib/runtime.sh"
        . "$MODDIR/lib/device.sh"
        . "$MODDIR/common.sh"
        # Wait for user 0 CE storage unlock before running xapps_setup so old app shared_prefs
        # are readable and never lost when retiring old modules after a recovery flash.
        until user0_unlocked; do
            sleep 3
        done
        sleep 5
        xapps_setup "$apk_file" > "$MODDIR/setup.log" 2>&1 && rm -f "$MODDIR/xapps.apk" "$MODDIR/XApps.apk"
    ) &
fi
# KernelSU and APatch run boot-completed.sh themselves; Magisk only runs service.sh.
if [ "$KSU" = true ] || [ "$APATCH" = true ]; then
    exit 0
fi
until [ "$(getprop sys.boot_completed 2>/dev/null)" = 1 ]; do sleep 2; done
exec /system/bin/sh "$MODDIR/boot-completed.sh"
