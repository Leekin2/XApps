#!/system/bin/sh
# XApps FreePPS runtime controller (status | enable | disable | boot).
# Pure POSIX sh, strict LF, zero Unicode emojis, safe for Magisk/KernelSU/APatch.

MODDIR=${XAPPS_FREEPPS_MODDIR:-${0%/*}}
[ "$MODDIR" = "$0" ] && MODDIR=.

STATE_FILE=${XAPPS_FREEPPS_STATE_FILE:-/data/adb/xapps_freepps}
PID_FILE=${XAPPS_FREEPPS_PID_FILE:-/data/adb/xapps_freepps.pid}
LOCK_FILE=${XAPPS_FREEPPS_LOCK_FILE:-/data/adb/xapps_freepps.lock}
CTL_LOCK_DIR=${XAPPS_FREEPPS_CTL_LOCK:-${LOCK_FILE}.ctl}
BIN_PATH=${XAPPS_FREEPPS_BIN:-$MODDIR/bin/xapps-freepps}

QCOM_NODE=${XAPPS_FREEPPS_QCOM_NODE:-/sys/class/qcom-battery/pd_verifed}
MTK_NODE=${XAPPS_FREEPPS_MTK_NODE:-/sys/class/Charging_Adapter/pd_adapter/usbpd_verifed}
BAT_STATUS=${XAPPS_FREEPPS_BAT_STATUS:-/sys/class/power_supply/battery/status}

STANDALONE_DIR=${XAPPS_FREEPPS_STANDALONE_DIR:-/data/adb/modules/FreePPS}
PROC_ROOT=${XAPPS_FREEPPS_PROC_ROOT:-/proc}

# Discover alternate kernel sysfs spellings only when caller did not override node paths.
if [ -z "${XAPPS_FREEPPS_QCOM_NODE:-}" ] && [ ! -e "$QCOM_NODE" ]; then
    for _q_cand in /sys/class/qcom-battery/pd_verified \
                   /sys/class/power_supply/usb/pd_verifed \
                   /sys/class/power_supply/usb/pd_verified \
                   /sys/class/xiaomi-battery/pd_verifed; do
        if [ -e "$_q_cand" ]; then
            QCOM_NODE="$_q_cand"
            break
        fi
    done
fi
if [ -z "${XAPPS_FREEPPS_MTK_NODE:-}" ] && [ ! -e "$MTK_NODE" ]; then
    if [ -e /sys/class/Charging_Adapter/pd_adapter/usbpd_verified ]; then
        MTK_NODE=/sys/class/Charging_Adapter/pd_adapter/usbpd_verified
    fi
fi

SLEEP_FRAC=""
CTL_LOCK_HELD=0

is_uint() {
    case "$1" in
        ""|*[!0-9]*) return 1 ;;
        *) return 0 ;;
    esac
}

sleep_short() {
    if [ "$SLEEP_FRAC" = "1" ]; then
        sleep 0.05 2>/dev/null || sleep 0.1 2>/dev/null || { SLEEP_FRAC=0; sleep 1 2>/dev/null; }
        return 0
    elif [ "$SLEEP_FRAC" = "0" ]; then
        sleep 1 2>/dev/null
        return 0
    fi
    if sleep 0.05 2>/dev/null; then
        SLEEP_FRAC=1
    elif sleep 0.1 2>/dev/null; then
        SLEEP_FRAC=1
    else
        SLEEP_FRAC=0
        sleep 1 2>/dev/null
    fi
}

run_pidof() {
    name="$1"
    if [ -n "${XAPPS_FREEPPS_PIDOF_BIN:-}" ]; then
        "$XAPPS_FREEPPS_PIDOF_BIN" "$name" 2>/dev/null
        return $?
    fi
    if command -v pidof > /dev/null 2>&1; then
        pidof "$name" 2>/dev/null
        return $?
    fi
    for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
        if [ -x "$bb" ]; then
            "$bb" pidof "$name" 2>/dev/null
            return $?
        fi
    done
    return 127
}

ps_list_pids() {
    pat="$1"
    _ps_out=""
    if command -v ps > /dev/null 2>&1; then
        _ps_out=$(ps -A -o pid=,args= 2>/dev/null) || _ps_out=""
        if [ -z "$_ps_out" ]; then
            _ps_out=$(ps -o pid,args 2>/dev/null) || _ps_out=""
        fi
        if [ -z "$_ps_out" ]; then
            _ps_out=$(ps w 2>/dev/null || ps 2>/dev/null) || _ps_out=""
        fi
    fi
    if [ -z "$_ps_out" ]; then
        for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
            if [ -x "$bb" ]; then
                _ps_out=$("$bb" ps -o pid,args 2>/dev/null || "$bb" ps w 2>/dev/null || "$bb" ps 2>/dev/null) || _ps_out=""
                [ -n "$_ps_out" ] && break
            fi
        done
    fi
    [ -n "$_ps_out" ] || return 0
    printf '%s\n' "$_ps_out" | sed -n "/$pat/s/^[[:space:]]*\([0-9][0-9]*\).*/\1/p"
}

# toybox tr spins forever when read() fails (process gone, sysfs error); cat stops, so it does the reading.
read_trimmed() {
    [ -n "$1" ] && [ ! -L "$1" ] && [ -r "$1" ] || return 1
    cat "$1" 2>/dev/null | tr -d '\r\n[:space:]' 2>/dev/null
}

read_state_flag() {
    val=$(read_trimmed "$STATE_FILE" 2>/dev/null) || val="0"
    if [ "$val" = "1" ]; then
        printf '1\n'
    else
        printf '0\n'
    fi
}

write_state_atomic() {
    val="$1"
    [ ! -L "$STATE_FILE" ] || return 1
    parent=${STATE_FILE%/*}
    if [ -n "$parent" ] && [ "$parent" != "$STATE_FILE" ]; then
        [ ! -L "$parent" ] || return 1
        mkdir -p "$parent" 2>/dev/null || return 1
    fi
    tmp="$STATE_FILE.$$.tmp"
    [ ! -L "$tmp" ] || return 1
    rm -f "$tmp" 2>/dev/null || true
    if { printf '%s\n' "$val" 2>/dev/null > "$tmp"; } 2>/dev/null &&
       [ ! -L "$tmp" ] &&
       chmod 0600 "$tmp" 2>/dev/null &&
       mv -f "$tmp" "$STATE_FILE" 2>/dev/null; then
        return 0
    fi
    rm -f "$tmp" 2>/dev/null || true
    return 1
}

release_ctl_lock() {
    if [ "$CTL_LOCK_HELD" = "1" ]; then
        CTL_LOCK_HELD=0
        rm -rf "$CTL_LOCK_DIR" 2>/dev/null || true
    fi
}

# Fails when the stale lock cannot be moved away, so the caller waits instead of spinning on it.
drop_stale_ctl_lock() {
    mv "$CTL_LOCK_DIR" "${CTL_LOCK_DIR}.stale.$$" 2>/dev/null || return 1
    rm -rf "${CTL_LOCK_DIR}.stale.$$" 2>/dev/null
    return 0
}

acquire_ctl_lock() {
    [ ! -L "$CTL_LOCK_DIR" ] || return 1
    parent=${CTL_LOCK_DIR%/*}
    if [ -n "$parent" ] && [ "$parent" != "$CTL_LOCK_DIR" ]; then
        [ ! -L "$parent" ] || return 1
        mkdir -p "$parent" 2>/dev/null || return 1
    fi
    wait_i=0
    max_wait=40
    while [ "$wait_i" -lt "$max_wait" ]; do
        if mkdir "$CTL_LOCK_DIR" 2>/dev/null; then
            CTL_LOCK_HELD=1
            { printf '%s\n' "$$" 2>/dev/null > "$CTL_LOCK_DIR/pid"; } 2>/dev/null || true
            trap 'release_ctl_lock' EXIT HUP INT TERM
            return 0
        fi
        # Reclaim stale lock if recorded holder PID is gone (or lock dir has no pid after 10 ticks).
        if [ -f "$CTL_LOCK_DIR/pid" ] && [ ! -L "$CTL_LOCK_DIR/pid" ]; then
            holder=$(read_trimmed "$CTL_LOCK_DIR/pid" 2>/dev/null) || holder=""
            if is_uint "$holder" && ! kill -0 "$holder" 2>/dev/null; then
                drop_stale_ctl_lock && continue
            fi
        elif [ "$wait_i" -ge 10 ] && [ -d "$CTL_LOCK_DIR" ] && [ ! -f "$CTL_LOCK_DIR/pid" ]; then
            drop_stale_ctl_lock && continue
        fi
        sleep_short
        [ "$SLEEP_FRAC" = "0" ] && max_wait=3
        wait_i=$((wait_i + 1))
    done
    return 1
}

detect_nodes() {
    HAS_QCOM=0
    HAS_MTK=0
    [ -e "$QCOM_NODE" ] && HAS_QCOM=1
    [ -e "$MTK_NODE" ] && HAS_MTK=1
    if [ "$HAS_QCOM" = "1" ] && [ "$HAS_MTK" = "1" ]; then
        NODE_TAG="both"
    elif [ "$HAS_QCOM" = "1" ]; then
        NODE_TAG="qcom"
    elif [ "$HAS_MTK" = "1" ]; then
        NODE_TAG="mtk"
    else
        NODE_TAG="none"
    fi
}

read_pd_value() {
    if [ "$HAS_QCOM" = "1" ] && [ "$HAS_MTK" = "1" ]; then
        vq=$(read_trimmed "$QCOM_NODE" 2>/dev/null) || vq=""
        vm=$(read_trimmed "$MTK_NODE" 2>/dev/null) || vm=""
        if [ "$vq" = "1" ] && [ "$vm" = "1" ]; then
            printf '1\n'
        elif [ "$vq" = "0" ] || [ "$vm" = "0" ]; then
            printf '0\n'
        elif [ -n "$vq" ]; then
            printf '%s\n' "$vq"
        elif [ -n "$vm" ]; then
            printf '%s\n' "$vm"
        else
            printf 'na\n'
        fi
        return 0
    fi
    if [ "$HAS_QCOM" = "1" ]; then
        v=$(read_trimmed "$QCOM_NODE" 2>/dev/null) || v=""
        [ -n "$v" ] && { printf '%s\n' "$v"; return 0; }
    fi
    if [ "$HAS_MTK" = "1" ]; then
        v=$(read_trimmed "$MTK_NODE" 2>/dev/null) || v=""
        [ -n "$v" ] && { printf '%s\n' "$v"; return 0; }
    fi
    printf 'na\n'
}

proc_argv0() {
    p="$1"
    [ -r "$PROC_ROOT/$p/cmdline" ] || return 1
    cat "$PROC_ROOT/$p/cmdline" 2>/dev/null | tr '\0' '\n' 2>/dev/null | head -n 1
}

pid_alive() {
    p="$1"
    is_uint "$p" || return 1
    if [ "$PROC_ROOT" != "/proc" ]; then
        [ -d "$PROC_ROOT/$p" ]
        return $?
    fi
    kill -0 "$p" 2>/dev/null
}

is_xapps_freepps_pid() {
    p="$1"
    pid_alive "$p" || return 1
    arg0=$(proc_argv0 "$p") || return 1
    case "$arg0" in
        xapps-freepps|*/xapps-freepps) return 0 ;;
        *) return 1 ;;
    esac
}

