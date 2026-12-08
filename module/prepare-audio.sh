#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.

# BusyBox ships in a different place per root manager (KernelSU, APatch, Magisk).
BB=""
for candidate in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do
    if [ -x "$candidate" ]; then BB="$candidate"; break; fi
done
[ -n "$BB" ] || BB=$(command -v busybox 2>/dev/null || true)

AWK_BIN=""
if [ -n "$BB" ]; then
    AWK_BIN="$BB awk"
elif command -v awk > /dev/null 2>&1; then
    AWK_BIN="awk"
fi
if [ -z "$AWK_BIN" ]; then
    echo 'unsupported' > "$MODDIR/audio-state"
    exit 0
fi

# The installed copy of this module, else the xgoogle_companion module it replaced.
OLD=""
for candidate in /data/adb/modules/xapps /data/adb/modules/xgoogle_companion; do
    if [ -d "$candidate/audio-originals" ] || [ -r "$candidate/audio-original.xml" ]; then
        OLD="$candidate"
        break
    fi
done

# Collect candidate Qualcomm PAL resourcemanager XML files across ColorOS (/odm/etc/resourcemanager.xml)
# and HyperOS (/odm/etc/audio/sku_*/resourcemanager*.xml, /vendor/etc/audio/sku_*/resourcemanager*.xml).
# Prefer the active SoC SKU directory when it matches ro.board.platform / ro.boot.product.vendor.sku;
# otherwise scan all sku_* directories so newer SoCs (e.g. Xiaomi 17 / canoe) are never missed.
CANDIDATES=""
add_candidate() {
    [ -r "$1" ] || return 0
    case " $CANDIDATES " in
        *" $1 "*) return 0 ;;
    esac
    CANDIDATES="$CANDIDATES $1"
}

for f in /odm/etc/resourcemanager*.xml /vendor/etc/resourcemanager*.xml /odm/etc/audio/resourcemanager*.xml /vendor/etc/audio/resourcemanager*.xml; do
    add_candidate "$f"
done

SKU_FOUND=0
for prop in ro.board.platform ro.boot.product.vendor.sku ro.hardware.chipname; do
    sku=$(getprop "$prop" 2>/dev/null | tr '[:upper:]' '[:lower:]')
    [ -n "$sku" ] || continue
    for dir in /odm/etc/audio/sku_"$sku"* /vendor/etc/audio/sku_"$sku"*; do
        [ -d "$dir" ] || continue
        for f in "$dir"/resourcemanager*.xml; do
            [ -r "$f" ] || continue
            add_candidate "$f"
            SKU_FOUND=1
        done
    done
done

if [ "$SKU_FOUND" = "0" ]; then
    for f in /odm/etc/audio/*/resourcemanager*.xml /vendor/etc/audio/*/resourcemanager*.xml; do
        add_candidate "$f"
    done
fi

if [ -z "$CANDIDATES" ]; then
    echo 'missing' > "$MODDIR/audio-state"
    exit 0
fi

PATCHED_COUNT=0
ALREADY_TRUE_COUNT=0
FAILED_COUNT=0
LABEL_FAILED_COUNT=0

same_file() {
    [ "$1" = "$2" ] && return 0
    r1=$(readlink -f "$1" 2>/dev/null)
    r2=$(readlink -f "$2" 2>/dev/null)
    [ -n "$r1" ] && [ "$r1" = "$r2" ]
}

copy_context() {
    ref="$1"
    dst="$2"
    ctx=$(/system/bin/ls -dZ "$ref" 2>/dev/null || ls -dZ "$ref" 2>/dev/null)
    ctx=${ctx%% *}
    case "$ctx" in
        u:object_r:*:s0*) ;;
        *) ctx="u:object_r:vendor_configs_file:s0" ;;
    esac
    chown 0:0 "$dst" 2>/dev/null || true
    chcon "$ctx" "$dst" 2>/dev/null || { [ -n "$BB" ] && "$BB" chcon "$ctx" "$dst" 2>/dev/null; }
}

