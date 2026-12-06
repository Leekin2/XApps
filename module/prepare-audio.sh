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

copy_context() {
    ref="$1"
    dst="$2"
    if [ -n "$BB" ]; then
        "$BB" chcon --reference="$ref" "$dst" 2>/dev/null && return 0
    fi
    chcon --reference="$ref" "$dst" 2>/dev/null
}

for src in $CANDIDATES; do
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
    grep -Fq "HOTWORD_VOICE_UI" "$orig_src" 2>/dev/null || continue

    tmp="$MODDIR/audio-patch.$$.tmp"
    $AWK_BIN -f "$MODDIR/patch-audio.awk" "$orig_src" > "$tmp" 2>/dev/null
    res=$?
    if [ "$res" != "0" ] || [ ! -s "$tmp" ]; then
        rm -f "$tmp"
        continue
    fi

    # Only create an overlay if patch-audio.awk actually changed get_module_version (false -> true).
    if cmp -s "$orig_src" "$tmp" 2>/dev/null; then
        rm -f "$tmp"
        ALREADY_TRUE_COUNT=$((ALREADY_TRUE_COUNT + 1))
        continue
    fi

    target_dir=${target%/*}
    orig_dir="$MODDIR/audio-originals/${rel%/*}"
    sha_dir="$MODDIR/audio-patched/${rel%/*}"
    if ! mkdir -p "$target_dir" "$orig_dir" "$sha_dir" 2>/dev/null; then
        rm -f "$tmp"
        FAILED_COUNT=$((FAILED_COUNT + 1))
        continue
    fi

    if ! cp -f "$orig_src" "$MODDIR/audio-originals/$rel" 2>/dev/null || ! mv -f "$tmp" "$target" 2>/dev/null; then
        rm -f "$tmp" "$target"
        FAILED_COUNT=$((FAILED_COUNT + 1))
        continue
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
    copy_context "$src" "$target"

    digest=$(sha256sum "$target" 2>/dev/null)
    echo "${digest%% *}" > "$MODDIR/audio-patched/$rel.sha256" 2>/dev/null
    PATCHED_COUNT=$((PATCHED_COUNT + 1))
done

if [ "$PATCHED_COUNT" -gt 0 ]; then
    echo "prepared:$PATCHED_COUNT" > "$MODDIR/audio-state"
elif [ "$ALREADY_TRUE_COUNT" -gt 0 ]; then
    echo 'already-enabled' > "$MODDIR/audio-state"
elif [ "$FAILED_COUNT" -gt 0 ]; then
    echo 'io-failed' > "$MODDIR/audio-state"
else
    echo 'unsupported' > "$MODDIR/audio-state"
fi
fp=$(getprop ro.build.fingerprint 2>/dev/null)
[ -n "$fp" ] && printf '%s\n' "$fp" > "$MODDIR/audio-fp" 2>/dev/null
exit 0