is_standalone_freepps_pid() {
    p="$1"
    pid_alive "$p" || return 1
    arg0=$(proc_argv0 "$p") || return 1
    case "$arg0" in
        FreePPS|*/FreePPS) return 0 ;;
        *) return 1 ;;
    esac
}

list_xapps_pids() {
    found=""
    if [ -f "$PID_FILE" ] && [ ! -L "$PID_FILE" ]; then
        cand=$(read_trimmed "$PID_FILE" 2>/dev/null) || cand=""
        if is_xapps_freepps_pid "$cand"; then
            found="$cand"
        fi
    fi
    if [ "$PROC_ROOT" = "/proc" ]; then
        p_out=$(run_pidof xapps-freepps)
        p_rc=$?
        if [ "$p_rc" -ne 127 ]; then
            for p in $p_out; do
                [ "$p" = "$$" ] && continue
                case " $found " in
                    *" $p "*) continue ;;
                esac
                if is_xapps_freepps_pid "$p"; then
                    found="${found}${found:+ }$p"
                fi
            done
        else
            for p in $(ps_list_pids '[x]apps-freepps'); do
                [ "$p" = "$$" ] && continue
                case " $found " in
                    *" $p "*) continue ;;
                esac
                if is_xapps_freepps_pid "$p"; then
                    found="${found}${found:+ }$p"
                fi
            done
        fi
    else
        for pdir in "$PROC_ROOT"/[0-9]*; do
            [ -d "$pdir" ] || continue
            p=${pdir##*/}
            [ "$p" = "$$" ] && continue
            case " $found " in
                *" $p "*) continue ;;
            esac
            if is_xapps_freepps_pid "$p"; then
                found="${found}${found:+ }$p"
            fi
        done
    fi
    printf '%s\n' "$found"
}