process_candidate() {
    src="$1"
    rel=${src#/}
    target="$MODDIR/system/$rel"
    orig_src="$src"

    # Reuse saved original snapshot when the live file matches our previously patched output.
    if [ -n "$OLD" ]; then
        old_orig="$OLD/audio-originals/$rel"
        old_sha="$OLD/audio-patched/$rel.sha256"
        # Backward compatibility with 1.0.7 single-file layout (/odm/etc/resourcemanager.xml).
        if [ "$src" = "/odm/etc/resourcemanager.xml" ] && [ ! -r "$old_orig" ] && [ -r "$OLD/audio-original.xml" ]; then
            old_orig="$OLD/audio-original.xml"
            old_sha="$OLD/audio-patched.sha256"
        fi
        if [ -r "$old_orig" ] && [ -r "$old_sha" ]; then
            current=$(sha256sum "$src" 2>/dev/null); current=${current%% *}
            previous=$(cat "$old_sha" 2>/dev/null)
            [ -n "$current" ] && [ "$current" = "$previous" ] && orig_src="$old_orig"
        fi
    fi

    # Skip files that do not define HOTWORD_VOICE_UI.
    grep -Fq "HOTWORD_VOICE_UI" "$orig_src" 2>/dev/null || return 0

    # Detect devices (e.g. Xiaomi 17 Pro Max / canoe) where mixer_paths left va-mic-mono-lpi
    # wired to an unpopulated MSM_DMIC while va-mic-dmic uses the real SWR_MIC analog mics.
    # Read base mixer_paths*.xml first and overlay files last so overrides win cleanly.
    fix_lpi_dmic=0
    src_dir=${src%/*}
    mixer_files=""
    for mf in "$src_dir"/mixer_paths*.xml; do
        [ -r "$mf" ] || continue
        case "${mf##*/}" in
            mixer_paths_overlay_static.xml|mixer_paths_overlay_dynamic.xml) continue ;;
        esac
        mixer_files="$mixer_files $mf"
    done
    [ -r "$src_dir/mixer_paths_overlay_static.xml" ] && mixer_files="$mixer_files $src_dir/mixer_paths_overlay_static.xml"
    [ -r "$src_dir/mixer_paths_overlay_dynamic.xml" ] && mixer_files="$mixer_files $src_dir/mixer_paths_overlay_dynamic.xml"
    if [ -n "$mixer_files" ]; then
        # shellcheck disable=SC2086
        fix_lpi_dmic=$($AWK_BIN '
            /<path[ \t]+name="va-mic-mono-lpi"[^>]*>/ && !/\/>/ { in_mono=1; mono_dmic=0; mono_swr=0 }
            in_mono && /MSM_DMIC/ { mono_dmic=1 }
            in_mono && /SWR_MIC/ { mono_swr=1 }
            in_mono && /<\/path>/ { in_mono=0 }
            /<path[ \t]+name="va-mic-dmic"[^>]*>/ && !/\/>/ { in_dmic=1; dmic_swr=0 }
            in_dmic && /SWR_MIC/ { dmic_swr=1 }
            in_dmic && /<\/path>/ { in_dmic=0 }
            END { print (mono_dmic && !mono_swr && dmic_swr) ? 1 : 0 }
        ' $mixer_files 2>/dev/null)
        [ "$fix_lpi_dmic" = "1" ] || fix_lpi_dmic=0
    fi

    tmp="$MODDIR/audio-patch.$$.tmp"
    $AWK_BIN -v fix_lpi_dmic="$fix_lpi_dmic" -f "$MODDIR/patch-audio.awk" "$orig_src" > "$tmp" 2>/dev/null
    res=$?
    if [ "$res" != "0" ] || [ ! -s "$tmp" ]; then
        rm -f "$tmp"
        return 0
    fi

    # Only create an overlay if patch-audio.awk actually changed the XML.
    if cmp -s "$orig_src" "$tmp" 2>/dev/null; then
        rm -f "$tmp"
        ALREADY_TRUE_COUNT=$((ALREADY_TRUE_COUNT + 1))
        return 0
    fi

    target_dir=${target%/*}
    orig_dir="$MODDIR/audio-originals/${rel%/*}"
    sha_dir="$MODDIR/audio-patched/${rel%/*}"
    if ! mkdir -p "$target_dir" "$orig_dir" "$sha_dir" 2>/dev/null; then
        rm -f "$tmp"
        FAILED_COUNT=$((FAILED_COUNT + 1))
        return 0
    fi

    orig_dst="$MODDIR/audio-originals/$rel"
    if { ! same_file "$orig_src" "$orig_dst" && ! cp -f "$orig_src" "$orig_dst" 2>/dev/null; } || ! mv -f "$tmp" "$target" 2>/dev/null; then
        rm -f "$tmp" "$target"
        FAILED_COUNT=$((FAILED_COUNT + 1))
        return 0
    fi

    # Set permissions and SELinux contexts on each created directory up to $rel.
    walk=""
    old_ifs=$IFS
    IFS=/
    for part in ${rel%/*}; do
        walk="${walk:+$walk/}$part"
        chmod 0755 "$MODDIR/system/$walk" 2>/dev/null
        [ -e "/$walk" ] && copy_context "/$walk" "$MODDIR/system/$walk"
    done
    IFS=$old_ifs
    chmod 0644 "$target" 2>/dev/null
    if ! copy_context "$src" "$target"; then
        rm -f "$target" "$MODDIR/audio-patched/$rel.sha256"
        LABEL_FAILED_COUNT=$((LABEL_FAILED_COUNT + 1))
        FAILED_COUNT=$((FAILED_COUNT + 1))
        return 0
    fi

    digest=$(sha256sum "$target" 2>/dev/null)
    echo "${digest%% *}" > "$MODDIR/audio-patched/$rel.sha256" 2>/dev/null
    PATCHED_COUNT=$((PATCHED_COUNT + 1))
}

for src in $CANDIDATES; do
    process_candidate "$src"
done

# If the matched sku_* directory had no HOTWORD_VOICE_UI entries, fall back to scanning
# all remaining sku_* / audio subdirs so multi-SKU or differently named SoCs are covered.
if [ "$SKU_FOUND" = "1" ] && [ "$PATCHED_COUNT" = "0" ] && [ "$ALREADY_TRUE_COUNT" = "0" ]; then
    PREV_CANDIDATES="$CANDIDATES"
    CANDIDATES=""
    for f in /odm/etc/audio/*/resourcemanager*.xml /vendor/etc/audio/*/resourcemanager*.xml; do
        case " $PREV_CANDIDATES " in
            *" $f "*) continue ;;
        esac
        add_candidate "$f"
    done
    for src in $CANDIDATES; do
        process_candidate "$src"
    done
fi

if [ "$PATCHED_COUNT" -gt 0 ]; then
    echo "prepared:$PATCHED_COUNT" > "$MODDIR/audio-state"
elif [ "$ALREADY_TRUE_COUNT" -gt 0 ]; then
    echo 'already-enabled' > "$MODDIR/audio-state"
elif [ "$LABEL_FAILED_COUNT" -gt 0 ]; then
    echo 'label-failed' > "$MODDIR/audio-state"
elif [ "$FAILED_COUNT" -gt 0 ]; then
    echo 'io-failed' > "$MODDIR/audio-state"
else
    echo 'unsupported' > "$MODDIR/audio-state"
fi
fp=$(getprop ro.build.fingerprint 2>/dev/null)
[ -n "$fp" ] && printf '%s\n' "$fp" > "$MODDIR/audio-fp" 2>/dev/null
exit 0
