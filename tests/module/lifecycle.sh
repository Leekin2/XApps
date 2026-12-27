#!/bin/sh
# Run under POSIX sh or Android's /system/bin/sh. No device privileges needed.
set -eu
src=$1
base=$(mktemp -d "${2:-${TMPDIR:-/tmp}}/xapps-test.XXXXXX")
base=$(cd "$base" && pwd -P)
trap 'rm -rf "$base"' EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() {
    actual=$(cat "$1" 2>/dev/null || true)
    [ "$actual" = "$2" ] || fail "$1: expected '$2', got '$actual'"
}
export XAPPS_ROM_ROOT="$base/rom" XAPPS_ADB_DIR="$base/adb" XAPPS_CARDS="$base/cards"
export XAPPS_RESETPROP="$base/bin/resetprop"
export PATH="$base/bin:$PATH"
MODDIR="$base/mod"
mkdir -p "$base/bin" "$MODDIR/system" "$XAPPS_ADB_DIR"
cp -R "$src/lib" "$MODDIR/"
for file in prepare-audio.sh patch-audio.awk mount-google.sh post-fs-data.sh late-load.sh systemize-aa.sh androidauto-permissions.txt; do
    cp "$src/$file" "$MODDIR/"
done
for command in chown chcon resetprop pm; do
    printf '#!/bin/sh\nexit 0\n' > "$base/bin/$command"
done
cat > "$base/bin/getprop" <<'PROP'
#!/bin/sh
case "$1" in
    ro.board.platform) echo sun ;;
    ro.soc.manufacturer) echo "${SOC:-Qualcomm}" ;;
    ro.build.fingerprint) echo "${FP:-rom1}" ;;
esac
PROP
cat > "$base/bin/dumpsys" <<'DUMP'
#!/bin/sh
echo 'requested permissions:'
echo '  com.example.REQUESTED'
DUMP
for command in mount umount ksud nm; do
    printf '#!/bin/sh\necho unexpected >> "$XAPPS_ADB_DIR/calls"\nexit 1\n' > "$base/bin/$command"
