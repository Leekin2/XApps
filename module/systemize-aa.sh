#!/system/bin/sh
# Android Auto runs as a privileged system app through the stub in
# system/product/priv-app/AndroidAutoStub: the Play Store version installs as its update,
# whenever it is installed. This keeps the privileged-permission allow-list in step with it.
# Usage: systemize-aa.sh <module dir>
# Prints "missing" when Android Auto is not installed yet (the shipped list is kept then).
M=${1:-${0%/*}}
[ "$M" = "$0" ] && M=.
AA=com.google.android.projection.gearhead
XML=$M/system/product/etc/permissions/privapp-permissions-xgoogle-androidauto.xml

pm path "$AA" > /dev/null 2>&1 || { echo missing; exit 0; }

run_awk() {
    for candidate in /data/adb/ksu/bin/busybox /data/adb/magisk/busybox /data/adb/ap/bin/busybox; do
        if [ -x "$candidate" ]; then
            "$candidate" awk "$@"
            return $?
        fi
    done
    if command -v busybox > /dev/null 2>&1; then
        busybox awk "$@"
    elif command -v awk > /dev/null 2>&1; then
        awk "$@"
    else
        return 1
    fi
}

# HyperOS stops boot when a privileged app holds a privileged permission that is not
# allow-listed, so list everything the installed version requests (extra entries are harmless).
# The shipped list stays in as well, so a newer version that asks for more still boots.
perms=$( {
    dumpsys -t 10 package "$AA" 2>/dev/null | run_awk '
        /requested permissions:/ {
            f = 1
            match($0, /^ */)
            indent = RLENGTH
            next
        }
        f {
            match($0, /^ */)
            if (RLENGTH <= indent && $0 ~ /[^ ]/) { f = 0; next }
            if ($0 ~ /^ *[A-Za-z ]+:$/) { f = 0; next }
            p = $1
            sub(/:.*/, "", p)
            if (p ~ /^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$/) print p
        }'
    cat "$M/androidauto-permissions.txt" 2>/dev/null
} | tr -d '\r' | grep -E '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$' | sort -u)
[ -n "$perms" ] || exit 1

xml_dir=${XML%/*}
if [ ! -d "$xml_dir" ]; then
    mkdir -p "$xml_dir" || exit 1
    chown 0:0 "$xml_dir" 2>/dev/null || true
    chmod 0755 "$xml_dir" 2>/dev/null || true
    chcon u:object_r:system_file:s0 "$xml_dir" 2>/dev/null || true
fi
tmp="$XML.$$.tmp"
{
    printf '%s\n' '<?xml version="1.0" encoding="utf-8"?>'
    printf '%s\n' '<permissions>'
    printf '    <privapp-permissions package="%s">\n' "$AA"
    for p in $perms; do
        printf '        <permission name="%s" />\n' "$p"
    done
    printf '%s\n' '    </privapp-permissions>'
    printf '%s\n' '</permissions>'
} > "$tmp" || { rm -f "$tmp"; exit 1; }

if [ ! -f "$XML" ] || ! cmp -s "$tmp" "$XML"; then
    chown 0:0 "$tmp" 2>/dev/null || true
    chmod 0644 "$tmp"
    chcon u:object_r:system_file:s0 "$tmp" 2>/dev/null || true
    mv -f "$tmp" "$XML" || { rm -f "$tmp"; exit 1; }
else
    rm -f "$tmp"
fi
count=$(printf '%s\n' "$perms" | wc -l | tr -d ' ')
echo "ok $count"
