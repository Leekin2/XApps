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
if [ -n "$BB" ] && "$BB" awk 'BEGIN { exit 0 }' > /dev/null 2>&1; then
    AWK_BIN="$BB awk"
elif command -v awk > /dev/null 2>&1; then
    AWK_BIN="awk"
fi
if [ -z "$AWK_BIN" ]; then
    echo 'unsupported' > "$MODDIR/audio-state"
    exit 0
fi

# Cleanly skip with 'unsupported' when the platform explicitly reports no audio DSP / SoundTrigger.
qspa_audio=$(getprop ro.boot.vendor.qspa.audio 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
hotword_ops=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
if [ "$qspa_audio" = "disabled" ] || [ "$hotword_ops" = "none" ]; then
    echo 'unsupported' > "$MODDIR/audio-state"
    fp=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
    [ -n "$fp" ] && printf '%s\n' "$fp" > "$MODDIR/audio-fp" 2>/dev/null
    exit 0
fi

SHA256_BIN=""
if command -v sha256sum > /dev/null 2>&1; then
    SHA256_BIN="sha256sum"
elif [ -n "$BB" ]; then
    SHA256_BIN="$BB sha256sum"
fi

CMP_BIN=""
if command -v cmp > /dev/null 2>&1; then
    CMP_BIN="cmp"
elif [ -n "$BB" ]; then
    CMP_BIN="$BB cmp"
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
    [ -f "$1" ] && [ -r "$1" ] || return 0
    case " $CANDIDATES " in
        *" $1 "*) return 0 ;;
    esac
    CANDIDATES="$CANDIDATES $1"
}

for f in /odm/etc/resourcemanager*.xml /vendor/etc/resourcemanager*.xml /odm/etc/audio/resourcemanager*.xml /vendor/etc/audio/resourcemanager*.xml; do
    add_candidate "$f"
done

SKU_FOUND=0
ODM_FOUND=0
VENDOR_FOUND=0
for prop in ro.board.platform ro.boot.product.vendor.sku ro.hardware.chipname ro.boot.hardware.sku; do
    sku=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$sku" in
        ""|*[!a-z0-9_.-]*) continue ;;
    esac
    for dir in /odm/etc/audio/sku_"$sku"* /odm/etc/audio/"$sku"*; do
        [ -d "$dir" ] || continue
        for f in "$dir"/resourcemanager*.xml; do
            [ -f "$f" ] && [ -r "$f" ] || continue
            add_candidate "$f"
            SKU_FOUND=1
            ODM_FOUND=1
        done
    done
    for dir in /vendor/etc/audio/sku_"$sku"* /vendor/etc/audio/"$sku"*; do
        [ -d "$dir" ] || continue
        for f in "$dir"/resourcemanager*.xml; do
            [ -f "$f" ] && [ -r "$f" ] || continue
            add_candidate "$f"
            SKU_FOUND=1
            VENDOR_FOUND=1
        done
    done
done

# Always ensure /odm/etc/audio and /vendor/etc/audio subdirectories are scanned independently when unmatched.
if [ "$ODM_FOUND" = "0" ]; then
    for f in /odm/etc/audio/*/resourcemanager*.xml; do
        add_candidate "$f"
    done
fi
if [ "$VENDOR_FOUND" = "0" ]; then
    for f in /vendor/etc/audio/*/resourcemanager*.xml; do
        add_candidate "$f"
    done
fi

# The audio service opens the one file named after the sound card: sun-mtp-snd-card -> resourcemanager_sun_mtp.xml.
# Its neighbours belong to Qualcomm's test boards; patching those does nothing here and only adds mounts.
BOARD=$(sed -n 's/.* \([A-Za-z0-9_-]*\)-snd-card.*/\1/p' /proc/asound/cards 2>/dev/null | head -n 1 | sed 's/-/_/g')
if [ -n "$BOARD" ]; then
    printf '%s\n' "$BOARD" > "$MODDIR/audio-board" 2>/dev/null
else
    # Too early in the boot for the sound card (refresh after a ROM update): use the name seen at install.
    BOARD=$(cat "$MODDIR/audio-board" 2>/dev/null)
fi

