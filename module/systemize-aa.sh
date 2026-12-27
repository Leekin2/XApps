#!/system/bin/sh
# Android Auto runs as a privileged system app through the stub in
# system/product/priv-app/AndroidAutoStub: the Play Store version installs as its update,
# whenever it is installed. This keeps the privileged-permission allow-list in step with it.
# Usage: systemize-aa.sh <module dir>
# Prints "missing" when Android Auto is not installed yet (the shipped list is kept then).
M=${1:-${0%/*}}
[ "$M" = "$0" ] && M=.
. "$M/lib/runtime.sh"
. "$M/lib/device.sh"
. "$M/lib/overlay.sh"
[ -f "$M/common.sh" ] && . "$M/common.sh"
AA=com.google.android.projection.gearhead
if has_stock_android_auto || { is_tablet && ! has_real_android_auto; }; then
    echo skipped
    exit 0
fi

pm path "$AA" > /dev/null 2>&1 || { echo missing; exit 0; }

AWK_BIN=$(find_awk) || exit 1

# HyperOS stops boot when a privileged app holds a privileged permission that is not
# allow-listed, so list everything the installed version requests (extra entries are harmless).
# The shipped list stays in as well, so a newer version that asks for more still boots.
perms=$( {
    dumpsys -t 10 package "$AA" 2>/dev/null | $AWK_BIN '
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

tmp="$M/.androidauto.$$.tmp"
cleanup() { rm -f "$tmp"; }
trap cleanup EXIT
trap 'cleanup; exit 130' INT
trap 'cleanup; exit 143' TERM
trap 'cleanup; exit 129' HUP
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

publish_overlay "$M" product/etc/permissions/privapp-permissions-xgoogle-androidauto.xml "$tmp" || exit 1
count=$(printf '%s\n' "$perms" | wc -l | tr -d '[:space:]')
echo "ok $count"
