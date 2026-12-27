find_busybox() {
  for bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    [ -x "$bb" ] && { printf '%s\n' "$bb"; return 0; }
  done
  command -v busybox 2>/dev/null || true
}

resolve_tool() {
  tool="$1"
  bb="$2"
  if command -v "$tool" > /dev/null 2>&1; then
    printf '%s\n' "$tool"
  elif [ -n "$bb" ]; then
    printf '%s %s\n' "$bb" "$tool"
  else
    return 1
  fi
}

find_awk() {
  bb=$(find_busybox)
  if [ -n "$bb" ] && "$bb" awk 'BEGIN { exit 0 }' > /dev/null 2>&1; then
    printf '%s awk\n' "$bb"
  elif command -v awk > /dev/null 2>&1; then
    printf 'awk\n'
  else
    return 1
  fi
}

is_uint() {
  case "$1" in
    ""|*[!0-9]*) return 1 ;;
    *) return 0 ;;
  esac
}

is_sha256_hex() {
  case "$1" in
    *[!0-9a-f]*) return 1 ;;
    *) [ "${#1}" -eq 64 ] ;;
  esac
}

# set_prop [-n] NAME VALUE; -n bypasses property_service, so a persist.* value is not written to disk.
set_prop() {
    if [ -n "${XAPPS_RESETPROP:-}" ] && [ -x "$XAPPS_RESETPROP" ]; then
        "$XAPPS_RESETPROP" "$@"
        return $?
    fi
    for rp in /data/adb/ksu/bin/resetprop /data/adb/ap/bin/resetprop /data/adb/magisk/resetprop /sbin/resetprop /debug_ramdisk/resetprop; do
        if [ -x "$rp" ]; then
            "$rp" "$@"
            return $?
        fi
    done
    if command -v resetprop > /dev/null 2>&1; then
        resetprop "$@"
        return $?
    fi
    for mg in /data/adb/magisk/magisk /sbin/magisk /system/bin/magisk; do
        if [ -x "$mg" ]; then
            "$mg" resetprop "$@"
            return $?
        fi
    done
    return 1
}
# grep_bin_q TEXT FILE...; true when any of the files has the text, missing files are skipped.
grep_bin_q() {
    needle=$1
    shift
    if [ -n "$BB" ]; then
        "$BB" grep -Fqa "$needle" "$@" 2>/dev/null
    else
        grep -Fqa "$needle" "$@" 2>/dev/null
    fi
}

same_bytes() {
    if command -v cmp >/dev/null 2>&1; then
        cmp -s "$1" "$2" 2>/dev/null
    else
        [ -n "$BB" ] && "$BB" cmp -s "$1" "$2" 2>/dev/null
    fi
}

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        _sum=$(sha256sum "$1" 2>/dev/null) || return 1
    else
        [ -n "$BB" ] && _sum=$("$BB" sha256sum "$1" 2>/dev/null) || return 1
    fi
    _sum=${_sum%% *}
    is_sha256_hex "$_sum" && printf '%s\n' "$_sum"
}

# Small, private state files. Never truncate a good copy on a failed write.
write_state() (
    [ ! -L "$1" ] || exit 1
    [ -f "$1" ] && [ "$(cat "$1" 2>/dev/null)" = "$2" ] && exit 0
    umask 077
    tmp="$1.tmp.$$"
    trap 'rm -f "$tmp"' EXIT
    (set -C; printf '%s\n' "$2" > "$tmp") && mv -f "$tmp" "$1"
)

BB=$(find_busybox)