is_this_board() {
    board_name=${1##*/resourcemanager}
    board_name=${board_name%.xml}
    board_name=${board_name#_}
    case "${board_name}_" in "${BOARD}_"*) return 0 ;; esac
    case "${BOARD}_" in "${board_name}_"*) return 0 ;; esac
    return 1
}

# Only names known to be test boards count as "other"; anything unfamiliar is still patched.
is_other_board() {
    is_this_board "$1" && return 1
    case "${board_name}_" in
        *_mtp_*|*_qrd_*|*_cdp_*|*_idp_*|*_hdk_*|*_atp_*|*_rumi_*) return 0 ;;
    esac
    return 1
}

BOARD_FOUND=0
if [ -n "$BOARD" ]; then
    for f in $CANDIDATES; do
        if is_this_board "$f" && grep -Fq "HOTWORD_VOICE_UI" "$f" 2>/dev/null; then
            BOARD_FOUND=1
            break
        fi
    done
fi

if [ -z "$CANDIDATES" ]; then
    echo 'unsupported' > "$MODDIR/audio-state"
    fp=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
    [ -n "$fp" ] && printf '%s\n' "$fp" > "$MODDIR/audio-fp" 2>/dev/null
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

files_equal() {
    if [ -n "$CMP_BIN" ]; then
        $CMP_BIN -s "$1" "$2" 2>/dev/null
        return $?
    fi
    if [ -n "$SHA256_BIN" ]; then
        _fe1=$($SHA256_BIN "$1" 2>/dev/null); _fe1=${_fe1%% *}
        _fe2=$($SHA256_BIN "$2" 2>/dev/null); _fe2=${_fe2%% *}
        [ -n "$_fe1" ] && [ "$_fe1" = "$_fe2" ]
        return $?
    fi
    return 1
}

