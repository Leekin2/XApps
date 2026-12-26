#!/system/bin/sh
# Stages user-installed Android System Intelligence (ASI) and Private Compute Services (PCS)
# as privileged system apps during module install when /data/adb/xapps_live_caption is present.
# Usage: systemize-caption.sh <module dir>
# Prints one word: off | missing | stock | failed | ok
# and leaves it in caption-state for status.sh and the app (no file when the feature is off).
M=${1:-${0%/*}}
[ "$M" = "$0" ] && M=.
ADB_DIR=${XAPPS_ADB_DIR:-/data/adb}
ROM_ROOT=${XAPPS_ROM_ROOT:-}

ASI_PKG=com.google.android.as
PCS_PKG=com.google.android.as.oss
ASI_DIR="$M/system/priv-app/AndroidSystemIntelligence"
PCS_DIR="$M/system/priv-app/PrivateComputeServices"
PERM_XML="$M/system/etc/permissions/privapp-permissions-xapps-caption.xml"
SYSCONFIG_XML="$M/system/etc/sysconfig/xapps-caption.xml"
ASI_SIZES="$M/caption-asi.sizes"
PCS_SIZES="$M/caption-pcs.sizes"
MARKER="$ADB_DIR/xapps_live_caption"
STAGE="$M/.caption-stage.$$"
STATE="$M/caption-state"

finish() {
    if [ "$1" = off ]; then
        rm -f "$STATE" 2>/dev/null || true
    else
        printf '%s\n' "$1" > "$STATE" 2>/dev/null || true
    fi
    echo "$1"
    exit 0
}

clean_caption() {
    rm -rf "$STAGE" "$ASI_DIR" "$PCS_DIR" \
        "$PERM_XML" "$PERM_XML."*.tmp \
        "$SYSCONFIG_XML" "$SYSCONFIG_XML."*.tmp \
        "$ASI_SIZES" "$ASI_SIZES."*.tmp \
        "$PCS_SIZES" "$PCS_SIZES."*.tmp 2>/dev/null || true
    rmdir "$M/system/etc/sysconfig" 2>/dev/null || true
}

fail_caption() {
    clean_caption
    finish failed
}

trap 'rm -rf "$STAGE" 2>/dev/null || true' EXIT
trap 'clean_caption; exit 130' INT
trap 'clean_caption; exit 143' TERM
trap 'clean_caption; exit 129' HUP

if [ ! -f "$MARKER" ] || [ -L "$MARKER" ]; then
    clean_caption
    finish off
fi

[ -f "$M/mount-google.sh" ] && . "$M/mount-google.sh" || fail_caption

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
        return $?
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

ensure_dir() {
    _ed_dir=$1
    if [ ! -d "$_ed_dir" ]; then
        mkdir -p "$_ed_dir" || return 1
    fi
    chown 0:0 "$_ed_dir" 2>/dev/null || true
    chmod 0755 "$_ed_dir" || return 1
    run_chcon u:object_r:system_file:s0 "$_ed_dir" || return 1
    return 0
}

has_own_asi=0
for _own_apk in "$ADB_DIR/modules/xapps/system/priv-app/AndroidSystemIntelligence"/*.apk; do
    [ -f "$_own_apk" ] && { has_own_asi=1; break; }
done

is_stock_asi_path() {
    _sp=$1
    if [ -n "$ROM_ROOT" ]; then
        case "$_sp" in
            "$ROM_ROOT"/*) _sp=${_sp#"$ROM_ROOT"} ;;
        esac
    fi
    # Any copy on a system partition is the ROM's, except the one XApps mounted itself.
    case "$_sp" in
        /system/priv-app/AndroidSystemIntelligence|/system/priv-app/AndroidSystemIntelligence/*)
            [ "$has_own_asi" = "1" ] && return 1
            return 0 ;;
        /system/*|/system_ext/*|/product/*|/mi_ext/*|/vendor/*|/odm/*)
            return 0 ;;
    esac
    return 1
}

asi_paths=$(pm path "$ASI_PKG" 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')
pcs_paths=$(pm path "$PCS_PKG" 2>/dev/null | sed -n 's/^package://p' | tr -d '\r')
asi_dump=$(dumpsys -t 10 package "$ASI_PKG" 2>/dev/null | tr -d '\r')

stock_asi=0
for _fs_apk in "$ROM_ROOT"/product/priv-app/AndroidSystemIntelligence*/*.apk \
               "$ROM_ROOT"/system/product/priv-app/AndroidSystemIntelligence*/*.apk \
               "$ROM_ROOT"/system_ext/priv-app/AndroidSystemIntelligence*/*.apk \
               "$ROM_ROOT"/system/system_ext/priv-app/AndroidSystemIntelligence*/*.apk \
               "$ROM_ROOT"/mi_ext/product/priv-app/AndroidSystemIntelligence*/*.apk \
               "$ROM_ROOT"/product/priv-app/DevicePersonalizationPrebuilt*/*.apk \
               "$ROM_ROOT"/system/product/priv-app/DevicePersonalizationPrebuilt*/*.apk \
               "$ROM_ROOT"/system_ext/priv-app/DevicePersonalizationPrebuilt*/*.apk \
               "$ROM_ROOT"/system/system_ext/priv-app/DevicePersonalizationPrebuilt*/*.apk \
               "$ROM_ROOT"/mi_ext/product/priv-app/DevicePersonalizationPrebuilt*/*.apk \
               "$ROM_ROOT"/system/priv-app/DevicePersonalizationPrebuilt*/*.apk \
               "$ROM_ROOT"/system/priv-app/AndroidSystemIntelligence*/*.apk; do
    [ -f "$_fs_apk" ] || continue
    if is_stock_asi_path "$_fs_apk"; then
        stock_asi=1
        break
    fi
done

if [ "$stock_asi" = "0" ] && [ -n "$asi_paths" ]; then
    _old_ifs=$IFS
    IFS='
'
    for _ap in $asi_paths; do
        [ -n "$_ap" ] || continue
        if is_stock_asi_path "$_ap"; then
            stock_asi=1
            break
        fi
    done
    IFS=$_old_ifs
fi

if [ "$stock_asi" = "0" ] && [ -n "$asi_dump" ]; then
    _code_paths=$(printf '%s\n' "$asi_dump" | sed -n 's/^[[:space:]]*codePath=//p')
    _old_ifs=$IFS
    IFS='
'
    for _cp in $_code_paths; do
        [ -n "$_cp" ] || continue
        if is_stock_asi_path "$_cp"; then
            stock_asi=1
            break
        fi
    done
    IFS=$_old_ifs
fi

if [ "$stock_asi" = "1" ]; then
    clean_caption
    finish stock
fi

filter_pkg_apks() {
    _fpa_paths=$1
    _fpa_name=$2
    _fpa_base=$(printf '%s\n' "$_fpa_paths" | grep -F '/base.apk' | head -n 1)
    [ -n "$_fpa_base" ] && [ -f "$_fpa_base" ] || return 1
    _fpa_dir=${_fpa_base%/*}
    case "$_fpa_dir" in
        "$ROM_ROOT"/data/app/*|"$ROM_ROOT"/system/priv-app/"$_fpa_name")
            ;;
        *)
            return 1 ;;
    esac
    printf '%s\n' "$_fpa_paths" | grep -F -- "$_fpa_dir/" | sort -u
}

asi_apks=$(filter_pkg_apks "$asi_paths" "AndroidSystemIntelligence") || {
    clean_caption
    finish missing
}
pcs_apks=$(filter_pkg_apks "$pcs_paths" "PrivateComputeServices") || {
    clean_caption
    finish missing
}

pcs_dump=$(dumpsys -t 10 package "$PCS_PKG" 2>/dev/null | tr -d '\r')

extract_requested_perms() {
    printf '%s\n' "$1" | run_awk '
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
        }' | tr -d '\r' | grep -E '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$' | sort -u
}

asi_dump_perms=$(extract_requested_perms "$asi_dump")
pcs_dump_perms=$(extract_requested_perms "$pcs_dump")
[ -n "$asi_dump_perms" ] && [ -n "$pcs_dump_perms" ] || fail_caption

ASI_STATIC_PERMS="
ACCESS_CONTEXT_HUB
ACCESS_HIDDEN_PROFILES_FULL
ACCESS_TEXT_CLASSIFIER_BY_TYPE
ACCESS_ULTRASOUND
BLUETOOTH_PRIVILEGED
CAPTURE_AUDIO_HOTWORD
CAPTURE_AUDIO_OUTPUT
CAPTURE_MEDIA_OUTPUT
CAPTURE_VOICE_COMMUNICATION_OUTPUT
BYPASS_CONCURRENT_RECORD_AUDIO_RESTRICTION
CONTROL_INCALL_EXPERIENCE
EXEMPT_FROM_AUDIO_RECORD_RESTRICTIONS
INTERACT_ACROSS_USERS
LOCATION_HARDWARE
MANAGE_CLOUDSEARCH
MANAGE_SOUND_TRIGGER
MANAGE_MUSIC_RECOGNITION
MANAGE_UI_TRANSLATION
MODIFY_AUDIO_ROUTING
MODIFY_AUDIO_SETTINGS_PRIVILEGED
MODIFY_PHONE_STATE
MONITOR_DEFAULT_SMS_PACKAGE
PACKAGE_USAGE_STATS
QUERY_USERS
READ_OEM_UNLOCK_STATE
READ_SYSTEM_GRAMMATICAL_GENDER
REQUEST_NOTIFICATION_ASSISTANT_SERVICE
SET_SYSTEM_AUDIO_CAPTION
START_ACTIVITIES_FROM_BACKGROUND
SUBSTITUTE_NOTIFICATION_APP_NAME
SYSTEM_CAMERA
UPDATE_DEVICE_STATS
USE_ON_DEVICE_INTELLIGENCE
WRITE_SECURE_SETTINGS
PERSONAL_CONTEXT_PUBLISH_HINTS
PERSONAL_CONTEXT_RECEIVE_HINTS
"

PCS_STATIC_PERMS="
READ_RESTRICTED_STATS
READ_SYSTEM_GRAMMATICAL_GENDER
PROVIDE_PRIVATE_COMPUTE_SERVICES
WRITE_SECURE_SETTINGS
PERSONAL_CONTEXT_RECEIVE_INSIGHTS
"

asi_perms=$( {
    printf '%s\n' "$asi_dump_perms"
    for _p in $ASI_STATIC_PERMS; do
        printf 'android.permission.%s\n' "$_p"
    done
} | grep -E '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$' | sort -u)

pcs_perms=$( {
    printf '%s\n' "$pcs_dump_perms"
    for _p in $PCS_STATIC_PERMS; do
        printf 'android.permission.%s\n' "$_p"
    done
} | grep -E '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$' | sort -u)

[ -n "$asi_perms" ] && [ -n "$pcs_perms" ] || fail_caption

copy_apk_checked() {
    _ca_src=$1
    _ca_dst=$2
    [ -f "$_ca_src" ] || return 1
    cp -f "$_ca_src" "$_ca_dst" || return 1
    command -v stat >/dev/null 2>&1 || return 1
    _ca_s1=$(stat -c '%s' "$_ca_src" 2>/dev/null) || return 1
    _ca_s2=$(stat -c '%s' "$_ca_dst" 2>/dev/null) || return 1
    case "$_ca_s1" in
        ""|*[!0-9]*) return 1 ;;
    esac
    [ "$_ca_s1" = "$_ca_s2" ] || return 1
    chown 0:0 "$_ca_dst" 2>/dev/null || true
    chmod 0644 "$_ca_dst" || return 1
    run_chcon u:object_r:system_file:s0 "$_ca_dst" || return 1
    return 0
}

copy_apk_set() {
    _cas_list=$1
    _cas_dst_dir=$2
    _cas_ok=1
    _cas_old_ifs=$IFS
    case $- in *f*) _cas_noglob=1 ;; *) _cas_noglob=0; set -f ;; esac
    IFS='
'
    for _cas_apk in $_cas_list; do
        [ -n "$_cas_apk" ] || continue
        if ! copy_apk_checked "$_cas_apk" "$_cas_dst_dir/${_cas_apk##*/}"; then
            _cas_ok=0
            break
        fi
    done
    IFS=$_cas_old_ifs
    [ "$_cas_noglob" = 0 ] && set +f
    [ "$_cas_ok" = "1" ] && [ -f "$_cas_dst_dir/base.apk" ]
}

