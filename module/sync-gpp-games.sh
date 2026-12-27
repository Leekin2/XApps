#!/system/bin/sh
# Syncs installed games (Android CATEGORY_GAME + HyperOS Game Turbo + dynamically detected games)
# into Qualcomm's GPP whitelist (/product/etc/displayconfig/gpp_app_list and /system_ext/etc/gpp_app_list)
# Publish files to the module tree. Only the mount backend controls their visibility.
# Optional flags: --no-kill (never restart gppservice live), --boot (boot-time sync),
# --cleanup (remove generated GPP overlays/legacy bind-mounts without touching props).
# Remaining arguments: additional package names to persist and include immediately.

MODDIR=${XAPPS_MODDIR:-${0%/*}}
[ "$MODDIR" = "$0" ] && MODDIR=/data/adb/modules/xapps
ADB_DIR=${XAPPS_ADB_DIR:-/data/adb}
OPT_IN_FLAG=${XAPPS_GPP_OPT_IN:-$ADB_DIR/xapps_gpp_on}

ALLOW_KILL=1
CLEANUP_ONLY=0
while [ $# -gt 0 ]; do
    case "$1" in
        --no-kill) ALLOW_KILL=0; shift ;;
        --boot) shift ;;
        --cleanup) CLEANUP_ONLY=1; shift ;;
        --) shift; break ;;
        -*) shift ;;
        *) break ;;
    esac
done
case "$MODDIR" in
    */modules_update/*) ALLOW_KILL=0 ;;
esac

PROD_LIST=${XAPPS_GPP_PROD_LIST:-/product/etc/displayconfig/gpp_app_list}
SYSEXT_LIST=${XAPPS_GPP_SYSEXT_LIST:-/system_ext/etc/gpp_app_list}
GB_DB=${XAPPS_GPP_GB_DB:-/data/data/com.miui.securitycenter/databases/gamebooster.db}
. "${0%/*}/lib/runtime.sh"
. "${0%/*}/lib/device.sh"
. "${0%/*}/lib/overlay.sh"

LEGACY_LIVE_LIST="$ADB_DIR/xapps_gpp_app_list"
STOCK_BACKUP="$ADB_DIR/xapps_gpp_stock_list"
STOCK_FP="$ADB_DIR/xapps_gpp_stock_fp"
EXTRA_PKGS="$ADB_DIR/xapps_gpp_extra_pkgs"
LOCK_DIR="$ADB_DIR/xapps_gpp_sync.lock"

TMP_LIST="$ADB_DIR/xapps_gpp_app_list.$$.tmp"
TMP_PKGS="$ADB_DIR/xapps_gpp_app_list.$$.pkgs"
TMP_PM3="$ADB_DIR/xapps_gpp_pm3.$$.tmp"
TMP_GAME_PKGS="$ADB_DIR/xapps_gpp_games.$$.tmp"
EXTRA_TMP="$ADB_DIR/xapps_gpp_extra_pkgs.$$.tmp"
STOCK_TMP="$ADB_DIR/xapps_gpp_stock_list.$$.tmp"
TMP_GB_DIR="$ADB_DIR/xapps_gpp_gb.$$.tmp"

LOCK_OWNED=0
cleanup() {
    rm -f "$TMP_LIST" "$TMP_PKGS" "$TMP_PM3" "$TMP_GAME_PKGS" "$EXTRA_TMP" "$STOCK_TMP"
    rm -rf "$TMP_GB_DIR" 2>/dev/null || true
    if [ "$LOCK_OWNED" = "1" ] && [ -d "$LOCK_DIR" ]; then
        owner_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null)
        if [ "$owner_pid" = "$$" ]; then
            rm -rf "$LOCK_DIR" 2>/dev/null || true
        fi
        LOCK_OWNED=0
    fi
}
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM
trap 'cleanup; exit 129' HUP

acquire_lock() {
    i=0
    while [ "$i" -lt 6 ]; do
        if mkdir "$LOCK_DIR" 2>/dev/null; then
            if printf '%s\n' "$$" 2>/dev/null > "$LOCK_DIR/pid.tmp.$$" &&
               mv -f "$LOCK_DIR/pid.tmp.$$" "$LOCK_DIR/pid" 2>/dev/null; then
                LOCK_OWNED=1
                return 0
            fi
            rm -rf "$LOCK_DIR" 2>/dev/null || true
            return 1
        fi
        # If LOCK_DIR does not even exist (e.g. ENOSPC or read-only /data), fail immediately.
        [ -d "$LOCK_DIR" ] || return 1
        old_pid=$(cat "$LOCK_DIR/pid" 2>/dev/null | tr -d '[:space:]')
        stale=0
        case "$old_pid" in
            "")
                [ "$i" -ge 3 ] && stale=1
                ;;
            *[!0-9]*)
                stale=1
                ;;
            *)
                if ! kill -0 "$old_pid" 2>/dev/null ||
                   ! cat "/proc/$old_pid/cmdline" 2>/dev/null | tr '\0' ' ' | grep -Fq 'sync-gpp-games.sh'; then
                    stale=1
                fi
                ;;
        esac
        if [ "$stale" = "1" ]; then
            stale_dir="$LOCK_DIR.stale.$$"
            if mv "$LOCK_DIR" "$stale_dir" 2>/dev/null; then
                rm -rf "$stale_dir" 2>/dev/null || true
                i=$((i + 1))
                continue
            fi
        fi
        sleep 1
        i=$((i + 1))
    done
    return 1
}

cleanup_gpp_state() {
    rm -f "$LEGACY_LIVE_LIST" 2>/dev/null || true
    cleanup_gpp_overlays "$MODDIR"
}

# Explicit opt-in gate (/data/adb/xapps_gpp_on): when disabled or when --cleanup is requested,
# never touch vendor.gpp.* props and never generate gpp_app_list overlays; only clean up.
if [ "$CLEANUP_ONLY" = "1" ] || [ ! -f "$OPT_IN_FLAG" ] || [ -L "$OPT_IN_FLAG" ]; then
    acquire_lock || exit 75
    cleanup_gpp_state
    rm -f "$EXTRA_PKGS" 2>/dev/null || true
    exit 0
fi

if ! has_qualcomm_gpp_service; then
    acquire_lock && cleanup_gpp_state || true
    exit 0
fi

# Reject incompatible games plus all browsers, WebViews, git/dev tools, and system/companion apps
# so non-game packages can never leak into gpp_app_list from any source.
is_excluded_gpp_pkg() {
    _pkg_lc=$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')
    case "$_pkg_lc" in
        ""|android) return 0 ;;
        # Dual-process Vulkan child renderer (:UnityKillsMe) stalls under forced Qualcomm GPP VPP.
        com.mobile.legends) return 0 ;;
        # Platform, OEM, GMS, Microsoft, and WebView packages.
        com.android.*|com.google.android.*|com.miui.*|com.xiaomi.*|com.microsoft.*|cn.nubia.*|*webview*) return 0 ;;
        # Browsers and Chromium/Gecko forks.
        com.chrome.*|org.chromium.*|org.mozilla.*|com.brave.*|com.opera.*|com.vivaldi.*|com.kiwibrowser.*) return 0 ;;
        com.ucmobile|com.ucmobile.*|mark.via|mark.via.*|com.quark.*|com.baidu.*) return 0 ;;
        com.yandex.browser*|com.duckduckgo.*|com.sec.android.app.sbrowser*|com.samsung.android.sbrowser*) return 0 ;;
        org.adblockplus.browser*|com.hsv.freeadblockerbrowser*|org.cromite.*|org.bromite.*|app.vanadium.*) return 0 ;;
        org.torproject.*|net.waterfox.*|com.ecosia.*|com.alohamobile.*|com.cloudmosa.*|com.mx.browser*) return 0 ;;
        com.naver.whale*|com.huawei.browser*|com.heytap.browser*|com.vivo.browser*|com.coloros.browser*) return 0 ;;
        com.tencent.mtt*|com.sogou.mobile.explorer*|com.qihoo.browser*|com.ksmobile.cb*|com.soul.browser*) return 0 ;;
        com.mmbox.xbrowser*|com.xbrowser.*|com.stoutner.privacybrowser*|info.plateaukao.einkbro*) return 0 ;;
        *.browser|*.browser.*) return 0 ;;
        # Developer, git, root/module, messaging, social, and quick-reply companion apps.
        com.github.*|com.gitlab.*|io.github.leekin2.*|io.github.forkmaintainers.*|io.github.vvb2060.*) return 0 ;;
        com.termux|com.termux.*|com.whatsapp|com.whatsapp.*|com.tencent.mm|com.tencent.mobileqq|com.tencent.tim|com.tencent.wework) return 0 ;;
        org.telegram.*|org.thunderdog.challegram*|com.facebook.*|com.instagram.*|com.twitter.*) return 0 ;;
        com.discord|com.discord.*|com.reddit.*|com.slack|com.slack.*|com.coolapk.*) return 0 ;;
        *.smartglass|*.leagueconnect|*.auto.*) return 0 ;;
        *) return 1 ;;
    esac
}

is_verified_game_pkg() {
    _v_pkg="$1"
    [ -n "$_v_pkg" ] || return 1
    if [ -s "$TMP_GAME_PKGS" ] && grep -Fqx "$_v_pkg" "$TMP_GAME_PKGS" 2>/dev/null; then
        return 0
    fi
    _v_dump=$(dumpsys -t 2 package "$_v_pkg" 2>/dev/null | tr -d '\r')
    if [ -z "$_v_dump" ]; then
        _v_dump=$(pm dump "$_v_pkg" 2>/dev/null | tr -d '\r')
    fi
    [ -n "$_v_dump" ] || return 1
    if printf '%s\n' "$_v_dump" | grep -E '^[[:space:]]+(pkgF|f)lags=\[' | head -n 1 | grep -Eq '(^|[[:space:]]|\[)IS_GAME([[:space:]]|\]|$)'; then
        return 0
    fi
    if printf '%s\n' "$_v_dump" | grep -Eq '(^|[[:space:]])(appCategory|category)=0([[:space:]]|$)'; then
        return 0
    fi
    return 1
}

is_xapps_list() {
    [ -f "$1" ] && grep -Fq "Auto-synced by XApps" "$1" 2>/dev/null
}

acquire_lock || exit 75

rm -f "$LEGACY_LIVE_LIST" 2>/dev/null || true

# Enable Qualcomm GPP FRC Surface extension props ONLY when the user opted in AND the stock ROM
# already declares Qualcomm FRC/G-FRC support (e.g. SM8750/SM8850 xuanyuan/piano/canoe).
# Never force create_frc_extension=1 on non-FRC SoCs (e.g. SM8635 / Redmi Turbo 3) where libgui.so
# crashes Chromium/WebView surfaces.
gpp_frc_sup=$(getprop ro.vendor.gpp.frc.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
gpp_gfrc_sup=$(getprop ro.vendor.gpp.gfrc.support 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
if [ "$gpp_frc_sup" = "true" ] || [ "$gpp_gfrc_sup" = "true" ]; then
    [ "$(getprop vendor.gpp.create_frc_extension 2>/dev/null | tr -d '\r')" = "1" ] || set_prop vendor.gpp.create_frc_extension 1
    [ "$(getprop vendor.gpp.dynamic.settings.enable 2>/dev/null | tr -d '\r')" = "1" ] || set_prop vendor.gpp.dynamic.settings.enable 1
fi

# Save stock list before overlay replaces it; refresh after ROM OTA when unpatched.
cur_fp=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
prev_fp=$(cat "$STOCK_FP" 2>/dev/null | tr -d '\r')
if [ ! -f "$STOCK_BACKUP" ] || { [ -n "$cur_fp" ] && [ "$cur_fp" != "$prev_fp" ]; }; then
    {
        if [ -s "$PROD_LIST" ] && ! is_xapps_list "$PROD_LIST"; then
            cat "$PROD_LIST" 2>/dev/null
            printf '\n'
        fi
        if [ -s "$SYSEXT_LIST" ] && ! is_xapps_list "$SYSEXT_LIST"; then
            cat "$SYSEXT_LIST" 2>/dev/null
            printf '\n'
        fi
    } > "$STOCK_TMP"
    if grep -q '[^[:space:]]' "$STOCK_TMP" 2>/dev/null; then
        mv -f "$STOCK_TMP" "$STOCK_BACKUP"
        [ -n "$cur_fp" ] && printf '%s\n' "$cur_fp" > "$STOCK_FP" 2>/dev/null
    else
        rm -f "$STOCK_TMP"
    fi
fi

# Fetch installed third-party packages and Android GameManager games once for validation.
pm list packages -3 2>/dev/null | sed -n 's/^package://p' | tr -d '\r' | sort -u > "$TMP_PM3"
dumpsys -t 5 game 2>/dev/null | tr -d '\r' | sed -n 's/.*package \([A-Za-z][A-Za-z0-9_.]*\).*/\1/p' | sort -u > "$TMP_GAME_PKGS"

# Persist any newly passed package names only if valid, installed as a third-party app, and not excluded.
# Also prune excluded dual-process render games from legacy EXTRA_PKGS files.
if [ $# -gt 0 ] || [ -f "$EXTRA_PKGS" ]; then
    {
        if [ -f "$EXTRA_PKGS" ]; then
            tr -d '\r' < "$EXTRA_PKGS" | while IFS= read -r epkg; do
                [ -n "$epkg" ] || continue
                is_excluded_gpp_pkg "$epkg" && continue
                if [ ! -s "$TMP_PM3" ] || grep -Fqx "$epkg" "$TMP_PM3"; then
                    printf '%s\n' "$epkg"
                fi
            done
        fi
        if [ $# -gt 0 ] && [ -s "$TMP_PM3" ]; then
            for arg in "$@"; do
                case "$arg" in
                    *[!A-Za-z0-9_.]*|"") continue ;;
                    *.*)
                        is_excluded_gpp_pkg "$arg" && continue
                        if printf '%s\n' "$arg" | grep -Eq '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' &&
                           grep -Fqx "$arg" "$TMP_PM3"; then
                            printf '%s\n' "$arg"
                        fi
                        ;;
                esac
            done
        fi
    } | grep -E '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' | sort -u > "$EXTRA_TMP"
    if [ -s "$EXTRA_TMP" ]; then
        mv -f "$EXTRA_TMP" "$EXTRA_PKGS"
    else
        rm -f "$EXTRA_TMP" "$EXTRA_PKGS"
    fi
fi

{
    # 1. Stock Qualcomm/Xiaomi entries (never filtered)
    if [ -f "$STOCK_BACKUP" ]; then
        tr -d '\r' < "$STOCK_BACKUP" | grep -v '^[[:space:]]*#' | sed 's/[[:space:]]*$//'
    elif [ -f "$PROD_LIST" ]; then
        tr -d '\r' < "$PROD_LIST" | grep -v '^[[:space:]]*#' | sed 's/[[:space:]]*$//'
    elif [ -f "$SYSEXT_LIST" ]; then
        tr -d '\r' < "$SYSEXT_LIST" | grep -v '^[[:space:]]*#' | sed 's/[[:space:]]*$//'
    fi

    # 2-4. Non-stock games (filtered to exclude incompatible dual-process render games)
    {
        # 2. All Android CATEGORY_GAME / FLAG_IS_GAME packages from GameManagerService
        if [ -s "$TMP_GAME_PKGS" ]; then
            cat "$TMP_GAME_PKGS"
        fi

        # 3. Third-party apps registered in HyperOS Game Turbo.
        # Prefer sqlite3 with (is_del IS NULL OR is_del = 0) on a snapshot copy so deleted rows,
        # freelist pages, and quickreply_table companion apps never leak into gpp_app_list.
        if [ -f "$GB_DB" ] && [ -s "$TMP_PM3" ]; then
            SQLITE_BIN=""
            if [ "${XAPPS_NO_SQLITE3:-0}" != "1" ]; then
                if [ -n "${XAPPS_SQLITE3_BIN:-}" ] && [ -x "$XAPPS_SQLITE3_BIN" ]; then
                    SQLITE_BIN="$XAPPS_SQLITE3_BIN"
                else
                    for sb in /system/bin/sqlite3 /vendor/bin/sqlite3 /data/adb/ksu/bin/sqlite3 /data/adb/ap/bin/sqlite3; do
                        if [ -x "$sb" ]; then
                            SQLITE_BIN="$sb"
                            break
                        fi
                    done
                    [ -n "$SQLITE_BIN" ] || SQLITE_BIN=$(command -v sqlite3 2>/dev/null || true)
                fi
            fi
            SQLITE_OK=0
            if [ -n "$SQLITE_BIN" ] && mkdir -p "$TMP_GB_DIR" 2>/dev/null &&
               cp -f "$GB_DB" "$TMP_GB_DIR/gamebooster.db" 2>/dev/null; then
                [ -f "$GB_DB-wal" ] && cp -f "$GB_DB-wal" "$TMP_GB_DIR/gamebooster.db-wal" 2>/dev/null || true
                [ -f "$GB_DB-shm" ] && cp -f "$GB_DB-shm" "$TMP_GB_DIR/gamebooster.db-shm" 2>/dev/null || true
                if gb_sql_out=$("$SQLITE_BIN" "$TMP_GB_DIR/gamebooster.db" \
                    "SELECT package_name FROM gamebooster_table WHERE package_name IS NOT NULL AND package_name != '' AND package_name != 'none' AND (is_del IS NULL OR is_del = 0) AND (pop_game IS NULL OR pop_game = '');" \
                    2>/dev/null); then
                    SQLITE_OK=1
                    printf '%s\n' "$gb_sql_out" | tr -d '\r' | grep -Fxf "$TMP_PM3" 2>/dev/null | sort -u
                fi
                rm -rf "$TMP_GB_DIR" 2>/dev/null || true
            fi
            if [ "$SQLITE_OK" != "1" ]; then
                # Safe raw binary fallback when sqlite3 is absent: scan main DB file only (skip WAL churn),
                # reject every excluded browser/WebView/tool/companion package, and require Android game
                # category/flag verification (dumpsys game or IS_GAME / category=0) so non-game apps in
                # quickreply_table or freelist pages can never leak into gpp_app_list.
                AWK_BIN=""
                if [ -n "$BB" ] && "$BB" awk 'BEGIN { exit 0 }' > /dev/null 2>&1; then
                    AWK_BIN="$BB awk"
                fi
                [ -n "$AWK_BIN" ] || AWK_BIN=$(command -v awk 2>/dev/null || true)
                probe_count=0
                {
                    if [ -n "$AWK_BIN" ]; then
                        cat "$GB_DB" 2>/dev/null | tr -cs 'A-Za-z0-9._' '\n' | tr -d '\r' | grep -F '.' | $AWK_BIN '
                            NR==FNR { pkgs[++n]=$0; next }
                            {
                                t=$0
                                for (i=1; i<=n; i++) {
                                    if (i in seen) continue
                                    p=pkgs[i]
                                    idx=index(t, p)
                                    if (idx >= 1 && idx <= 3) {
                                        prev = (idx > 1) ? substr(t, idx - 1, 1) : ""
                                        after = substr(t, idx + length(p), 1)
                                        if ((prev == "" || prev !~ /[a-z.]/) && (after == "" || after !~ /[a-z0-9_.]/)) {
                                            seen[i]=1
                                            print p
                                        }
                                    }
                                }
                            }
                        ' "$TMP_PM3" - | sort -u
                    else
                        cat "$GB_DB" 2>/dev/null | tr -cs 'A-Za-z0-9._' '\n' | tr -d '\r' | grep -F '.' | grep -Fof "$TMP_PM3" | sort -u
                    fi
                } | while IFS= read -r raw_pkg; do
                    [ -n "$raw_pkg" ] || continue
                    is_excluded_gpp_pkg "$raw_pkg" && continue
                    if [ -s "$TMP_GAME_PKGS" ] && grep -Fqx "$raw_pkg" "$TMP_GAME_PKGS" 2>/dev/null; then
                        printf '%s\n' "$raw_pkg"
                        continue
                    fi
                    if [ "$probe_count" -lt 24 ]; then
                        probe_count=$((probe_count + 1))
                        if is_verified_game_pkg "$raw_pkg"; then
                            printf '%s\n' "$raw_pkg"
                        fi
                    fi
                done
            fi
        fi

        # 4. Extra packages added dynamically on install or launch (pruned to installed apps when available)
        if [ -f "$EXTRA_PKGS" ]; then
            if [ -s "$TMP_PM3" ]; then
                tr -d '\r' < "$EXTRA_PKGS" | grep -Fxf "$TMP_PM3" 2>/dev/null || true
            else
                tr -d '\r' < "$EXTRA_PKGS"
            fi
        fi
    } | while IFS= read -r cand_pkg; do
        [ -n "$cand_pkg" ] || continue
        is_excluded_gpp_pkg "$cand_pkg" && continue
        printf '%s\n' "$cand_pkg"
    done
} | tr -d '\r' | grep -E '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' | sort -u > "$TMP_PKGS"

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

CHANGED=0
sync_overlay_copy() {
    [ -f "$1" ] || return 0
    if publish_overlay "$MODDIR" "$2" "$TMP_LIST" "$1" && [ "$OVERLAY_CHANGED" = 1 ]; then
        CHANGED=1
    fi
}
sync_overlay_copy "$PROD_LIST" product/etc/displayconfig/gpp_app_list
sync_overlay_copy "$SYSEXT_LIST" system_ext/etc/gpp_app_list
rm -f "$TMP_LIST"

is_game_active() {
    gb_on=$(settings get secure gb_boosting 2>/dev/null | tr -d '\r[:space:]')
    [ "$gb_on" = "1" ] && return 0
    frc_en=$(getprop vendor.gpp.frc.enable 2>/dev/null | tr -d '\r[:space:]')
    case "$frc_en" in
        0x22|0X22) return 0 ;;
    esac
    return 1
}

# Restart gppservice only when the list actually changed, --no-kill was not requested,
# and no game / active VPP session is currently running in foreground.
if [ "$CHANGED" = "1" ] && [ "$ALLOW_KILL" = "1" ] && ! is_game_active; then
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