prune_empty_dirs() {
    _ped_dir="$1"
    _ped_stop="$2"
    while [ -n "$_ped_dir" ] && [ "$_ped_dir" != "$_ped_stop" ] && [ "$_ped_dir" != "/" ]; do
        rmdir "$_ped_dir" 2>/dev/null || break
        _ped_next=${_ped_dir%/*}
        [ "$_ped_next" = "$_ped_dir" ] && break
        _ped_dir="$_ped_next"
    done
}

# Evaluates a single board mixer_paths file plus optional static/dynamic overlays.
# Returns "fix" only when va-mic-mono-lpi uses unwired MSM_DMIC (without SWR_MIC) AND
# va-mic-dmic-lpi is genuinely wired to SWR_MIC (directly or via <path name="va-mic-dmic" />).
check_mixer_lpi_dmic_pair() {
    $AWK_BIN '
        {
            line = $0
            while (in_comment) {
                c_end = index(line, "-->")
                if (c_end > 0) {
                    line = substr(line, c_end + 3)
                    in_comment = 0
                } else {
                    line = ""
                    break
                }
            }
            while ((c_start = index(line, "<!--")) > 0) {
                c_end = index(substr(line, c_start + 4), "-->")
                if (c_end > 0) {
                    line = substr(line, 1, c_start - 1) substr(line, c_start + 4 + c_end + 2)
                } else {
                    line = substr(line, 1, c_start - 1)
                    in_comment = 1
                    break
                }
            }
            if (line ~ /<path[ \t]+[^>]*name=["\047]va-mic-mono-lpi["\047][^>]*>/ && line !~ /<path[ \t]+[^>]*name=["\047]va-mic-mono-lpi["\047][^>]*\/>/) {
                in_mono = 1; mono_seen = 1; mono_dmic = 0; mono_swr = 0
            }
            if (in_mono && line ~ /MSM_DMIC/) mono_dmic = 1
            if (in_mono && line ~ /SWR_MIC/) mono_swr = 1
            if (in_mono && line ~ /<\/path>/) in_mono = 0

            if (line ~ /<path[ \t]+[^>]*name=["\047]va-mic-dmic-lpi["\047][^>]*>/ && line !~ /<path[ \t]+[^>]*name=["\047]va-mic-dmic-lpi["\047][^>]*\/>/) {
                in_dmic_lpi = 1; dmic_lpi_seen = 1; dmic_lpi_swr = 0; dmic_lpi_dmic = 0; dmic_lpi_ref_dmic = 0
            }
            if (in_dmic_lpi && line ~ /SWR_MIC/) dmic_lpi_swr = 1
            if (in_dmic_lpi && line ~ /MSM_DMIC/) dmic_lpi_dmic = 1
            if (in_dmic_lpi && line ~ /<path[ \t]+[^>]*name=["\047]va-mic-dmic["\047][^>]*\/>/) dmic_lpi_ref_dmic = 1
            if (in_dmic_lpi && line ~ /<\/path>/) in_dmic_lpi = 0

            if (line ~ /<path[ \t]+[^>]*name=["\047]va-mic-dmic["\047][^>]*>/ && line !~ /<path[ \t]+[^>]*name=["\047]va-mic-dmic["\047][^>]*\/>/) {
                in_dmic = 1; dmic_swr = 0
            }
            if (in_dmic && line ~ /SWR_MIC/) dmic_swr = 1
            if (in_dmic && line ~ /<\/path>/) in_dmic = 0
        }
        END {
            if (!mono_seen) {
                print "none"
            } else {
                dmic_lpi_ok = dmic_lpi_seen && !dmic_lpi_dmic && (dmic_lpi_swr || (dmic_lpi_ref_dmic && dmic_swr))
                print (mono_dmic && !mono_swr && dmic_lpi_ok) ? "fix" : "ok"
            }
        }
    ' "$@" 2>/dev/null
}

# The patched copies stay out of $MODDIR/system: post-fs-data.sh mounts them file by file. One file under
# system/vendor or system/odm would make overlay mount modules cover that whole partition (see #6).
process_candidate() {
    src="$1"
    [ "$BOARD_FOUND" = "1" ] && is_other_board "$src" && return 0
    rel=${src#/}
    target="$MODDIR/audio-patched/$rel"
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
        if [ -r "$old_orig" ] && [ -r "$old_sha" ] && [ -n "$SHA256_BIN" ]; then
            current=$($SHA256_BIN "$src" 2>/dev/null); current=${current%% *}
            previous=$(cat "$old_sha" 2>/dev/null | tr -d '\r')
            [ -n "$current" ] && [ "$current" = "$previous" ] && orig_src="$old_orig"
        fi
    fi

    # Skip files that do not define HOTWORD_VOICE_UI.
    grep -Fq "HOTWORD_VOICE_UI" "$orig_src" 2>/dev/null || return 0

    # Detect devices (e.g. Xiaomi 17 Pro Max / canoe) where mixer_paths left va-mic-mono-lpi
    # wired to an unpopulated MSM_DMIC while va-mic-dmic-lpi uses the real SWR_MIC analog mics.
    # Match the board-specific mixer_paths file for $src (or evaluate each board file independently)
    # so alphabetically later board variants (e.g. qrd) never overwrite the active board (e.g. mtp).
    fix_lpi_dmic=0
    src_dir=${src%/*}
    src_base=${src##*/}
    rm_suffix=${src_base#resourcemanager}
    ov_static=""
    ov_dynamic=""
    [ -f "$src_dir/mixer_paths_overlay_static.xml" ] && [ -r "$src_dir/mixer_paths_overlay_static.xml" ] && ov_static="$src_dir/mixer_paths_overlay_static.xml"
    [ -f "$src_dir/mixer_paths_overlay_dynamic.xml" ] && [ -r "$src_dir/mixer_paths_overlay_dynamic.xml" ] && ov_dynamic="$src_dir/mixer_paths_overlay_dynamic.xml"

    matched_mixer=""
    if [ -n "$rm_suffix" ] && [ -f "$src_dir/mixer_paths${rm_suffix}" ] && [ -r "$src_dir/mixer_paths${rm_suffix}" ]; then
        matched_mixer="$src_dir/mixer_paths${rm_suffix}"
    else
        case "$rm_suffix" in
            *_*)
                board_tail=${rm_suffix##*_}
                if [ -f "$src_dir/mixer_paths_${board_tail}" ] && [ -r "$src_dir/mixer_paths_${board_tail}" ]; then
                    matched_mixer="$src_dir/mixer_paths_${board_tail}"
                fi
                ;;
        esac
    fi

    if [ -n "$matched_mixer" ]; then
        set -- "$matched_mixer"
        [ -n "$ov_static" ] && set -- "$@" "$ov_static"
        [ -n "$ov_dynamic" ] && set -- "$@" "$ov_dynamic"
        [ "$(check_mixer_lpi_dmic_pair "$@")" = "fix" ] && fix_lpi_dmic=1
    else
        seen_fix=0
        seen_ok=0
        base_count=0
        for mf in "$src_dir"/mixer_paths*.xml; do
            [ -f "$mf" ] && [ -r "$mf" ] || continue
            case "${mf##*/}" in
                mixer_paths_overlay_static.xml|mixer_paths_overlay_dynamic.xml) continue ;;
            esac
            base_count=$((base_count + 1))
            set -- "$mf"
            [ -n "$ov_static" ] && set -- "$@" "$ov_static"
            [ -n "$ov_dynamic" ] && set -- "$@" "$ov_dynamic"
            case "$(check_mixer_lpi_dmic_pair "$@")" in
                fix) seen_fix=1 ;;
                ok) seen_ok=1 ;;
            esac
        done
        if [ "$base_count" = "0" ] && [ -n "$ov_static$ov_dynamic" ]; then
            set --
            [ -n "$ov_static" ] && set -- "$@" "$ov_static"
            [ -n "$ov_dynamic" ] && set -- "$@" "$ov_dynamic"
            case "$(check_mixer_lpi_dmic_pair "$@")" in
                fix) seen_fix=1 ;;
                ok) seen_ok=1 ;;
            esac
        fi
        [ "$seen_fix" = "1" ] && [ "$seen_ok" = "0" ] && fix_lpi_dmic=1
    fi

    tmp="$MODDIR/audio-patch.$$.tmp"
    $AWK_BIN -v fix_lpi_dmic="$fix_lpi_dmic" -f "$MODDIR/patch-audio.awk" "$orig_src" > "$tmp" 2>/dev/null
    res=$?
    if [ "$res" != "0" ] || [ ! -s "$tmp" ]; then
        rm -f "$tmp"
        return 0
    fi

    # Only keep a copy if patch-audio.awk actually changed the XML.
    if files_equal "$orig_src" "$tmp"; then
        rm -f "$tmp"
        ALREADY_TRUE_COUNT=$((ALREADY_TRUE_COUNT + 1))
        return 0
    fi

    target_dir=${target%/*}
    orig_dir="$MODDIR/audio-originals/${rel%/*}"
    if ! mkdir -p "$target_dir" "$orig_dir" 2>/dev/null; then
        rm -f "$tmp"
        prune_empty_dirs "$target_dir" "$MODDIR/audio-patched"
        prune_empty_dirs "$orig_dir" "$MODDIR/audio-originals"
        FAILED_COUNT=$((FAILED_COUNT + 1))
        return 0
    fi

    orig_dst="$MODDIR/audio-originals/$rel"
    if { ! same_file "$orig_src" "$orig_dst" && ! cp -f "$orig_src" "$orig_dst" 2>/dev/null; } || ! mv -f "$tmp" "$target" 2>/dev/null; then
        rm -f "$tmp" "$target"
        prune_empty_dirs "$target_dir" "$MODDIR/audio-patched"
        FAILED_COUNT=$((FAILED_COUNT + 1))
        return 0
    fi

    chmod 0644 "$target" 2>/dev/null
    if ! copy_context "$src" "$target"; then
        rm -f "$target" "$target.sha256"
        prune_empty_dirs "$target_dir" "$MODDIR/audio-patched"
        LABEL_FAILED_COUNT=$((LABEL_FAILED_COUNT + 1))
        FAILED_COUNT=$((FAILED_COUNT + 1))
        return 0
    fi

    if [ -n "$SHA256_BIN" ]; then
        digest=$($SHA256_BIN "$target" 2>/dev/null)
        [ -n "${digest%% *}" ] && printf '%s\n' "${digest%% *}" > "$target.sha256" 2>/dev/null
    fi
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
fp=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
[ -n "$fp" ] && printf '%s\n' "$fp" > "$MODDIR/audio-fp" 2>/dev/null
exit 0
