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
XML=$M/system/product/etc/permissions/privapp-permissions-xgoogle-androidauto.xml

if command -v is_tablet > /dev/null 2>&1 && is_tablet && ! has_real_android_auto; then
    echo skipped
    exit 0
fi

# EEA/Global ROMs already ship AndroidAutoStubPrebuilt with its own partition privapp permissions.
for aa_apk in /product/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system/product/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system_ext/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system/system_ext/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /mi_ext/product/priv-app/AndroidAutoStubPrebuilt/*.apk \
              /system/priv-app/AndroidAutoStubPrebuilt/*.apk; do
    if [ -f "$aa_apk" ]; then
        echo skipped
        exit 0
    fi
done

pm path "$AA" > /dev/null 2>&1 || { echo missing; exit 0; }

BB=""
for candidate in /data/adb/ksu/bin/busybox /data/adb/magisk/busybox /data/adb/ap/bin/busybox; do
    if [ -x "$candidate" ]; then BB="$candidate"; break; fi
done
[ -n "$BB" ] || BB=$(command -v busybox 2>/dev/null || true)

run_awk() {
    if [ -n "$BB" ]; then
        "$BB" awk "$@"
        return $?
    elif command -v awk > /dev/null 2>&1; then
        awk "$@"
    else
        return 1
    fi
}

run_cmp() {
    if command -v cmp > /dev/null 2>&1; then
        cmp "$@"
    elif [ -n "$BB" ]; then
        "$BB" cmp "$@"
    else
        return 1
    fi
}

run_chcon() {
    if command -v chcon > /dev/null 2>&1 && chcon "$@" 2>/dev/null; then
        return 0
    fi
    if [ -n "$BB" ] && "$BB" chcon "$@" 2>/dev/null; then
        return 0
    fi
    return 1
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
    chmod 0755 "$xml_dir" || exit 1
    if ! run_chcon u:object_r:system_file:s0 "$xml_dir"; then
        rmdir "$xml_dir" 2>/dev/null || true
        exit 1
    fi
fi
tmp="$XML.$$.tmp"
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

if [ ! -f "$XML" ] || ! run_cmp -s "$tmp" "$XML" 2>/dev/null; then
    chown 0:0 "$tmp" 2>/dev/null || true
    chmod 0644 "$tmp" || { rm -f "$tmp"; exit 1; }
    # Fail closed if SELinux labeling fails: never leave an adb_data_file XML on overlayfs.
    if ! run_chcon u:object_r:system_file:s0 "$tmp"; then
        rm -f "$tmp"
        exit 1
    fi
    mv -f "$tmp" "$XML" || { rm -f "$tmp"; exit 1; }
else
    rm -f "$tmp"
fi
count=$(printf '%s\n' "$perms" | wc -l | tr -d '[:space:]')
echo "ok $count"
