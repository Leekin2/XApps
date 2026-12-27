#!/system/bin/sh
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
. "$MODDIR/lib/runtime.sh"
. "$MODDIR/lib/device.sh"
. "$MODDIR/lib/overlay.sh"
. "$MODDIR/lib/audio.sh"

# Installation may see the previous module's files. Only a pre-mount pass
# reads an unmodified ROM, so never substitute saved originals at that stage.
phase=${1:-install}
case "$phase" in
    install|pre-mount) ;;
    *) exit 2 ;;
esac

discard_audio() {
    audio_prune "" || return 1
    rm -rf "${MODDIR:?}/audio"
    write_state "$MODDIR/audio-state" "$1"
}

fail_audio() {
    discard_audio "$1"
    exit 1
}

detect_soc
qspa_audio=$(getprop ro.boot.vendor.qspa.audio 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
hotword_ops=$(getprop ro.xapps.hotword_signal_ops 2>/dev/null | tr -d '\r')
if [ "$qspa_audio" = disabled ] || [ "$hotword_ops" = none ] ||
   [ "$IS_XRING" = 1 ] || [ "$IS_MTK" = 1 ]; then
    discard_audio unsupported
    exit $?
fi

# The sound card is sometimes not registered yet during post-fs-data.
BOARD=$(sed -n 's/.* \([A-Za-z0-9_-]*\)-snd-card.*/\1/p' "${XAPPS_CARDS:-/proc/asound/cards}" 2>/dev/null | head -n 1 | sed 's/-/_/g')
if [ -n "$BOARD" ]; then
    write_state "$MODDIR/audio-board" "$BOARD" || true
else
    BOARD=$(cat "$MODDIR/audio-board" 2>/dev/null)
fi
fp=$(getprop ro.build.fingerprint 2>/dev/null | tr -d '\r')
IDENTITY="v1|$fp|$BOARD"
SKUS=""
for prop in ro.board.platform ro.boot.product.vendor.sku ro.hardware.chipname ro.boot.hardware.sku; do
    sku=$(getprop "$prop" 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
    case "$sku" in ""|*[!a-z0-9_.-]*) continue ;; esac
    IDENTITY="$IDENTITY|$sku"
    SKUS="$SKUS $sku"
done

if [ "$phase" = pre-mount ] && [ ! -L "$AUDIO" ] && audio_check stock; then
    write_state "$MODDIR/audio-state" "$generation"
    exit $?
fi

AWK_BIN=$(find_awk) || fail_audio unsupported
WORK=$(mktemp -d "$MODDIR/.audio.XXXXXX") || fail_audio io-failed
trap 'rm -rf "$WORK"' EXIT
trap 'exit 1' HUP INT TERM
printf '%s\n' "$IDENTITY" > "$WORK/manifest" || fail_audio io-failed

# Only trust a backup when the visible XML matches the corresponding output.
# Old releases used one file, then a directory with per-file .sha256 sidecars.
original_at_install() {
    for old in "$ADB_DIR/modules/xapps" "$ADB_DIR/modules/xgoogle_companion" "$ADB_DIR/modules/coogle_companion"; do
        [ -d "$old" ] || continue
        if [ -f "$old/audio/manifest" ]; then
            while IFS='|' read -r before after path; do
                [ "$path" = "$1" ] && [ "$after" = "$2" ] && [ "$before" != "$after" ] || continue
                saved="$old/audio/originals/$path"
                is_sha256_hex "$before" && [ "$(sha256_of "$saved")" = "$before" ] || continue
                printf '%s\n' "$saved"
                return 0
            done < "$old/audio/manifest"
        fi
        saved="$old/audio-originals/$1"
        digest="$old/audio-patched/$1.sha256"
        if [ ! -f "$saved" ] && [ "$1" = odm/etc/resourcemanager.xml ]; then
            saved="$old/audio-original.xml"
            digest="$old/audio-patched.sha256"
        fi
        if [ -r "$saved" ] && [ "$(cat "$digest" 2>/dev/null)" = "$2" ]; then
            printf '%s\n' "$saved"
            return 0
        fi
    done
    return 1
}

# Collect candidate Qualcomm PAL resourcemanager XML files across ColorOS (/odm/etc/resourcemanager.xml)
# and HyperOS (/odm/etc/audio/sku_*/resourcemanager*.xml, /vendor/etc/audio/sku_*/resourcemanager*.xml).
# Prefer the active SoC SKU directory when it matches ro.board.platform / ro.boot.product.vendor.sku;
# otherwise scan all sku_* directories so newer SoCs (e.g. Xiaomi 17 / canoe) are never missed.
CANDIDATES=""
add_candidate() {
    [ -f "$1" ] && [ -r "$1" ] || return 0
    resolved=$(readlink -f "$1" 2>/dev/null) || return 0
    case "$resolved" in "$ROM_ROOT"/*) ;; *) return 0 ;; esac
    canonical=${resolved#"$ROM_ROOT/"}
    canonical=${canonical#system/}
    audio_path "$canonical" || return 0
    case " $CANDIDATES " in *" $canonical "*) return 0 ;; esac
    CANDIDATES="$CANDIDATES $canonical"
}

for f in "$ROM_ROOT"/odm/etc/resourcemanager*.xml "$ROM_ROOT"/vendor/etc/resourcemanager*.xml \
         "$ROM_ROOT"/odm/etc/audio/resourcemanager*.xml "$ROM_ROOT"/vendor/etc/audio/resourcemanager*.xml; do
    add_candidate "$f"
done

SKU_FOUND=0
ODM_FOUND=0
VENDOR_FOUND=0
for sku in $SKUS; do
    for dir in "$ROM_ROOT"/odm/etc/audio/sku_"$sku"* "$ROM_ROOT"/odm/etc/audio/"$sku"*; do
        [ -d "$dir" ] || continue
        for f in "$dir"/resourcemanager*.xml; do
            [ -f "$f" ] && [ -r "$f" ] || continue
            add_candidate "$f"
            SKU_FOUND=1
            ODM_FOUND=1
        done
    done
    for dir in "$ROM_ROOT"/vendor/etc/audio/sku_"$sku"* "$ROM_ROOT"/vendor/etc/audio/"$sku"*; do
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
    for f in "$ROM_ROOT"/odm/etc/audio/*/resourcemanager*.xml; do
        add_candidate "$f"
    done
fi
if [ "$VENDOR_FOUND" = "0" ]; then
    for f in "$ROM_ROOT"/vendor/etc/audio/*/resourcemanager*.xml; do
        add_candidate "$f"
    done
fi

# Keep known Qualcomm test boards out of the overlay when the sound card matches.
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
        if is_this_board "$f" && grep -Fq "HOTWORD_VOICE_UI" "$ROM_ROOT/$f" 2>/dev/null; then
            BOARD_FOUND=1
            break
        fi
    done
fi

PATCHED_COUNT=0
ALREADY_TRUE_COUNT=0
PUBLISHED=""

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

process_candidate() {
    rel="$1"
    src="$ROM_ROOT/$rel"
    [ "$BOARD_FOUND" = 1 ] && is_other_board "$src" && return 0
    orig_src="$src"
    if [ "$phase" = install ]; then
        current=$(sha256_of "$src") || fail_audio io-failed
        orig_src=$(original_at_install "$rel" "$current") || orig_src="$src"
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

    tmp="$WORK/output"
    if ! $AWK_BIN -v fix_lpi_dmic="$fix_lpi_dmic" -f "$MODDIR/patch-audio.awk" "$orig_src" > "$tmp"; then
        return 0  # Malformed/ambiguous stream; never guess.
    fi
    [ -s "$tmp" ] || fail_audio io-failed
    before=$(sha256_of "$orig_src") || fail_audio io-failed
    after=$(sha256_of "$tmp") || fail_audio io-failed
    if [ "$before" = "$after" ]; then
        ALREADY_TRUE_COUNT=$((ALREADY_TRUE_COUNT + 1))
    else
        mkdir -p "$WORK/originals/${rel%/*}" &&
            cp "$orig_src" "$WORK/originals/$rel" || fail_audio io-failed
        publish_overlay "$MODDIR" "$rel" "$tmp" "$src" u:object_r:vendor_configs_file:s0 ||
            case $? in 2) fail_audio label-failed ;; *) fail_audio io-failed ;; esac
        PUBLISHED="$PUBLISHED $rel"
        PATCHED_COUNT=$((PATCHED_COUNT + 1))
    fi
    printf '%s|%s|%s\n' "$before" "$after" "$rel" >> "$WORK/manifest" || fail_audio io-failed
}

for src in $CANDIDATES; do
    process_candidate "$src"
done

# If the matched sku_* directory had no HOTWORD_VOICE_UI entries, fall back to scanning
# all remaining sku_* / audio subdirs so multi-SKU or differently named SoCs are covered.
if [ "$SKU_FOUND" = "1" ] && [ "$PATCHED_COUNT" = "0" ] && [ "$ALREADY_TRUE_COUNT" = "0" ]; then
    PREV_CANDIDATES="$CANDIDATES"
    CANDIDATES=""
    for f in "$ROM_ROOT"/odm/etc/audio/*/resourcemanager*.xml "$ROM_ROOT"/vendor/etc/audio/*/resourcemanager*.xml; do
        add_candidate "$f"
    done
    for src in $CANDIDATES; do
        case " $PREV_CANDIDATES " in *" $src "*) continue ;; esac
        process_candidate "$src"
    done
fi

if [ "$PATCHED_COUNT" -gt 0 ]; then
    generation="staged:$PATCHED_COUNT"
elif [ "$ALREADY_TRUE_COUNT" -gt 0 ]; then
    generation=already-enabled
else
    discard_audio unsupported
    exit $?
fi
audio_prune "$PUBLISHED" || fail_audio io-failed
rm -f "$WORK/output"
checksum=$(sha256_of "$WORK/manifest") || fail_audio io-failed
write_state "$WORK/state" "$generation|$checksum" || fail_audio io-failed
rm -rf "${MODDIR:?}/audio" && mv "$WORK" "$AUDIO" || fail_audio io-failed
write_state "$MODDIR/audio-state" "$generation" || fail_audio io-failed