done
# Use the shell available on this host for fixture commands.
for file in "$base/bin"/*; do
    sed -i "1s|/bin/sh|$(command -v sh)|" "$file"
    chmod 755 "$file"
done
echo ' 0 [sunmtpsndcard ]: sun-mtp-snd-car - sun-mtp-snd-card' > "$XAPPS_CARDS"
rel=vendor/etc/audio/sku_sun/resourcemanager_sun_mtp.xml
odm=odm/etc/resourcemanager.xml
stock="$XAPPS_ROM_ROOT/$rel"
xml="$MODDIR/system/$rel"
state="$MODDIR/audio-state"
mkdir -p "${stock%/*}" "$XAPPS_ROM_ROOT/odm/etc"
raw='<stream_config><name>HOTWORD_VOICE_UI</name><param get_module_version="false"/></stream_config>'
patched=$(echo "$raw" | sed 's/false/true/')
echo "$raw" > "$stock"
echo "$raw" > "${stock%/*}/resourcemanager_sun_qrd.xml"
# A second SKU with the same board suffix must not enter the active SKU set.
other="$XAPPS_ROM_ROOT/vendor/etc/audio/sku_other/resourcemanager_sun_mtp.xml"
mkdir -p "${other%/*}"
echo "$raw" > "$other"
echo "$raw" > "$XAPPS_ROM_ROOT/$odm"
touch "$XAPPS_ADB_DIR/xapps_dsp_off"
prepare() { sh "$MODDIR/prepare-audio.sh" "$@"; }
verify() (
    set +u
    . "$MODDIR/lib/runtime.sh"
    . "$MODDIR/lib/audio.sh"
    verify_audio
)
prepare install
expect "$state" staged:2
expect "$stock" "$raw"
expect "$xml" "$patched"
expect "$MODDIR/system/$odm" "$patched"
expect "$MODDIR/audio/originals/$rel" "$raw"
[ "$(find "$MODDIR/system" -type f | wc -l)" -eq 2 ] || fail 'unexpected overlay'
# Missing backend, partial backend, then repeated reads after audio HAL restarts.
if verify; then fail 'accepted unmounted files'; fi
expect "$state" not-loaded
echo "$patched" > "$stock"
if verify; then fail 'accepted partial backend'; fi
echo "$patched" > "$XAPPS_ROM_ROOT/$odm"
verify
verify
expect "$state" prepared:2
# Reinstall while the previous module is still visible.
mkdir -p "$XAPPS_ADB_DIR/modules/xapps"
cp -R "$MODDIR/audio" "$XAPPS_ADB_DIR/modules/xapps/"
prepare install
expect "$MODDIR/audio/originals/$rel" "$raw"
expect "$state" staged:2
# Upgrade from build 156 and the original single-file companion.
old="$XAPPS_ADB_DIR/modules/xapps"
mv "$old/audio" "$old/previous"
mkdir -p "$old/audio-originals/${rel%/*}" "$old/audio-patched/${rel%/*}"
echo "$raw" > "$old/audio-originals/$rel"
sha256sum "$xml" | cut -d' ' -f1 > "$old/audio-patched/$rel.sha256"
echo "$raw" > "$old/audio-original.xml"
cp "$old/audio-patched/$rel.sha256" "$old/audio-patched.sha256"
prepare install
expect "$state" staged:2
expect "$MODDIR/audio/originals/$odm" "$raw"
echo "$raw" > "$stock"
echo "$raw" > "$XAPPS_ROM_ROOT/$odm"
# A clean boot must not regenerate the overlay.
inode=$(stat -c %i "$xml")
prepare pre-mount
[ "$(stat -c %i "$xml")" = "$inode" ] || fail 'rewrote unchanged XML'
echo damaged > "$xml"
prepare pre-mount
expect "$xml" "$patched"
echo "<!-- changed -->$raw" > "$stock"
prepare pre-mount
expect "$xml" "<!-- changed -->$patched"
rm "$XAPPS_ROM_ROOT/$odm"
export FP=rom2
prepare pre-mount
expect "$state" staged:1
[ ! -e "$MODDIR/system/odm" ] || fail 'stale OTA directory'
echo "$patched" > "$stock"
prepare pre-mount
expect "$state" already-enabled
verify
[ ! -e "$xml" ] || fail 'unneeded XML'
# Recovery from broken metadata, handling of real partition aliases.
echo "$raw" > "$stock"
echo corrupt > "$MODDIR/audio/manifest"
mkdir -p "$MODDIR/vendor"
if ln -s ../vendor "$MODDIR/system/vendor" 2>/dev/null && [ -L "$MODDIR/system/vendor" ]; then
    ln -s "../../$rel" "$XAPPS_ROM_ROOT/$odm"
    prepare pre-mount
    expect "$state" staged:1
    expect "$MODDIR/vendor/${rel#vendor/}" "$patched"
    rm "$XAPPS_ROM_ROOT/$odm"
    # The other installer layout points the top-level alias into system/.
    rm "$MODDIR/system/vendor"
    mv "$MODDIR/vendor" "$MODDIR/system/vendor"
    ln -s ./system/vendor "$MODDIR/vendor"
    prepare pre-mount
    expect "$xml" "$patched"
    # A link outside the module is never a valid partition alias.
    mkdir -p "$base/foreign"
    ln -s "$base/foreign" "$MODDIR/system/odm"
    if ( . "$MODDIR/lib/overlay.sh"; overlay_path "$MODDIR" "$odm" ); then fail 'escaped tree'; fi
    rm "$MODDIR/system/odm"
    echo 'partition alias checks passed'
else
    echo 'symbolic links unavailable on this host'
    prepare pre-mount
    expect "$xml" "$patched"
fi
# The late-load entry must run the same pre-mount repair as cold boot.
echo bad > "$xml"
sh "$MODDIR/late-load.sh"
expect "$xml" "$patched"
# A matching mono path wired to MSM_DMIC needs the low power dual-mic profile.
profile=DUAL_MIC_16KHZ_16BIT_RAW_LPI
cat > "$stock" <<EOF
<capture_profile name="$profile"/>
<stream_config><name>HOTWORD_VOICE_UI</name>
<low_power capture_profile_handset="SINGLE_MIC_16KHZ_16BIT_RAW_LPI"/></stream_config>
EOF
cat > "${stock%/*}/mixer_paths_sun_mtp.xml" <<EOF
<path name="va-mic-mono-lpi">MSM_DMIC</path>
<path name="va-mic-dmic-lpi">SWR_MIC</path>
EOF
prepare pre-mount
grep -Fq "capture_profile_handset=\"$profile\"" "$xml" || fail 'LPI microphone fix missing'
export SOC=MediaTek
prepare pre-mount
expect "$state" unsupported
[ ! -e "$xml" ] || fail 'MediaTek overlay'
export SOC=XRING
prepare pre-mount
expect "$state" unsupported
export SOC=Qualcomm
# Generate Android Auto's allow-list and never replace it with a partial file.
aa="$MODDIR/system/product/etc/permissions/privapp-permissions-xgoogle-androidauto.xml"
stub="$XAPPS_ROM_ROOT/product/priv-app/AndroidAutoStubPrebuilt"
mkdir -p "$stub"
touch "$stub/base.apk"
[ "$(sh "$MODDIR/systemize-aa.sh" "$MODDIR")" = skipped ] || fail 'ignored stock Android Auto'
[ ! -e "$aa" ] || fail 'overlaid stock Android Auto'
rm "$stub/base.apk"
sh "$MODDIR/systemize-aa.sh" "$MODDIR" | grep -q '^ok ' || fail 'Android Auto allow-list generation'
grep -Fq 'com.example.REQUESTED' "$aa" || fail 'missing Android Auto permission'
sed -i 's/exit 0/exit 1/' "$base/bin/chcon"
sed -i 's/REQUESTED/EXTRA/' "$base/bin/dumpsys"
if sh "$MODDIR/systemize-aa.sh" "$MODDIR"; then fail 'accepted a bad permission label'; fi
grep -Fq 'com.example.REQUESTED' "$aa" || fail 'lost Android Auto permission list'
if prepare pre-mount; then fail 'accepted label failure'; fi
expect "$state" label-failed
[ ! -e "$xml" ] || fail 'bad label exposed'
[ ! -e "$XAPPS_ADB_DIR/calls" ] || fail 'manual mount operation'
echo 'audio lifecycle checks passed'

# Exercise the very same role functions used at boot and during removal.
set +u
. "$MODDIR/lib/runtime.sh"
. "$MODDIR/lib/roles.sh"
cmd() {
    case "$2" in
        get-role-holders) echo "$holder" ;;
        add-role-holder) holder=$6 ;;
        remove-role-holder) holder="" ;;
        *) return 1 ;;
    esac
}
holder=$AA_PACKAGE
grant_role "$AA_ROLE" "$AA_PACKAGE" "$AA_RECORD"
release_role "$AA_ROLE" "$AA_PACKAGE" "$AA_RECORD"
[ "$holder" = "$AA_PACKAGE" ] || fail 'removed stock Android Auto role'
holder=""
grant_role "$AA_ROLE" "$AA_PACKAGE" "$AA_RECORD"
expect "$AA_RECORD" "$AA_PACKAGE"
release_role "$AA_ROLE" "$AA_PACKAGE" "$AA_RECORD"
[ -z "$holder" ] && [ ! -f "$AA_RECORD" ] || fail 'retained owned role'
grant_role "$CAP_ROLE" "$CAP_PACKAGE" "$CAP_RECORD"
holder=rom.other
release_role "$CAP_ROLE" "$CAP_PACKAGE" "$CAP_RECORD"
[ "$holder" = rom.other ] || fail 'overwrote user choice'
echo 'role ownership checks passed'

# No ownership record means a stock enrollment update must survive removal.
. "$MODDIR/lib/privapps.sh"
pm() { echo "$*" >> "$base/pm-log"; }
remove_enrollment_update com.android.hotwordenrollment.xgoogle
[ ! -f "$base/pm-log" ] || fail 'touched a stock enrollment package'