rm -rf "$STAGE" 2>/dev/null || true
mkdir -p "$STAGE/AndroidSystemIntelligence" "$STAGE/PrivateComputeServices" || fail_caption

copy_apk_set "$asi_apks" "$STAGE/AndroidSystemIntelligence" || fail_caption
copy_apk_set "$pcs_apks" "$STAGE/PrivateComputeServices" || fail_caption

apk_sizes "$STAGE/AndroidSystemIntelligence" > "$STAGE/caption-asi.sizes" || fail_caption
apk_sizes "$STAGE/PrivateComputeServices" > "$STAGE/caption-pcs.sizes" || fail_caption
[ -s "$STAGE/caption-asi.sizes" ] && [ -s "$STAGE/caption-pcs.sizes" ] || fail_caption

{
    printf '%s\n' '<?xml version="1.0" encoding="utf-8"?>'
    printf '%s\n' '<permissions>'
    printf '    <privapp-permissions package="%s">\n' "$ASI_PKG"
    for _p in $asi_perms; do
        printf '        <permission name="%s" />\n' "$_p"
    done
    printf '%s\n' '    </privapp-permissions>'
    printf '    <privapp-permissions package="%s">\n' "$PCS_PKG"
    for _p in $pcs_perms; do
        printf '        <permission name="%s" />\n' "$_p"
    done
    printf '%s\n' '    </privapp-permissions>'
    printf '%s\n' '</permissions>'
} > "$STAGE/privapp-permissions-xapps-caption.xml" || fail_caption

