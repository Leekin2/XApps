#!/system/bin/sh
# Syncs installed games (Android CATEGORY_GAME + HyperOS Game Turbo + dynamically detected games)
# into Qualcomm's GPP whitelist (/product/etc/displayconfig/gpp_app_list and /system_ext/etc/gpp_app_list)
# via the module's native system/ overlay tree (mounted cleanly by KernelSU/Magisk/metamodule with
# full SUS_MOUNT / umount hiding — zero runtime bind-mounts in /proc/self/mountinfo).
# Optional arguments: additional package names to persist and include immediately.

MODDIR=${XAPPS_MODDIR:-${0%/*}}
[ "$MODDIR" = "$0" ] && MODDIR=/data/adb/modules/xapps

PROD_LIST=/product/etc/displayconfig/gpp_app_list
SYSEXT_LIST=/system_ext/etc/gpp_app_list

LEGACY_LIVE_LIST=/data/adb/xapps_gpp_app_list
STOCK_BACKUP=/data/adb/xapps_gpp_stock_list
STOCK_FP=/data/adb/xapps_gpp_stock_fp
EXTRA_PKGS=/data/adb/xapps_gpp_extra_pkgs
LOCK_DIR=/data/adb/xapps_gpp_sync.lock

# Skip all work on non-GPP devices (e.g. MediaTek or Snapdragon without Qualcomm GPP).
if [ ! -f "$PROD_LIST" ] && [ ! -f "$SYSEXT_LIST" ] && [ ! -x /system_ext/bin/gppservice ] &&
   [ "$(getprop ro.vendor.display.gppservice.support)" != "true" ] &&
   [ "$(getprop ro.vendor.gpp.frc.support)" != "true" ]; then
    exit 0
fi

TMP_LIST="/data/adb/xapps_gpp_app_list.$$.tmp"
TMP_PKGS="/data/adb/xapps_gpp_app_list.$$.pkgs"
TMP_PM3="/data/adb/xapps_gpp_pm3.$$.tmp"
EXTRA_TMP="/data/adb/xapps_gpp_extra_pkgs.$$.tmp"
STOCK_TMP="/data/adb/xapps_gpp_stock_list.$$.tmp"

find_resetprop() {
    for rp in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop /sbin/resetprop /debug_ramdisk/resetprop; do
        [ -x "$rp" ] && { printf '%s\n' "$rp"; return 0; }
    done
    command -v resetprop 2>/dev/null
}

LOCK_OWNED=0
cleanup() {
    rm -f "$TMP_LIST" "$TMP_PKGS" "$TMP_PM3" "$EXTRA_TMP" "$STOCK_TMP"
    if [ "$LOCK_OWNED" = "1" ] && [ -d "$LOCK_DIR" ]; then
        owner_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null)
        if [ "$owner_pid" = "$$" ]; then
            rm -rf "$LOCK_DIR" 2>/dev/null || true
        fi
    fi
}
trap cleanup EXIT INT TERM HUP

acquire_lock() {
    i=0
    while [ "$i" -lt 6 ]; do
        if mkdir "$LOCK_DIR" 2>/dev/null; then
            if printf '%s\n' "$$" > "$LOCK_DIR/pid.tmp.$$" 2>/dev/null &&
               mv -f "$LOCK_DIR/pid.tmp.$$" "$LOCK_DIR/pid" 2>/dev/null; then
                LOCK_OWNED=1
                return 0
            fi
            rm -rf "$LOCK_DIR" 2>/dev/null || true
            return 1
        fi
        # If LOCK_DIR does not even exist (e.g. ENOSPC or read-only /data), fail immediately.
        [ -d "$LOCK_DIR" ] || return 1
        old_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null)
        stale=0
        if [ -n "$old_pid" ]; then
            if ! kill -0 "$old_pid" 2>/dev/null ||
               ! tr '\0' ' ' < "/proc/$old_pid/cmdline" 2>/dev/null | grep -Fq 'sync-gpp-games.sh'; then
                stale=1
            fi
        elif [ "$i" -ge 3 ]; then
            stale=1
        fi
        if [ "$stale" = "1" ]; then
            stale_dir="$LOCK_DIR.stale.$$"
            if mv "$LOCK_DIR" "$stale_dir" 2>/dev/null; then
                rm -rf "$stale_dir" 2>/dev/null || true
                continue
            fi
        fi
        sleep 1
        i=$((i + 1))
    done
    return 1
}

is_xapps_list() {
    [ -f "$1" ] && grep -Fq "Auto-synced by XApps" "$1" 2>/dev/null
}

acquire_lock || exit 75

# Clean up any legacy manual bind-mounts left by earlier builds so /proc/self/mountinfo stays clean.
for legacy_tgt in "$PROD_LIST" "$SYSEXT_LIST"; do
    if grep -Fq " $legacy_tgt " /proc/self/mountinfo 2>/dev/null &&
       grep -F " $legacy_tgt " /proc/self/mountinfo 2>/dev/null | grep -Fq "xapps_gpp_app_list"; then
        umount -l "$legacy_tgt" 2>/dev/null || true
    fi
done
rm -f "$LEGACY_LIVE_LIST" 2>/dev/null || true

# Enable Qualcomm GPP Surface extension props immediately on GPP devices.
RESETPROP=$(find_resetprop)
if [ -n "$RESETPROP" ]; then
    [ "$(getprop vendor.gpp.create_frc_extension)" = "1" ] || "$RESETPROP" vendor.gpp.create_frc_extension 1
    [ "$(getprop vendor.gpp.dynamic.settings.enable)" = "1" ] || "$RESETPROP" vendor.gpp.dynamic.settings.enable 1
fi

# Save stock list before overlay replaces it; refresh after ROM OTA when unpatched.
cur_fp=$(getprop ro.build.fingerprint 2>/dev/null)
prev_fp=$(cat "$STOCK_FP" 2>/dev/null)
if [ ! -f "$STOCK_BACKUP" ] || { [ -n "$cur_fp" ] && [ "$cur_fp" != "$prev_fp" ]; }; then
    {
        if [ -f "$PROD_LIST" ] && ! is_xapps_list "$PROD_LIST"; then
            cat "$PROD_LIST" 2>/dev/null
            printf '\n'
        fi
        if [ -f "$SYSEXT_LIST" ] && ! is_xapps_list "$SYSEXT_LIST"; then
            cat "$SYSEXT_LIST" 2>/dev/null
            printf '\n'
        fi
    } > "$STOCK_TMP"
    if [ -s "$STOCK_TMP" ]; then
        mv -f "$STOCK_TMP" "$STOCK_BACKUP"
        [ -n "$cur_fp" ] && printf '%s\n' "$cur_fp" > "$STOCK_FP" 2>/dev/null
    else
        rm -f "$STOCK_TMP"
    fi
fi

# Fetch installed third-party packages once for validation and Game Turbo DB matching.
pm list packages -3 2>/dev/null | sed -n 's/^package://p' | tr -d '\r' | sort -u > "$TMP_PM3"

# Persist any newly passed package names only if valid AND installed as a third-party app.
if [ $# -gt 0 ] && [ -s "$TMP_PM3" ]; then
    {
        [ -f "$EXTRA_PKGS" ] && cat "$EXTRA_PKGS"
        for arg in "$@"; do
            case "$arg" in
                *[!A-Za-z0-9_.]*|"") continue ;;
                *.*)
                    if printf '%s\n' "$arg" | grep -Eq '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' &&
                       grep -Fqx "$arg" "$TMP_PM3"; then
                        printf '%s\n' "$arg"
                    fi
                    ;;
            esac
        done
    } | grep -E '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' | sort -u > "$EXTRA_TMP"
    if [ -s "$EXTRA_TMP" ]; then
        mv -f "$EXTRA_TMP" "$EXTRA_PKGS"
    else
        rm -f "$EXTRA_TMP"
    fi
fi

{
    # 1. Stock Qualcomm/Xiaomi entries
    if [ -f "$STOCK_BACKUP" ]; then
        grep -v '^[[:space:]]*#' "$STOCK_BACKUP" | sed 's/[[:space:]]*$//'
    elif [ -f "$PROD_LIST" ]; then
        grep -v '^[[:space:]]*#' "$PROD_LIST" | sed 's/[[:space:]]*$//'
    fi

    # 2. All Android CATEGORY_GAME / FLAG_IS_GAME packages from GameManagerService
    dumpsys -t 5 game 2>/dev/null | sed -n 's/.*package \([A-Za-z][A-Za-z0-9_.]*\).*/\1/p'

    # 3. Third-party apps registered in HyperOS Game Turbo (single-pass DB + WAL match).
    # In SQLite record pages, 1-2 printable header bytes can precede package_name and the adjacent
    # app_name column (typically starting with an uppercase letter) can immediately follow it
    # (e.g. "com.mobile.legendsMobile"). Require non-package boundaries around the match so
    # all Game Turbo games are matched while prefix false positives (com.foo vs com.foo.bar) are rejected.
    GB_DB=/data/data/com.miui.securitycenter/databases/gamebooster.db
    if [ -f "$GB_DB" ] && [ -s "$TMP_PM3" ]; then
        AWK_BIN=""
        for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
            [ -x "$bb" ] && { AWK_BIN="$bb awk"; break; }
        done
        [ -n "$AWK_BIN" ] || AWK_BIN=$(command -v awk 2>/dev/null || true)
        if [ -n "$AWK_BIN" ]; then
            {
                cat "$GB_DB" 2>/dev/null
                [ -f "$GB_DB-wal" ] && cat "$GB_DB-wal" 2>/dev/null
            } | tr -cs 'A-Za-z0-9._' '\n' | grep -F '.' | $AWK_BIN '
                NR==FNR { pkgs[++n]=$0; next }
                {
                    t=$0
                    for (i=1; i<=n; i++) {
                        p=pkgs[i]
                        idx=index(t, p)
                        if (idx >= 1 && idx <= 3) {
                            prev = (idx > 1) ? substr(t, idx - 1, 1) : ""
                            after = substr(t, idx + length(p), 1)
                            if ((prev == "" || prev !~ /[a-z.]/) && (after == "" || after !~ /[a-z0-9_.]/)) {
                                print p
                            }
                        }
                    }
                }
            ' "$TMP_PM3" - | sort -u
        else
            {
                cat "$GB_DB" 2>/dev/null
                [ -f "$GB_DB-wal" ] && cat "$GB_DB-wal" 2>/dev/null
            } | tr -cs 'A-Za-z0-9._' '\n' | grep -F '.' | grep -Fof "$TMP_PM3" | sort -u
        fi
    fi

    # 4. Extra packages added dynamically on install or launch (pruned to installed apps when available)
    if [ -f "$EXTRA_PKGS" ]; then
        if [ -s "$TMP_PM3" ]; then
            grep -Fxf "$TMP_PM3" "$EXTRA_PKGS" 2>/dev/null || true
        else
            cat "$EXTRA_PKGS"
        fi
    fi
} | grep -E '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' | sort -u > "$TMP_PKGS"

if ! {
    printf '#!\n'
    printf '# Auto-synced by XApps for Qualcomm GPP G-FRC+ & Super Resolution\n'
    printf '# game package name, there must be no extra spaces at the end of each line\n\n'
    cat "$TMP_PKGS"
} > "$TMP_LIST" || [ ! -s "$TMP_LIST" ]; then
    rm -f "$TMP_PKGS" "$TMP_LIST"
    exit 1
fi
rm -f "$TMP_PKGS"

# Update the module's system/ overlay copies atomically via tmp+mv so ENOSPC never truncates
# existing files. KernelSU/Magisk mounts them natively on boot with full SUS_MOUNT / umount
# hiding; never create runtime bind-mounts that leak into /proc/self/mountinfo.
CHANGED=0
sync_overlay_copy() {
    target="$1"
    [ -f "$target" ] || return 0
    rel=${target#/}
    ov="$MODDIR/system/$rel"
    ov_dir=${ov%/*}
    mkdir -p "$ov_dir" 2>/dev/null || return 0
    chown 0:0 "$ov_dir" 2>/dev/null || true
    chmod 0755 "$ov_dir" 2>/dev/null || true
    ctx=$(/system/bin/ls -dZ "$target" 2>/dev/null || ls -dZ "$target" 2>/dev/null)
    ctx=${ctx%% *}
    case "$ctx" in
        u:object_r:*:s0*) ;;
        *) ctx="u:object_r:system_file:s0" ;;
    esac
    if [ ! -f "$ov" ] || ! cmp -s "$TMP_LIST" "$ov" 2>/dev/null; then
        ov_tmp="$ov.$$.tmp"
        if cp -f "$TMP_LIST" "$ov_tmp" 2>/dev/null &&
           { chown 0:0 "$ov_tmp" 2>/dev/null || true; } &&
           chmod 644 "$ov_tmp" 2>/dev/null &&
           { chcon "$ctx" "$ov_tmp" 2>/dev/null || true; } &&
           mv -f "$ov_tmp" "$ov" 2>/dev/null; then
            CHANGED=1
        else
            rm -f "$ov_tmp" 2>/dev/null || true
            return 0
        fi
    fi
    if grep -F " $target " /proc/self/mountinfo 2>/dev/null | grep -Fq "/xapps/"; then
        umount -l "$target" 2>/dev/null || true
    fi
}
sync_overlay_copy "$PROD_LIST"
sync_overlay_copy "$SYSEXT_LIST"
rm -f "$TMP_LIST"

# Restart gppservice only when the list actually changed so it reloads loadWhitelistApps().
if [ "$CHANGED" = "1" ]; then
    pids=$(pidof gppservice 2>/dev/null)
    if [ -n "$pids" ]; then
        for p in $pids; do
            kill "$p" 2>/dev/null || true
        done
    else
        killall gppservice 2>/dev/null || true
    fi
fi
exit 0