find_xapps_pid() {
    if [ -f "$PID_FILE" ] && [ ! -L "$PID_FILE" ]; then
        cand=$(read_trimmed "$PID_FILE" 2>/dev/null) || cand=""
        if is_xapps_freepps_pid "$cand"; then
            printf '%s\n' "$cand"
            return 0
        fi
    fi
    xpids=$(list_xapps_pids)
    for p in $xpids; do
        printf '%s\n' "$p"
        return 0
    done
    return 1
}

find_standalone_pids() {
    found=""
    if [ "$PROC_ROOT" = "/proc" ]; then
        p_out=$(run_pidof FreePPS)
        p_rc=$?
        if [ "$p_rc" -ne 127 ]; then
            for p in $p_out; do
                [ "$p" = "$$" ] && continue
                if is_standalone_freepps_pid "$p"; then
                    found="${found}${found:+ }$p"
                fi
            done
        else
            for p in $(ps_list_pids '[F]reePPS'); do
                [ "$p" = "$$" ] && continue
                if is_standalone_freepps_pid "$p"; then
                    found="${found}${found:+ }$p"
                fi
            done
        fi
    else
        for pdir in "$PROC_ROOT"/[0-9]*; do
            [ -d "$pdir" ] || continue
            p=${pdir##*/}
            [ "$p" = "$$" ] && continue
            if is_standalone_freepps_pid "$p"; then
                found="${found}${found:+ }$p"
            fi
        done
    fi
    printf '%s\n' "$found"
}

standalone_module_enabled() {
    [ -f "$STANDALONE_DIR/module.prop" ] &&
    [ ! -f "$STANDALONE_DIR/disable" ] &&
    [ ! -f "$STANDALONE_DIR/remove" ]
}

standalone_active() {
    if standalone_module_enabled; then
        return 0
    fi
    spids=$(find_standalone_pids)
    [ -n "$spids" ]
}

stop_xapps_daemon() {
    xpids=$(list_xapps_pids)
    if [ -n "$xpids" ]; then
        for p in $xpids; do
            if is_xapps_freepps_pid "$p"; then
                kill -TERM "$p" 2>/dev/null || kill -15 "$p" 2>/dev/null || true
            fi
        done
        wait_i=0
        max_wait=30
        while [ "$wait_i" -lt "$max_wait" ]; do
            still_alive=0
            for p in $xpids; do
                if is_xapps_freepps_pid "$p"; then
                    still_alive=1
                    break
                fi
            done
            [ "$still_alive" = "0" ] && break
            sleep_short
            [ "$SLEEP_FRAC" = "0" ] && max_wait=3
            wait_i=$((wait_i + 1))
        done
        killed_any=0
        for p in $xpids; do
            if is_xapps_freepps_pid "$p"; then
                kill -KILL "$p" 2>/dev/null || kill -9 "$p" 2>/dev/null || true
                killed_any=1
            fi
        done
        if [ "$killed_any" = "1" ]; then
            wait_i=0
            max_wait=6
            while [ "$wait_i" -lt "$max_wait" ]; do
                still_alive=0
                for p in $xpids; do
                    if is_xapps_freepps_pid "$p"; then
                        still_alive=1
                        break
                    fi
                done
                [ "$still_alive" = "0" ] && break
                sleep_short
                [ "$SLEEP_FRAC" = "0" ] && max_wait=1
                wait_i=$((wait_i + 1))
            done
        fi
    fi
    if [ -f "$PID_FILE" ] && [ ! -L "$PID_FILE" ]; then
        xpid=$(find_xapps_pid 2>/dev/null) || xpid=""
        [ -z "$xpid" ] && rm -f "$PID_FILE" 2>/dev/null || true
    fi
}

neutralize_standalone() {
    TOOK_OVER=0
    # 1. Stop any running standalone FreePPS process FIRST so it cannot overwrite pd_verifed or module.prop.
    spids=$(find_standalone_pids)
    if [ -n "$spids" ]; then
        TOOK_OVER=1
        for sp in $spids; do
            if is_standalone_freepps_pid "$sp"; then
                kill -TERM "$sp" 2>/dev/null || kill -15 "$sp" 2>/dev/null || true
            fi
        done
        wait_i=0
        max_wait=15
        while [ "$wait_i" -lt "$max_wait" ]; do
            still_alive=0
            for sp in $spids; do
                if is_standalone_freepps_pid "$sp"; then
                    still_alive=1
                    break
                fi
            done
            [ "$still_alive" = "0" ] && break
            sleep_short
            [ "$SLEEP_FRAC" = "0" ] && max_wait=3
            wait_i=$((wait_i + 1))
        done
        for sp in $spids; do
            # Re-verify proc_argv0 immediately before SIGKILL to prevent killing a reused PID.
            if is_standalone_freepps_pid "$sp"; then
                kill -KILL "$sp" 2>/dev/null || kill -9 "$sp" 2>/dev/null || true
            fi
        done
    fi
    # 2. Only after the standalone process has exited, disable its flag and module directory.
    if [ -d "$STANDALONE_DIR" ] && [ ! -L "$STANDALONE_DIR" ]; then
        if [ -f "$STANDALONE_DIR/free" ] && [ ! -L "$STANDALONE_DIR/free" ]; then
            { printf '0' 2>/dev/null > "$STANDALONE_DIR/free"; } 2>/dev/null || true
        fi
        if [ ! -L "$STANDALONE_DIR/disable" ]; then
            if [ -f "$STANDALONE_DIR/disable" ] || { : 2>/dev/null > "$STANDALONE_DIR/disable"; } 2>/dev/null; then
                TOOK_OVER=1
            fi
        fi
    fi
}

restore_pd_when_idle() {
    bat=$(read_trimmed "$BAT_STATUS" 2>/dev/null) || bat=""
    if [ "$bat" != "Discharging" ]; then
        return 0
    fi
    if [ "$HAS_QCOM" = "1" ] && [ ! -L "$QCOM_NODE" ]; then
        { printf '0' 2>/dev/null > "$QCOM_NODE"; } 2>/dev/null || true
    fi
    if [ "$HAS_MTK" = "1" ] && [ ! -L "$MTK_NODE" ]; then
        { printf '0' 2>/dev/null > "$MTK_NODE"; } 2>/dev/null || true
    fi
}

refresh_module_status() {
    [ -n "${XAPPS_FREEPPS_SKIP_STATUS:-}" ] && return 0
    [ -r "$MODDIR/status.sh" ] && [ ! -L "$MODDIR/status.sh" ] || return 0
    if command -v nohup > /dev/null 2>&1; then
        nohup /system/bin/sh "$MODDIR/status.sh" </dev/null >/dev/null 2>&1 &
    else
        /system/bin/sh "$MODDIR/status.sh" </dev/null >/dev/null 2>&1 &
    fi
}

cmd_status() {
    detect_nodes
    flag=$(read_state_flag)
    pd=$(read_pd_value)
    sa=0
    standalone_active && sa=1
    if [ "$NODE_TAG" = "none" ]; then
        printf 'UNSUPPORTED node=none pid=none pd=na flag=%s standalone=%s\n' "$flag" "$sa"
        return 0
    fi
    xpid=$(find_xapps_pid 2>/dev/null) || xpid=""
    if [ "$flag" = "1" ] && [ -n "$xpid" ]; then
        printf 'ACTIVE node=%s pid=%s pd=%s flag=1 standalone=%s\n' "$NODE_TAG" "$xpid" "$pd" "$sa"
    elif [ "$flag" = "1" ] && [ -z "$xpid" ]; then
        printf 'INACTIVE_STALE node=%s pid=none pd=%s flag=1 standalone=%s\n' "$NODE_TAG" "$pd" "$sa"
    elif [ -n "$xpid" ]; then
        printf 'ACTIVE node=%s pid=%s pd=%s flag=0 standalone=%s\n' "$NODE_TAG" "$xpid" "$pd" "$sa"
    elif [ "$sa" = "1" ]; then
        printf 'CONFLICT_STANDALONE node=%s pid=none pd=%s flag=%s standalone=1\n' "$NODE_TAG" "$pd" "$flag"
    else
        printf 'INACTIVE node=%s pid=none pd=%s flag=%s standalone=0\n' "$NODE_TAG" "$pd" "$flag"
    fi
}

cmd_enable() {
    detect_nodes
    if [ "$NODE_TAG" = "none" ]; then
        printf 'UNSUPPORTED node=none pid=none pd=na flag=0 standalone=0\n'
        return 2
    fi
    if [ ! -x "$BIN_PATH" ] || [ -L "$BIN_PATH" ]; then
        printf 'ERROR reason=binary_missing\n'
        return 1
    fi
    TOOK_OVER=0
    if standalone_active; then
        neutralize_standalone
    fi
    prev_flag=$(read_state_flag)
    if ! write_state_atomic "1"; then
        printf 'ERROR reason=state_write_failed\n'
        return 1
    fi
    xpid=$(find_xapps_pid 2>/dev/null) || xpid=""
    if [ -z "$xpid" ]; then
        # Close stdin/stdout/stderr completely so su -c callers never hang waiting for pipe EOF.
        if command -v nohup > /dev/null 2>&1; then
            nohup "$BIN_PATH" --pid-file "$PID_FILE" --lock-file "$LOCK_FILE" </dev/null >/dev/null 2>&1 &
        else
            "$BIN_PATH" --pid-file "$PID_FILE" --lock-file "$LOCK_FILE" </dev/null >/dev/null 2>&1 &
        fi
        spawn_pid=$!
        wait_i=0
        max_wait=20
        while [ "$wait_i" -lt "$max_wait" ]; do
            xpid=$(find_xapps_pid 2>/dev/null) || xpid=""
            if [ -n "$xpid" ] && [ -f "$PID_FILE" ] && [ ! -L "$PID_FILE" ]; then
                pd=$(read_pd_value)
                [ "$pd" = "1" ] && break
                [ "$wait_i" -ge 6 ] && break
            elif [ -n "$spawn_pid" ] && ! pid_alive "$spawn_pid" && [ -z "$xpid" ]; then
                break
            fi
            sleep_short
            [ "$SLEEP_FRAC" = "0" ] && max_wait=3
            wait_i=$((wait_i + 1))
        done
        if [ -z "$xpid" ]; then
            xpid=$(find_xapps_pid 2>/dev/null) || xpid=""
        fi
    fi
    if [ -z "$xpid" ]; then
        # Roll back STATE_FILE so a failed start never leaves a stale flag=1 behind.
        write_state_atomic "$prev_flag" 2>/dev/null || true
        printf 'ERROR reason=start_failed\n'
        return 1
    fi
    pd=$(read_pd_value)
    bat=$(read_trimmed "$BAT_STATUS" 2>/dev/null) || bat=""
    replug=0
    [ "$bat" = "Charging" ] && replug=1
    sa=0
    standalone_active && sa=1
    refresh_module_status
    printf 'ACTIVE node=%s pid=%s pd=%s flag=1 standalone=%s took_over=%s replug=%s\n' \
        "$NODE_TAG" "$xpid" "$pd" "$sa" "$TOOK_OVER" "$replug"
    return 0
}

cmd_disable() {
    detect_nodes
    if ! write_state_atomic "0"; then
        printf 'ERROR reason=state_write_failed\n'
        return 1
    fi
    stop_xapps_daemon
    restore_pd_when_idle
    pd=$(read_pd_value)
    sa=0
    standalone_active && sa=1
    refresh_module_status
    printf 'INACTIVE node=%s pid=none pd=%s flag=0 standalone=%s\n' "$NODE_TAG" "$pd" "$sa"
    return 0
}

cmd_boot() {
    flag=$(read_state_flag)
    [ "$flag" = "1" ] || return 0
    detect_nodes
    [ "$NODE_TAG" != "none" ] || return 0
    cmd_enable > /dev/null 2>&1
    return 0
}

case "${1:-status}" in
    status) cmd_status ;;
    enable)
        acquire_ctl_lock || { printf 'ERROR reason=lock_busy\n'; exit 1; }
        cmd_enable
        ;;
    disable)
        acquire_ctl_lock || { printf 'ERROR reason=lock_busy\n'; exit 1; }
        cmd_disable
        ;;
    boot)
        acquire_ctl_lock || exit 0
        cmd_boot
        ;;
    *)
        printf 'Usage: %s {status|enable|disable|boot}\n' "$0" >&2
        exit 2
        ;;
esac