cat > "$STAGE/xapps-caption.xml" <<EOF || fail_caption
<?xml version="1.0" encoding="utf-8"?>
<config>
    <feature name="com.google.android.feature.ASI"/>
    <allow-in-power-save package="$ASI_PKG"/>
    <allow-in-power-save package="$PCS_PKG"/>
    <allow-in-data-usage-save package="$PCS_PKG"/>
</config>
EOF

for _d in "$STAGE/AndroidSystemIntelligence" "$STAGE/PrivateComputeServices"; do
    chown 0:0 "$_d" 2>/dev/null || true
    chmod 0755 "$_d" || fail_caption
    run_chcon u:object_r:system_file:s0 "$_d" || fail_caption
done

for _f in "$STAGE/privapp-permissions-xapps-caption.xml" "$STAGE/xapps-caption.xml"; do
    chown 0:0 "$_f" 2>/dev/null || true
    chmod 0644 "$_f" || fail_caption
    run_chcon u:object_r:system_file:s0 "$_f" || fail_caption
done

for _sf in "$STAGE/caption-asi.sizes" "$STAGE/caption-pcs.sizes"; do
    chown 0:0 "$_sf" 2>/dev/null || true
    chmod 0644 "$_sf" || fail_caption
done

ensure_dir "$M/system" || fail_caption
ensure_dir "$M/system/priv-app" || fail_caption
ensure_dir "$M/system/etc" || fail_caption
ensure_dir "$M/system/etc/permissions" || fail_caption
ensure_dir "$M/system/etc/sysconfig" || fail_caption

rm -rf "$ASI_DIR" "$PCS_DIR" || fail_caption
mv "$STAGE/AndroidSystemIntelligence" "$ASI_DIR" || fail_caption
mv "$STAGE/PrivateComputeServices" "$PCS_DIR" || fail_caption
mv -f "$STAGE/privapp-permissions-xapps-caption.xml" "$PERM_XML" || fail_caption
mv -f "$STAGE/xapps-caption.xml" "$SYSCONFIG_XML" || fail_caption
mv -f "$STAGE/caption-asi.sizes" "$ASI_SIZES" || fail_caption
mv -f "$STAGE/caption-pcs.sizes" "$PCS_SIZES" || fail_caption
rm -rf "$STAGE" 2>/dev/null || true

finish ok
